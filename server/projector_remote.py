"""Persistent Android TV Remote v2 controller for Lumio Arc 7 projector.

Manages a persistent TLS connection (port 6466) via `androidtvremote2` with:
- 1-tap in-app PIN pairing (port 6467) storing cert/key in
  `~/.config/pc-control/projector-remote/{cert.pem,key.pem}` (chmod 600).
- Background asyncio event loop thread with automatic reconnect when the
  projector wakes up and IP re-resolution via `ProjectorController.resolve_ip()`.
- Instant key (~5-15ms), text (IME), and app launch commands with automatic
  ADB fallback when unpaired or temporarily disconnected.
"""

from __future__ import annotations

import asyncio
import glob
import json
import os
import re
import shlex
import sys
import threading
import time
from typing import Any, Callable


def _ensure_androidtvremote2_path() -> None:
    """Make `androidtvremote2` importable even under `/usr/bin/python3 -I`."""
    try:
        import androidtvremote2  # noqa: F401
        return
    except ImportError:
        pass

    py_ver = f"python{sys.version_info.major}.{sys.version_info.minor}"
    candidates: list[str] = []
    env_dir = os.environ.get("PCAPI_PYDEPS_DIR", "").strip()
    if env_dir:
        candidates.append(os.path.expanduser(env_dir))

    home = os.path.expanduser("~")
    candidates.extend([
        os.path.join(home, ".local", "share", "pc-control", "venv", "lib", py_ver, "site-packages"),
        os.path.join(home, ".local", "lib", py_ver, "site-packages"),
    ])
    candidates.extend(
        sorted(glob.glob(os.path.join(home, ".local", "share", "pc-control", "venv", "lib", "python*", "site-packages")))
    )

    for path in candidates:
        if path and os.path.isdir(path) and path not in sys.path:
            sys.path.append(path)
            try:
                import androidtvremote2  # noqa: F401
                return
            except ImportError:
                continue


_ensure_androidtvremote2_path()

try:
    from androidtvremote2 import (
        AndroidTVRemote,
        CannotConnect,
        ConnectionClosed,
        InvalidAuth,
    )
    from androidtvremote2.remotemessage_pb2 import RemoteMessage

    ANDROIDTVREMOTE_AVAILABLE = True
    _IMPORT_ERROR: str | None = None
except Exception as _exc:  # pragma: no cover - degraded mode if package missing
    AndroidTVRemote = None  # type: ignore[assignment,misc]
    RemoteMessage = None  # type: ignore[assignment,misc]

    class CannotConnect(Exception):  # type: ignore[no-redef]
        pass

    class ConnectionClosed(Exception):  # type: ignore[no-redef]
        pass

    class InvalidAuth(Exception):  # type: ignore[no-redef]
        pass

    ANDROIDTVREMOTE_AVAILABLE = False
    _IMPORT_ERROR = f"{type(_exc).__name__}: {_exc}"


DEFAULT_CERT_DIR = os.path.expanduser("~/.config/pc-control/projector-remote")
DEFAULT_CLIENT_NAME = "PC Control"
DEFAULT_API_PORT = 6466
DEFAULT_PAIR_PORT = 6467

VALID_DIRECTIONS = frozenset({"SHORT", "START_LONG", "END_LONG"})

# Friendly aliases -> canonical Android RemoteKeyCode name (without KEYCODE_ prefix).
KEY_ALIASES: dict[str, str] = {
    "UP": "DPAD_UP",
    "DOWN": "DPAD_DOWN",
    "LEFT": "DPAD_LEFT",
    "RIGHT": "DPAD_RIGHT",
    "OK": "DPAD_CENTER",
    "SELECT": "DPAD_CENTER",
    "CENTER": "DPAD_CENTER",
    "VOL_UP": "VOLUME_UP",
    "VOL_DOWN": "VOLUME_DOWN",
    "MUTE": "VOLUME_MUTE",
    "PLAY_PAUSE": "MEDIA_PLAY_PAUSE",
    "PLAY": "MEDIA_PLAY",
    "PAUSE": "MEDIA_PAUSE",
    "STOP": "MEDIA_STOP",
    "NEXT": "MEDIA_NEXT",
    "PREV": "MEDIA_PREVIOUS",
    "PREVIOUS": "MEDIA_PREVIOUS",
    "REWIND": "MEDIA_REWIND",
    "FAST_FORWARD": "MEDIA_FAST_FORWARD",
    "OPTIONS": "MENU",
    "BACKSPACE": "DEL",
    "DELETE": "DEL",
}

ALLOWED_KEYS: frozenset[str] = frozenset({
    "DPAD_UP",
    "DPAD_DOWN",
    "DPAD_LEFT",
    "DPAD_RIGHT",
    "DPAD_CENTER",
    "BACK",
    "HOME",
    "MENU",
    "POWER",
    "SLEEP",
    "WAKEUP",
    "VOLUME_UP",
    "VOLUME_DOWN",
    "VOLUME_MUTE",
    "MUTE",
    "MEDIA_PLAY_PAUSE",
    "MEDIA_PLAY",
    "MEDIA_PAUSE",
    "MEDIA_STOP",
    "MEDIA_NEXT",
    "MEDIA_PREVIOUS",
    "MEDIA_REWIND",
    "MEDIA_FAST_FORWARD",
    "SETTINGS",
    "SEARCH",
    "ENTER",
    "DEL",
    "ESCAPE",
    "INFO",
    "GUIDE",
    "CAPTIONS",
    "TV_INPUT",
    "CHANNEL_UP",
    "CHANNEL_DOWN",
    "PAGE_UP",
    "PAGE_DOWN",
    "ASSIST",
    "APP_SWITCH",
})

APP_ALIASES: dict[str, str] = {
    "jellyfin": "com.neekhar.jellyfinprojectortv",
    "youtube": "com.google.android.youtube.tv",
    "netflix": "com.netflix.ninja",
    "settings": "com.android.tv.settings",
    "prime": "com.amazon.amazonvideo.livingroom",
    "primevideo": "com.amazon.amazonvideo.livingroom",
    "hotstar": "in.startv.hotstar",
    "spotify": "com.spotify.tv.android",
    "plex": "com.plexapp.android",
    "stremio": "com.stremio.one",
    "kodi": "org.xbmc.kodi",
    "vlc": "org.videolan.vlc",
    "playstore": "com.android.vending",
}

APP_LABELS: dict[str, str] = {
    "com.neekhar.jellyfinprojectortv": "Jellyfin",
    "org.jellyfin.androidtv": "Jellyfin",
    "com.google.android.youtube.tv": "YouTube",
    "com.google.android.youtube.tvmusic": "YouTube Music",
    "com.netflix.ninja": "Netflix",
    "com.android.tv.settings": "Settings",
    "com.google.android.tvlauncher": "Home",
    "com.google.android.apps.tv.launcherx": "Google TV Home",
    "com.amazon.amazonvideo.livingroom": "Prime Video",
    "in.startv.hotstar": "JioHotstar",
    "com.spotify.tv.android": "Spotify",
    "com.plexapp.android": "Plex",
    "com.stremio.one": "Stremio",
    "org.xbmc.kodi": "Kodi",
    "org.videolan.vlc": "VLC",
    "com.android.vending": "Play Store",
}

APP_DEEP_LINKS: dict[str, str] = {
    "youtube": "https://www.youtube.com",
    "com.google.android.youtube.tv": "https://www.youtube.com",
    "netflix": "https://www.netflix.com/title",
    "com.netflix.ninja": "https://www.netflix.com/title",
    "spotify": "https://open.spotify.com",
    "com.spotify.tv.android": "https://open.spotify.com",
    "prime": "https://app.primevideo.com",
    "primevideo": "https://app.primevideo.com",
    "com.amazon.amazonvideo.livingroom": "https://app.primevideo.com",
    "playstore": "https://play.google.com/store",
    "com.android.vending": "https://play.google.com/store",
}

_SAFE_PACKAGE_RE = re.compile(r"^[A-Za-z0-9._-]+$")
_URL_SCHEME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9+.-]*://")
_IME_CLOSE_KEYS = frozenset({
    "BACK",
    "HOME",
    "ESCAPE",
    "ENTER",
    "POWER",
    "SLEEP",
    "APP_SWITCH",
    "TV_INPUT",
})


def normalize_key(raw_key: Any) -> str | None:
    """Normalize a requested key name to an allowed RemoteKeyCode suffix (e.g. 'DPAD_UP')."""
    if not isinstance(raw_key, str):
        return None
    cleaned = raw_key.strip().upper().replace("-", "_").replace(" ", "_")
    if not cleaned:
        return None
    if cleaned.startswith("KEYCODE_"):
        cleaned = cleaned[len("KEYCODE_"):]
    cleaned = KEY_ALIASES.get(cleaned, cleaned)
    if cleaned in ALLOWED_KEYS:
        return cleaned
    return None


def normalize_direction(raw_direction: Any) -> str | None:
    """Normalize key direction to SHORT | START_LONG | END_LONG."""
    if raw_direction is None or raw_direction == "":
        return "SHORT"
    if not isinstance(raw_direction, str):
        return None
    cleaned = raw_direction.strip().upper().replace("-", "_")
    if cleaned in VALID_DIRECTIONS:
        return cleaned
    return None


def friendly_app_label(package_name: str | None) -> str | None:
    """Return a clean human label for an Android TV package name."""
    if not isinstance(package_name, str) or not package_name.strip():
        return None
    pkg = package_name.strip()
    if pkg in APP_LABELS:
        return APP_LABELS[pkg]
    tail = pkg.rsplit(".", 1)[-1]
    if not tail:
        return pkg
    return tail.replace("_", " ").replace("-", " ").title()


def _escape_adb_input_text(text: str) -> str:
    """Escape text for `adb shell input text <arg>`."""
    # `input text` interprets `%s` as space; shell-escape everything else safely.
    escaped = text.replace("%", "%%").replace(" ", "%s")
    return shlex.quote(escaped)


class ProjectorRemoteController:
    """Persistent Android TV Remote v2 controller with in-app PIN pairing and ADB fallback."""

    def __init__(
        self,
        projector_controller: Any = None,
        *,
        cert_dir: str | None = None,
        client_name: str = DEFAULT_CLIENT_NAME,
        api_port: int = DEFAULT_API_PORT,
        pair_port: int = DEFAULT_PAIR_PORT,
        remote_factory: Callable[..., Any] | None = None,
        reconnect_min_delay: float = 2.0,
        reconnect_max_delay: float = 15.0,
        op_timeout: float = 10.0,
        auto_start: bool = True,
    ) -> None:
        self._projector = projector_controller
        resolved_dir = (
            cert_dir
            or os.environ.get("PCAPI_PROJECTOR_REMOTE_DIR", "").strip()
            or DEFAULT_CERT_DIR
        )
        self.cert_dir = os.path.abspath(os.path.expanduser(resolved_dir))
        self.cert_file = os.path.join(self.cert_dir, "cert.pem")
        self.key_file = os.path.join(self.cert_dir, "key.pem")
        self.paired_meta_file = os.path.join(self.cert_dir, "paired.json")
        self.client_name = client_name
        self.api_port = int(api_port)
        self.pair_port = int(pair_port)
        self._remote_factory = remote_factory or AndroidTVRemote
        self._reconnect_min_delay = max(0.05, float(reconnect_min_delay))
        self._reconnect_max_delay = max(self._reconnect_min_delay, float(reconnect_max_delay))
        self._op_timeout = max(1.0, float(op_timeout))

        self._state_lock = threading.Lock()
        self._connected = False
        self._is_on: bool | None = None
        self._current_app: str | None = None
        self._volume: int | None = None
        self._max_volume: int | None = None
        self._muted: bool | None = None
        self._pairing_active = False
        self._last_error: str | None = None
        self._last_ip: str | None = None
        self._ime_active = False
        self._ime_text: str | None = None
        self._ime_hint: str | None = None
        self._ime_counter: int | None = None
        self._ime_text_sent = False

        self._loop: asyncio.AbstractEventLoop | None = None
        self._loop_thread: threading.Thread | None = None
        self._loop_ready = threading.Event()
        self._stop_requested = False

        # Owned strictly by the asyncio event loop thread.
        self._remote: Any = None
        self._pairing_remote: Any = None
        self._supervisor_task: asyncio.Task[None] | None = None
        self._wake_event: asyncio.Event | None = None
        self._status_listeners: list[Callable[[dict[str, Any]], None]] = []
        self._status_listeners_lock = threading.Lock()
        self._last_published_sig: str | None = None

        if auto_start:
            self.start()

    def add_status_listener(self, fn: Callable[[dict[str, Any]], None]) -> None:
        with self._status_listeners_lock:
            if fn not in self._status_listeners:
                self._status_listeners.append(fn)

    def remove_status_listener(self, fn: Callable[[dict[str, Any]], None]) -> None:
        with self._status_listeners_lock:
            try:
                self._status_listeners.remove(fn)
            except ValueError:
                pass

    def _notify_status_change(self, *, force: bool = False) -> None:
        with self._status_listeners_lock:
            listeners = list(self._status_listeners)
        if not listeners:
            return
        payload = self._build_status_payload()
        sig = json.dumps(payload, sort_keys=True, separators=(",", ":"))
        with self._status_listeners_lock:
            if not force and sig == self._last_published_sig:
                return
            self._last_published_sig = sig
        for fn in listeners:
            try:
                fn(dict(payload))
            except Exception:
                pass

    # ── Certificate & pairing persistence ────────────────────────────────────

    def _has_cert_files(self) -> bool:
        return os.path.isfile(self.cert_file) and os.path.isfile(self.key_file)

    def _is_paired_on_disk(self) -> bool:
        if not self._has_cert_files():
            return False
        if not os.path.isfile(self.paired_meta_file):
            return False
        try:
            with open(self.paired_meta_file, "r", encoding="utf-8") as f:
                meta = json.load(f)
            return bool(isinstance(meta, dict) and meta.get("paired"))
        except Exception:
            return False

    def _ensure_cert_dir(self) -> None:
        os.makedirs(self.cert_dir, mode=0o700, exist_ok=True)
        try:
            os.chmod(self.cert_dir, 0o700)
        except OSError:
            pass

    def _chmod_cert_files(self) -> None:
        for path in (self.cert_file, self.key_file, self.paired_meta_file):
            if os.path.isfile(path):
                try:
                    os.chmod(path, 0o600)
                except OSError:
                    pass

    def _write_paired_meta(self, ip: str | None) -> None:
        self._ensure_cert_dir()
        tmp = f"{self.paired_meta_file}.{os.getpid()}.tmp"
        payload = {
            "paired": True,
            "host": ip,
            "clientName": self.client_name,
            "pairedAt": int(time.time()),
        }
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(payload, f, indent=2)
                f.write("\n")
            os.replace(tmp, self.paired_meta_file)
        finally:
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except OSError:
                    pass
        self._chmod_cert_files()

    def _clear_paired_meta(self, *, delete_certs: bool = False) -> None:
        targets = [self.paired_meta_file]
        if delete_certs:
            targets.extend([self.cert_file, self.key_file])
        for path in targets:
            try:
                if os.path.exists(path):
                    os.remove(path)
            except OSError:
                pass

    # ── Projector IP & ADB helpers ───────────────────────────────────────────

    def _resolve_ip(self) -> str | None:
        if self._projector is not None:
            try:
                ip = self._projector.resolve_ip(persist=True)
                if isinstance(ip, str) and ip.strip():
                    with self._state_lock:
                        self._last_ip = ip.strip()
                    return ip.strip()
            except Exception:
                pass
        with self._state_lock:
            return self._last_ip

    def _jellyfin_package(self) -> str:
        if self._projector is not None and hasattr(self._projector, "_settings"):
            try:
                pkg = self._projector._settings().get("jellyfin_package")
                if isinstance(pkg, str) and pkg.strip():
                    return pkg.strip()
            except Exception:
                pass
        return APP_ALIASES["jellyfin"]

    def _adb_target_and_path(self) -> tuple[str | None, str]:
        if self._projector is None or not hasattr(self._projector, "_settings"):
            return None, ""
        try:
            st = self._projector._settings()
            ip = self._projector.resolve_ip(st, persist=True)
            port = st.get("adb_port", 5555)
            adb_path = st.get("adb_path", "")
            return f"{ip}:{port}", adb_path
        except Exception:
            return None, ""

    def _adb_fallback_key(self, key: str, direction: str) -> tuple[bool, str]:
        if self._projector is None:
            return False, "ADB controller unavailable"
        if direction == "END_LONG":
            # ADB `input keyevent` is atomic; no separate key-up needed.
            return True, "noop"
        target, adb_path = self._adb_target_and_path()
        if not target:
            return False, "Projector IP unknown"
        ok, msg = self._projector._adb_connect(target, adb_path=adb_path)
        if not ok:
            return False, f"ADB connect failed: {msg}"
        cmd = ["input", "keyevent"]
        if direction == "START_LONG":
            cmd.append("--longpress")
        cmd.append(f"KEYCODE_{key}")
        try:
            res = self._projector._adb_shell(target, cmd, adb_path=adb_path, timeout=3.0)
        except Exception as exc:
            return False, f"ADB keyevent failed: {exc}"
        if res.returncode != 0:
            err = (res.stderr or res.stdout or "").strip() or f"exit {res.returncode}"
            return False, f"ADB keyevent failed: {err}"
        return True, "ok"

    def _adb_fallback_text(self, text: str) -> tuple[bool, str]:
        if self._projector is None:
            return False, "ADB controller unavailable"
        target, adb_path = self._adb_target_and_path()
        if not target:
            return False, "Projector IP unknown"
        ok, msg = self._projector._adb_connect(target, adb_path=adb_path)
        if not ok:
            return False, f"ADB connect failed: {msg}"
        escaped = _escape_adb_input_text(text)
        try:
            res = self._projector._adb_shell(
                target,
                [f"input text {escaped}"],
                adb_path=adb_path,
                timeout=3.5,
            )
        except Exception as exc:
            return False, f"ADB input text failed: {exc}"
        if res.returncode != 0:
            err = (res.stderr or res.stdout or "").strip() or f"exit {res.returncode}"
            return False, f"ADB input text failed: {err}"
        return True, "ok"

    def _adb_fallback_launch(self, app_key: str, resolved_target: str) -> tuple[bool, str]:
        if self._projector is None:
            return False, "ADB controller unavailable"
        if app_key == "jellyfin" and hasattr(self._projector, "launch_jellyfin"):
            return self._projector.launch_jellyfin()
        target, adb_path = self._adb_target_and_path()
        if not target:
            return False, "Projector IP unknown"
        ok, msg = self._projector._adb_connect(target, adb_path=adb_path)
        if not ok:
            return False, f"ADB connect failed: {msg}"
        if app_key == "settings":
            try:
                res = self._projector._adb_shell(
                    target,
                    ["am", "start", "-a", "android.settings.SETTINGS"],
                    adb_path=adb_path,
                    timeout=4.0,
                )
                if res.returncode == 0:
                    return True, resolved_target
            except Exception:
                pass
        if _URL_SCHEME_RE.match(resolved_target):
            try:
                res = self._projector._adb_shell(
                    target,
                    ["am", "start", "-a", "android.intent.action.VIEW", "-d", resolved_target],
                    adb_path=adb_path,
                    timeout=4.0,
                )
                if res.returncode == 0:
                    return True, resolved_target
                err = (res.stderr or res.stdout or "").strip() or f"exit {res.returncode}"
                return False, err
            except Exception as exc:
                return False, str(exc)
        if hasattr(self._projector, "_try_launch_package"):
            return self._projector._try_launch_package(target, resolved_target, adb_path=adb_path)
        return False, "ADB launch unsupported"

    # ── Background asyncio event loop ────────────────────────────────────────

    def start(self) -> None:
        if self._loop_thread is not None and self._loop_thread.is_alive():
            return
        self._stop_requested = False
        self._loop_ready.clear()
        self._loop_thread = threading.Thread(
            target=self._run_loop_thread,
            name="pcapi-projector-remote",
            daemon=True,
        )
        self._loop_thread.start()
        self._loop_ready.wait(timeout=5.0)

    def stop(self, timeout: float = 3.0) -> None:
        self._stop_requested = True
        loop = self._loop
        if loop is not None and loop.is_running():
            try:
                fut = asyncio.run_coroutine_threadsafe(self._async_shutdown(), loop)
                fut.result(timeout=min(timeout, 2.0))
            except Exception:
                pass
            try:
                loop.call_soon_threadsafe(loop.stop)
            except Exception:
                pass
        thread = self._loop_thread
        if thread is not None and thread.is_alive() and thread is not threading.current_thread():
            thread.join(timeout=timeout)
        self._loop = None
        self._loop_thread = None

    def trigger_reconnect(self) -> None:
        """Nudge the background supervisor to reconnect immediately (e.g. after WoL wake)."""
        loop = self._loop
        if loop is None or not loop.is_running():
            return

        def _set() -> None:
            if self._wake_event is not None:
                self._wake_event.set()

        try:
            loop.call_soon_threadsafe(_set)
        except Exception:
            pass

    def _run_loop_thread(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        self._loop = loop
        self._wake_event = asyncio.Event()
        if self._remote_factory is not None:
            self._supervisor_task = loop.create_task(self._connection_supervisor())
        self._loop_ready.set()
        try:
            loop.run_forever()
        finally:
            try:
                pending = asyncio.all_tasks(loop)
                for task in pending:
                    task.cancel()
                if pending:
                    loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
            except Exception:
                pass
            loop.close()

    def _run_coro(self, coro: Any, *, timeout: float | None = None) -> Any:
        self.start()
        loop = self._loop
        if loop is None or not loop.is_running():
            raise RuntimeError("Projector remote event loop is not running")
        fut = asyncio.run_coroutine_threadsafe(coro, loop)
        return fut.result(timeout=self._op_timeout if timeout is None else timeout)

    async def _async_shutdown(self) -> None:
        if self._supervisor_task is not None:
            self._supervisor_task.cancel()
            try:
                await self._supervisor_task
            except BaseException:
                pass
            self._supervisor_task = None
        self._disconnect_active_remote()
        self._disconnect_pairing_remote()

    def _reset_ime_locked(self) -> None:
        self._ime_active = False
        self._ime_text = None
        self._ime_hint = None
        self._ime_counter = None
        self._ime_text_sent = False

    def _disconnect_active_remote(self) -> None:
        rem = self._remote
        self._remote = None
        if rem is not None:
            try:
                rem.disconnect()
            except Exception:
                pass
        with self._state_lock:
            self._connected = False
            self._reset_ime_locked()
        self._notify_status_change()

    def _disconnect_pairing_remote(self) -> None:
        prem = self._pairing_remote
        self._pairing_remote = None
        if prem is not None:
            try:
                prem.disconnect()
            except Exception:
                pass
        with self._state_lock:
            self._pairing_active = False

    def _build_remote(self, host: str) -> Any:
        if self._remote_factory is None:
            raise RuntimeError(f"androidtvremote2 unavailable ({_IMPORT_ERROR or 'not installed'})")
        return self._remote_factory(
            client_name=self.client_name,
            certfile=self.cert_file,
            keyfile=self.key_file,
            host=host,
            api_port=self.api_port,
            pair_port=self.pair_port,
            loop=self._loop,
            enable_ime=True,
            enable_voice=False,
        )

    def _handle_remote_message(self, msg: Any) -> None:
        """Inspect incoming Android TV RemoteMessage frames for IME open/close state."""
        if msg is None or not hasattr(msg, "HasField"):
            return
        try:
            if msg.HasField("remote_ime_show_request"):
                req = msg.remote_ime_show_request
                if hasattr(req, "HasField") and req.HasField("remote_text_field_status"):
                    status = req.remote_text_field_status
                    raw_val = getattr(status, "value", "")
                    raw_hint = getattr(status, "label", "")
                    raw_counter = getattr(status, "counter_field", None)
                    with self._state_lock:
                        self._ime_active = True
                        self._ime_text = raw_val if isinstance(raw_val, str) and raw_val != "" else None
                        self._ime_hint = raw_hint.strip() if isinstance(raw_hint, str) and raw_hint.strip() else None
                        self._ime_counter = raw_counter if isinstance(raw_counter, int) else None
                        self._ime_text_sent = False
                    self._notify_status_change()
                else:
                    with self._state_lock:
                        self._reset_ime_locked()
                    self._notify_status_change()
        except Exception:
            pass

    def _inspect_raw_remote_message(self, raw_msg: bytes) -> None:
        if RemoteMessage is None or not raw_msg:
            return
        msg = RemoteMessage()
        try:
            msg.ParseFromString(raw_msg)
        except Exception:
            return
        self._handle_remote_message(msg)

    def _attach_protocol_ime_hook(self, remote: Any) -> None:
        """Wrap RemoteProtocol._handle_message so remote_ime_show_request frames update imeActive."""
        proto = getattr(remote, "_remote_message_protocol", None)
        if proto is None or getattr(proto, "_pcapi_ime_hooked", False):
            return
        orig_handle = getattr(proto, "_handle_message", None)
        if not callable(orig_handle):
            return

        def _wrapped_handle_message(raw_msg: bytes) -> None:
            orig_handle(raw_msg)
            self._inspect_raw_remote_message(raw_msg)

        proto._handle_message = _wrapped_handle_message
        proto._pcapi_ime_hooked = True

    def _attach_remote_callbacks(self, remote: Any) -> None:
        def _on_available(available: bool) -> None:
            with self._state_lock:
                self._connected = bool(available)
                if not available:
                    self._is_on = False
                    self._reset_ime_locked()
            if available:
                self._attach_protocol_ime_hook(remote)
            elif self._wake_event is not None:
                self._wake_event.set()
            self._notify_status_change()

        def _on_is_on(is_on: bool) -> None:
            with self._state_lock:
                self._is_on = bool(is_on)
                if not is_on:
                    self._reset_ime_locked()
            self._notify_status_change()

        def _on_current_app(app: str) -> None:
            normalized = (app or "").strip() or None
            with self._state_lock:
                if normalized != self._current_app:
                    self._reset_ime_locked()
                self._current_app = normalized
            self._notify_status_change()

        def _on_volume(vol_info: Any) -> None:
            if not isinstance(vol_info, dict):
                return
            with self._state_lock:
                lvl = vol_info.get("level")
                mx = vol_info.get("max")
                muted = vol_info.get("muted")
                if isinstance(lvl, int):
                    self._volume = lvl
                if isinstance(mx, int):
                    self._max_volume = mx
                if isinstance(muted, bool):
                    self._muted = muted
            self._notify_status_change()

        if hasattr(remote, "add_is_available_updated_callback"):
            remote.add_is_available_updated_callback(_on_available)
        if hasattr(remote, "add_is_on_updated_callback"):
            remote.add_is_on_updated_callback(_on_is_on)
        if hasattr(remote, "add_current_app_updated_callback"):
            remote.add_current_app_updated_callback(_on_current_app)
        if hasattr(remote, "add_volume_info_updated_callback"):
            remote.add_volume_info_updated_callback(_on_volume)

    def _sync_state_from_remote(self, remote: Any, *, connected: bool) -> None:
        vol = getattr(remote, "volume_info", None)
        cur_app = getattr(remote, "current_app", None)
        is_on = getattr(remote, "is_on", None)
        with self._state_lock:
            self._connected = connected
            if isinstance(is_on, bool):
                self._is_on = is_on
            elif connected:
                self._is_on = True
            if isinstance(cur_app, str) and cur_app.strip():
                self._current_app = cur_app.strip()
            if isinstance(vol, dict):
                if isinstance(vol.get("level"), int):
                    self._volume = vol["level"]
                if isinstance(vol.get("max"), int):
                    self._max_volume = vol["max"]
                if isinstance(vol.get("muted"), bool):
                    self._muted = vol["muted"]
            if connected:
                self._last_error = None
        self._notify_status_change()

    async def _connect_remote_once(self) -> bool:
        """Attempt one TLS remote connection using the persisted cert."""
        if not self._is_paired_on_disk() or self._remote_factory is None:
            return False
        with self._state_lock:
            if self._pairing_active:
                return False

        ip = await asyncio.to_thread(self._resolve_ip)
        if not ip:
            return False

        self._disconnect_active_remote()
        remote = self._build_remote(ip)
        self._attach_remote_callbacks(remote)

        def _on_invalid_auth() -> None:
            self._clear_paired_meta(delete_certs=False)
            with self._state_lock:
                self._connected = False
                self._last_error = "Projector pairing expired — pair again"

        try:
            await asyncio.wait_for(remote.async_connect(), timeout=5.0)
        except InvalidAuth:
            try:
                remote.disconnect()
            except Exception:
                pass
            _on_invalid_auth()
            return False
        except (CannotConnect, ConnectionClosed, asyncio.TimeoutError, OSError):
            try:
                remote.disconnect()
            except Exception:
                pass
            with self._state_lock:
                self._connected = False
            return False

        self._remote = remote
        self._attach_protocol_ime_hook(remote)
        self._sync_state_from_remote(remote, connected=True)
        if hasattr(remote, "keep_reconnecting"):
            try:
                remote.keep_reconnecting(invalid_auth_callback=_on_invalid_auth)
            except TypeError:
                remote.keep_reconnecting()
        return True

    async def _connection_supervisor(self) -> None:
        delay = self._reconnect_min_delay
        while not self._stop_requested:
            wake = self._wake_event
            if wake is not None:
                wake.clear()

            with self._state_lock:
                currently_connected = self._connected
                pairing = self._pairing_active

            if not self._is_paired_on_disk() or pairing:
                delay = self._reconnect_min_delay
                if wake is not None:
                    await wake.wait()
                else:
                    await asyncio.sleep(5.0)
                continue

            if currently_connected and self._remote is not None:
                delay = self._reconnect_min_delay
                if wake is not None:
                    await wake.wait()
                else:
                    await asyncio.sleep(10.0)
                continue

            connected = await self._connect_remote_once()
            if connected:
                delay = self._reconnect_min_delay
                continue

            if wake is not None:
                try:
                    await asyncio.wait_for(wake.wait(), timeout=delay)
                    delay = self._reconnect_min_delay
                except asyncio.TimeoutError:
                    delay = min(delay * 1.8, self._reconnect_max_delay)
            else:
                await asyncio.sleep(delay)
                delay = min(delay * 1.8, self._reconnect_max_delay)

    # ── Async operations invoked from HTTP threads ───────────────────────────

    async def _async_pair_start(self) -> tuple[int, dict[str, Any]]:
        if self._remote_factory is None:
            return 503, {
                "ok": False,
                "error": f"androidtvremote2 is not installed ({_IMPORT_ERROR or 'missing'})",
            }
        ip = await asyncio.to_thread(self._resolve_ip)
        if not ip:
            return 502, {"ok": False, "error": "Could not resolve projector IP address"}

        self._ensure_cert_dir()
        self._disconnect_active_remote()
        self._disconnect_pairing_remote()

        remote = self._build_remote(ip)
        try:
            await remote.async_generate_cert_if_missing()
            self._chmod_cert_files()
            await asyncio.wait_for(remote.async_start_pairing(), timeout=6.0)
        except (CannotConnect, ConnectionClosed, asyncio.TimeoutError, OSError) as exc:
            try:
                remote.disconnect()
            except Exception:
                pass
            with self._state_lock:
                self._pairing_active = False
                self._last_error = f"Could not reach projector at {ip}:{self.pair_port}"
            return 502, {
                "ok": False,
                "paired": self._is_paired_on_disk(),
                "connected": False,
                "pairingActive": False,
                "ip": ip,
                "error": f"Could not reach projector at {ip}:{self.pair_port} — make sure the projector is awake ({exc})",
            }

        self._pairing_remote = remote
        with self._state_lock:
            self._pairing_active = True
            self._last_error = None
        self._notify_status_change()
        return 200, {
            "ok": True,
            "pairingActive": True,
            "ip": ip,
            "message": "Enter the 6-character code displayed on your projector.",
        }

    async def _async_pair_finish(self, code: str) -> tuple[int, dict[str, Any]]:
        prem = self._pairing_remote
        if prem is None:
            with self._state_lock:
                self._pairing_active = False
            return 409, {
                "ok": False,
                "pairingActive": False,
                "error": "No active pairing session. Tap 'Pair Projector Remote' first.",
            }

        try:
            await asyncio.wait_for(prem.async_finish_pairing(code), timeout=8.0)
        except InvalidAuth:
            self._disconnect_pairing_remote()
            return 400, {
                "ok": False,
                "paired": self._is_paired_on_disk(),
                "connected": False,
                "pairingActive": False,
                "error": "Invalid pairing code — check the code on your projector and start pairing again.",
            }
        except (ConnectionClosed, CannotConnect, asyncio.TimeoutError, OSError) as exc:
            self._disconnect_pairing_remote()
            return 409, {
                "ok": False,
                "paired": self._is_paired_on_disk(),
                "connected": False,
                "pairingActive": False,
                "error": f"Pairing session expired or cancelled on projector ({exc}). Start pairing again.",
            }

        host_ip = getattr(prem, "host", None) or self._resolve_ip()
        self._disconnect_pairing_remote()
        self._write_paired_meta(host_ip)

        connected = await self._connect_remote_once()
        if not connected and self._wake_event is not None:
            self._wake_event.set()
        self._notify_status_change(force=True)
        return 200, self._build_status_payload()

    async def _async_unpair(self) -> tuple[int, dict[str, Any]]:
        self._disconnect_pairing_remote()
        self._disconnect_active_remote()
        self._clear_paired_meta(delete_certs=True)
        with self._state_lock:
            self._connected = False
            self._is_on = None
            self._current_app = None
            self._volume = None
            self._max_volume = None
            self._muted = None
            self._pairing_active = False
            self._last_error = None
            self._reset_ime_locked()
        self._notify_status_change(force=True)
        return 200, self._build_status_payload()

    async def _async_send_key(self, key: str, direction: str) -> tuple[bool, str | None]:
        rem = self._remote
        with self._state_lock:
            is_conn = self._connected
        if rem is None or not is_conn:
            return False, "not_connected"
        try:
            rem.send_key_command(key, direction)
            return True, None
        except (ConnectionClosed, OSError) as exc:
            with self._state_lock:
                self._connected = False
            if self._wake_event is not None:
                self._wake_event.set()
            return False, str(exc)
        except Exception as exc:
            return False, str(exc)

    async def _async_send_text(self, text: str) -> tuple[bool, str | None]:
        rem = self._remote
        with self._state_lock:
            is_conn = self._connected
        if rem is None or not is_conn:
            return False, "not_connected"
        try:
            rem.send_text(text)
            return True, None
        except (ConnectionClosed, OSError) as exc:
            with self._state_lock:
                self._connected = False
            if self._wake_event is not None:
                self._wake_event.set()
            return False, str(exc)
        except Exception as exc:
            return False, str(exc)

    async def _async_launch_app(self, app_target: str) -> tuple[bool, str | None]:
        rem = self._remote
        with self._state_lock:
            is_conn = self._connected
        if rem is None or not is_conn:
            return False, "not_connected"
        try:
            rem.send_launch_app_command(app_target)
            return True, None
        except (ConnectionClosed, OSError) as exc:
            with self._state_lock:
                self._connected = False
            if self._wake_event is not None:
                self._wake_event.set()
            return False, str(exc)
        except Exception as exc:
            return False, str(exc)

    # ── Public HTTP handlers ─────────────────────────────────────────────────

    def _build_status_payload(self) -> dict[str, Any]:
        paired = self._is_paired_on_disk()
        ip = self._resolve_ip()
        with self._state_lock:
            connected = self._connected and paired
            cur_app = self._current_app if connected else None
            volume = self._volume if connected else None
            max_volume = self._max_volume if connected else None
            muted = self._muted if connected else None
            is_on = self._is_on if connected else None
            pairing_active = self._pairing_active
            last_error = self._last_error
            ime_active = bool(self._ime_active) if connected else False
            ime_text = self._ime_text if (connected and ime_active) else None
            ime_hint = self._ime_hint if (connected and ime_active) else None
            ime_counter = self._ime_counter if (connected and ime_active) else None
        return {
            "ok": True,
            "available": self._remote_factory is not None,
            "paired": paired,
            "connected": connected,
            "ip": ip,
            "currentApp": cur_app,
            "currentAppLabel": friendly_app_label(cur_app),
            "volume": volume,
            "maxVolume": max_volume,
            "muted": muted,
            "isOn": is_on,
            "pairingActive": pairing_active,
            "adbFallbackAvailable": self._projector is not None,
            "imeActive": ime_active,
            "imeText": ime_text,
            "imeHint": ime_hint,
            "imeCounter": ime_counter,
            "error": last_error,
        }

    def get_status(self) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/projector/remote/status."""
        if self._is_paired_on_disk():
            with self._state_lock:
                not_conn = not self._connected and not self._pairing_active
            if not_conn:
                self.trigger_reconnect()
        return 200, self._build_status_payload()

    def handle_pair_start(self) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/projector/remote/pair/start."""
        try:
            return self._run_coro(self._async_pair_start(), timeout=12.0)
        except Exception as exc:
            return 502, {"ok": False, "error": f"Failed to start pairing: {exc}"}

    def handle_pair_finish(self, body: Any) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/projector/remote/pair/finish with {'code': '<6-hex>'}."""
        if not isinstance(body, dict):
            return 400, {"ok": False, "error": "invalid request body"}
        raw_code = body.get("code")
        if not isinstance(raw_code, str):
            return 400, {"ok": False, "error": "code is required"}
        code = raw_code.strip().replace(" ", "").replace("-", "").upper()
        if not code or len(code) > 16:
            return 400, {"ok": False, "error": "code must be the 6-character PIN shown on screen"}
        try:
            return self._run_coro(self._async_pair_finish(code), timeout=15.0)
        except Exception as exc:
            return 502, {"ok": False, "error": f"Failed to finish pairing: {exc}"}

    def handle_unpair(self) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/projector/remote/unpair."""
        try:
            return self._run_coro(self._async_unpair(), timeout=8.0)
        except Exception as exc:
            return 500, {"ok": False, "error": f"Failed to unpair: {exc}"}

    def handle_key(self, body: Any) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/projector/remote/key with {'key': '...', 'direction': 'SHORT|START_LONG|END_LONG'}."""
        if not isinstance(body, dict):
            return 400, {"ok": False, "error": "invalid request body"}
        key = normalize_key(body.get("key"))
        if not key:
            return 400, {"ok": False, "error": f"unsupported key: {body.get('key')!r}"}
        direction = normalize_direction(body.get("direction"))
        if not direction:
            return 400, {"ok": False, "error": "direction must be SHORT, START_LONG, or END_LONG"}

        t0 = time.monotonic()
        if self._is_paired_on_disk():
            try:
                sent, _err = self._run_coro(self._async_send_key(key, direction), timeout=3.0)
            except Exception:
                sent = False
            if sent:
                if direction != "END_LONG":
                    with self._state_lock:
                        if key in _IME_CLOSE_KEYS or (key == "DPAD_CENTER" and self._ime_text_sent):
                            self._reset_ime_locked()
                return 200, {
                    "ok": True,
                    "key": key,
                    "direction": direction,
                    "transport": "androidtvremote2",
                    "latencyMs": int((time.monotonic() - t0) * 1000),
                }

        adb_ok, adb_msg = self._adb_fallback_key(key, direction)
        if adb_ok:
            return 200, {
                "ok": True,
                "key": key,
                "direction": direction,
                "transport": "adb",
                "latencyMs": int((time.monotonic() - t0) * 1000),
            }

        return 503, {
            "ok": False,
            "key": key,
            "direction": direction,
            "error": f"Projector remote not connected and ADB fallback failed ({adb_msg})",
        }

    def handle_text(self, body: Any) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/projector/remote/text with {'text': '...'}."""
        if not isinstance(body, dict):
            return 400, {"ok": False, "error": "invalid request body"}
        raw = body.get("text")
        if not isinstance(raw, str) or not raw:
            return 400, {"ok": False, "error": "text must be a non-empty string"}
        if len(raw) > 512:
            return 400, {"ok": False, "error": "text exceeds 512 characters"}

        if self._is_paired_on_disk():
            try:
                sent, _err = self._run_coro(self._async_send_text(raw), timeout=3.5)
            except Exception:
                sent = False
            if sent:
                with self._state_lock:
                    if self._ime_active:
                        self._ime_text_sent = True
                return 200, {
                    "ok": True,
                    "transport": "androidtvremote2",
                    "length": len(raw),
                }

        adb_ok, adb_msg = self._adb_fallback_text(raw)
        if adb_ok:
            return 200, {
                "ok": True,
                "transport": "adb",
                "length": len(raw),
            }

        return 503, {
            "ok": False,
            "error": f"Projector remote not connected and ADB text fallback failed ({adb_msg})",
        }

    def handle_launch(self, body: Any) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/projector/remote/launch with {'app': 'jellyfin|youtube|netflix|settings|<pkg-or-url>'}."""
        if not isinstance(body, dict):
            return 400, {"ok": False, "error": "invalid request body"}
        raw_app = body.get("app")
        if not isinstance(raw_app, str) or not raw_app.strip():
            return 400, {"ok": False, "error": "app is required"}
        app_input = raw_app.strip()
        app_key = app_input.lower()

        if app_key == "jellyfin":
            resolved = self._jellyfin_package()
        elif app_key in APP_ALIASES:
            resolved = APP_ALIASES[app_key]
        elif _URL_SCHEME_RE.match(app_input):
            resolved = app_input
        elif _SAFE_PACKAGE_RE.match(app_input):
            resolved = app_input
        else:
            return 400, {"ok": False, "error": f"invalid app identifier: {app_input!r}"}

        is_url_target = bool(_URL_SCHEME_RE.match(resolved))

        if is_url_target:
            # URL deep-links work natively via androidtvremote2 RemoteAppLinkLaunchRequest.
            if self._is_paired_on_disk():
                try:
                    sent, _err = self._run_coro(self._async_launch_app(resolved), timeout=4.0)
                except Exception:
                    sent = False
                if sent:
                    with self._state_lock:
                        self._reset_ime_locked()
                    return 200, {
                        "ok": True,
                        "app": resolved,
                        "label": friendly_app_label(resolved),
                        "transport": "androidtvremote2",
                    }

            adb_ok, adb_detail = self._adb_fallback_launch(app_key, resolved)
            if adb_ok:
                with self._state_lock:
                    self._reset_ime_locked()
                return 200, {
                    "ok": True,
                    "app": adb_detail if isinstance(adb_detail, str) and adb_detail else resolved,
                    "label": friendly_app_label(resolved),
                    "transport": "adb",
                }

            return 503, {
                "ok": False,
                "app": resolved,
                "error": f"Failed to launch {resolved} ({adb_detail})",
            }

        # Package-name targets: androidtvremote2's RemoteAppLinkLaunchRequest only accepts URL
        # deep-links and silently ignores Android package names, so launch via ADB first.
        adb_ok, adb_detail = self._adb_fallback_launch(app_key, resolved)
        if adb_ok:
            with self._state_lock:
                self._reset_ime_locked()
            return 200, {
                "ok": True,
                "app": adb_detail if isinstance(adb_detail, str) and adb_detail else resolved,
                "label": friendly_app_label(resolved),
                "transport": "adb",
            }

        # If ADB is unavailable, fall back to androidtvremote2 using a known URL deep-link.
        deep_link = APP_DEEP_LINKS.get(app_key) or APP_DEEP_LINKS.get(resolved.lower())
        if deep_link and self._is_paired_on_disk():
            try:
                sent, _err = self._run_coro(self._async_launch_app(deep_link), timeout=4.0)
            except Exception:
                sent = False
            if sent:
                with self._state_lock:
                    self._reset_ime_locked()
                return 200, {
                    "ok": True,
                    "app": resolved,
                    "deepLink": deep_link,
                    "label": friendly_app_label(resolved),
                    "transport": "androidtvremote2",
                }

        return 503, {
            "ok": False,
            "app": resolved,
            "error": f"Failed to launch {resolved} ({adb_detail})",
        }
