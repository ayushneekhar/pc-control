"""Unified multiplexed SSE event bus, systemd D-Bus watcher, ctypes inotify watcher,
and on-demand topic publishers for pc-api.

Design goals:
- Zero idle wakeups & zero subprocess forks when nothing is changing or unwatched.
- Ref-counted topic lifecycles: upstream streams/watchers activate on first subscriber
  and tear down cleanly when the last subscriber disconnects.
- Clean dependency injection so every component is unit-testable without real D-Bus,
  qBittorrent, Jellyfin, or live sockets.
"""

from __future__ import annotations

import ctypes
import ctypes.util
import errno
import fcntl
import json
import os
import queue
import re
import select
import socket
import struct
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Callable


# ---------------------------------------------------------------- Topic Event Bus

TOPIC_ALIASES: dict[str, str] = {
    "services": "services",
    "health": "services",
    "downloads": "downloads",
    "space_jobs": "space_jobs",
    "space-jobs": "space_jobs",
    "projector": "projector",
    "projector_remote": "projector",
    "tv_session": "tv_session",
    "tv": "tv_session",
    "syncplay": "syncplay",
    "usage": "usage",
    "agent_usage": "usage",
    "mcp_servers": "mcp_servers",
    "mcp": "mcp_servers",
    "agent": "agent",
    "agent_state": "agent",
    "vitals": "vitals",
    "vitals_procs": "vitals_procs",
    "root": "root",
}

CANONICAL_TOPICS = frozenset(TOPIC_ALIASES.values())


def parse_topics(raw: str | list[str] | None) -> list[str]:
    """Parse `?topics=a,b,c` into deduplicated canonical topic names (preserving order)."""
    if raw is None:
        return []
    parts: list[str] = []
    if isinstance(raw, list):
        for item in raw:
            parts.extend(str(item or "").split(","))
    else:
        parts.extend(str(raw).split(","))
    out: list[str] = []
    seen: set[str] = set()
    for p in parts:
        key = p.strip().lower()
        if not key:
            continue
        canon = TOPIC_ALIASES.get(key)
        if canon and canon not in seen:
            seen.add(canon)
            out.append(canon)
    return out


class TopicEventBus:
    """Multiplexed topic pub/sub bus with dynamic topic ref-counting."""

    def __init__(self, max_queue_size: int = 128) -> None:
        self._lock = threading.Lock()
        self._max_queue_size = max(16, int(max_queue_size))
        self._next_id = 1
        # sub_id -> (queue, frozenset(topics), query_params)
        self._subs: dict[int, tuple[queue.Queue[tuple[str, Any] | None], frozenset[str], dict[str, Any]]] = {}
        # topic -> set(sub_id)
        self._topic_subs: dict[str, set[int]] = {}
        # topic -> {"on_first": fn, "on_last": fn, "snapshot": fn}
        self._hooks: dict[str, dict[str, Callable[..., Any] | None]] = {}

    def register_topic_hooks(
        self,
        topic: str,
        *,
        on_first: Callable[[], Any] | None = None,
        on_last: Callable[[], Any] | None = None,
        snapshot_fn: Callable[[dict[str, Any]], list[tuple[str, Any]] | tuple[str, Any] | None] | None = None,
    ) -> None:
        canon = TOPIC_ALIASES.get(topic.strip().lower(), topic.strip().lower())
        with self._lock:
            self._hooks[canon] = {
                "on_first": on_first,
                "on_last": on_last,
                "snapshot": snapshot_fn,
            }

    def subscribe(
        self,
        topics: list[str] | set[str] | tuple[str, ...],
        *,
        query_params: dict[str, Any] | None = None,
    ) -> tuple[int, queue.Queue[tuple[str, Any] | None], list[str]]:
        resolved = parse_topics(list(topics))
        q: queue.Queue[tuple[str, Any] | None] = queue.Queue(maxsize=self._max_queue_size)
        qparams = dict(query_params or {})
        first_callbacks: list[Callable[[], Any]] = []
        with self._lock:
            sub_id = self._next_id
            self._next_id += 1
            self._subs[sub_id] = (q, frozenset(resolved), qparams)
            for t in resolved:
                s = self._topic_subs.setdefault(t, set())
                was_empty = len(s) == 0
                s.add(sub_id)
                if was_empty:
                    hook = self._hooks.get(t)
                    if hook and hook.get("on_first") is not None:
                        first_callbacks.append(hook["on_first"])  # type: ignore[arg-type]
        for fn in first_callbacks:
            try:
                fn()
            except Exception as exc:
                print(f"event-bus on_first hook error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
        return sub_id, q, resolved

    def collect_initial_snapshots(
        self,
        topics: list[str],
        query_params: dict[str, Any] | None = None,
    ) -> list[tuple[str, Any]]:
        """Collect initial SSE `(event_name, payload)` frames for newly subscribed topics."""
        qparams = dict(query_params or {})
        with self._lock:
            snap_fns = [
                (t, self._hooks[t]["snapshot"])
                for t in topics
                if t in self._hooks and self._hooks[t].get("snapshot") is not None
            ]
        events: list[tuple[str, Any]] = []
        for topic, fn in snap_fns:
            try:
                res = fn(qparams)  # type: ignore[misc]
            except Exception as exc:
                print(f"event-bus snapshot ({topic}) error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
                continue
            if res is None:
                continue
            if isinstance(res, tuple) and len(res) == 2 and isinstance(res[0], str):
                events.append(res)
            elif isinstance(res, list):
                for item in res:
                    if isinstance(item, tuple) and len(item) == 2 and isinstance(item[0], str):
                        events.append(item)
        return events

    def unsubscribe(self, sub_id: int) -> None:
        last_callbacks: list[Callable[[], Any]] = []
        with self._lock:
            entry = self._subs.pop(sub_id, None)
            if entry is None:
                return
            _, topics, _ = entry
            for t in topics:
                s = self._topic_subs.get(t)
                if s is not None:
                    s.discard(sub_id)
                    if not s:
                        self._topic_subs.pop(t, None)
                        hook = self._hooks.get(t)
                        if hook and hook.get("on_last") is not None:
                            last_callbacks.append(hook["on_last"])  # type: ignore[arg-type]
        for fn in last_callbacks:
            try:
                fn()
            except Exception as exc:
                print(f"event-bus on_last hook error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)

    def subscriber_count(self, topic: str | None = None) -> int:
        with self._lock:
            if topic is None:
                return len(self._subs)
            canon = TOPIC_ALIASES.get(topic.strip().lower(), topic.strip().lower())
            return len(self._topic_subs.get(canon, ()))

    def publish(self, topic: str, event_name: str, data: Any) -> int:
        canon = TOPIC_ALIASES.get(topic.strip().lower(), topic.strip().lower())
        msg = (event_name, data)
        delivered = 0
        with self._lock:
            sub_ids = list(self._topic_subs.get(canon, ()))
            queues = [self._subs[sid][0] for sid in sub_ids if sid in self._subs]
        for q in queues:
            try:
                q.put_nowait(msg)
                delivered += 1
            except queue.Full:
                # Drop oldest unread event to keep live stream fresh without tearing down slow clients unnecessarily.
                try:
                    q.get_nowait()
                    q.put_nowait(msg)
                    delivered += 1
                except (queue.Empty, queue.Full):
                    pass
        return delivered

    def close_all(self) -> None:
        with self._lock:
            queues = [entry[0] for entry in self._subs.values()]
        for q in queues:
            try:
                q.put_nowait(None)
            except queue.Full:
                try:
                    q.get_nowait()
                    q.put_nowait(None)
                except (queue.Empty, queue.Full):
                    pass


# ---------------------------------------------------------------- Linux ctypes inotify watcher

IN_MODIFY = 0x00000002
IN_ATTRIB = 0x00000004
IN_CLOSE_WRITE = 0x00000008
IN_MOVED_FROM = 0x00000040
IN_MOVED_TO = 0x00000080
IN_CREATE = 0x00000100
IN_DELETE = 0x00000200
IN_DELETE_SELF = 0x00000400
IN_MOVE_SELF = 0x00000800
IN_Q_OVERFLOW = 0x00004000
IN_IGNORED = 0x00008000

IN_NONBLOCK = 0o0004000
IN_CLOEXEC = 0o2000000

DEFAULT_INOTIFY_MASK = (
    IN_MODIFY
    | IN_CLOSE_WRITE
    | IN_MOVED_TO
    | IN_MOVED_FROM
    | IN_CREATE
    | IN_DELETE
    | IN_DELETE_SELF
    | IN_MOVE_SELF
    | IN_ATTRIB
)

_INOTIFY_EVENT_HDR = struct.Struct("iIII")


def _load_libc() -> ctypes.CDLL | None:
    try:
        lib_name = ctypes.util.find_library("c") or "libc.so.6"
        libc = ctypes.CDLL(lib_name, use_errno=True)
        libc.inotify_init1.argtypes = [ctypes.c_int]
        libc.inotify_init1.restype = ctypes.c_int
        libc.inotify_add_watch.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_uint32]
        libc.inotify_add_watch.restype = ctypes.c_int
        libc.inotify_rm_watch.argtypes = [ctypes.c_int, ctypes.c_int]
        libc.inotify_rm_watch.restype = ctypes.c_int
        return libc
    except Exception:
        return None


def _set_nonblock_cloexec(fd: int) -> None:
    try:
        flags = fcntl.fcntl(fd, fcntl.F_GETFL)
        fcntl.fcntl(fd, fcntl.F_SETFL, flags | os.O_NONBLOCK)
    except OSError:
        pass
    try:
        os.set_inheritable(fd, False)
    except OSError:
        pass


class InotifyWatcher:
    """Lightweight wakeable Linux inotify watcher using ctypes libc + pipe wakeup.

    Falls back gracefully to a threading.Event wait if inotify cannot be initialized.
    """

    def __init__(self, mask: int = DEFAULT_INOTIFY_MASK) -> None:
        self._mask = int(mask)
        self._lock = threading.Lock()
        self._libc = _load_libc()
        self._fd = -1
        self._wake_r = -1
        self._wake_w = -1
        self._closed = False
        self._fallback_wake = threading.Event()
        self._wd_to_path: dict[int, str] = {}
        self._path_to_wd: dict[str, int] = {}

        if self._libc is not None:
            fd = self._libc.inotify_init1(IN_NONBLOCK | IN_CLOEXEC)
            if fd >= 0:
                try:
                    r_fd, w_fd = os.pipe()
                    _set_nonblock_cloexec(r_fd)
                    _set_nonblock_cloexec(w_fd)
                    self._fd = fd
                    self._wake_r = r_fd
                    self._wake_w = w_fd
                except OSError:
                    try:
                        os.close(fd)
                    except OSError:
                        pass

    @property
    def available(self) -> bool:
        return self._fd >= 0 and not self._closed

    def add_watch(self, path: str, mask: int | None = None) -> bool:
        if not self.available or not path:
            return False
        norm = os.path.abspath(os.path.expanduser(path))
        if not os.path.exists(norm):
            return False
        with self._lock:
            if self._closed or self._fd < 0 or self._libc is None:
                return False
            if norm in self._path_to_wd:
                return True
            use_mask = self._mask if mask is None else int(mask)
            wd = self._libc.inotify_add_watch(self._fd, os.fsencode(norm), use_mask)
            if wd < 0:
                return False
            old_path = self._wd_to_path.get(wd)
            if old_path and old_path != norm:
                self._path_to_wd.pop(old_path, None)
            self._wd_to_path[wd] = norm
            self._path_to_wd[norm] = wd
            return True

    def sync_paths(self, paths: list[str]) -> int:
        """Ensure watches exist for every existing path (or its nearest existing parent dir)."""
        if not self.available:
            return 0
        targets: set[str] = set()
        for raw in paths:
            if not raw:
                continue
            p = os.path.abspath(os.path.expanduser(raw))
            if os.path.exists(p):
                targets.add(p)
                parent = os.path.dirname(p)
                if parent and os.path.isdir(parent):
                    targets.add(parent)
            else:
                cur = os.path.dirname(p)
                for _ in range(5):
                    if not cur or cur == "/":
                        break
                    if os.path.isdir(cur):
                        targets.add(cur)
                        break
                    nxt = os.path.dirname(cur)
                    if nxt == cur:
                        break
                    cur = nxt

        with self._lock:
            stale = [p for p in self._path_to_wd if p not in targets]
            for p in stale:
                wd = self._path_to_wd.pop(p, None)
                if wd is not None:
                    self._wd_to_path.pop(wd, None)
                    if self._fd >= 0 and self._libc is not None:
                        try:
                            self._libc.inotify_rm_watch(self._fd, wd)
                        except Exception:
                            pass

        added = 0
        for t in sorted(targets):
            if self.add_watch(t):
                added += 1
        return added

    def wake(self) -> None:
        self._fallback_wake.set()
        w_fd = self._wake_w
        if w_fd >= 0:
            try:
                os.write(w_fd, b"\x01")
            except OSError:
                pass

    def _drain_pipe(self) -> None:
        r_fd = self._wake_r
        if r_fd < 0:
            return
        while True:
            try:
                chunk = os.read(r_fd, 4096)
                if not chunk:
                    break
            except BlockingIOError:
                break
            except OSError:
                break

    def _read_events(self) -> list[str]:
        if self._fd < 0:
            return []
        raw = bytearray()
        while True:
            try:
                chunk = os.read(self._fd, 16384)
                if not chunk:
                    break
                raw.extend(chunk)
            except BlockingIOError:
                break
            except OSError as exc:
                if exc.errno == errno.EINTR:
                    continue
                break

        changed: list[str] = []
        off = 0
        total = len(raw)
        hdr_size = _INOTIFY_EVENT_HDR.size
        with self._lock:
            while off + hdr_size <= total:
                wd, mask, _cookie, name_len = _INOTIFY_EVENT_HDR.unpack_from(raw, off)
                off += hdr_size
                name_bytes = bytes(raw[off : off + name_len]).rstrip(b"\x00")
                off += name_len
                base = self._wd_to_path.get(wd)
                if mask & (IN_IGNORED | IN_DELETE_SELF | IN_MOVE_SELF):
                    if wd in self._wd_to_path:
                        removed = self._wd_to_path.pop(wd)
                        if self._path_to_wd.get(removed) == wd:
                            self._path_to_wd.pop(removed, None)
                if base:
                    if name_bytes:
                        try:
                            changed.append(os.path.join(base, os.fsdecode(name_bytes)))
                        except Exception:
                            changed.append(base)
                    else:
                        changed.append(base)
                elif mask & IN_Q_OVERFLOW:
                    changed.append("*")
        return changed

    def wait(self, timeout: float | None = None) -> tuple[bool, list[str], bool]:
        """Block until a filesystem event occurs, `wake()` is called, or `timeout` elapses.

        Returns `(fs_event_occurred, changed_paths, timed_out)`.
        """
        if not self.available:
            woke = self._fallback_wake.wait(timeout=timeout)
            self._fallback_wake.clear()
            return False, [], (not woke)

        fds = [self._fd, self._wake_r]
        try:
            rlist, _, _ = select.select(fds, [], [], timeout)
        except (OSError, ValueError):
            return False, [], False

        if not rlist:
            return False, [], True

        if self._wake_r in rlist:
            self._drain_pipe()
            self._fallback_wake.clear()

        if self._fd in rlist:
            paths = self._read_events()
            return True, paths, False

        return False, [], False

    def close(self) -> None:
        with self._lock:
            if self._closed:
                return
            self._closed = True
            fd, r_fd, w_fd = self._fd, self._wake_r, self._wake_w
            self._fd = -1
            self._wake_r = -1
            self._wake_w = -1
            self._wd_to_path.clear()
            self._path_to_wd.clear()
        self._fallback_wake.set()
        for f in (w_fd, r_fd, fd):
            if f >= 0:
                try:
                    os.close(f)
                except OSError:
                    pass


def expand_watch_directories(watch_paths: list[tuple[str, int]]) -> list[str]:
    """Expand `(path_or_glob, max_depth)` activity specs into concrete directories/files for inotify."""
    import glob as _glob

    out: list[str] = []
    seen: set[str] = set()

    def _add(p: str) -> None:
        ap = os.path.abspath(os.path.expanduser(p))
        if ap not in seen:
            seen.add(ap)
            out.append(ap)

    for raw_path, max_depth in watch_paths:
        expanded = os.path.expanduser(raw_path)
        if any(ch in expanded for ch in "*?["):
            parent = os.path.dirname(expanded)
            if parent:
                _add(parent)
            for match in _glob.glob(expanded):
                _add(match)
            continue

        _add(expanded)
        if max_depth <= 0 or not os.path.isdir(expanded):
            continue

        # Walk up to max_depth subdirectories so child writes trigger inotify immediately.
        stack: list[tuple[str, int]] = [(expanded, 0)]
        while stack:
            cur, depth = stack.pop()
            if depth >= max_depth:
                continue
            try:
                with os.scandir(cur) as it:
                    for entry in it:
                        try:
                            if entry.is_dir(follow_symlinks=False):
                                _add(entry.path)
                                stack.append((entry.path, depth + 1))
                        except OSError:
                            continue
            except OSError:
                continue
    return out


# ---------------------------------------------------------------- Systemd session D-Bus watcher

_DBUS_HEX_RE = re.compile(r"_([0-9a-fA-F]{2})")


def decode_systemd_unit_path(object_path: str) -> str | None:
    """Decode `/org/freedesktop/systemd1/unit/pc_2dapi_2eservice` -> `pc-api.service`."""
    prefix = "/org/freedesktop/systemd1/unit/"
    if not isinstance(object_path, str) or not object_path.startswith(prefix):
        return None
    raw = object_path[len(prefix) :]
    if not raw:
        return None
    try:
        return _DBUS_HEX_RE.sub(lambda m: chr(int(m.group(1), 16)), raw)
    except ValueError:
        return None


class SystemdDbusWatcher:
    """Watches user systemd units via session D-Bus signals (`PropertiesChanged`, `UnitNew`, `UnitRemoved`).

    Runs an isolated `GLib.MainContext` / `GLib.MainLoop` on its own daemon thread so it
    consumes 0% CPU while idle and fires callbacks within milliseconds of unit state changes.
    """

    def __init__(
        self,
        on_unit_event: Callable[[str, str | None, str | None], None],
        *,
        unit_filter: Callable[[str], bool] | None = None,
        reconnect_min_s: float = 2.0,
        reconnect_max_s: float = 30.0,
    ) -> None:
        self.on_unit_event = on_unit_event
        self.unit_filter = unit_filter
        self.reconnect_min_s = float(reconnect_min_s)
        self.reconnect_max_s = float(reconnect_max_s)
        self._stop = threading.Event()
        self._connected = threading.Event()
        self._thread: threading.Thread | None = None
        self._loop_lock = threading.Lock()
        self._glib_loop: Any = None
        self._last_error: str | None = None

    @property
    def is_connected(self) -> bool:
        return self._connected.is_set()

    def start(self) -> "SystemdDbusWatcher":
        if self._thread is not None and self._thread.is_alive():
            return self
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="systemd-dbus-watcher", daemon=True)
        self._thread.start()
        return self

    def stop(self, timeout: float = 2.0) -> None:
        self._stop.set()
        self._connected.clear()
        with self._loop_lock:
            loop = self._glib_loop
        if loop is not None:
            try:
                loop.quit()
            except Exception:
                pass
        t = self._thread
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=timeout)

    def _emit_if_watched(self, unit: str | None, active_state: str | None, sub_state: str | None) -> None:
        if not unit or not unit.endswith(".service"):
            return
        if self.unit_filter is not None:
            try:
                if not self.unit_filter(unit):
                    return
            except Exception:
                return
        try:
            self.on_unit_event(unit, active_state, sub_state)
        except Exception as exc:
            print(f"systemd-dbus callback error ({unit}): {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)

    def _run(self) -> None:
        try:
            from gi.repository import Gio, GLib  # type: ignore[import-not-found]
        except Exception as exc:
            self._last_error = f"gi.repository unavailable: {exc}"
            return

        backoff = self.reconnect_min_s
        while not self._stop.is_set():
            ctx = GLib.MainContext.new()
            ctx.push_thread_default()
            loop = GLib.MainLoop.new(ctx, False)
            with self._loop_lock:
                self._glib_loop = loop
            conn = None
            sub_ids: list[int] = []
            closed_handler_id = None
            try:
                addr = Gio.dbus_address_get_for_bus_sync(Gio.BusType.SESSION, None)
                conn = Gio.DBusConnection.new_for_address_sync(
                    addr,
                    Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT
                    | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
                    None,
                    None,
                )
                conn.set_exit_on_close(False)

                # Ask systemd --user to emit unit PropertiesChanged signals.
                try:
                    conn.call_sync(
                        "org.freedesktop.systemd1",
                        "/org/freedesktop/systemd1",
                        "org.freedesktop.systemd1.Manager",
                        "Subscribe",
                        None,
                        None,
                        Gio.DBusCallFlags.NONE,
                        3000,
                        None,
                    )
                except Exception:
                    # Subscribe is idempotent; ignore AlreadySubscribed errors if any.
                    pass

                def _on_closed(_connection: Any, _remote_peer_vanished: bool, _error: Any) -> None:
                    self._connected.clear()
                    try:
                        loop.quit()
                    except Exception:
                        pass

                closed_handler_id = conn.connect("closed", _on_closed)

                def _on_props_changed(
                    _conn: Any,
                    _sender: Any,
                    obj_path: str,
                    _iface: str,
                    _signal: str,
                    params: Any,
                ) -> None:
                    try:
                        unpacked = params.unpack()
                    except Exception:
                        return
                    if not isinstance(unpacked, tuple) or len(unpacked) < 2:
                        return
                    prop_iface, changed = unpacked[0], unpacked[1]
                    if prop_iface != "org.freedesktop.systemd1.Unit" or not isinstance(changed, dict):
                        return
                    if "ActiveState" not in changed and "SubState" not in changed:
                        return
                    unit = decode_systemd_unit_path(obj_path)
                    active_state = changed.get("ActiveState")
                    sub_state = changed.get("SubState")
                    self._emit_if_watched(
                        unit,
                        str(active_state) if active_state is not None else None,
                        str(sub_state) if sub_state is not None else None,
                    )

                def _on_unit_lifecycle(
                    _conn: Any,
                    _sender: Any,
                    _obj_path: str,
                    _iface: str,
                    _signal: str,
                    params: Any,
                ) -> None:
                    try:
                        unpacked = params.unpack()
                    except Exception:
                        return
                    if isinstance(unpacked, tuple) and unpacked:
                        unit = str(unpacked[0])
                        self._emit_if_watched(unit, None, None)

                sub_ids.append(
                    conn.signal_subscribe(
                        "org.freedesktop.systemd1",
                        "org.freedesktop.DBus.Properties",
                        "PropertiesChanged",
                        None,
                        "org.freedesktop.systemd1.Unit",
                        Gio.DBusSignalFlags.NONE,
                        _on_props_changed,
                    )
                )
                sub_ids.append(
                    conn.signal_subscribe(
                        "org.freedesktop.systemd1",
                        "org.freedesktop.systemd1.Manager",
                        "UnitNew",
                        "/org/freedesktop/systemd1",
                        None,
                        Gio.DBusSignalFlags.NONE,
                        _on_unit_lifecycle,
                    )
                )
                sub_ids.append(
                    conn.signal_subscribe(
                        "org.freedesktop.systemd1",
                        "org.freedesktop.systemd1.Manager",
                        "UnitRemoved",
                        "/org/freedesktop/systemd1",
                        None,
                        Gio.DBusSignalFlags.NONE,
                        _on_unit_lifecycle,
                    )
                )

                self._connected.set()
                self._last_error = None
                backoff = self.reconnect_min_s
                if not self._stop.is_set():
                    loop.run()
            except Exception as exc:
                self._last_error = f"{type(exc).__name__}: {exc}"
            finally:
                self._connected.clear()
                with self._loop_lock:
                    if self._glib_loop is loop:
                        self._glib_loop = None
                if conn is not None:
                    for sid in sub_ids:
                        try:
                            conn.signal_unsubscribe(sid)
                        except Exception:
                            pass
                    if closed_handler_id is not None:
                        try:
                            conn.disconnect(closed_handler_id)
                        except Exception:
                            pass
                    try:
                        conn.close_sync(None)
                    except Exception:
                        pass
                try:
                    ctx.pop_thread_default()
                except Exception:
                    pass

            if self._stop.is_set():
                return
            self._stop.wait(backoff)
            backoff = min(self.reconnect_max_s, backoff * 2.0)


# ---------------------------------------------------------------- On-demand qBittorrent maindata publisher

class DownloadsEventPublisher:
    """On-demand qBittorrent `sync/maindata?rid=` delta publisher.

    - Sleeps indefinitely (0 HTTP requests, 0% CPU) when 0 `downloads` SSE subscribers
      are attached AND no active torrents exist.
    - While subscribers are connected OR active torrents exist, polls qBittorrent's
      lightweight incremental `sync/maindata?rid=` endpoint and emits `downloads` SSE
      snapshots ONLY when visible state changes.
    - When 0 SSE subscribers are connected (e.g. phone screen off) and active downloads
      hit 25%/50%/75% milestones or finish, sends discrete FCM notifications via
      `on_background_milestone` so Android `LiveDownloadsService` needs zero polling!
    """

    def __init__(
        self,
        bus: TopicEventBus,
        *,
        get_downloads_client: Callable[[], Any],
        build_all_payload: Callable[[], dict[str, Any]],
        is_live_enabled: Callable[[], bool] | None = None,
        on_torrents_delta: Callable[[dict[str, dict[str, Any]]], None] | None = None,
        on_background_milestone: Callable[[dict[str, Any]], None] | None = None,
        active_interval_s: float = 2.0,
        idle_sub_interval_s: float = 8.0,
        bg_interval_s: float = 5.0,
    ) -> None:
        self.bus = bus
        self._get_downloads_client = get_downloads_client
        self._build_all_payload = build_all_payload
        self._is_live_enabled = is_live_enabled or (lambda: True)
        self._on_torrents_delta = on_torrents_delta
        self._on_background_milestone = on_background_milestone
        self.active_interval_s = max(0.25, float(active_interval_s))
        self.idle_sub_interval_s = max(1.0, float(idle_sub_interval_s))
        self.bg_interval_s = max(0.5, float(bg_interval_s))

        self._lock = threading.Lock()
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._rid = 0
        self._torrents: dict[str, dict[str, Any]] = {}
        self._last_payload: dict[str, Any] | None = None
        self._last_sig: str | None = None
        self._armed_until = 0.0
        self._seen_active: dict[str, dict[str, Any]] = {}
        self._last_milestone_bucket: int = -1

    def start(self) -> "DownloadsEventPublisher":
        if self._thread is not None and self._thread.is_alive():
            return self
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="downloads-sse-publisher", daemon=True)
        self._thread.start()
        return self

    def stop(self, timeout: float = 2.0) -> None:
        self._stop.set()
        self._wake.set()
        t = self._thread
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=timeout)

    def notify_activity(self, arm_seconds: float = 60.0) -> None:
        """Wake immediately after Grab/Download webhook, pause/resume/delete, or magnet add."""
        with self._lock:
            self._armed_until = max(self._armed_until, time.monotonic() + max(0.0, float(arm_seconds)))
            self._last_sig = None
        self.start()
        self._wake.set()

    def on_first_subscriber(self) -> None:
        self.start()
        self._wake.set()

    def on_last_subscriber(self) -> None:
        self._wake.set()

    def snapshot_for_client(self) -> tuple[str, dict[str, Any]]:
        with self._lock:
            cached = dict(self._last_payload) if self._last_payload is not None else None
        if cached is not None:
            cached["enabled"] = bool(self._is_live_enabled())
            return ("downloads", cached)
        payload = self._build_payload()
        return ("downloads", payload)

    def _build_payload(self) -> dict[str, Any]:
        payload = dict(self._build_all_payload())
        payload["enabled"] = bool(self._is_live_enabled())
        return payload

    @staticmethod
    def _payload_sig(payload: dict[str, Any]) -> str:
        copy = dict(payload)
        copy.pop("ts", None)
        return json.dumps(copy, sort_keys=True, separators=(",", ":"))

    def _sync_maindata_once(self) -> tuple[bool, int, dict[str, dict[str, Any]]]:
        """Call qBittorrent `sync/maindata?rid=`, updating local torrent map.

        Returns `(changed, active_download_count, torrents_snapshot)`.
        """
        dl = self._get_downloads_client()
        if dl is None or not hasattr(dl, "qbt"):
            return False, 0, {}
        with self._lock:
            rid = self._rid
        data = dl.qbt(f"sync/maindata?rid={rid}", get=True, timeout=6)
        if not isinstance(data, dict):
            return False, 0, {}

        changed = False
        new_rid = data.get("rid")
        full_update = bool(data.get("full_update"))
        delta_torrents = data.get("torrents") if isinstance(data.get("torrents"), dict) else {}
        removed = data.get("torrents_removed") if isinstance(data.get("torrents_removed"), list) else []
        server_state = data.get("server_state") if isinstance(data.get("server_state"), dict) else {}

        with self._lock:
            if isinstance(new_rid, int):
                self._rid = new_rid
            if full_update:
                self._torrents = {
                    str(h).lower(): dict(v)
                    for h, v in delta_torrents.items()
                    if isinstance(v, dict)
                }
                changed = True
            else:
                if delta_torrents or removed or "use_alt_speed_limits" in server_state:
                    changed = True
                for h, patch in delta_torrents.items():
                    if not isinstance(patch, dict):
                        continue
                    key = str(h).lower()
                    cur = self._torrents.setdefault(key, {"hash": key})
                    cur.update(patch)
                    cur.setdefault("hash", key)
                for h in removed:
                    self._torrents.pop(str(h).lower(), None)
            snap = {k: dict(v) for k, v in self._torrents.items()}

        active_states = {
            "downloading",
            "forcedDL",
            "stalledDL",
            "metaDL",
            "forcedMetaDL",
            "queuedDL",
            "checkingDL",
            "checkingResumeData",
            "allocating",
            "moving",
        }
        active_count = sum(1 for t in snap.values() if t.get("state") in active_states)
        return changed, active_count, snap

    def _track_background_milestones(self, payload: dict[str, Any], has_subs: bool) -> None:
        torrents = payload.get("torrents") if isinstance(payload.get("torrents"), list) else []
        active_states = {"downloading", "stalled", "metadata", "checking", "moving", "queued"}
        active = [t for t in torrents if isinstance(t, dict) and t.get("state") in active_states]
        active_ids = {str(t.get("id") or t.get("hash") or "") for t in active}

        done_names: list[str] = []
        with self._lock:
            for item in active:
                iid = str(item.get("id") or item.get("hash") or "")
                if iid:
                    self._seen_active[iid] = dict(item)
            finished_keys = [k for k in self._seen_active if k not in active_ids]
            for k in finished_keys:
                prev = self._seen_active.pop(k, {})
                if float(prev.get("progress") or 0.0) >= 0.85:
                    name = str(prev.get("name") or "").strip()
                    if name:
                        done_names.append(name)

            total = payload.get("total") if isinstance(payload.get("total"), dict) else {}
            prog = total.get("progress")
            bucket = int(float(prog) * 4.0) if isinstance(prog, (int, float)) else -1
            prev_bucket = self._last_milestone_bucket
            if not active:
                self._last_milestone_bucket = -1
            elif bucket > prev_bucket and bucket in (1, 2, 3):
                self._last_milestone_bucket = bucket
            else:
                bucket = -1

        if has_subs or self._on_background_milestone is None:
            return

        if done_names or (not active and finished_keys):
            try:
                self._on_background_milestone(
                    {
                        "event": "complete" if done_names else "idle",
                        "count": len(active),
                        "done_names": done_names[:4],
                        "progress": (payload.get("total") or {}).get("progress"),
                    }
                )
            except Exception:
                pass
        elif bucket in (1, 2, 3):
            try:
                self._on_background_milestone(
                    {
                        "event": "milestone",
                        "pct": bucket * 25,
                        "count": len(active),
                        "progress": (payload.get("total") or {}).get("progress"),
                    }
                )
            except Exception:
                pass

    def step_once(self) -> tuple[bool, int]:
        """Run one sync cycle; returns `(had_active_or_armed, active_count)`."""
        has_subs = self.bus.subscriber_count("downloads") > 0
        now_mono = time.monotonic()
        with self._lock:
            armed = now_mono < self._armed_until
            had_seen = bool(self._seen_active)
        if not has_subs and not armed and not had_seen:
            return False, 0

        try:
            changed, active_count, snap = self._sync_maindata_once()
        except Exception:
            with self._lock:
                self._rid = 0
            changed, active_count, snap = True, 0, {}

        if snap and self._on_torrents_delta is not None:
            try:
                self._on_torrents_delta(snap)
            except Exception:
                pass

        should_rebuild = changed or self._last_sig is None or has_subs
        if should_rebuild:
            try:
                payload = self._build_payload()
                sig = self._payload_sig(payload)
                with self._lock:
                    prev_sig = self._last_sig
                    self._last_payload = payload
                    self._last_sig = sig
                if has_subs and sig != prev_sig:
                    self.bus.publish("downloads", "downloads", payload)
                self._track_background_milestones(payload, has_subs)
            except Exception:
                pass

        return (has_subs or active_count > 0 or armed), active_count

    def _loop(self) -> None:
        while not self._stop.is_set():
            self._wake.clear()
            has_subs = self.bus.subscriber_count("downloads") > 0
            now_mono = time.monotonic()
            with self._lock:
                armed = now_mono < self._armed_until
                had_seen = bool(self._seen_active)

            if not has_subs and not armed and not had_seen:
                # Zero subscribers & zero active downloads: block indefinitely!
                self._wake.wait()
                continue

            _, active_count = self.step_once()
            if self._stop.is_set():
                return

            has_subs = self.bus.subscriber_count("downloads") > 0
            if active_count > 0:
                wait_s = self.active_interval_s if has_subs else self.bg_interval_s
            elif has_subs:
                wait_s = self.idle_sub_interval_s
            else:
                with self._lock:
                    rem = self._armed_until - time.monotonic()
                if rem <= 0 and not self._seen_active:
                    continue
                wait_s = min(self.bg_interval_s, max(0.5, rem)) if rem > 0 else self.bg_interval_s
            self._wake.wait(timeout=wait_s)


# ---------------------------------------------------------------- On-demand SyncPlay groups publisher

class SyncPlayPublisher:
    """On-demand SyncPlay room publisher (zero work when 0 `syncplay` subscribers exist)."""

    def __init__(
        self,
        bus: TopicEventBus,
        fetch_groups: Callable[[], tuple[int, dict[str, Any]]],
        *,
        poll_interval_s: float = 15.0,
    ) -> None:
        self.bus = bus
        self._fetch_groups = fetch_groups
        self.poll_interval_s = max(1.0, float(poll_interval_s))
        self._lock = threading.Lock()
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._last_payload: dict[str, Any] | None = None
        self._last_sig: str | None = None

    def start(self) -> "SyncPlayPublisher":
        if self._thread is not None and self._thread.is_alive():
            return self
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="syncplay-sse-publisher", daemon=True)
        self._thread.start()
        return self

    def stop(self, timeout: float = 2.0) -> None:
        self._stop.set()
        self._wake.set()
        t = self._thread
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=timeout)

    def notify_activity(self) -> None:
        if self.bus.subscriber_count("syncplay") > 0:
            self._wake.set()

    def on_first_subscriber(self) -> None:
        self.start()
        self._wake.set()

    def on_last_subscriber(self) -> None:
        self._wake.set()

    def snapshot_for_client(self) -> tuple[str, dict[str, Any]] | None:
        with self._lock:
            cached = dict(self._last_payload) if self._last_payload is not None else None
        if cached is not None:
            return ("syncplay", cached)
        payload = self._fetch_once(publish=False)
        return ("syncplay", payload) if payload is not None else None

    def _fetch_once(self, *, publish: bool = True) -> dict[str, Any] | None:
        try:
            code, body = self._fetch_groups()
        except Exception:
            return None
        if code != 200 or not isinstance(body, dict):
            return None
        groups = body.get("groups") if isinstance(body.get("groups"), list) else []
        payload = {"groups": groups, "ts": int(time.time())}
        sig = json.dumps(groups, sort_keys=True, separators=(",", ":"))
        with self._lock:
            prev_sig = self._last_sig
            self._last_payload = payload
            self._last_sig = sig
        if publish and sig != prev_sig:
            self.bus.publish("syncplay", "syncplay", payload)
        return payload

    def _loop(self) -> None:
        while not self._stop.is_set():
            self._wake.clear()
            if self.bus.subscriber_count("syncplay") == 0:
                self._wake.wait()
                continue
            self._fetch_once(publish=True)
            if self._stop.is_set():
                return
            self._wake.wait(timeout=self.poll_interval_s)


# ---------------------------------------------------------------- On-demand Vitals SSE bridge

class VitalsSseBridge:
    """Bridges upstream `vitals.c` SSE `/vitals/stream` into `TopicEventBus` on demand.

    Opens upstream SSE strictly when `vitals` or `vitals_procs` subscribers > 0, and
    closes the upstream socket immediately when subscribers drop to 0 so `vitals.c`
    returns to 0% CPU with zero 15s polling tail!
    """

    def __init__(
        self,
        bus: TopicEventBus,
        *,
        vitals_api_url: str = "http://127.0.0.1:1989/vitals/api",
        vitals_stream_url: str | None = None,
        fallback_poll_s: float = 2.0,
    ) -> None:
        self.bus = bus
        self.vitals_api_url = vitals_api_url.rstrip("/")
        if vitals_stream_url:
            self.vitals_stream_url = vitals_stream_url.rstrip("/")
        else:
            if self.vitals_api_url.endswith("/vitals/api"):
                self.vitals_stream_url = self.vitals_api_url[: -len("/api")] + "/stream"
            else:
                self.vitals_stream_url = self.vitals_api_url + "/stream"
        self.fallback_poll_s = max(0.5, float(fallback_poll_s))
        self._lock = threading.Lock()
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._active_resp: Any = None
        self._active_procs = False
        self._last_snapshot: dict[str, Any] | None = None

    def _want_procs(self) -> bool:
        return self.bus.subscriber_count("vitals_procs") > 0

    def _has_subscribers(self) -> bool:
        return (self.bus.subscriber_count("vitals") + self.bus.subscriber_count("vitals_procs")) > 0

    def _close_upstream(self) -> None:
        with self._lock:
            resp = self._active_resp
            self._active_resp = None
        if resp is not None:
            try:
                raw_sock = getattr(getattr(resp, "fp", None), "raw", None)
                sock = getattr(raw_sock, "_sock", None)
                if sock is not None:
                    sock.shutdown(socket.SHUT_RDWR)
            except Exception:
                pass
            try:
                resp.close()
            except Exception:
                pass

    def start(self) -> "VitalsSseBridge":
        if self._thread is not None and self._thread.is_alive():
            return self
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="vitals-sse-bridge", daemon=True)
        self._thread.start()
        return self

    def stop(self, timeout: float = 2.0) -> None:
        self._stop.set()
        self._wake.set()
        self._close_upstream()
        t = self._thread
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=timeout)

    def on_subscriber_change(self) -> None:
        want_procs = self._want_procs()
        has_subs = self._has_subscribers()
        if has_subs:
            self.start()
            with self._lock:
                procs_changed = self._active_resp is not None and want_procs != self._active_procs
            if procs_changed:
                self._close_upstream()
            self._wake.set()
        else:
            self._close_upstream()
            self._wake.set()

    def _publish_payload(self, data: dict[str, Any]) -> None:
        with self._lock:
            self._last_snapshot = data
        if self.bus.subscriber_count("vitals") > 0:
            self.bus.publish("vitals", "vitals", data)
        if self.bus.subscriber_count("vitals_procs") > 0:
            self.bus.publish("vitals_procs", "vitals", data)

    def _stream_once(self, want_procs: bool) -> bool:
        """Consume upstream `/vitals/stream` until disconnect or mode change. Returns False if 404."""
        qs = "full=1&procs=1" if want_procs else "full=1"
        url = f"{self.vitals_stream_url}?{qs}"
        req = urllib.request.Request(url, headers={"Accept": "text/event-stream", "Cache-Control": "no-cache"})
        try:
            resp = urllib.request.urlopen(req, timeout=10)
        except urllib.error.HTTPError as exc:
            if exc.code == 404:
                return False
            raise
        with self._lock:
            self._active_resp = resp
            self._active_procs = want_procs
        try:
            data_lines: list[str] = []
            while not self._stop.is_set() and self._has_subscribers():
                if self._want_procs() != want_procs:
                    break
                raw_line = resp.readline()
                if not raw_line:
                    break
                line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                if not line:
                    if data_lines:
                        raw_json = "\n".join(data_lines)
                        data_lines.clear()
                        try:
                            parsed = json.loads(raw_json)
                            if isinstance(parsed, dict):
                                self._publish_payload(parsed)
                        except ValueError:
                            pass
                    continue
                if line.startswith(":"):
                    continue
                if line.startswith("data:"):
                    data_lines.append(line[5:].lstrip())
        finally:
            self._close_upstream()
        return True

    def _fallback_poll_once(self, want_procs: bool, full: bool) -> None:
        params = []
        if full:
            params.append("full=1")
        if want_procs:
            params.append("procs=1")
        url = f"{self.vitals_api_url}?{'&'.join(params)}" if params else self.vitals_api_url
        with urllib.request.urlopen(url, timeout=5) as resp:
            parsed = json.loads(resp.read().decode("utf-8", errors="replace"))
            if isinstance(parsed, dict):
                self._publish_payload(parsed)

    def _loop(self) -> None:
        backoff = 1.0
        fallback_full = True
        while not self._stop.is_set():
            self._wake.clear()
            if not self._has_subscribers():
                backoff = 1.0
                fallback_full = True
                self._wake.wait()
                continue
            want_procs = self._want_procs()
            try:
                supported = self._stream_once(want_procs)
                if supported:
                    backoff = 1.0
                    if self._has_subscribers() and not self._stop.is_set():
                        self._wake.wait(timeout=0.5)
                else:
                    # Legacy vitals binary without /vitals/stream: fall back cleanly.
                    self._fallback_poll_once(want_procs, full=fallback_full)
                    fallback_full = False
                    backoff = 1.0
                    self._wake.wait(timeout=self.fallback_poll_s)
            except Exception:
                if not self._has_subscribers() or self._stop.is_set():
                    continue
                self._wake.wait(timeout=backoff)
                backoff = min(10.0, backoff * 2.0)
