"""T3 Code event stream supervisor for run completions, needs_input, and watched threads."""

from __future__ import annotations

import queue
import secrets
import socket
import sys
import threading
from typing import Any, Callable

from .activity import _callback_accepts_kwarg
from .delivery import T3DeliveryStateStore, T3RunCoordinator

class T3RunEventWatcher:
    """Event-driven MCP `events/stream` subscriber for active T3 chat threads and external watched threads."""

    def __init__(
        self,
        *,
        get_watched_threads: Callable[[], dict[str, tuple[str, Any]]],
        coordinator: T3RunCoordinator,
        delivery_store: T3DeliveryStateStore,
        on_unsolicited_run: Callable[[str, Any, str, str], None],
        on_external_event: Callable[[str, str, dict[str, Any], dict[str, Any]], None] | None = None,
        on_thread_settled: Callable[[str, str, str, str], None] | None = None,
        on_needs_input: Callable[[str, str, dict[str, Any]], None] | None = None,
        get_default_client: Callable[[], Any] | None = None,
        reconnect_base_s: float = 1.0,
        reconnect_max_s: float = 15.0,
        stream_timeout_s: float = 90.0,
    ) -> None:
        self.get_watched_threads = get_watched_threads
        self.coordinator = coordinator
        self.delivery_store = delivery_store
        self.on_unsolicited_run = on_unsolicited_run
        self.on_external_event = on_external_event
        self.on_thread_settled = on_thread_settled
        self.on_needs_input = on_needs_input
        self.get_default_client = get_default_client
        self.reconnect_base_s = max(0.05, float(reconnect_base_s))
        self.reconnect_max_s = max(self.reconnect_base_s, float(reconnect_max_s))
        self.stream_timeout_s = max(1.0, float(stream_timeout_s))

        self._lock = threading.Lock()
        self._stop_event = threading.Event()
        self._refresh_event = threading.Event()
        self._active_resps: set[Any] = set()
        self._watched_keys: tuple[str, ...] = ()
        self._external_watches: dict[str, dict[str, Any]] = (
            delivery_store.get_external_watches() if hasattr(delivery_store, "get_external_watches") else {}
        )
        self._external_keys: tuple[str, ...] = ()
        self._watch_generation = 0
        self._external_ready_waiters: list[tuple[set[str], threading.Event]] = []
        self._open_settled_tids: set[str] = set()
        self._open_needs_input_tids: set[str] = set()
        self._delivery_queue: queue.Queue[tuple[Any, ...] | None] = queue.Queue()
        self._pending_deliveries = 0
        self._supervisor_thread: threading.Thread | None = None
        self._delivery_thread: threading.Thread | None = None
        self._started = False

    def start(self) -> None:
        with self._lock:
            if self._started:
                return
            self._started = True
            self._stop_event.clear()
            self._delivery_thread = threading.Thread(
                target=self._delivery_loop,
                name="pcapi-t3-deliver",
                daemon=True,
            )
            self._supervisor_thread = threading.Thread(
                target=self._supervisor_loop,
                name="pcapi-t3-events",
                daemon=True,
            )
            self._delivery_thread.start()
            self._supervisor_thread.start()

    def stop(self, timeout: float = 3.0) -> None:
        self._stop_event.set()
        self._refresh_event.set()
        with self._lock:
            for _, evt in self._external_ready_waiters:
                evt.set()
            self._external_ready_waiters.clear()
        self._close_active_responses()
        try:
            self._delivery_queue.put_nowait(None)
        except Exception:
            pass
        sup = self._supervisor_thread
        dlv = self._delivery_thread
        if sup is not None and sup.is_alive() and sup is not threading.current_thread():
            sup.join(timeout=timeout)
        if dlv is not None and dlv.is_alive() and dlv is not threading.current_thread():
            dlv.join(timeout=timeout)

    @staticmethod
    def _force_close_resp(resp: Any) -> None:
        try:
            fp = getattr(resp, "fp", None)
            raw = getattr(fp, "raw", None) if fp is not None else None
            sock = getattr(raw, "_sock", None) if raw is not None else None
            if sock is not None:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
        except Exception:
            pass
        try:
            resp.close()
        except Exception:
            pass

    def _close_active_responses(self) -> None:
        with self._lock:
            resps = list(self._active_resps)
            self._active_resps.clear()
            self._open_settled_tids.clear()
            self._open_needs_input_tids.clear()
        for resp in resps:
            self._force_close_resp(resp)

    def _register_resp(self, resp: Any) -> None:
        should_close = False
        with self._lock:
            if self._stop_event.is_set():
                should_close = True
            else:
                self._active_resps.add(resp)
        if should_close:
            self._force_close_resp(resp)

    def _unregister_resp(self, resp: Any) -> None:
        with self._lock:
            self._active_resps.discard(resp)

    def _mark_stream_open(self, event_name: str, tids: list[str]) -> None:
        with self._lock:
            if event_name == "thread.run_settled":
                self._open_settled_tids.update(tids)
            elif event_name == "thread.needs_input":
                self._open_needs_input_tids.update(tids)
            remaining: list[tuple[set[str], threading.Event]] = []
            for req_tids, evt in self._external_ready_waiters:
                if req_tids.issubset(self._open_settled_tids) and req_tids.issubset(self._open_needs_input_tids):
                    evt.set()
                else:
                    remaining.append((req_tids, evt))
            self._external_ready_waiters = remaining

    def register_external_watch(
        self,
        thread_id: str,
        meta: dict[str, Any],
        *,
        ready_timeout: float = 5.0,
    ) -> bool:
        """Register an external T3 thread and wait until both SSE streams cover it (zero TOCTOU)."""
        tid = (thread_id or "").strip()
        if not tid:
            return False
        stored_meta = dict(meta)
        if not stored_meta.get("_watch_id"):
            stored_meta["_watch_id"] = secrets.token_hex(8)
        ready_evt = threading.Event()
        with self._lock:
            already_open = (
                tid in self._external_watches
                and tid in self._open_settled_tids
                and tid in self._open_needs_input_tids
            )
            self._external_watches[tid] = stored_meta
            if already_open:
                ready_evt.set()
            else:
                self._external_ready_waiters.append(({tid}, ready_evt))
                self._watch_generation += 1
                self._refresh_event.set()
        if hasattr(self.delivery_store, "set_external_watch"):
            self.delivery_store.set_external_watch(tid, stored_meta)
        try:
            return ready_evt.wait(timeout=max(0.1, float(ready_timeout)))
        finally:
            if not ready_evt.is_set():
                with self._lock:
                    self._external_ready_waiters = [
                        (req_tids, ev)
                        for req_tids, ev in self._external_ready_waiters
                        if ev is not ready_evt
                    ]

    def get_external_watch(self, thread_id: str) -> dict[str, Any] | None:
        """Peek at a watched external thread without removing it."""
        tid = (thread_id or "").strip()
        if not tid:
            return None
        with self._lock:
            meta = self._external_watches.get(tid)
            return dict(meta) if meta is not None else None

    def consume_external_watch(
        self,
        thread_id: str,
        *,
        expected_watch_id: str | None = None,
    ) -> dict[str, Any] | None:
        """Atomically pop a watched external thread (guarantees exactly-once wake)."""
        tid = (thread_id or "").strip()
        if not tid:
            return None
        with self._lock:
            cur = self._external_watches.get(tid)
            if cur is None:
                return None
            if expected_watch_id and cur.get("_watch_id") and cur.get("_watch_id") != expected_watch_id:
                return None
            meta = self._external_watches.pop(tid, None)
            if meta is not None:
                self._watch_generation += 1
                self._refresh_event.set()
        if hasattr(self.delivery_store, "pop_external_watch"):
            self.delivery_store.pop_external_watch(tid)
        return meta

    def unregister_external_watch(self, thread_id: str) -> bool:
        return self.consume_external_watch(thread_id) is not None

    def list_external_watches(self) -> dict[str, dict[str, Any]]:
        with self._lock:
            return {
                k: {mk: mv for mk, mv in v.items() if not mk.startswith("_")}
                for k, v in self._external_watches.items()
            }

    def enqueue_delivery(self, engine: str, adapter: Any, thread_id: str, run_id: str) -> None:
        if self._stop_event.is_set():
            return
        with self._lock:
            self._pending_deliveries += 1
        self._delivery_queue.put(("unsolicited", engine, adapter, thread_id, run_id))

    def _enqueue_external_event(
        self,
        thread_id: str,
        event_name: str,
        data: dict[str, Any],
        meta: dict[str, Any],
    ) -> None:
        if self._stop_event.is_set() or self.on_external_event is None:
            return
        with self._lock:
            self._pending_deliveries += 1
        self._delivery_queue.put(("external", thread_id, event_name, data, meta))

    def has_pending_deliveries(self) -> bool:
        with self._lock:
            return self._pending_deliveries > 0

    def refresh_threads(self) -> None:
        """Re-check active T3 thread IDs; only reconnect streams if the watched set changed."""
        try:
            current = tuple(sorted(self.get_watched_threads().keys()))
        except Exception:
            return
        with self._lock:
            ext_keys = tuple(sorted(self._external_watches.keys()))
            if not self._started or (current == self._watched_keys and ext_keys == self._external_keys):
                return
            self._watch_generation += 1
            self._refresh_event.set()

    def _enqueue_thread_settled(
        self,
        engine: str,
        thread_id: str,
        run_id: str,
        outcome: str,
    ) -> None:
        if self._stop_event.is_set() or self.on_thread_settled is None:
            return
        with self._lock:
            self._pending_deliveries += 1
        self._delivery_queue.put(("settled", engine, thread_id, run_id, outcome))

    def _enqueue_needs_input(
        self,
        thread_id: str,
        event_name: str,
        data: dict[str, Any],
    ) -> None:
        if self._stop_event.is_set() or self.on_needs_input is None:
            return
        with self._lock:
            self._pending_deliveries += 1
        self._delivery_queue.put(("needs_input", thread_id, event_name, data))

    def _delivery_loop(self) -> None:
        while True:
            item = self._delivery_queue.get()
            if item is None:
                return
            try:
                if not self._stop_event.is_set():
                    if item[0] == "unsolicited":
                        _, engine, adapter, thread_id, run_id = item
                        self.on_unsolicited_run(engine, adapter, thread_id, run_id)
                    elif item[0] == "external" and self.on_external_event is not None:
                        _, thread_id, event_name, data, meta = item
                        self.on_external_event(thread_id, event_name, data, meta)
                    elif item[0] == "settled" and self.on_thread_settled is not None:
                        _, engine, thread_id, run_id, outcome = item
                        self.on_thread_settled(engine, thread_id, run_id, outcome)
                    elif item[0] == "needs_input" and self.on_needs_input is not None:
                        _, thread_id, event_name, data = item
                        self.on_needs_input(thread_id, event_name, data)
            except Exception as exc:
                print(
                    f"chat event delivery error ({item[1:]}): {type(exc).__name__}: {exc}",
                    file=sys.stderr,
                    flush=True,
                )
            finally:
                with self._lock:
                    self._pending_deliveries = max(0, self._pending_deliveries - 1)

    def _stream_group(
        self,
        client: Any,
        event_name: str,
        thread_ids: list[str],
        chat_thread_map: dict[str, tuple[str, Any]],
        local_stop: threading.Event,
    ) -> None:
        sorted_tids = sorted(set(thread_ids))
        use_cursor = event_name == "thread.run_settled" and bool(chat_thread_map)
        accepts_on_open = _callback_accepts_kwarg(client.stream_events, "on_open")
        backoff = self.reconnect_base_s
        while not self._stop_event.is_set() and not local_stop.is_set():
            try:
                cursor = self.delivery_store.get_stream_cursor(sorted_tids) if use_cursor else None
            except Exception:
                cursor = None
            saw_active = False
            saw_terminated = False
            current_resp: list[Any] = []

            def _on_open(
                resp: Any,
                _resps: list[Any] = current_resp,
                _local_stop: threading.Event = local_stop,
            ) -> None:
                if self._stop_event.is_set() or _local_stop.is_set():
                    self._force_close_resp(resp)
                    return
                _resps.append(resp)
                self._register_resp(resp)
                self._mark_stream_open(event_name, sorted_tids)

            try:
                stream_kwargs: dict[str, Any] = {
                    "cursor": cursor,
                    "stop_event": local_stop,
                    "timeout": self.stream_timeout_s,
                }
                if accepts_on_open:
                    stream_kwargs["on_open"] = _on_open
                for method, params in client.stream_events(
                    event_name,
                    {"threadIds": sorted_tids},
                    **stream_kwargs,
                ):
                    if self._stop_event.is_set() or local_stop.is_set():
                        break
                    cur = params.get("cursor") if isinstance(params, dict) else None
                    if use_cursor and isinstance(cur, str) and cur.strip():
                        try:
                            self.delivery_store.set_stream_cursor(sorted_tids, cur.strip())
                        except Exception:
                            pass
                    if method == "notifications/events/active":
                        saw_active = True
                        backoff = self.reconnect_base_s
                        self._mark_stream_open(event_name, sorted_tids)
                    elif method == "notifications/events/event":
                        saw_active = True
                        backoff = self.reconnect_base_s
                        data = (
                            params.get("data")
                            if isinstance(params, dict) and isinstance(params.get("data"), dict)
                            else {}
                        )
                        tid = str(data.get("threadId") or "").strip()
                        rid = str(data.get("runId") or "").strip()
                        outcome = str(data.get("outcome") or data.get("status") or "").strip().lower()
                        if tid and event_name in ("thread.run_settled", "thread.needs_input"):
                            ext_meta = self.get_external_watch(tid)
                            if ext_meta is not None:
                                self._enqueue_external_event(tid, event_name, data, ext_meta)
                        if event_name == "thread.run_settled" and tid and rid and tid in chat_thread_map:
                            engine, adapter = chat_thread_map[tid]
                            should_deliver = self.coordinator.on_run_settled(tid, rid, outcome)
                            if should_deliver:
                                if outcome == "completed":
                                    self.enqueue_delivery(engine, adapter, tid, rid)
                                elif outcome in ("failed", "cancelled", "interrupted", "rolled_back"):
                                    self.delivery_store.clear_submitted(tid, rid)
                            self._enqueue_thread_settled(engine, tid, rid, outcome)
                        elif event_name in ("thread.needs_input", "thread.input_resolved") and tid and tid in chat_thread_map:
                            self._enqueue_needs_input(tid, event_name, data)
                    elif method == "notifications/events/terminated":
                        saw_terminated = True
                        break
            except Exception as exc:
                if self._stop_event.is_set() or local_stop.is_set():
                    return
                if use_cursor and cursor and not saw_active:
                    try:
                        self.delivery_store.set_stream_cursor(sorted_tids, None)
                    except Exception:
                        pass
                print(
                    f"chat t3 events stream ({event_name}) reconnecting after error: {exc}",
                    file=sys.stderr,
                    flush=True,
                )
                local_stop.wait(backoff)
                backoff = min(backoff * 2.0, self.reconnect_max_s)
                continue
            finally:
                for resp in current_resp:
                    self._unregister_resp(resp)

            if self._stop_event.is_set() or local_stop.is_set():
                return
            if saw_terminated:
                backoff = self.reconnect_base_s
                continue
            local_stop.wait(backoff)
            backoff = min(backoff * 2.0, self.reconnect_max_s)

    def _supervisor_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                watched_failed = False
                try:
                    thread_map = self.get_watched_threads()
                except Exception as exc:
                    watched_failed = True
                    thread_map = {}
                    print(
                        f"chat t3 events supervisor get_watched_threads failed: {exc}",
                        file=sys.stderr,
                        flush=True,
                    )

                keys = tuple(sorted(thread_map.keys()))
                with self._lock:
                    self._refresh_event.clear()
                    gen = self._watch_generation
                    self._watched_keys = keys
                    ext_tids = sorted(self._external_watches.keys())
                    self._external_keys = tuple(ext_tids)

                if not thread_map and not ext_tids:
                    if watched_failed:
                        self._refresh_event.wait(timeout=self.reconnect_base_s)
                    else:
                        self._refresh_event.wait()
                    continue

                # Group chat threads by distinct client instance.
                groups: dict[int, tuple[Any, dict[str, tuple[str, Any]], list[str]]] = {}
                default_client: Any = None
                for tid, (eng, adapter) in thread_map.items():
                    client = getattr(adapter, "client", None)
                    if client is None or not hasattr(client, "stream_events"):
                        continue
                    if default_client is None:
                        default_client = client
                    cid = id(client)
                    if cid not in groups:
                        groups[cid] = (client, {}, [])
                    groups[cid][1][tid] = (eng, adapter)
                    groups[cid][2].append(tid)

                if ext_tids:
                    if default_client is None and self.get_default_client is not None:
                        try:
                            cand = self.get_default_client()
                            if cand is not None and hasattr(cand, "stream_events"):
                                default_client = cand
                        except Exception:
                            default_client = None
                    if default_client is not None:
                        cid = id(default_client)
                        if cid not in groups:
                            groups[cid] = (default_client, {}, [])
                        groups[cid][2].extend(ext_tids)

                if not groups:
                    if watched_failed:
                        self._refresh_event.wait(timeout=self.reconnect_base_s)
                    else:
                        self._refresh_event.wait()
                    continue

                local_stop = threading.Event()
                workers: list[threading.Thread] = []
                needs_input_covered_clients: set[int] = set()

                def _spawn_worker(
                    c: Any,
                    ev_name: str,
                    tids: list[str],
                    smap: dict[str, tuple[str, Any]],
                    wname: str,
                    _stop: threading.Event = local_stop,
                    _workers: list[threading.Thread] = workers,
                ) -> None:
                    def _run(_ev: threading.Event = _stop) -> None:
                        try:
                            self._stream_group(c, ev_name, tids, smap, _ev)
                        finally:
                            if not _ev.is_set() and not self._stop_event.is_set():
                                self._refresh_event.set()

                    wt = threading.Thread(target=_run, name=wname, daemon=True)
                    wt.start()
                    _workers.append(wt)

                for idx, (client, sub_map, sub_tids) in enumerate(groups.values()):
                    _spawn_worker(client, "thread.run_settled", sub_tids, sub_map, f"pcapi-t3-settled-{idx}")
                    if getattr(client, "supports_multi_event_streams", False):
                        needs_input_covered_clients.add(id(client))
                        _spawn_worker(client, "thread.needs_input", sub_tids, sub_map, f"pcapi-t3-needs-input-{idx}")
                        _spawn_worker(client, "thread.input_resolved", sub_tids, sub_map, f"pcapi-t3-input-res-{idx}")

                if ext_tids and default_client is not None and id(default_client) not in needs_input_covered_clients:
                    _spawn_worker(default_client, "thread.needs_input", ext_tids, {}, "pcapi-t3-needs-input")

                # Block indefinitely until refresh, stop, or any worker exits unexpectedly (0 idle wakeups/day!).
                while not self._stop_event.is_set() and not self._refresh_event.is_set():
                    with self._lock:
                        if self._watch_generation != gen:
                            break
                    if not any(w.is_alive() for w in workers):
                        break
                    self._refresh_event.wait()

                local_stop.set()
                self._close_active_responses()
                for wt in workers:
                    wt.join(timeout=2.0)
            except Exception as exc:
                print(
                    f"chat t3 events supervisor error: {type(exc).__name__}: {exc}",
                    file=sys.stderr,
                    flush=True,
                )
                self._stop_event.wait(self.reconnect_base_s)

