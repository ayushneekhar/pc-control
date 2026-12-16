"""Scoped Amazon Echo bridge for Ayush's Echo Dot (`aioamazondevices`).

Design invariants:
- Strictly targets ONLY the single pinned Echo serial number (`Ayush's Echo Dot`,
  192.168.0.11, MAC 08:a6:bc:f4:68:d7). Never broadcasts to all devices, never
  falls back to an arbitrary/default device, and refuses multi-device clusters
  or blocked household Echoes (e.g., Shivam's Echo Dot).
- Runs gracefully in standby mode when `~/.config/pc-control/echo-auth.json` is
  absent or incomplete, so `pc-api` always starts cleanly with zero crashes.
- Enforces configurable Quiet Hours (default 23:30-08:00 IST) and Home/Away
  presence gating for non-urgent speech/announcements.
- Exposes native Alexa room light control via `text_command` targeting the
  configured bedroom light name (default `"Ayush's Bedroom Light"`), avoiding
  any local Tuya key extraction or risk to other rooms' bulbs.
"""

from __future__ import annotations

import asyncio
import base64
import copy
import datetime
import glob
import hashlib
import hmac
import json
import os
import re
import struct
import sys
import threading
import time
from pathlib import Path
from typing import Any, Callable

try:
    from zoneinfo import ZoneInfo
except ImportError:  # pragma: no cover
    ZoneInfo = None  # type: ignore[assignment,misc]


DEFAULT_ECHO_NAME = "Ayush's Echo Dot"
DEFAULT_ECHO_IP = "192.168.0.11"
DEFAULT_ECHO_MAC = "08:a6:bc:f4:68:d7"
DEFAULT_BLOCKED_NAMES = ("Shivam's Echo Dot", "Shivam")
DEFAULT_BEDROOM_LIGHT = "Ayush's Bedroom Light"
DEFAULT_QUIET_START = "23:30"
DEFAULT_QUIET_END = "08:00"
DEFAULT_TIMEZONE = "Asia/Kolkata"
DEFAULT_SITE = "amazon.in"
DEFAULT_LANGUAGE = "en-IN"

DEFAULT_CONF_DIR = os.path.expanduser("~/.config/pc-control")
DEFAULT_DATA_DIR = os.path.expanduser("~/.local/share/pc-control")
DEFAULT_CONFIG_PATH = os.path.join(DEFAULT_CONF_DIR, "echo-config.json")
DEFAULT_AUTH_PATH = os.path.join(DEFAULT_CONF_DIR, "echo-auth.json")
DEFAULT_STATE_DIR = os.path.join(DEFAULT_DATA_DIR, "echo-state")
DEFAULT_VENV_DIR = os.path.join(DEFAULT_DATA_DIR, "echo-venv")

_HHMM_RE = re.compile(r"^([01]\d|2[0-3]):([0-5]\d)$")
_DEVICE_CACHE_TTL_SEC = 300.0
_IST_FIXED_TZ = datetime.timezone(datetime.timedelta(hours=5, minutes=30))


def _ensure_aioamazondevices_path() -> None:
    """Make `aioamazondevices` importable even under `/usr/bin/python3 -I`."""
    try:
        import aioamazondevices  # noqa: F401
        return
    except ImportError:
        pass

    py_ver = f"python{sys.version_info.major}.{sys.version_info.minor}"
    candidates: list[str] = []

    env_dir = os.environ.get("PCAPI_ECHO_VENV_DIR", "").strip()
    if env_dir:
        base = os.path.expanduser(env_dir)
        candidates.append(os.path.join(base, "lib", py_ver, "site-packages"))
        candidates.append(base)

    home = os.path.expanduser("~")
    candidates.extend([
        os.path.join(home, ".local", "share", "pc-control", "echo-venv", "lib", py_ver, "site-packages"),
        os.path.join(home, ".local", "share", "pc-control", "venv", "lib", py_ver, "site-packages"),
        os.path.join(home, ".local", "lib", py_ver, "site-packages"),
    ])
    candidates.extend(
        sorted(glob.glob(os.path.join(home, ".local", "share", "pc-control", "echo-venv", "lib", "python*", "site-packages")))
    )

    for path in candidates:
        if path and os.path.isdir(path) and path not in sys.path:
            sys.path.append(path)
            try:
                import aioamazondevices  # noqa: F401
                return
            except ImportError:
                continue


_ensure_aioamazondevices_path()

try:
    import aiohttp
    from aioamazondevices.api import AmazonEchoApi
    from aioamazondevices.structures import AmazonSaveDataConfig

    AIOAMAZONDEVICES_AVAILABLE = True
    _IMPORT_ERROR: str | None = None
except Exception as _exc:  # pragma: no cover - graceful degradation if package missing
    aiohttp = None  # type: ignore[assignment]
    AmazonEchoApi = None  # type: ignore[assignment,misc]
    AmazonSaveDataConfig = None  # type: ignore[assignment,misc]
    AIOAMAZONDEVICES_AVAILABLE = False
    _IMPORT_ERROR = f"{type(_exc).__name__}: {_exc}"


def _atomic_write_json(path: str, data: dict[str, Any], mode: int = 0o600) -> None:
    parent = os.path.dirname(os.path.abspath(path))
    os.makedirs(parent, mode=0o700, exist_ok=True)
    tmp = f"{path}.tmp.{os.getpid()}.{threading.get_ident()}"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, indent=2, ensure_ascii=False)
            f.write("\n")
        os.chmod(tmp, mode)
        os.replace(tmp, path)
    finally:
        if os.path.exists(tmp):
            try:
                os.unlink(tmp)
            except OSError:
                pass


def _load_json_dict(path: str) -> dict[str, Any] | None:
    try:
        with open(path, encoding="utf-8") as f:
            raw = json.load(f)
        return raw if isinstance(raw, dict) else None
    except (OSError, ValueError):
        return None


def generate_totp(secret: str, *, for_time: float | None = None, step: int = 30, digits: int = 6) -> str:
    """RFC 6238 TOTP generator in pure stdlib (for automated Amazon 2FA login)."""
    cleaned = re.sub(r"[\s-]+", "", str(secret or "")).upper()
    if not cleaned:
        raise ValueError("empty TOTP secret")
    pad = "=" * ((8 - len(cleaned) % 8) % 8)
    key = base64.b32decode(cleaned + pad, casefold=True)
    ts = int(time.time() if for_time is None else for_time)
    counter = ts // step
    digest = hmac.new(key, struct.pack(">Q", counter), hashlib.sha1).digest()
    offset = digest[-1] & 0x0F
    code_int = struct.unpack(">I", digest[offset : offset + 4])[0] & 0x7FFFFFFF
    return str(code_int % (10 ** digits)).zfill(digits)


def _get_timezone(tz_name: str | None) -> datetime.tzinfo:
    name = str(tz_name or DEFAULT_TIMEZONE).strip() or DEFAULT_TIMEZONE
    if ZoneInfo is not None:
        try:
            return ZoneInfo(name)
        except Exception:
            pass
    if name in ("Asia/Kolkata", "Asia/Calcutta", "IST"):
        return _IST_FIXED_TZ
    return datetime.timezone.utc


def _parse_hhmm(value: Any, fallback: str) -> tuple[int, int]:
    s = str(value or "").strip()
    m = _HHMM_RE.fullmatch(s)
    if not m:
        m = _HHMM_RE.fullmatch(fallback)
        assert m is not None
    return int(m.group(1)), int(m.group(2))


def default_echo_config() -> dict[str, Any]:
    return {
        "pinned_serial": "",
        "pinned_device_name": DEFAULT_ECHO_NAME,
        "expected_ip": DEFAULT_ECHO_IP,
        "expected_mac": DEFAULT_ECHO_MAC,
        "blocked_serials": [],
        "blocked_names": list(DEFAULT_BLOCKED_NAMES),
        "bedroom_light_name": DEFAULT_BEDROOM_LIGHT,
        "quiet_hours": {
            "enabled": True,
            "start": DEFAULT_QUIET_START,
            "end": DEFAULT_QUIET_END,
            "timezone": DEFAULT_TIMEZONE,
        },
        "presence_gating": True,
        "site": DEFAULT_SITE,
        "language": DEFAULT_LANGUAGE,
    }


def _merge_config(raw: dict[str, Any] | None) -> dict[str, Any]:
    cfg = default_echo_config()
    if not isinstance(raw, dict):
        return cfg
    for key in (
        "pinned_serial",
        "pinned_device_name",
        "expected_ip",
        "expected_mac",
        "bedroom_light_name",
        "site",
        "language",
    ):
        val = raw.get(key)
        if isinstance(val, str):
            cfg[key] = val.strip()
    if isinstance(raw.get("presence_gating"), bool):
        cfg["presence_gating"] = raw["presence_gating"]
    if isinstance(raw.get("blocked_serials"), list):
        cfg["blocked_serials"] = [str(x).strip() for x in raw["blocked_serials"] if str(x).strip()]
    if isinstance(raw.get("blocked_names"), list):
        names = [str(x).strip() for x in raw["blocked_names"] if str(x).strip()]
        # Always keep Shivam's Echo blocked unless explicitly stripped from list (preserve safety defaults)
        for req in DEFAULT_BLOCKED_NAMES:
            if not any(req.lower() == n.lower() for n in names):
                names.append(req)
        cfg["blocked_names"] = names
    qh = raw.get("quiet_hours")
    if isinstance(qh, dict):
        if isinstance(qh.get("enabled"), bool):
            cfg["quiet_hours"]["enabled"] = qh["enabled"]
        if isinstance(qh.get("start"), str) and _HHMM_RE.fullmatch(qh["start"].strip()):
            cfg["quiet_hours"]["start"] = qh["start"].strip()
        if isinstance(qh.get("end"), str) and _HHMM_RE.fullmatch(qh["end"].strip()):
            cfg["quiet_hours"]["end"] = qh["end"].strip()
        if isinstance(qh.get("timezone"), str) and qh["timezone"].strip():
            cfg["quiet_hours"]["timezone"] = qh["timezone"].strip()
    return cfg


def build_light_command_phrase(
    action: str,
    light_name: str,
    *,
    brightness: int | float | None = None,
    color_temp: str | None = None,
) -> tuple[bool, str]:
    """Translate a semantic light action into a natural Alexa command targeting `light_name`."""
    light = str(light_name or "").strip()
    if not light:
        return False, "bedroom light name is not configured"
    act = str(action or "").strip().lower()
    if act in ("on", "turn_on", "turn-on"):
        if brightness is not None:
            pct = max(1, min(100, int(round(float(brightness)))))
            if color_temp:
                return True, f"set {light} to {pct} percent {str(color_temp).strip()}"
            return True, f"set {light} to {pct} percent"
        return True, f"turn on {light}"
    if act in ("off", "turn_off", "turn-off"):
        return True, f"turn off {light}"
    if act in ("dim", "cinema", "movie"):
        pct = 10 if brightness is None else max(1, min(100, int(round(float(brightness)))))
        return True, f"dim {light} to {pct} percent"
    if act in ("daylight", "focus", "bright"):
        pct = 100 if brightness is None else max(1, min(100, int(round(float(brightness)))))
        temp = str(color_temp or "daylight").strip() or "daylight"
        return True, f"set {light} to {pct} percent {temp}"
    if act in ("warm", "amber", "relax"):
        pct = 40 if brightness is None else max(1, min(100, int(round(float(brightness)))))
        return True, f"set {light} to {pct} percent warm white"
    if act == "brightness":
        if brightness is None:
            return False, "brightness (0..100) is required"
        pct = max(0, min(100, int(round(float(brightness)))))
        if pct == 0:
            return True, f"turn off {light}"
        return True, f"set {light} to {pct} percent"
    return False, f"unsupported light action: {action!r}"


class EchoSecurityError(ValueError):
    """Raised when an Echo operation violates serial pinning or single-device isolation."""


class EchoBridge:
    """Thread-safe synchronous facade over `aioamazondevices` strictly pinned to one Echo."""

    def __init__(
        self,
        *,
        config_path: str | None = None,
        auth_path: str | None = None,
        state_dir: str | None = None,
        presence_fn: Callable[[], Any] | None = None,
        clock_fn: Callable[[], datetime.datetime] | None = None,
        api_factory: Callable[..., Any] | None = None,
    ) -> None:
        self.config_path = os.path.expanduser(
            config_path or os.environ.get("PCAPI_ECHO_CONFIG", DEFAULT_CONFIG_PATH)
        )
        self.auth_path = os.path.expanduser(
            auth_path or os.environ.get("PCAPI_ECHO_AUTH", DEFAULT_AUTH_PATH)
        )
        self.state_dir = os.path.expanduser(
            state_dir or os.environ.get("PCAPI_ECHO_STATE_DIR", DEFAULT_STATE_DIR)
        )
        self._presence_fn = presence_fn
        self._clock_fn = clock_fn
        self._api_factory = api_factory

        self._lock = threading.RLock()
        self._loop: asyncio.AbstractEventLoop | None = None
        self._loop_thread: threading.Thread | None = None
        self._session: Any = None
        self._api: Any = None
        self._authenticated: bool = False
        self._devices_cache: dict[str, Any] = {}
        self._devices_fetched_at: float = 0.0
        self._last_error: str | None = None
        self._dnd_state: bool | None = None
        self._quiet_forced_until: float | None = None
        self._non_critical_silenced: bool = False
        self._auth_mtime_ns: int | None = None

    # ------------------------------------------------------------------ config & auth

    def set_presence_fn(self, fn: Callable[[], Any] | None) -> None:
        with self._lock:
            self._presence_fn = fn

    def load_config(self) -> dict[str, Any]:
        raw = _load_json_dict(self.config_path)
        cfg = _merge_config(raw)
        # Allow pinned_serial in auth file as fallback ONLY if config doesn't set it
        if not cfg["pinned_serial"]:
            auth = self._load_auth()
            if auth and isinstance(auth.get("pinned_serial"), str) and auth["pinned_serial"].strip():
                cfg["pinned_serial"] = auth["pinned_serial"].strip()
        return cfg

    def save_config(self, patch: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        if not isinstance(patch, dict):
            return 400, {"ok": False, "error": "config payload must be an object"}
        with self._lock:
            current = _load_json_dict(self.config_path) or {}
            merged = copy.deepcopy(current)
            if "quiet_hours" in patch:
                if not isinstance(patch["quiet_hours"], dict):
                    return 400, {"ok": False, "error": "quiet_hours must be an object"}
                qh = dict(merged.get("quiet_hours") or {})
                for k in ("start", "end"):
                    if k in patch["quiet_hours"]:
                        val = str(patch["quiet_hours"][k]).strip()
                        if not _HHMM_RE.fullmatch(val):
                            return 400, {"ok": False, "error": f"quiet_hours.{k} must be HH:MM"}
                        qh[k] = val
                if "enabled" in patch["quiet_hours"]:
                    if not isinstance(patch["quiet_hours"]["enabled"], bool):
                        return 400, {"ok": False, "error": "quiet_hours.enabled must be boolean"}
                    qh["enabled"] = patch["quiet_hours"]["enabled"]
                if "timezone" in patch["quiet_hours"]:
                    tz = str(patch["quiet_hours"]["timezone"]).strip()
                    if not tz:
                        return 400, {"ok": False, "error": "quiet_hours.timezone must be non-empty"}
                    qh["timezone"] = tz
                merged["quiet_hours"] = qh
            for k in ("pinned_serial", "pinned_device_name", "bedroom_light_name", "expected_ip", "expected_mac", "site", "language"):
                if k in patch:
                    if not isinstance(patch[k], str):
                        return 400, {"ok": False, "error": f"{k} must be a string"}
                    merged[k] = patch[k].strip()
            if "presence_gating" in patch:
                if not isinstance(patch["presence_gating"], bool):
                    return 400, {"ok": False, "error": "presence_gating must be boolean"}
                merged["presence_gating"] = patch["presence_gating"]
            if "blocked_serials" in patch:
                if not isinstance(patch["blocked_serials"], list):
                    return 400, {"ok": False, "error": "blocked_serials must be a list"}
                merged["blocked_serials"] = [str(x).strip() for x in patch["blocked_serials"] if str(x).strip()]
            normalized = _merge_config(merged)
            # Refuse pinning a serial that is explicitly blocked
            if normalized["pinned_serial"] and normalized["pinned_serial"] in normalized["blocked_serials"]:
                return 400, {"ok": False, "error": "pinned_serial cannot be in blocked_serials"}
            _atomic_write_json(self.config_path, normalized, mode=0o600)
            return 200, {"ok": True, "config": normalized, "status": self.status()}

    def _load_auth(self) -> dict[str, Any] | None:
        raw = _load_json_dict(self.auth_path)
        if not raw:
            return None
        email = str(raw.get("email") or "").strip()
        password = str(raw.get("password") or "")
        login_data = raw.get("login_data") if isinstance(raw.get("login_data"), dict) else None
        if not login_data and not (email and password):
            return None
        return raw

    def _auth_file_mtime(self) -> int | None:
        try:
            return os.stat(self.auth_path).st_mtime_ns
        except OSError:
            return None

    def is_available(self) -> bool:
        return self._api_factory is not None or AIOAMAZONDEVICES_AVAILABLE

    def is_configured(self) -> bool:
        return self._load_auth() is not None

    def is_ready(self) -> bool:
        cfg = self.load_config()
        return self.is_available() and self.is_configured() and bool(cfg.get("pinned_serial"))

    # ------------------------------------------------------------------ time, quiet hours, presence

    def _now_local(self, tz_name: str | None = None) -> datetime.datetime:
        tz = _get_timezone(tz_name)
        if self._clock_fn is not None:
            dt = self._clock_fn()
            if dt.tzinfo is None:
                return dt.replace(tzinfo=tz)
            return dt.astimezone(tz)
        return datetime.datetime.now(tz)

    def _now_epoch(self) -> float:
        if self._clock_fn is not None:
            dt = self._clock_fn()
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=_get_timezone(None))
            return dt.timestamp()
        return time.time()

    def is_quiet_hours(self, *, now: datetime.datetime | None = None, cfg: dict[str, Any] | None = None) -> bool:
        cfg = cfg or self.load_config()
        qh = cfg.get("quiet_hours") or {}
        now_dt = now or self._now_local(qh.get("timezone"))
        now_ts = now_dt.timestamp()

        with self._lock:
            if self._quiet_forced_until is not None:
                if now_ts < self._quiet_forced_until:
                    return True
                self._quiet_forced_until = None

        if not qh.get("enabled", True):
            return False

        sh, sm = _parse_hhmm(qh.get("start"), DEFAULT_QUIET_START)
        eh, em = _parse_hhmm(qh.get("end"), DEFAULT_QUIET_END)
        cur_m = now_dt.hour * 60 + now_dt.minute
        start_m = sh * 60 + sm
        end_m = eh * 60 + em
        if start_m == end_m:
            return False
        if start_m < end_m:
            return start_m <= cur_m < end_m
        # Overnight window (e.g., 23:30 -> 08:00)
        return cur_m >= start_m or cur_m < end_m

    def set_quiet_until_next_end(self) -> float:
        """Activate quiet hours immediately until the next configured quiet_hours.end (e.g. 08:00 IST)."""
        cfg = self.load_config()
        qh = cfg.get("quiet_hours") or {}
        now_dt = self._now_local(qh.get("timezone"))
        eh, em = _parse_hhmm(qh.get("end"), DEFAULT_QUIET_END)
        target = now_dt.replace(hour=eh, minute=em, second=0, microsecond=0)
        if target <= now_dt:
            target = target + datetime.timedelta(days=1)
        ts = target.timestamp()
        with self._lock:
            self._quiet_forced_until = ts
        return ts

    def clear_quiet_override(self) -> None:
        with self._lock:
            self._quiet_forced_until = None
            self._non_critical_silenced = False

    def set_non_critical_silenced(self, silenced: bool) -> None:
        with self._lock:
            self._non_critical_silenced = bool(silenced)

    def _presence_state(self) -> str:
        fn = self._presence_fn
        if fn is None:
            return "unknown"
        try:
            res = fn()
        except Exception:
            return "unknown"
        if isinstance(res, dict):
            return str(res.get("state") or "unknown").strip().lower()
        return str(res or "unknown").strip().lower()

    def should_suppress(self, *, force: bool = False, urgent: bool = False, cfg: dict[str, Any] | None = None) -> tuple[bool, str | None]:
        """Determine whether non-critical Echo speech should be suppressed right now."""
        if force or urgent:
            return False, None
        cfg = cfg or self.load_config()
        with self._lock:
            if self._dnd_state is True:
                return True, "dnd"
            if self._non_critical_silenced:
                return True, "focus_silenced"
        if self.is_quiet_hours(cfg=cfg):
            return True, "quiet_hours"
        if cfg.get("presence_gating", True):
            pstate = self._presence_state()
            if pstate == "away":
                return True, "away"
        return False, None

    # ------------------------------------------------------------------ status

    def status(self) -> dict[str, Any]:
        cfg = self.load_config()
        avail = self.is_available()
        configured = self.is_configured()
        pinned_serial = cfg.get("pinned_serial") or ""
        pinned = bool(pinned_serial)
        if not avail:
            mode = "unavailable"
        elif not configured:
            mode = "standby"
        elif not pinned:
            mode = "unpinned"
        else:
            mode = "ready"

        qh = cfg.get("quiet_hours") or {}
        with self._lock:
            forced_until = self._quiet_forced_until
            dnd = self._dnd_state
            silenced = self._non_critical_silenced
            last_error = self._last_error
            authenticated = self._authenticated

        if not authenticated and configured:
            auth = self._load_auth() or {}
            authenticated = bool(auth.get("login_data"))

        return {
            "ok": True,
            "available": avail,
            "configured": configured,
            "authenticated": authenticated,
            "pinned": pinned,
            "pinned_serial": pinned_serial or None,
            "pinned_device_name": cfg.get("pinned_device_name") or DEFAULT_ECHO_NAME,
            "expected_ip": cfg.get("expected_ip") or DEFAULT_ECHO_IP,
            "expected_mac": cfg.get("expected_mac") or DEFAULT_ECHO_MAC,
            "bedroom_light_name": cfg.get("bedroom_light_name") or DEFAULT_BEDROOM_LIGHT,
            "mode": mode,
            "quiet_hours": {
                "enabled": bool(qh.get("enabled", True)),
                "active": self.is_quiet_hours(cfg=cfg),
                "start": qh.get("start", DEFAULT_QUIET_START),
                "end": qh.get("end", DEFAULT_QUIET_END),
                "timezone": qh.get("timezone", DEFAULT_TIMEZONE),
                "forced_until": forced_until,
            },
            "dnd": dnd,
            "non_critical_silenced": silenced,
            "presence_gating": bool(cfg.get("presence_gating", True)),
            "presence_state": self._presence_state(),
            "last_error": last_error or (_IMPORT_ERROR if not avail else None),
        }

    # ------------------------------------------------------------------ asyncio loop & client

    def _ensure_loop(self) -> asyncio.AbstractEventLoop:
        with self._lock:
            if self._loop is not None and not self._loop.is_closed():
                return self._loop
            ready = threading.Event()
            loop_holder: list[asyncio.AbstractEventLoop] = []

            def _runner() -> None:
                loop = asyncio.new_event_loop()
                asyncio.set_event_loop(loop)
                loop_holder.append(loop)
                ready.set()
                loop.run_forever()
                pending = asyncio.all_tasks(loop)
                for t in pending:
                    t.cancel()
                if pending:
                    loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
                loop.close()

            t = threading.Thread(target=_runner, name="pcapi-echo-loop", daemon=True)
            t.start()
            ready.wait(timeout=5.0)
            self._loop = loop_holder[0]
            self._loop_thread = t
            return self._loop

    def _run_coro(self, coro: Any, timeout: float = 20.0) -> Any:
        loop = self._ensure_loop()
        fut = asyncio.run_coroutine_threadsafe(coro, loop)
        return fut.result(timeout=timeout)

    def stop(self, timeout: float = 2.0) -> None:
        with self._lock:
            loop = self._loop
            thread = self._loop_thread
            session = self._session
            self._loop = None
            self._loop_thread = None
            self._session = None
            self._api = None
            self._authenticated = False
        if loop is not None and not loop.is_closed():
            if session is not None:
                try:
                    asyncio.run_coroutine_threadsafe(session.close(), loop).result(timeout=1.0)
                except Exception:
                    pass
            try:
                loop.call_soon_threadsafe(loop.stop)
            except Exception:
                pass
        if thread is not None and thread.is_alive():
            thread.join(timeout=timeout)

    async def _async_ensure_api(self, cfg: dict[str, Any], auth: dict[str, Any]) -> Any:
        mtime = self._auth_file_mtime()
        if self._api is not None and self._authenticated and self._auth_mtime_ns == mtime:
            return self._api

        # Rebuild client if auth file changed on disk or not yet initialized
        if self._session is not None:
            try:
                await self._session.close()
            except Exception:
                pass
            self._session = None
        self._api = None
        self._authenticated = False
        self._devices_cache = {}
        self._devices_fetched_at = 0.0

        email = str(auth.get("email") or "").strip()
        password = str(auth.get("password") or "")
        login_data = copy.deepcopy(auth.get("login_data")) if isinstance(auth.get("login_data"), dict) else None
        site = str(auth.get("site") or cfg.get("site") or DEFAULT_SITE).strip() or DEFAULT_SITE
        if login_data is not None and "site" not in login_data:
            login_data["site"] = site

        if self._api_factory is not None:
            api = self._api_factory(email=email, password=password, login_data=login_data, site=site)
        else:
            if not AIOAMAZONDEVICES_AVAILABLE:
                raise RuntimeError(f"aioamazondevices unavailable: {_IMPORT_ERROR}")
            os.makedirs(self.state_dir, mode=0o700, exist_ok=True)
            self._session = aiohttp.ClientSession()
            save_cfg = AmazonSaveDataConfig(Path(self.state_dir))
            api = AmazonEchoApi(
                self._session,
                email,
                password,
                save_data=save_cfg,
                login_data=login_data or {"site": site},
            )

        # Authenticate using stored login_data first, falling back to interactive OTP/TOTP if provided.
        new_login_data: dict[str, Any] | None = None
        login_mgr = getattr(api, "login", None)
        if login_mgr is not None:
            if login_data:
                new_login_data = await login_mgr.login_mode_stored_data()
            else:
                otp = str(auth.get("otp_code") or "").strip()
                if not otp and auth.get("totp_secret"):
                    otp = generate_totp(str(auth["totp_secret"]))
                if not otp:
                    raise RuntimeError("echo-auth.json has no login_data and no otp_code/totp_secret")
                new_login_data = await login_mgr.login_mode_interactive(otp)

            if isinstance(new_login_data, dict) and new_login_data:
                updated_auth = dict(auth)
                updated_auth["login_data"] = new_login_data
                updated_auth.pop("otp_code", None)
                try:
                    _atomic_write_json(self.auth_path, updated_auth, mode=0o600)
                    mtime = self._auth_file_mtime()
                except OSError:
                    pass

        self._api = api
        self._authenticated = True
        self._auth_mtime_ns = mtime
        return api

    # ------------------------------------------------------------------ strict single-device isolation

    def _validate_target_device(
        self,
        devices: dict[str, Any],
        cfg: dict[str, Any],
        requested_serial: str | None = None,
    ) -> Any:
        pinned_serial = str(cfg.get("pinned_serial") or "").strip()
        if not pinned_serial:
            raise EchoSecurityError("Echo serial is not pinned; refusing to target any device")

        if requested_serial is not None:
            req = str(requested_serial).strip()
            if req and req != pinned_serial:
                raise EchoSecurityError(
                    f"requested serial {req!r} does not match pinned Echo serial {pinned_serial!r}"
                )

        blocked_serials = {str(s).strip() for s in (cfg.get("blocked_serials") or []) if str(s).strip()}
        if pinned_serial in blocked_serials:
            raise EchoSecurityError(f"pinned serial {pinned_serial!r} is in blocked_serials")

        if not isinstance(devices, dict) or pinned_serial not in devices:
            raise EchoSecurityError(f"pinned Echo serial {pinned_serial!r} not found in account devices")

        device = devices[pinned_serial]
        dev_serial = str(getattr(device, "serial_number", "") or "").strip()
        if dev_serial != pinned_serial:
            raise EchoSecurityError(
                f"device object serial mismatch: expected {pinned_serial!r}, got {dev_serial!r}"
            )

        account_name = str(getattr(device, "account_name", "") or "").strip()
        blocked_names = [str(n).strip().lower() for n in (cfg.get("blocked_names") or DEFAULT_BLOCKED_NAMES) if str(n).strip()]
        if account_name and any(b in account_name.lower() for b in blocked_names):
            raise EchoSecurityError(f"refusing to target blocked Echo device {account_name!r}")

        # Guard against multi-room / speaker-group clusters so Announcement NEVER hits another Echo
        cluster = getattr(device, "device_cluster_members", None)
        if isinstance(cluster, dict):
            other_serials = [s for s in cluster.keys() if str(s).strip() != pinned_serial]
            if other_serials:
                raise EchoSecurityError(
                    f"refusing multi-device cluster target containing other serials: {other_serials}"
                )
        elif isinstance(cluster, (list, set, tuple)):
            other_serials = [s for s in cluster if str(s).strip() != pinned_serial]
            if other_serials:
                raise EchoSecurityError(
                    f"refusing multi-device cluster target containing other serials: {other_serials}"
                )

        return device

    async def _async_get_pinned_device(
        self,
        api: Any,
        cfg: dict[str, Any],
        *,
        requested_serial: str | None = None,
        force_refresh: bool = False,
    ) -> Any:
        now = time.monotonic()
        if force_refresh or not self._devices_cache or (now - self._devices_fetched_at) > _DEVICE_CACHE_TTL_SEC:
            devices = await api.get_devices_data()
            self._devices_cache = devices if isinstance(devices, dict) else {}
            self._devices_fetched_at = now
        return self._validate_target_device(self._devices_cache, cfg, requested_serial=requested_serial)

    def _preflight(
        self,
        *,
        cfg: dict[str, Any],
        serial: str | None,
        check_gating: bool,
        force: bool,
        urgent: bool,
    ) -> tuple[int, dict[str, Any]] | None:
        """Validate serial pin, gating, availability, and auth before hitting Amazon."""
        pinned_serial = str(cfg.get("pinned_serial") or "").strip()
        if serial is not None:
            req = str(serial).strip()
            if req and pinned_serial and req != pinned_serial:
                return 403, {
                    "ok": False,
                    "error": "requested serial does not match pinned Echo serial",
                }
            if req and not pinned_serial:
                return 403, {
                    "ok": False,
                    "error": "Echo serial is not pinned; refusing unpinned target",
                }

        if check_gating:
            suppressed, reason = self.should_suppress(force=force, urgent=urgent, cfg=cfg)
            if suppressed:
                return 200, {
                    "ok": True,
                    "delivered": False,
                    "skipped": True,
                    "reason": reason,
                }

        if not self.is_available():
            return 503, {
                "ok": False,
                "available": False,
                "standby": True,
                "error": f"aioamazondevices unavailable ({_IMPORT_ERROR})",
            }

        auth = self._load_auth()
        if auth is None:
            return 503, {
                "ok": False,
                "configured": False,
                "standby": True,
                "error": "Echo bridge is in standby (echo-auth.json not configured)",
            }

        if not pinned_serial:
            return 503, {
                "ok": False,
                "configured": True,
                "pinned": False,
                "error": "Echo serial is not pinned in echo-config.json; refusing unpinned broadcast/target",
            }

        blocked_serials = {str(s).strip() for s in (cfg.get("blocked_serials") or []) if str(s).strip()}
        if pinned_serial in blocked_serials:
            return 403, {
                "ok": False,
                "error": "pinned Echo serial is blocked",
            }

        return None

    def _execute_action(
        self,
        action_name: str,
        coro_fn: Callable[[Any, Any], Any],
        *,
        serial: str | None = None,
        check_gating: bool = True,
        force: bool = False,
        urgent: bool = False,
        extra_result: dict[str, Any] | None = None,
    ) -> tuple[int, dict[str, Any]]:
        cfg = self.load_config()
        blocked = self._preflight(
            cfg=cfg,
            serial=serial,
            check_gating=check_gating,
            force=force,
            urgent=urgent,
        )
        if blocked is not None:
            code, payload = blocked
            if extra_result:
                payload = {**extra_result, **payload}
            return code, payload

        auth = self._load_auth()
        assert auth is not None

        async def _run() -> dict[str, Any]:
            api = await self._async_ensure_api(cfg, auth)
            device = await self._async_get_pinned_device(api, cfg, requested_serial=serial)
            await coro_fn(api, device)
            return {
                "ok": True,
                "delivered": True,
                "action": action_name,
                "serial": str(getattr(device, "serial_number", cfg["pinned_serial"])),
                "device": str(getattr(device, "account_name", cfg.get("pinned_device_name") or DEFAULT_ECHO_NAME)),
            }

        try:
            res = self._run_coro(_run(), timeout=20.0)
            with self._lock:
                self._last_error = None
            if extra_result:
                res = {**extra_result, **res}
            return 200, res
        except EchoSecurityError as e:
            with self._lock:
                self._last_error = str(e)
            return 403, {**(extra_result or {}), "ok": False, "error": str(e)}
        except Exception as e:
            msg = f"Echo {action_name} failed: {type(e).__name__}: {e}"
            with self._lock:
                self._last_error = msg
            return 502, {**(extra_result or {}), "ok": False, "error": msg}

    # ------------------------------------------------------------------ public Echo actions

    def speak(
        self,
        text: str,
        *,
        force: bool = False,
        urgent: bool = False,
        serial: str | None = None,
    ) -> tuple[int, dict[str, Any]]:
        msg = str(text or "").strip()
        if not msg:
            return 400, {"ok": False, "error": "text is required"}
        msg = msg[:500]
        return self._execute_action(
            "speak",
            lambda api, dev: api.call_alexa_speak(dev, msg),
            serial=serial,
            check_gating=True,
            force=force,
            urgent=urgent,
            extra_result={"text": msg},
        )

    def announce(
        self,
        text: str,
        *,
        display_text: str | None = None,
        force: bool = False,
        urgent: bool = False,
        serial: str | None = None,
    ) -> tuple[int, dict[str, Any]]:
        msg = str(text or "").strip()
        if not msg:
            return 400, {"ok": False, "error": "text is required"}
        msg = msg[:500]
        disp = str(display_text).strip()[:200] if display_text is not None and str(display_text).strip() else None

        async def _call(api: Any, dev: Any) -> None:
            # Ensure Announcement targets strictly the single pinned serial, never a cluster
            members = getattr(dev, "device_cluster_members", None)
            if members is None or (isinstance(members, dict) and not members):
                dev_copy = copy.copy(dev)
                dev_copy.device_cluster_members = {
                    dev.serial_number: getattr(dev, "device_type", "")
                }
                await api.call_alexa_announcement(dev_copy, msg, display_text=disp)
            else:
                await api.call_alexa_announcement(dev, msg, display_text=disp)

        return self._execute_action(
            "announce",
            _call,
            serial=serial,
            check_gating=True,
            force=force,
            urgent=urgent,
            extra_result={"text": msg},
        )

    def text_command(
        self,
        phrase: str,
        *,
        force: bool = True,
        urgent: bool = False,
        serial: str | None = None,
    ) -> tuple[int, dict[str, Any]]:
        cmd = str(phrase or "").strip()
        if not cmd:
            return 400, {"ok": False, "error": "phrase is required"}
        cmd = cmd[:300]
        return self._execute_action(
            "text_command",
            lambda api, dev: api.call_alexa_text_command(dev, cmd),
            serial=serial,
            check_gating=not force,
            force=force,
            urgent=urgent,
            extra_result={"phrase": cmd},
        )

    def set_dnd(
        self,
        enabled: bool,
        *,
        serial: str | None = None,
    ) -> tuple[int, dict[str, Any]]:
        if not isinstance(enabled, bool):
            return 400, {"ok": False, "error": "enabled must be true or false"}
        with self._lock:
            self._dnd_state = enabled
        code, res = self._execute_action(
            "dnd",
            lambda api, dev: api.set_do_not_disturb(dev, enabled),
            serial=serial,
            check_gating=False,
            force=True,
            extra_result={"dnd": enabled},
        )
        return code, res

    def light_control(
        self,
        action: str,
        *,
        brightness: int | float | None = None,
        color_temp: str | None = None,
        light_name: str | None = None,
        serial: str | None = None,
    ) -> tuple[int, dict[str, Any]]:
        """Control Ayush's bedroom smart light natively via Alexa `text_command`."""
        cfg = self.load_config()
        target_light = str(light_name or cfg.get("bedroom_light_name") or DEFAULT_BEDROOM_LIGHT).strip()
        ok, phrase_or_err = build_light_command_phrase(
            action,
            target_light,
            brightness=brightness,
            color_temp=color_temp,
        )
        if not ok:
            return 400, {"ok": False, "error": phrase_or_err, "light": target_light}
        code, res = self.text_command(phrase_or_err, force=True, serial=serial)
        res["light"] = target_light
        res["light_action"] = str(action).strip().lower()
        return code, res

    def discover_devices(self) -> tuple[int, dict[str, Any]]:
        """Authenticate and list Echo devices on the account (read-only) so Ayush can verify & pin his serial."""
        cfg = self.load_config()
        if not self.is_available():
            return 503, {"ok": False, "error": f"aioamazondevices unavailable ({_IMPORT_ERROR})"}
        auth = self._load_auth()
        if auth is None:
            return 503, {"ok": False, "standby": True, "error": "echo-auth.json not configured"}

        blocked_names = [str(n).strip().lower() for n in (cfg.get("blocked_names") or DEFAULT_BLOCKED_NAMES) if str(n).strip()]

        async def _list() -> list[dict[str, Any]]:
            api = await self._async_ensure_api(cfg, auth)
            devices = await api.get_devices_data()
            out = []
            for serial, dev in (devices or {}).items():
                name = str(getattr(dev, "account_name", "") or "").strip()
                out.append({
                    "serial": str(getattr(dev, "serial_number", serial) or serial),
                    "name": name,
                    "model": str(getattr(dev, "model", "") or ""),
                    "online": bool(getattr(dev, "online", False)),
                    "blocked": bool(name and any(b in name.lower() for b in blocked_names)),
                    "pinned": str(serial) == str(cfg.get("pinned_serial") or ""),
                })
            return out

        try:
            items = self._run_coro(_list(), timeout=25.0)
            return 200, {"ok": True, "devices": items}
        except Exception as e:
            return 502, {"ok": False, "error": f"Echo device discovery failed: {type(e).__name__}: {e}"}


def _cli_main(argv: list[str]) -> int:
    import argparse

    parser = argparse.ArgumentParser(description="PC Control Echo Bridge CLI")
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("status", help="Show Echo bridge configuration and readiness")
    p_disc = sub.add_parser("discover", help="Login with echo-auth.json and list Echo serial numbers")
    p_disc.add_argument("--auto-pin", action="store_true", help="Auto-pin exact match for pinned_device_name")
    p_pin = sub.add_parser("pin", help="Pin a specific Echo serial number in echo-config.json")
    p_pin.add_argument("serial", help="Exact Amazon Echo serial number to pin")

    args = parser.parse_args(argv)
    bridge = EchoBridge()
    try:
        if args.cmd == "status":
            print(json.dumps(bridge.status(), indent=2))
            return 0
        if args.cmd == "discover":
            code, res = bridge.discover_devices()
            if code == 200 and args.auto_pin:
                cfg = bridge.load_config()
                wanted = (cfg.get("pinned_device_name") or DEFAULT_ECHO_NAME).lower()
                matches = [d for d in res.get("devices", []) if not d["blocked"] and d["name"].lower() == wanted]
                if len(matches) == 1:
                    bridge.save_config({"pinned_serial": matches[0]["serial"]})
                    res["auto_pinned"] = matches[0]["serial"]
            print(json.dumps(res, indent=2))
            return 0 if code == 200 else 1
        if args.cmd == "pin":
            code, res = bridge.save_config({"pinned_serial": args.serial})
            print(json.dumps(res, indent=2))
            return 0 if code == 200 else 1
    finally:
        bridge.stop()
    return 1


if __name__ == "__main__":
    raise SystemExit(_cli_main(sys.argv[1:]))
