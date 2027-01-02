"""Chat job worker loop and single-turn execution pipeline."""

from __future__ import annotations

import collections
import sys
import threading
import time
from typing import Any

from .activity import (
    _inspect_callable_sig,
    _truncate_inline,
    classify_tool_category,
)
from .constants import (
    DELTA_MIN_INTERVAL,
    MAX_HTML_RENDERS_PER_MSG,
    MAX_PROGRESS_STEP_LEN,
    MAX_PROGRESS_STEPS,
)
from .media import (
    _attachment_summary,
    _clip,
    _public_message,
)
from .state import _coalesce_wake_jobs, _engine_label

class ChatWorkerMixin:
    """Mixin for the background chat job worker loop and turn execution."""

    def _worker_loop(self) -> None:
        while True:
            with self._lock:
                while not self._queue and not self._stop:
                    self._cond.wait()
                if self._stop:
                    return
                # Brief burst-coalescing debounce when idle and a watched-thread wake arrives,
                # so simultaneous multi-thread completions merge into a single LLM turn.
                # Immediately interrupted with 0ms extra delay if any user message arrives.
                if (
                    self._wake_coalesce_window_s > 0.0
                    and self._queue[0].get("origin") == "wake"
                    and self._queue[0].get("wake_is_thread_watch")
                    and not any(j.get("origin") != "wake" for j in self._queue)
                ):
                    start_mono = float(self._queue[0].get("wake_enqueued_mono") or time.monotonic())
                    max_deadline = start_mono + self._wake_coalesce_max_s
                    while not self._stop and self._queue:
                        if any(j.get("origin") != "wake" for j in self._queue):
                            break
                        if not (
                            self._queue[0].get("origin") == "wake"
                            and self._queue[0].get("wake_is_thread_watch")
                        ):
                            break
                        last_wake_mono = max(
                            float(j.get("wake_enqueued_mono") or start_mono)
                            for j in self._queue
                            if j.get("origin") == "wake"
                        )
                        target = min(max_deadline, last_wake_mono + self._wake_coalesce_window_s)
                        rem = target - time.monotonic()
                        if rem <= 0.0:
                            break
                        self._cond.wait(timeout=rem)
                    if self._stop:
                        return
                    if not self._queue:
                        continue
                job = self._queue.popleft()
                if job.get("origin") == "wake" and self._queue:
                    coalesced = [job]
                    remaining_q: collections.deque[dict[str, Any]] = collections.deque()
                    target_engine = job["engine"]
                    while self._queue:
                        nxt = self._queue.popleft()
                        if nxt.get("origin") == "wake" and nxt.get("engine") == target_engine:
                            coalesced.append(nxt)
                        else:
                            remaining_q.append(nxt)
                    self._queue = remaining_q
                    if len(coalesced) > 1:
                        self._in_flight = max(1, self._in_flight - (len(coalesced) - 1))
                        job = _coalesce_wake_jobs(coalesced)
                self._active_job = job
                was_queued = bool(job.get("queued"))
                job["queued"] = False

            if was_queued and job.get("user_id"):
                try:
                    updated = self.store.reposition_to_end(
                        job["user_id"],
                        created_at=float(self.clock()),
                        queued=False,
                    )
                    if updated is not None:
                        self._emit(
                            "message",
                            {
                                "message": _public_message(updated),
                                "running": True,
                                "engine": job["engine"],
                                "ts": int(self.clock()),
                            },
                        )
                except Exception as exc:
                    print(f"chat worker reposition error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)

            msg_rec: dict[str, Any] | None = None
            post_persist: tuple[dict[str, Any], str, str, bool, bool] | None = None
            try:
                msg_rec = self._execute_job(job)
                post_persist = job.pop("_post_persist", None)
            except Exception as exc:
                print(f"chat worker execute error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
            finally:
                with self._lock:
                    if self._active_job is job:
                        self._active_job = None
                    if not job.get("in_flight_released"):
                        job["in_flight_released"] = True
                        self._in_flight = max(0, self._in_flight - 1)
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                    queued_ids = self._queued_message_ids_locked()
                try:
                    if msg_rec is not None:
                        # Emit SSE message immediately from memory before disk persistence / FCM push.
                        self._emit(
                            "message",
                            {
                                "message": _public_message(msg_rec),
                                "running": still_running,
                                "engine": job["engine"],
                                "progress": None if not still_running else self._snapshot_active_progress(),
                                "ts": int(self.clock()),
                            },
                        )
                    elif job.get("_emit_state_on_finish"):
                        self._emit(
                            "state",
                            {
                                "running": still_running,
                                "busy_kind": "running" if still_running else None,
                                "busy_reason": None,
                                "busy_since": None,
                                "background_tasks": [],
                                "engine": job["engine"],
                                "queued_ids": queued_ids,
                                "ts": int(self.clock()),
                            },
                        )
                except Exception as exc:
                    print(f"chat worker emit error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
                if post_persist is not None:
                    rec_to_save, push_title, push_body, push_err, should_push = post_persist
                    try:
                        self.store.persist_record(rec_to_save)
                    except Exception as exc:
                        print(f"chat store persist error: {exc}", file=sys.stderr, flush=True)
                    if should_push:
                        self._push_reply(
                            push_title,
                            push_body,
                            is_error=push_err,
                            message=_public_message(rec_to_save),
                            running=still_running,
                        )
                self._wake_external_tailer()
                if self.captains.enabled:
                    self._pending_poll_wake.set()

    @staticmethod
    def _callable_accepts_param(fn: Any, param_name: str) -> bool:
        names, has_var_kw, _, _ = _inspect_callable_sig(fn)
        return has_var_kw or (param_name in names)

    def _snapshot_active_progress(self) -> dict[str, Any] | None:
        with self._lock:
            p = self._active_progress
            if p is None:
                return None
            return {
                "engine": p["engine"],
                "started": p["started"],
                "steps": [dict(s) for s in p["steps"]],
            }

    def _execute_job(self, job: dict[str, Any]) -> dict[str, Any] | None:
        engine = job["engine"]
        user_id: str | None = job.get("user_id")
        origin = str(job.get("origin") or "app")
        channel = str(job.get("channel") or "app")
        text = job["text"]
        fresh = bool(job.get("fresh", False))
        attachments = job.get("attachments") or []
        adapter = self._adapter_for(engine)
        label = _engine_label(engine)

        started_ts = float(self.clock())
        phase_started_ts = started_ts
        assistant_msg_id = self._new_id()
        stream_msg_id = assistant_msg_id
        stream_item_key: str | None = None
        stream_msg_id_by_key: dict[str, tuple[str, float]] = {}
        stream_created_at = 0.0
        delivered_midturn_count = [0]
        final_item_meta: list[dict[str, Any] | None] = [None]
        raw_steps: list[dict[str, Any]] = []
        step_index_by_id: dict[str, int] = {}
        html_renders: list[dict[str, Any]] = []
        html_render_index_by_id: dict[str, int] = {}
        progress_lock = threading.Lock()
        last_publish = 0.0
        flush_timer: list[threading.Timer | None] = [None]
        delta_lock = threading.Lock()
        media_lock = threading.Lock()
        media_cache: dict[str, dict[str, Any]] = {}
        last_delta_publish = 0.0
        last_delta_text = ""
        pending_delta_text = ""
        delta_timer: list[threading.Timer | None] = [None]
        job_finished = threading.Event()

        def _snapshot_html_renders() -> list[dict[str, Any]]:
            with progress_lock:
                return [dict(r) for r in html_renders]

        delivered_ids: set[str] = set()
        delivered_id_by_key: dict[str, str] = {}

        def _publish_delta(text_val: str, *, item_key: str | None = None, force_emit: bool = False) -> None:
            nonlocal stream_created_at, last_delta_text
            renders_snap = _snapshot_html_renders()
            if job_finished.is_set() or job.get("stopped"):
                return
            if text_val:
                with media_lock:
                    display_text, _ = self._prepare_assistant_media(
                        text_val,
                        cache=media_cache,
                        streaming=True,
                    )
            else:
                display_text = ""
            if not display_text and not (force_emit and renders_snap):
                return
            with delta_lock:
                if item_key != stream_item_key:
                    # The bubble was delivered while this text was being prepared: publishing now
                    # would open a phantom streaming bubble under the next message id.
                    return
                cur_sid = stream_msg_id
                cur_key = stream_item_key
                if stream_created_at <= 0.0:
                    stream_created_at = self._monotonic_now()
                cur_created = stream_created_at
                if cur_key:
                    stream_msg_id_by_key[cur_key] = (cur_sid, cur_created)
                prev = last_delta_text
                delta_suffix = display_text[len(prev):] if prev and display_text.startswith(prev) else None
                last_delta_text = display_text
            stream_snap: dict[str, Any] = {
                "id": cur_sid,
                "role": "assistant",
                "engine": engine,
                "text": display_text,
                "created_at": cur_created,
                "status": "streaming",
                "reply_to": user_id,
            }
            if renders_snap:
                stream_snap["htmlRenders"] = renders_snap
            with self._lock:
                if job_finished.is_set() or job.get("stopped") or cur_sid in delivered_ids:
                    return
                self._active_stream = stream_snap
            payload: dict[str, Any] = {
                "id": cur_sid,
                "reply_to": user_id,
                "engine": engine,
                "text": display_text,
                "delta": delta_suffix,
                "created_at": cur_created,
                "running": True,
                "ts": int(self.clock()),
            }
            if renders_snap:
                payload["htmlRenders"] = renders_snap
            self._emit("delta", payload)

        def on_html_render(render: dict[str, Any]) -> None:
            if job_finished.is_set() or job.get("stopped") or not isinstance(render, dict):
                return
            rid = str(render.get("id") or "").strip()
            html_str = render.get("html")
            if not rid or not isinstance(html_str, str) or not html_str.strip():
                return
            clean_render = {
                "id": rid,
                "title": _clip(render.get("title") or "Visual", 120) or "Visual",
                "html": html_str,
                "height": max(80, min(2000, int(render.get("height") or 420))),
            }
            changed = False
            with progress_lock:
                if rid in html_render_index_by_id:
                    idx = html_render_index_by_id[rid]
                    if html_renders[idx] != clean_render:
                        html_renders[idx] = clean_render
                        changed = True
                elif len(html_renders) < MAX_HTML_RENDERS_PER_MSG:
                    html_render_index_by_id[rid] = len(html_renders)
                    html_renders.append(clean_render)
                    changed = True
            if changed:
                with delta_lock:
                    cur_txt = pending_delta_text or last_delta_text
                    cur_item_key = stream_item_key
                _publish_delta(cur_txt, item_key=cur_item_key, force_emit=True)

        def on_delta(full_text: str, *, item_key: str | None = None) -> None:
            nonlocal last_delta_publish, pending_delta_text, stream_msg_id, stream_item_key, stream_created_at, last_delta_text
            if job_finished.is_set() or job.get("stopped") or not full_text:
                return
            self._set_held_background(engine, [])
            now_mono = time.monotonic()
            should_publish = False
            with delta_lock:
                if item_key is not None and item_key != stream_item_key:
                    existing_pair = stream_msg_id_by_key.get(item_key)
                    if existing_pair is not None:
                        stream_msg_id, stream_created_at = existing_pair
                    elif stream_item_key is None and delivered_midturn_count[0] == 0:
                        stream_msg_id = assistant_msg_id
                        stream_created_at = 0.0
                    else:
                        stream_msg_id = self._new_id()
                        stream_created_at = 0.0
                    stream_item_key = item_key
                    last_delta_text = ""
                    pending_delta_text = ""
                    last_delta_publish = 0.0
                if full_text == pending_delta_text:
                    return
                pending_delta_text = full_text
                elapsed = now_mono - last_delta_publish
                if last_delta_publish <= 0.0 or elapsed >= DELTA_MIN_INTERVAL:
                    last_delta_publish = now_mono
                    should_publish = True
                    if delta_timer[0] is not None:
                        delta_timer[0].cancel()
                        delta_timer[0] = None
                elif delta_timer[0] is None:
                    delay_s = max(0.01, DELTA_MIN_INTERVAL - elapsed)

                    def _deferred_delta() -> None:
                        nonlocal last_delta_publish
                        with delta_lock:
                            delta_timer[0] = None
                            txt = pending_delta_text
                            txt_key = stream_item_key
                            last_delta_publish = time.monotonic()
                        if txt:
                            _publish_delta(txt, item_key=txt_key)

                    t = threading.Timer(delay_s, _deferred_delta)
                    t.daemon = True
                    delta_timer[0] = t
                    t.start()
                cur_item_key = stream_item_key
            if should_publish:
                _publish_delta(full_text, item_key=cur_item_key)

        def _serialize_step(s: dict[str, Any], *, finalize: bool = False, is_error_turn: bool = False) -> dict[str, Any]:
            out_s: dict[str, Any] = {
                "t": s["t"],
                "text": s["text"],
                "kind": s.get("kind") or "tool",
            }
            if s.get("toolName"):
                out_s["toolName"] = s["toolName"]
            if s.get("category"):
                out_s["category"] = s["category"]
            if s.get("summary"):
                out_s["summary"] = s["summary"]
            if s.get("command"):
                out_s["command"] = s["command"]
            if s.get("output"):
                out_s["output"] = s["output"]
            if s.get("fullText"):
                out_s["fullText"] = s["fullText"]
            if s.get("startedAt") is not None:
                out_s["startedAt"] = s["startedAt"]
            st = s.get("status")
            was_running = st == "running"
            if finalize and was_running:
                st = "error" if is_error_turn else "done"
            if st:
                out_s["status"] = st
            elapsed_val = s.get("elapsedMs")
            if finalize and was_running and elapsed_val is None and s.get("startedAt") is not None:
                elapsed_val = max(0, int(round((float(self.clock()) - float(s["startedAt"])) * 1000.0)))
            if elapsed_val is not None:
                out_s["elapsedMs"] = int(elapsed_val)
            return out_s

        def _publish_progress() -> None:
            if job_finished.is_set() or job.get("stopped"):
                return
            with progress_lock:
                snap_steps = [_serialize_step(s) for s in raw_steps[-MAX_PROGRESS_STEPS:]]
                cur_phase_start = phase_started_ts
            snap: dict[str, Any] | None = None
            with self._lock:
                if not job_finished.is_set() and not job.get("stopped"):
                    snap = {
                        "engine": engine,
                        "started": cur_phase_start,
                        "steps": snap_steps,
                    }
                    self._active_progress = snap
            if snap is not None:
                self._emit(
                    "progress",
                    {
                        "running": True,
                        "progress": {
                            "engine": snap["engine"],
                            "started": snap["started"],
                            "steps": snap["steps"],
                        },
                        "ts": int(self.clock()),
                    },
                )

        def on_step(
            step_text: str,
            kind: str = "tool",
            step_id: str | None = None,
            meta: dict[str, Any] | None = None,
        ) -> None:
            nonlocal last_publish
            cleaned = _truncate_inline(step_text, MAX_PROGRESS_STEP_LEN)
            if not cleaned:
                return
            self._set_held_background(engine, [])
            now_mono = time.monotonic()
            now_epoch = float(self.clock())
            should_publish = False
            delay_s = 0.0
            m = meta if isinstance(meta, dict) else {}
            inferred_category = m.get("category") or (
                "other" if kind == "reasoning" else classify_tool_category(str(m.get("toolName") or ""), "", cleaned)
            )
            inferred_status = str(m.get("status") or "done")
            with progress_lock:
                if step_id and step_id in step_index_by_id:
                    idx = step_index_by_id[step_id]
                    cur = raw_steps[idx]
                    prev_sig = (
                        cur.get("text"),
                        cur.get("status"),
                        cur.get("output"),
                        cur.get("command"),
                        cur.get("fullText"),
                    )
                    cur["text"] = cleaned
                    cur["summary"] = cleaned
                    cur["kind"] = kind
                    if m.get("toolName"):
                        cur["toolName"] = m["toolName"]
                    if inferred_category:
                        cur["category"] = inferred_category
                    if m.get("command"):
                        cur["command"] = m["command"]
                    if m.get("output"):
                        cur["output"] = m["output"]
                    if m.get("fullText"):
                        cur["fullText"] = m["fullText"]
                    if m.get("status"):
                        prev_st = cur.get("status")
                        cur["status"] = inferred_status
                        if prev_st == "running" and inferred_status != "running" and cur.get("elapsedMs") is None:
                            s_at = cur.get("startedAt") or cur.get("t") or now_epoch
                            cur["elapsedMs"] = max(0, int(round((now_epoch - float(s_at)) * 1000.0)))
                    if m.get("elapsedMs") is not None:
                        cur["elapsedMs"] = int(m["elapsedMs"])
                    new_sig = (
                        cur.get("text"),
                        cur.get("status"),
                        cur.get("output"),
                        cur.get("command"),
                        cur.get("fullText"),
                    )
                    if prev_sig == new_sig:
                        return
                else:
                    if not step_id and raw_steps and raw_steps[-1]["text"] == cleaned and raw_steps[-1].get("fullText") == m.get("fullText"):
                        return
                    step_started = m.get("startedAt") if isinstance(m.get("startedAt"), (int, float)) else now_epoch
                    entry: dict[str, Any] = {
                        "t": now_epoch,
                        "text": cleaned,
                        "summary": cleaned,
                        "kind": kind,
                        "category": inferred_category,
                        "startedAt": float(step_started),
                        "status": inferred_status,
                    }
                    if m.get("toolName"):
                        entry["toolName"] = m["toolName"]
                    if m.get("command"):
                        entry["command"] = m["command"]
                    if m.get("output"):
                        entry["output"] = m["output"]
                    if m.get("fullText"):
                        entry["fullText"] = m["fullText"]
                    if m.get("elapsedMs") is not None:
                        entry["elapsedMs"] = int(m["elapsedMs"])
                    raw_steps.append(entry)
                    if step_id:
                        step_index_by_id[step_id] = len(raw_steps) - 1
                elapsed = now_mono - last_publish
                if last_publish <= 0.0 or elapsed >= self.progress_min_interval:
                    last_publish = now_mono
                    should_publish = True
                    if flush_timer[0] is not None:
                        flush_timer[0].cancel()
                        flush_timer[0] = None
                elif flush_timer[0] is None:
                    delay_s = max(0.01, self.progress_min_interval - elapsed)

                    def _deferred_flush() -> None:
                        nonlocal last_publish
                        with progress_lock:
                            flush_timer[0] = None
                            last_publish = time.monotonic()
                        _publish_progress()

                    t = threading.Timer(delay_s, _deferred_flush)
                    t.daemon = True
                    flush_timer[0] = t
                    t.start()
            if should_publish:
                _publish_progress()

        def on_t3_state(t3_state: dict[str, Any]) -> None:
            nonlocal started_ts, phase_started_ts
            if job_finished.is_set() or job.get("stopped") or not isinstance(t3_state, dict):
                return
            new_queued = bool(t3_state.get("queued"))
            is_steered_evt = bool(t3_state.get("steered"))
            changed_msg: dict[str, Any] | None = None
            new_tid: str | None = None
            with self._lock:
                if self._active_job is not job:
                    return
                was_t3_queued = bool(job.get("t3_queued_run_id"))
                job["awaiting_t3_dispatch"] = False
                if t3_state.get("thread_id"):
                    new_tid = str(t3_state["thread_id"])
                    job["t3_thread_id"] = new_tid
                if t3_state.get("run_id"):
                    job["t3_run_id"] = str(t3_state["run_id"])
                job["t3_queued_run_id"] = (
                    str(t3_state["queued_run_id"]) if t3_state.get("queued_run_id") else None
                )
                if t3_state.get("active_run_id"):
                    job["t3_active_run_id"] = str(t3_state["active_run_id"])
                if new_queued:
                    if not (
                        isinstance(job.get("t3_external_busy_since"), (int, float))
                        and float(job["t3_external_busy_since"]) > 0.0
                    ):
                        cached_busy = self._t3_busy_cache.get(engine)
                        if isinstance(cached_busy, dict) and cached_busy.get("busy"):
                            cand_since = cached_busy.get("busy_since")
                            if isinstance(cand_since, (int, float)) and float(cand_since) > 0.0:
                                job["t3_external_busy_since"] = float(cand_since)
                            if not job.get("t3_external_busy_reason") and isinstance(cached_busy.get("reason"), str):
                                job["t3_external_busy_reason"] = cached_busy["reason"]
                else:
                    ext_since = job.get("t3_external_busy_since")
                    if (
                        (job.get("t3_promoted_target_run_id") or is_steered_evt)
                        and isinstance(ext_since, (int, float))
                        and float(ext_since) > 0.0
                    ):
                        started_ts = min(started_ts, float(ext_since))
                        if delivered_midturn_count[0] == 0:
                            phase_started_ts = started_ts
                        if self._active_progress is not None:
                            self._active_progress["started"] = phase_started_ts
                    elif was_t3_queued:
                        started_ts = float(self.clock())
                        if delivered_midturn_count[0] == 0:
                            phase_started_ts = started_ts
                        if self._active_progress is not None:
                            self._active_progress["started"] = phase_started_ts
                need_store_check = bool(user_id)
            if need_store_check and user_id:
                cur_msg = self.store.get_by_id(user_id)
                if cur_msg is not None and (
                    bool(cur_msg.get("queued")) != new_queued
                    or (is_steered_evt and not cur_msg.get("steered"))
                ):
                    if not new_queued:
                        upd_kw: dict[str, Any] = {"queued": False}
                        if is_steered_evt:
                            upd_kw["steered"] = True
                        changed_msg = self.store.reposition_to_end(
                            user_id,
                            created_at=float(self.clock()),
                            **upd_kw,
                        )
                    else:
                        changed_msg = self.store.update(user_id, queued=True)
            if new_tid and self._event_watcher is not None:
                self._event_watcher.refresh_threads()
            if changed_msg is not None:
                self._emit(
                    "message",
                    {
                        "message": _public_message(changed_msg),
                        "running": True,
                        "engine": engine,
                        **({"steered": True} if is_steered_evt else {}),
                        "ts": int(self.clock()),
                    },
                )

        def get_promoted_run_id() -> str | None:
            with self._lock:
                val = job.get("t3_promoted_target_run_id")
                return str(val) if isinstance(val, str) and val else None

        def wait_pending_queue_op() -> None:
            with self._lock:
                ev = job.get("t3_queue_op_event")
            if isinstance(ev, threading.Event):
                ev.wait(timeout=2.0)

        accepts_t3_state = self._callable_accepts_param(getattr(adapter, "send", None), "on_t3_state")
        with self._lock:
            cached_busy = self._t3_busy_cache.get(engine)
            if (
                isinstance(cached_busy, dict)
                and cached_busy.get("busy")
                and cached_busy.get("busy_kind") == "running"
                and isinstance(cached_busy.get("busy_since"), (int, float))
                and float(cached_busy["busy_since"]) > 0.0
            ):
                job["t3_external_busy_since"] = float(cached_busy["busy_since"])
                if isinstance(cached_busy.get("reason"), str) and cached_busy["reason"].strip():
                    job["t3_external_busy_reason"] = cached_busy["reason"]
            if accepts_t3_state:
                job["awaiting_t3_dispatch"] = True
            self._active_progress = {
                "engine": engine,
                "started": phase_started_ts,
                "steps": [],
            }

        def _build_progress_from(
            steps_list: list[dict[str, Any]],
            start_epoch: float,
            *,
            is_error_turn: bool = False,
        ) -> dict[str, Any] | None:
            steps_copy = list(steps_list)
            # Drop trailing assistant text steps emitted after the last tool_use (the final reply itself).
            while steps_copy and steps_copy[-1].get("kind") == "text":
                steps_copy.pop()
            if not steps_copy:
                return None
            duration_s = max(1, int(round(max(0.0, float(self.clock()) - start_epoch))))
            tool_count = sum(1 for s in steps_copy if (s.get("kind") or "tool") == "tool")
            reasoning_count = sum(1 for s in steps_copy if s.get("kind") == "reasoning")
            return {
                "started": start_epoch,
                "duration_s": duration_s,
                "step_count": len(steps_copy),
                "tool_count": tool_count,
                "reasoning_count": reasoning_count,
                "steps": [
                    _serialize_step(s, finalize=True, is_error_turn=is_error_turn)
                    for s in steps_copy[-MAX_PROGRESS_STEPS:]
                ],
            }

        def _build_final_progress(*, is_error_turn: bool = False) -> dict[str, Any] | None:
            with progress_lock:
                steps_copy = list(raw_steps)
                cur_start = phase_started_ts
            return _build_progress_from(steps_copy, cur_start, is_error_turn=is_error_turn)

        def on_assistant_message(info: dict[str, Any]) -> bool:
            nonlocal phase_started_ts, assistant_msg_id, stream_msg_id, stream_item_key, stream_created_at
            nonlocal last_delta_text, pending_delta_text, last_delta_publish, last_publish
            if job_finished.is_set() or job.get("stopped") or job.get("cancelled"):
                return False
            if not isinstance(info, dict):
                return False
            raw_txt = str(info.get("text") or "").strip()
            if not raw_txt:
                return False
            tid = str(info.get("thread_id") or "").strip()
            raw_all = info.get("all_message_ids")
            all_mids = (
                [str(m).strip() for m in raw_all if isinstance(m, str) and m.strip()]
                if isinstance(raw_all, list) and raw_all
                else ([str(info["message_id"]).strip()] if info.get("message_id") else [])
            )
            push_fcm = bool(info.get("push_fcm", True))
            if info.get("revision"):
                for k in (info.get("item_id"), *all_mids):
                    if k in delivered_id_by_key:
                        self._revise_delivered_message(engine, delivered_id_by_key[k], raw_txt)
                        return True
                return False

            if tid and all_mids:
                with self._delivery_lock:
                    if not self.delivery_store.claim_message(tid, all_mids):
                        return False

            with delta_lock:
                if delta_timer[0] is not None:
                    delta_timer[0].cancel()
                    delta_timer[0] = None
                bubble_id: str | None = None
                bubble_ts: float = 0.0
                lookup_keys = [k for k in (info.get("item_id"), info.get("message_id"), *all_mids) if isinstance(k, str) and k]
                for k in lookup_keys:
                    if k in stream_msg_id_by_key:
                        bubble_id, bubble_ts = stream_msg_id_by_key[k]
                        break
                if bubble_id is None:
                    if delivered_midturn_count[0] == 0 and stream_item_key is None:
                        bubble_id = assistant_msg_id
                        assistant_msg_id = self._new_id()
                    else:
                        bubble_id = self._new_id()
                elif bubble_id == assistant_msg_id:
                    assistant_msg_id = self._new_id()
                if stream_item_key is None or stream_item_key in lookup_keys or stream_msg_id == bubble_id:
                    stream_item_key = None
                    stream_msg_id = assistant_msg_id
                    stream_created_at = 0.0
                    last_delta_text = ""
                    pending_delta_text = ""
                    last_delta_publish = 0.0
                for k in lookup_keys:
                    delivered_id_by_key[k] = bubble_id

            with progress_lock:
                if flush_timer[0] is not None:
                    flush_timer[0].cancel()
                    flush_timer[0] = None
                drained_steps = list(raw_steps)
                drained_renders = [dict(r) for r in html_renders]
                prev_phase_start = phase_started_ts
                raw_steps.clear()
                step_index_by_id.clear()
                html_renders.clear()
                html_render_index_by_id.clear()
                phase_started_ts = max(float(self.clock()), prev_phase_start + 0.001)
                next_phase_start = phase_started_ts
                last_publish = 0.0

            bubble_progress = _build_progress_from(drained_steps, prev_phase_start, is_error_turn=False)
            with media_lock:
                clean_txt, bubble_atts = self._prepare_assistant_media(
                    raw_txt,
                    cache=media_cache,
                    streaming=False,
                )
            if not clean_txt and not bubble_atts:
                return False

            now_ts = bubble_ts if bubble_ts > 0.0 else self._monotonic_now()
            bubble_rec: dict[str, Any] = {
                "id": bubble_id,
                "role": "assistant",
                "engine": engine,
                "text": clean_txt,
                "created_at": now_ts,
                "status": "done",
                "error": None,
                "origin": origin,
                "channel": channel,
            }
            if bubble_atts:
                bubble_rec["attachments"] = bubble_atts
            if user_id:
                bubble_rec["reply_to"] = user_id
            if bubble_progress is not None:
                bubble_rec["progress"] = bubble_progress
            if drained_renders:
                bubble_rec["htmlRenders"] = drained_renders[:MAX_HTML_RENDERS_PER_MSG]

            fresh_prog = {
                "engine": engine,
                "started": next_phase_start,
                "steps": [],
            }
            with self._lock:
                delivered_ids.add(bubble_id)
                if self._active_stream is not None and self._active_stream.get("id") == bubble_id:
                    self._active_stream = None
                if not job_finished.is_set() and not job.get("stopped"):
                    self._active_progress = dict(fresh_prog)

            saved = self.store.append(bubble_rec)
            delivered_midturn_count[0] += 1
            self._emit(
                "message",
                {
                    "message": _public_message(saved),
                    "running": True,
                    "engine": engine,
                    "progress": fresh_prog,
                    "ts": int(now_ts),
                },
            )
            self._set_held_background(engine, info.get("held_tasks") or [])
            if push_fcm:
                push_preview = clean_txt or _attachment_summary(bubble_atts)
                self._push_reply(
                    label,
                    push_preview,
                    is_error=False,
                    message=_public_message(saved),
                    running=True,
                )
            return True

        def on_final_item(it: dict[str, Any]) -> None:
            final_item_meta[0] = dict(it) if isinstance(it, dict) else None

        msg_rec: dict[str, Any] | None = None
        try:
            send_fn = getattr(adapter, "send", None)
            accepts_asst_cb = self._callable_accepts_param(send_fn, "on_assistant_message")
            send_kwargs: dict[str, Any] = {"fresh": fresh}
            if attachments:
                send_kwargs["attachments"] = attachments
            if self._callable_accepts_param(send_fn, "on_step"):
                send_kwargs["on_step"] = on_step
            if self._callable_accepts_param(send_fn, "on_delta"):
                send_kwargs["on_delta"] = on_delta
            if self._callable_accepts_param(send_fn, "on_html_render"):
                send_kwargs["on_html_render"] = on_html_render
            if self._callable_accepts_param(send_fn, "on_t3_state"):
                send_kwargs["on_t3_state"] = on_t3_state
            if self._callable_accepts_param(send_fn, "get_promoted_run_id"):
                send_kwargs["get_promoted_run_id"] = get_promoted_run_id
            if self._callable_accepts_param(send_fn, "coordinator"):
                send_kwargs["coordinator"] = self.run_coordinator
            if self._callable_accepts_param(send_fn, "is_stopped"):
                send_kwargs["is_stopped"] = lambda: bool(job.get("stopped") or job.get("cancelled") or self._stop)
            if self._callable_accepts_param(send_fn, "on_unsolicited_runs"):
                send_kwargs["on_unsolicited_runs"] = (
                    lambda tid, evs, _eng=engine, _adp=adapter: self._dispatch_unsolicited_runs(_eng, _adp, tid, evs)
                )
            if self._callable_accepts_param(send_fn, "user_id"):
                send_kwargs["user_id"] = user_id
            if accepts_asst_cb:
                send_kwargs["on_assistant_message"] = on_assistant_message
            if self._callable_accepts_param(send_fn, "on_final_item"):
                send_kwargs["on_final_item"] = on_final_item
            if self._callable_accepts_param(send_fn, "wait_pending_queue_op"):
                send_kwargs["wait_pending_queue_op"] = wait_pending_queue_op
            if self._callable_accepts_param(send_fn, "has_pending_input"):
                send_kwargs["has_pending_input"] = self._has_pending_inputs_for_active_turn
            raw_reply = adapter.send(text, **send_kwargs)
            if job.get("cancelled") or job.get("stopped"):
                msg_rec = None
            else:
                raw_clean = str(raw_reply or "").strip()
                if not raw_clean and (delivered_midturn_count[0] > 0 or (accepts_asst_cb and raw_reply == "")):
                    # All messages were already delivered live mid-turn (or absorbed into an already-delivered run):
                    # cleanly finish without emitting a duplicate or empty "(no response)" bubble.
                    msg_rec = None
                    job["_emit_state_on_finish"] = True
                else:
                    if raw_clean:
                        with media_lock:
                            reply, reply_attachments = self._prepare_assistant_media(
                                raw_clean,
                                cache=media_cache,
                                streaming=False,
                            )
                    else:
                        reply, reply_attachments = "", []
                    if not reply and not reply_attachments:
                        reply = "(no response)"
                    final_progress = _build_final_progress(is_error_turn=False)
                    final_html_renders = _snapshot_html_renders()
                    final_id = assistant_msg_id
                    final_created = stream_created_at
                    if final_item_meta[0] is not None:
                        fm = final_item_meta[0]
                        fm_keys = [
                            k
                            for k in (
                                fm.get("item_id"),
                                fm.get("message_id"),
                                *(fm.get("all_message_ids") or []),
                            )
                            if isinstance(k, str) and k
                        ]
                        with delta_lock:
                            for k in fm_keys:
                                if k in stream_msg_id_by_key:
                                    final_id, final_created = stream_msg_id_by_key[k]
                                    break
                    msg_rec = {
                        "id": final_id,
                        "role": "assistant",
                        "engine": engine,
                        "text": reply,
                        "created_at": final_created if final_created > 0.0 else self._monotonic_now(),
                        "status": "done",
                        "error": None,
                        "origin": origin,
                        "channel": channel,
                    }
                    if reply_attachments:
                        msg_rec["attachments"] = reply_attachments
                    if user_id:
                        msg_rec["reply_to"] = user_id
                    if final_progress is not None:
                        msg_rec["progress"] = final_progress
                    if final_html_renders:
                        msg_rec["htmlRenders"] = final_html_renders
                    msg_rec = self.store.append_memory(msg_rec)
                    push_preview = reply or _attachment_summary(reply_attachments) or "(no response)"
                    job["_post_persist"] = (msg_rec, label, push_preview, False, True)
        except Exception as exc:
            if job.get("stopped") or job.get("cancelled"):
                msg_rec = None
            else:
                err = _clip(str(exc) or type(exc).__name__, 300)
                final_progress = _build_final_progress(is_error_turn=True)
                msg_rec = {
                    "id": assistant_msg_id,
                    "role": "assistant",
                    "engine": engine,
                    "text": "",
                    "created_at": self._monotonic_now(),
                    "status": "error",
                    "error": err,
                    "origin": origin,
                    "channel": channel,
                }
                if user_id:
                    msg_rec["reply_to"] = user_id
                if final_progress is not None:
                    msg_rec["progress"] = final_progress
                msg_rec = self.store.append_memory(msg_rec)
                job["_post_persist"] = (msg_rec, f"{label} · Error", err, True, True)
        finally:
            job_finished.set()
            with progress_lock:
                if flush_timer[0] is not None:
                    flush_timer[0].cancel()
                    flush_timer[0] = None
            with delta_lock:
                if delta_timer[0] is not None:
                    delta_timer[0].cancel()
                    delta_timer[0] = None
            cleared_user: dict[str, Any] | None = None
            with self._lock:
                self._active_progress = None
                self._active_stream = None
                self._held_background.pop(engine, None)
                self._t3_busy_cache.pop(engine, None)
                job["t3_queued_run_id"] = None
                job["awaiting_t3_dispatch"] = False
            if user_id:
                try:
                    cur_u = self.store.get_by_id(user_id)
                    if cur_u is not None and cur_u.get("queued"):
                        cleared_user = self.store.update(user_id, queued=False)
                except Exception as exc:
                    print(f"chat worker finalize user update error: {exc}", file=sys.stderr, flush=True)
            if cleared_user is not None:
                self._emit(
                    "message",
                    {
                        "message": _public_message(cleared_user),
                        "running": self.is_running(),
                        "engine": engine,
                        "ts": int(self.clock()),
                    },
                )
        return msg_rec

    def wait_idle(self, timeout: float = 5.0) -> bool:
        """Test helper: wait until queued jobs and pending unsolicited deliveries finish."""
        deadline = time.monotonic() + timeout
        while True:
            with self._lock:
                idle = (
                    self._in_flight == 0
                    and not self._queue
                    and self._active_job is None
                    and not self._steering_ids
                    and not self.store.has_pending()
                )
            if idle and (self._event_watcher is None or not self._event_watcher.has_pending_deliveries()):
                return True
            if time.monotonic() >= deadline:
                return False
            time.sleep(0.02)
