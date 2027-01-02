"""SSE subscriber management, event frame encoding, busy-state probing, and push notifications."""

from __future__ import annotations

import json
import queue
import sys
import threading
import time
from typing import Any

from .constants import VALID_ENGINES
from .media import _clip, _public_message
from .pending import (
    _T3_MAX_RECENT_RUNS,
    _background_wait_reason,
    _busy_emit_sig,
    _extract_pending_background_tasks,
    _extract_t3_thread_busy_info,
    _is_orphaned_run,
    _older_run_task_ids,
    _without_run_tasks,
)
from .state import _filter_user_queued_items, _is_internal_prompt_text

class ChatSseMixin:
    """Mixin for SSE streaming, busy-state probing, and push notifications."""

    def subscribe(self) -> queue.Queue[tuple[str, dict[str, Any]] | None]:
        q: queue.Queue[tuple[str, dict[str, Any]] | None] = queue.Queue(maxsize=128)
        with self._lock:
            self._subscribers.add(q)
        self._wake_external_tailer()
        if self.captains.enabled or self._tracking_threads():
            self._pending_poll_wake.set()
        return q

    def subscribe_with_replay(
        self,
        last_event_id: int | None = None,
        *,
        server_id: str | None = None,
    ) -> tuple[
        queue.Queue[tuple[int, str, dict[str, Any]] | None],
        list[tuple[int, str, dict[str, Any]]],
        bool,
        int,
    ]:
        """Subscribe to sequenced SSE events and compute missed events since `last_event_id`."""
        q: queue.Queue[tuple[int, str, dict[str, Any]] | None] = queue.Queue(maxsize=256)
        replay: list[tuple[int, str, dict[str, Any]]] = []
        replay_gap = False
        boot_mismatch = bool(server_id and server_id != self._boot_id)
        with self._lock:
            current_seq = self._event_seq
            if boot_mismatch:
                # Server restarted since the client last connected (even if new seq >= old seq).
                replay_gap = True
            elif last_event_id is not None and last_event_id >= 0:
                if last_event_id > current_seq:
                    # Server restarted with a lower sequence counter.
                    replay_gap = True
                elif last_event_id < current_seq:
                    if not self._event_ring:
                        replay_gap = True
                    else:
                        oldest_seq = self._event_ring[0][0]
                        if last_event_id + 1 < oldest_seq:
                            replay_gap = True
                        else:
                            replay = [item for item in self._event_ring if item[0] > last_event_id]
            self._seq_subscribers.add(q)
        self._wake_external_tailer()
        if self.captains.enabled or self._tracking_threads():
            self._pending_poll_wake.set()
        return q, replay, replay_gap, current_seq

    def unsubscribe(self, q: Any) -> None:
        with self._lock:
            self._subscribers.discard(q)
            self._seq_subscribers.discard(q)

    def encode_sse_frame(self, event_id: int, event: str, payload: dict[str, Any]) -> bytes:
        """Return pre-encoded UTF-8 SSE frame bytes for `event_id` (shared across subscribers/replays)."""
        is_delta = event == "delta"
        with self._lock:
            cached = (
                self._delta_frame_cache.get(event_id)
                if is_delta
                else self._frame_cache.get(event_id)
            )
        if cached is not None:
            return cached
        frame = (
            f"id: {event_id}\nevent: {event}\n"
            f"data: {json.dumps(payload, ensure_ascii=False, separators=(',', ':'))}\n\n"
        ).encode("utf-8", errors="replace")
        with self._lock:
            if is_delta:
                self._delta_frame_cache[event_id] = frame
                while len(self._delta_frame_cache) > self._delta_frame_cache_max:
                    self._delta_frame_cache.popitem(last=False)
            else:
                self._frame_cache[event_id] = frame
                while len(self._frame_cache) > self._frame_cache_max:
                    self._frame_cache.popitem(last=False)
        return frame

    def _emit(self, event: str, payload: dict[str, Any]) -> None:
        if event == "state":
            payload = {**payload, **self.captains.state(payload.get("engine") or self._current_engine())}
        is_delta = event == "delta"
        with self._lock:
            self._event_seq += 1
            seq = self._event_seq
            if event == "message_deleted":
                # Earlier events may contain the message or a quoted copy. Force clients
                # behind this boundary to recover from history instead of replaying it.
                self._event_ring.clear()
                self._frame_cache.clear()
                self._delta_frame_cache.clear()
            if not is_delta:
                self._event_ring.append((seq, event, payload))
            subs = list(self._subscribers)
            seq_subs = list(self._seq_subscribers)
        if not subs and not seq_subs:
            return
        if seq_subs:
            frame = (
                f"id: {seq}\nevent: {event}\n"
                f"data: {json.dumps(payload, ensure_ascii=False, separators=(',', ':'))}\n\n"
            ).encode("utf-8", errors="replace")
            with self._lock:
                if is_delta:
                    self._delta_frame_cache[seq] = frame
                    while len(self._delta_frame_cache) > self._delta_frame_cache_max:
                        self._delta_frame_cache.popitem(last=False)
                else:
                    self._frame_cache[seq] = frame
                    while len(self._frame_cache) > self._frame_cache_max:
                        self._frame_cache.popitem(last=False)
        if subs:
            item = (event, payload)
            for q in subs:
                try:
                    q.put_nowait(item)
                except queue.Full:
                    try:
                        q.get_nowait()
                        q.put_nowait(item)
                    except Exception:
                        pass
        if seq_subs:
            seq_item = (seq, event, payload)
            for q in seq_subs:
                try:
                    q.put_nowait(seq_item)
                except queue.Full:
                    try:
                        q.get_nowait()
                        q.put_nowait(seq_item)
                    except Exception:
                        pass

    def _snapshot_active_stream_locked(self) -> dict[str, Any] | None:
        s = self._active_stream
        if s is None:
            return None
        return dict(s)

    def _queued_message_ids_locked(self) -> list[str]:
        ids = [
            str(j["user_id"])
            for j in self._queue
            if isinstance(j.get("user_id"), str)
            and j.get("origin") != "wake"
            and not _is_internal_prompt_text(j.get("text"))
        ]
        if (
            self._active_job is not None
            and self._active_job.get("t3_queued_run_id")
            and self._active_job.get("origin") != "wake"
            and not _is_internal_prompt_text(self._active_job.get("text"))
            and isinstance(self._active_job.get("user_id"), str)
        ):
            aid = str(self._active_job["user_id"])
            if aid not in ids:
                ids.insert(0, aid)
        return ids

    def _active_browser_handoffs(self) -> list[dict[str, Any]]:
        fn = self.browser_handoffs_fn
        if fn is None:
            return []
        try:
            items = fn()
            return [dict(x) for x in items] if isinstance(items, list) else []
        except Exception:
            return []

    def emit_browser_handoff(self, payload: dict[str, Any]) -> None:
        """Broadcast a live browser_handoff SSE event to all connected chat streams."""
        if isinstance(payload, dict):
            self._emit("browser_handoff", payload)

    def _has_pending_inputs_for_active_turn(self) -> bool:
        with self._pending_lock:
            if self._pending_inputs:
                return True
        return bool(self._active_browser_handoffs())

    def _local_running_locked(self) -> bool:
        return self._in_flight > 0 or bool(self._queue) or self.store.has_pending()

    def _drop_orphaned_background_tasks(self, client: Any, thread_id: str, res: Any) -> Any:
        """Remove commands T3 still lists as running although their provider session is gone.

        Costs one extra read per new run while such a task is listed; an orphan stays an orphan.
        """
        candidates = _older_run_task_ids(res)
        if not candidates:
            return res
        latest = str(res["thread"].get("latestRunId") or "")
        with self._lock:
            known = {rid: self._orphaned_runs.get((thread_id, rid)) for rid in candidates}
        unknown = {rid for rid, hit in known.items() if hit is None or not (hit[1] or hit[0] == latest)}
        if unknown:
            try:
                runs_res = client.call_tool(
                    "t3_thread_read",
                    {"threadId": thread_id, "view": "activity", "limit": 1, "runLimit": _T3_MAX_RECENT_RUNS},
                )
            except Exception:
                runs_res = None
            raw = runs_res.get("recentRuns") if isinstance(runs_res, dict) else None
            if isinstance(raw, list):
                runs = [r for r in raw if isinstance(r, dict)]
                with self._lock:
                    for rid in unknown:
                        known[rid] = self._orphaned_runs[(thread_id, rid)] = (latest, _is_orphaned_run(rid, runs))
                    while len(self._orphaned_runs) > 128:
                        self._orphaned_runs.pop(next(iter(self._orphaned_runs)))
        orphaned = {rid for rid, hit in known.items() if hit is not None and hit[1]}
        return _without_run_tasks(res, orphaned) if orphaned else res

    def _resolve_waiting_info(self, engine: str, thread_id: str, info: dict[str, Any]) -> dict[str, Any]:
        """Report an answered turn as `waiting_for_children`, even while T3 keeps its run active."""
        run_id = info.get("active_run_id")
        if not info.get("busy") or info.get("busy_kind") != "running":
            return info
        tasks = list(info.get("background_tasks") or [])
        with self._lock:
            held = [dict(t) for t in self._held_background.get(engine) or []]
        count = int(info.get("pending_bg_tasks") or 0)
        delivered = (
            isinstance(run_id, str)
            and bool(run_id)
            and (count > 0 or info.get("work_state") == "waiting_for_children")
            and self.delivery_store.has_run(thread_id, run_id)
        )
        if not held and not delivered:
            return info
        tasks = tasks or held
        return {
            **info,
            "busy_kind": "waiting_for_children",
            "reason": _background_wait_reason(tasks, max(count, len(tasks))),
            "background_tasks": tasks,
        }

    def _probe_t3_thread_busy(
        self,
        engine: str | None = None,
        *,
        force: bool = False,
        emit_on_change: bool = False,
    ) -> dict[str, Any]:
        """Lightweight cached check of whether the active T3 thread is busy externally."""
        eng = engine if engine in VALID_ENGINES else self._current_engine()
        adapter = self._adapter_for(eng)
        empty = {
            "busy": False,
            "busy_kind": None,
            "reason": None,
            "active_run_id": None,
            "pending_bg_tasks": 0,
            "background_tasks": [],
            "busy_since": None,
            "thread_id": None,
        }
        if adapter is None or not hasattr(adapter, "active_thread_id"):
            return empty
        client = getattr(adapter, "client", None)
        if client is None or not hasattr(client, "call_tool"):
            return empty
        try:
            tid = adapter.active_thread_id()
        except Exception:
            tid = None
        if not isinstance(tid, str) or not tid.strip():
            return empty
        tid = tid.strip()

        now_mono = time.monotonic()
        inflight_key = (eng, tid)
        leader_ev: threading.Event | None = None
        wait_ev: threading.Event | None = None
        with self._lock:
            cached = self._t3_busy_cache.get(eng)
            if (
                cached is not None
                and not force
                and cached.get("thread_id") == tid
                and (now_mono - float(cached.get("checked_at") or 0.0)) < self._t3_busy_cache_ttl
            ):
                return {
                    "busy": bool(cached.get("busy")),
                    "busy_kind": cached.get("busy_kind"),
                    "reason": cached.get("reason"),
                    "active_run_id": cached.get("active_run_id"),
                    "pending_bg_tasks": int(cached.get("pending_bg_tasks") or 0),
                    "background_tasks": list(cached.get("background_tasks") or []),
                    "busy_since": cached.get("busy_since"),
                    "thread_id": tid,
                }
            existing_ev = self._t3_busy_inflight.get(inflight_key)
            if existing_ev is not None and not force:
                wait_ev = existing_ev
            elif existing_ev is None:
                leader_ev = threading.Event()
                self._t3_busy_inflight[inflight_key] = leader_ev

        if wait_ev is not None:
            wait_ev.wait(timeout=5.0)
            with self._lock:
                cached_after = self._t3_busy_cache.get(eng)
                if cached_after is not None and cached_after.get("thread_id") == tid:
                    return {
                        "busy": bool(cached_after.get("busy")),
                        "busy_kind": cached_after.get("busy_kind"),
                        "reason": cached_after.get("reason"),
                        "active_run_id": cached_after.get("active_run_id"),
                        "pending_bg_tasks": int(cached_after.get("pending_bg_tasks") or 0),
                        "background_tasks": list(cached_after.get("background_tasks") or []),
                        "busy_since": cached_after.get("busy_since"),
                        "thread_id": tid,
                    }

        try:
            rpc_failed = False
            try:
                res = client.call_tool(
                    "t3_thread_read",
                    {"threadId": tid, "view": "activity", "limit": 1},
                )
                info = _extract_t3_thread_busy_info(self._drop_orphaned_background_tasks(client, tid, res))
                active_rid = info.get("active_run_id")
                if (
                    info.get("busy")
                    and isinstance(active_rid, str)
                    and active_rid
                    and int(info.get("pending_bg_tasks") or 0) == 0
                    and info.get("work_state") != "waiting_for_children"
                    and self.delivery_store.has_run(tid, active_rid)
                ):
                    info = {
                        "busy": False,
                        "busy_kind": None,
                        "reason": None,
                        "active_run_id": None,
                        "latest_run_id": None,
                        "pending_bg_tasks": 0,
                        "background_tasks": [],
                        "work_state": "",
                        "busy_since": None,
                    }
                elif info.get("background_tasks") and not self.captains.active(tid):
                    info = {**info, "background_tasks": self._enrich_background_tasks(client, info["background_tasks"])}
                info = self._resolve_waiting_info(eng, tid, info)
            except Exception:
                rpc_failed = True
                info = {
                    "busy": False,
                    "busy_kind": None,
                    "reason": None,
                    "active_run_id": None,
                    "latest_run_id": None,
                    "pending_bg_tasks": 0,
                    "background_tasks": [],
                    "work_state": "",
                    "busy_since": None,
                }

            should_emit = False
            queued_ids: list[str] = []
            busy_since: float | None = None
            with self._lock:
                old = self._t3_busy_cache.get(eng)
                if rpc_failed and old is not None and old.get("thread_id") == tid:
                    return {
                        "busy": bool(old.get("busy")),
                        "busy_kind": old.get("busy_kind"),
                        "reason": old.get("reason"),
                        "active_run_id": old.get("active_run_id"),
                        "pending_bg_tasks": int(old.get("pending_bg_tasks") or 0),
                        "background_tasks": list(old.get("background_tasks") or []),
                        "busy_since": old.get("busy_since"),
                        "thread_id": tid,
                    }
                if info["busy"]:
                    parsed_since = info.get("busy_since")
                    if (
                        old is not None
                        and bool(old.get("busy"))
                        and old.get("thread_id") == tid
                        and isinstance(old.get("busy_since"), (int, float))
                        and float(old["busy_since"]) > 0.0
                    ):
                        new_active = info.get("active_run_id")
                        old_active = old.get("active_run_id")
                        new_latest = info.get("latest_run_id")
                        old_latest = old.get("latest_run_id")
                        if new_active:
                            episode_changed = old_active is not None and new_active != old_active
                        else:
                            episode_changed = (
                                bool(new_latest)
                                and old_latest is not None
                                and new_latest != old_latest
                            )
                        if episode_changed and isinstance(parsed_since, (int, float)) and float(parsed_since) > 0.0:
                            busy_since = float(parsed_since)
                        else:
                            busy_since = float(old["busy_since"])
                    elif isinstance(parsed_since, (int, float)) and float(parsed_since) > 0.0:
                        busy_since = float(parsed_since)
                    else:
                        busy_since = float(self.clock())
                entry = {
                    **info,
                    "busy_since": busy_since,
                    "thread_id": tid,
                    "checked_at": time.monotonic(),
                }
                self._t3_busy_cache[eng] = entry
                if (
                    emit_on_change
                    and not rpc_failed
                    and old is not None
                    and _busy_emit_sig(old) != _busy_emit_sig(entry)
                ):
                    if not self._local_running_locked():
                        should_emit = True
                        queued_ids = self._queued_message_ids_locked()
        finally:
            if leader_ev is not None:
                with self._lock:
                    if self._t3_busy_inflight.get(inflight_key) is leader_ev:
                        self._t3_busy_inflight.pop(inflight_key, None)
                leader_ev.set()

        if should_emit:
            self._emit(
                "state",
                {
                    "running": bool(info["busy"]),
                    "busy_kind": info.get("busy_kind"),
                    "busy_reason": info["reason"],
                    "busy_since": busy_since,
                    "background_tasks": list(info.get("background_tasks") or []),
                    "engine": eng,
                    "queued_ids": queued_ids,
                    "ts": int(self.clock()),
                },
            )
        if info["busy"] and self._ext_tail_thread is not None:
            self._wake_external_tailer()

        return {
            "busy": bool(info["busy"]),
            "busy_kind": info.get("busy_kind"),
            "reason": info["reason"],
            "active_run_id": info["active_run_id"],
            "pending_bg_tasks": int(info["pending_bg_tasks"] or 0),
            "background_tasks": list(info.get("background_tasks") or []),
            "busy_since": busy_since,
            "thread_id": tid,
        }

    def _on_t3_thread_settled(
        self,
        engine: str,
        thread_id: str,
        run_id: str,
        outcome: str,
    ) -> None:
        """Refresh T3 busy state on `thread.run_settled` and broadcast idle transition over SSE."""
        eng = engine if engine in VALID_ENGINES else self._current_engine()
        with self._lock:
            local_running = self._local_running_locked()
            prev_cached = self._t3_busy_cache.get(eng)
            self._ext_progress.pop(eng, None)
            self._ext_stream.pop(eng, None)
            if not local_running:
                self._held_background.pop(eng, None)
            if local_running:
                self._t3_busy_cache.pop(eng, None)
                return
        probed = self._probe_t3_thread_busy(eng, force=True, emit_on_change=False)
        with self._lock:
            local_running = self._local_running_locked()
            queued_ids = self._queued_message_ids_locked()
        if local_running:
            return
        now_busy = bool(probed["busy"])
        if now_busy:
            self._wake_external_tailer()
        self._pending_poll_wake.set()
        if _busy_emit_sig(prev_cached) != _busy_emit_sig(probed):
            self._emit(
                "state",
                {
                    "running": now_busy,
                    "busy_kind": probed.get("busy_kind") if now_busy else None,
                    "busy_reason": probed["reason"] if now_busy else None,
                    "busy_since": probed.get("busy_since") if now_busy else None,
                    "background_tasks": list(probed.get("background_tasks") or []) if now_busy else [],
                    "engine": eng,
                    "queued_ids": queued_ids,
                    "ts": int(self.clock()),
                },
            )
        self._emit_queue_snapshot(engine=eng)

    def _active_t3_queued_external_busy_locked(
        self,
        engine: str,
        prog: dict[str, Any] | None,
    ) -> tuple[bool, float | None, str | None]:
        """When the active local job is waiting in T3's queue behind an external run,
        return `(True, busy_since, busy_reason)` so callers preserve the external timer
        instead of resetting elapsed time to when the follow-up was queued."""
        active = self._active_job
        if active is None or active.get("engine") != engine:
            return False, None, None
        has_steps = bool(prog and prog.get("steps"))
        if has_steps:
            return False, None, None
        is_t3_queued = bool(active.get("t3_queued_run_id"))
        is_awaiting_ext = (
            bool(active.get("awaiting_t3_dispatch"))
            and isinstance(active.get("t3_external_busy_since"), (int, float))
            and float(active["t3_external_busy_since"]) > 0.0
        )
        if not is_t3_queued and not is_awaiting_ext:
            return False, None, None
        ext_since = active.get("t3_external_busy_since")
        ext_reason = active.get("t3_external_busy_reason")
        if not (isinstance(ext_since, (int, float)) and float(ext_since) > 0.0):
            cached = self._t3_busy_cache.get(engine)
            if isinstance(cached, dict) and cached.get("busy"):
                cand = cached.get("busy_since")
                if isinstance(cand, (int, float)) and float(cand) > 0.0:
                    ext_since = float(cand)
                    active["t3_external_busy_since"] = ext_since
                if not ext_reason and isinstance(cached.get("reason"), str):
                    ext_reason = cached["reason"]
                    active["t3_external_busy_reason"] = ext_reason
        since_val = float(ext_since) if isinstance(ext_since, (int, float)) and float(ext_since) > 0.0 else None
        reason_val = ext_reason if isinstance(ext_reason, str) and ext_reason.strip() else "Agent is working…"
        return True, since_val, reason_val

    def _compute_live_busy_state(
        self,
        cur_engine: str,
        *,
        emit_on_change: bool = False,
    ) -> dict[str, Any]:
        """Compute unified live busy/progress/streaming/pending state (shared by snapshot_state & GET /messages)."""
        with self._lock:
            local_running = self._local_running_locked()
            queued_ids = self._queued_message_ids_locked()
            p = self._active_progress
            prog = (
                {
                    "engine": p["engine"],
                    "started": p["started"],
                    "steps": [dict(s) for s in p["steps"]],
                }
                if p is not None
                else None
            )
            streaming = self._snapshot_active_stream_locked()
            ext_override, ext_since, ext_reason = self._active_t3_queued_external_busy_locked(cur_engine, prog)
        busy_kind: str | None = "running" if local_running else None
        busy_reason: str | None = None
        busy_since: float | None = None
        background_tasks: list[dict[str, Any]] = []
        running = local_running
        probed_once: dict[str, Any] | None = None
        if not local_running:
            probed_once = self._probe_t3_thread_busy(cur_engine, emit_on_change=emit_on_change)
            if probed_once["busy"]:
                running = True
                busy_kind = probed_once.get("busy_kind")
                busy_reason = probed_once["reason"]
                busy_since = probed_once.get("busy_since")
                background_tasks = list(probed_once.get("background_tasks") or [])
                if prog is None:
                    prog = self._snapshot_ext_progress(cur_engine)
                if streaming is None:
                    streaming = self._snapshot_ext_stream(cur_engine)
        elif ext_override:
            ext_p = self._snapshot_ext_progress(cur_engine)
            prog = ext_p if (ext_p and ext_p.get("steps")) else None
            busy_reason = ext_reason
            busy_since = ext_since
            if busy_since is None:
                probed_once = self._probe_t3_thread_busy(cur_engine, emit_on_change=False)
                if probed_once["busy"]:
                    busy_since = probed_once.get("busy_since")
                    if probed_once.get("reason"):
                        busy_reason = probed_once["reason"]
                    background_tasks = list(probed_once.get("background_tasks") or [])
        if local_running and not background_tasks:
            # Background agents stay visible while the main agent streams its own turn.
            if probed_once is not None:
                background_tasks = list(probed_once.get("background_tasks") or [])
            else:
                probed_bg = self._probe_t3_thread_busy(cur_engine, emit_on_change=False)
                background_tasks = list(probed_bg.get("background_tasks") or [])
        with self._lock:
            held = [dict(t) for t in self._held_background.get(cur_engine) or []]
        if running and held:
            background_tasks = background_tasks or held
            busy_kind = "waiting_for_children"
            busy_reason = _background_wait_reason(background_tasks)
            if busy_since is None and prog is not None:
                busy_since = prog["started"]
        if running and busy_kind == "waiting_for_children":
            # The reply is finished: no work log or live text while only background work runs.
            prog = None
            streaming = None
        with self._pending_lock:
            pending_inputs = [dict(x) for x in self._pending_inputs]
            queued_runs = _filter_user_queued_items(list(self._last_queue_items))
        return {
            "engine": cur_engine,
            "running": running,
            "busy_kind": busy_kind,
            "busy_reason": busy_reason,
            "busy_since": busy_since,
            "background_tasks": background_tasks,
            "pendingInputs": pending_inputs,
            "browser_handoffs": self._active_browser_handoffs(),
            "progress": prog,
            "streaming": streaming,
            "queued_ids": queued_ids,
            "queuedRuns": queued_runs,
        }

    def _set_held_background(self, engine: str, raw_tasks: list[dict[str, Any]]) -> None:
        """Mark (or clear, with `[]`) an answered turn as only waiting on background work."""
        tasks = _extract_pending_background_tasks(raw_tasks)
        with self._lock:
            if tasks == (self._held_background.get(engine) or []):
                return
            if tasks:
                self._held_background[engine] = tasks
            else:
                self._held_background.pop(engine, None)
                cached = self._t3_busy_cache.get(engine)
                if cached and cached.get("active_run_id") and cached.get("busy_kind") == "waiting_for_children":
                    # The turn resumed: don't keep reporting the wait until the cache expires.
                    self._t3_busy_cache[engine] = {**cached, "busy_kind": "running", "reason": "Agent is working…"}
        self.emit_state_change(engine)

    def _revise_delivered_message(self, engine: str, msg_id: str, text: str) -> None:
        """Replace the text of a reply that was delivered before T3 finalized it."""
        clean, attachments = self._prepare_assistant_media(text, streaming=False)
        prev = self.store.get_by_id(msg_id)
        if not clean or prev is None or prev.get("text") == clean:
            return
        fields: dict[str, Any] = {"text": clean}
        if attachments:
            fields["attachments"] = attachments
        updated = self.store.update(msg_id, **fields)
        if updated is not None:
            self._emit(
                "message",
                {
                    "message": _public_message(updated),
                    "running": self.is_running(),
                    "engine": engine,
                    "ts": int(self.clock()),
                },
            )

    def snapshot_state(self) -> dict[str, Any]:
        cur_engine = self._current_engine()
        state = self._compute_live_busy_state(cur_engine, emit_on_change=False)
        state.update(self.captains.state(cur_engine))
        state.update(self._live_threads(state))
        state.update(self.store.deletion_sync())
        state.update(self.store.reaction_sync())
        state["server_id"] = self._boot_id
        state["ts"] = int(self.clock())
        return state

    def emit_state_change(self, engine: str | None = None) -> None:
        """Broadcast a full, non-destructive `state` SSE frame (preserving queued_ids & busy metadata)."""
        eng = engine if engine in VALID_ENGINES else self._current_engine()
        live = self._compute_live_busy_state(eng, emit_on_change=False)
        self._emit(
            "state",
            {
                "running": bool(live["running"]),
                "busy_kind": live["busy_kind"],
                "busy_reason": live["busy_reason"],
                "busy_since": live["busy_since"],
                "background_tasks": list(live["background_tasks"]),
                "engine": eng,
                "queued_ids": list(live["queued_ids"]),
                "ts": int(self.clock()),
            },
        )

    @staticmethod
    def _build_chat_push_extra(
        message: dict[str, Any] | None,
        *,
        running: bool | None = None,
        is_error: bool = False,
    ) -> dict[str, str]:
        """Build compact, backwards-compatible FCM data metadata for instant Android cache hydration.
        Never includes secrets; exact byte budget is enforced downstream by `Notify.send`."""
        if not isinstance(message, dict):
            return {}
        msg_id = str(message.get("id") or "").strip()
        if not msg_id:
            return {}
        extra: dict[str, str] = {
            "chat_event": "message",
            "chat_msg_id": msg_id,
            "chat_role": str(message.get("role") or "assistant"),
            "chat_engine": str(message.get("engine") or "claude"),
            "chat_status": str(message.get("status") or ("error" if is_error else "done")),
        }
        created_at = message.get("created_at")
        if isinstance(created_at, (int, float)) and created_at > 0:
            extra["chat_created_at"] = f"{float(created_at):.6f}"
        reply_to = message.get("reply_to")
        if isinstance(reply_to, str) and reply_to.strip():
            extra["chat_reply_to"] = reply_to.strip()
        if running is not None:
            extra["chat_running"] = "1" if running else "0"
        if message.get("attachments") or message.get("job_attachments"):
            extra["chat_has_attachments"] = "1"
        err_val = message.get("error")
        if isinstance(err_val, str) and err_val.strip():
            extra["chat_error"] = _clip(err_val, 300)
        raw_text = message.get("text")
        if isinstance(raw_text, str):
            # Cap pre-trimming so huge replies stay fast to serialize; Notify.send enforces exact UTF-8 byte cap.
            max_chars = 2400
            if len(raw_text) > max_chars:
                extra["chat_text"] = raw_text[:max_chars]
                extra["chat_text_truncated"] = "1"
            else:
                extra["chat_text"] = raw_text
        return extra

    def _send_notify(self, cat: str, title: str, body: str, *, extra: dict[str, str] | None = None) -> bool:
        if self.notify is None:
            return False
        fn = getattr(self.notify, "send_async", None) or getattr(self.notify, "send", None)
        if fn is None:
            return False
        kwargs: dict[str, Any] = {"link": "pccontrol://chat"}
        if extra and self._callable_accepts_param(fn, "extra"):
            kwargs["extra"] = extra
        fn(cat, title, body, **kwargs)
        return True

    def _push_reply(
        self,
        title: str,
        body: str,
        *,
        is_error: bool = False,
        message: dict[str, Any] | None = None,
        running: bool | None = None,
    ) -> bool:
        if self.notify is None:
            return False
        preview = _clip(body, 240)
        extra = self._build_chat_push_extra(message, running=running, is_error=is_error)
        try:
            return self._send_notify("chat", title, preview, extra=extra or None)
        except Exception as exc:
            print(f"chat notify failed: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
        return False
