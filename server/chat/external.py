"""External T3 thread activity tailing, unsolicited run delivery, and watched-thread orchestration."""

from __future__ import annotations

import collections
import secrets
import sys
import threading
import time
from typing import Any

from t3client import t3_oauth_status

from .activity import (
    _extract_epoch_seconds,
    _is_thread_missing_error,
    _parse_json_object_text,
    _UNSET_PARSED,
    extract_html_render_from_activity_item,
    parse_t3_activity_step,
)
from .adapter import T3ThreadAdapter
from .constants import (
    _T3_IN_PROGRESS_STATUSES,
    MAX_HTML_RENDERS_PER_MSG,
    MAX_PROGRESS_STEPS,
    VALID_CHANNELS,
    VALID_ENGINES,
    VALID_ORIGINS,
)
from .delivery import (
    _is_t3_assistant_message_finalized,
    _QuietTextTracker,
    _t3_item_all_message_ids,
    _t3_item_message_id,
)
from .media import (
    _REPLY_TO_BLOCK_RE,
    _attachment_summary,
    _clip,
    _public_message,
    _strip_attached_job_blocks,
)
from .pending import (
    _busy_emit_sig,
    _extract_t3_thread_busy_info,
    _held_background_items,
    _is_watched_t3_thread_active,
)
from .state import (
    _engine_label,
    _is_direct_t3_user_item,
    _is_internal_prompt_text,
)
from .watcher import T3RunEventWatcher

class ChatExternalMixin:
    """Mixin for external T3 activity tailing, unsolicited delivery, and watched threads."""

    def start_event_watcher(
        self,
        *,
        reconnect_base_s: float = 1.0,
        reconnect_max_s: float = 15.0,
        stream_timeout_s: float = 90.0,
    ) -> T3RunEventWatcher:
        with self._lock:
            if self._event_watcher is None:
                self._event_watcher = T3RunEventWatcher(
                    get_watched_threads=self._watched_t3_threads,
                    coordinator=self.run_coordinator,
                    delivery_store=self.delivery_store,
                    on_unsolicited_run=self.deliver_unsolicited_run,
                    on_external_event=self._on_watched_thread_event,
                    on_thread_settled=self._on_t3_thread_settled,
                    on_needs_input=self._on_t3_needs_input,
                    on_reconnect=self._on_watcher_reconnected,
                    get_default_client=self._default_t3_client,
                    reconnect_base_s=reconnect_base_s,
                    reconnect_max_s=reconnect_max_s,
                    stream_timeout_s=stream_timeout_s,
                )
            watcher = self._event_watcher
            stopped = self._stop
        if stopped:
            return watcher
        watcher.start()
        self._start_external_tailer()
        self._start_pending_input_poller()
        if watcher.list_external_watches():
            self._schedule_reconcile_external_watches(watcher, wait_ready=True)
        return watcher

    def _on_watcher_reconnected(self, _event_name: str) -> None:
        """Re-reconcile watched threads and drain spooled wakes after any T3 Code restart or SSE drop."""
        watcher = self._event_watcher
        if watcher is None or self._stop:
            return
        self._maybe_drain_pending_wakes_nonempty()
        if watcher.list_external_watches():
            self._schedule_reconcile_external_watches(watcher, wait_ready=False)

    def _schedule_reconcile_external_watches(
        self,
        watcher: T3RunEventWatcher,
        *,
        wait_ready: bool = True,
    ) -> None:
        with self._reconcile_lock:
            if self._reconcile_running:
                self._reconcile_needed = True
                return
            self._reconcile_running = True
            self._reconcile_needed = False

        def _runner() -> None:
            cur_wait_ready = wait_ready
            try:
                while not self._stop:
                    self._reconcile_persisted_external_watches(watcher, wait_ready=cur_wait_ready)
                    cur_wait_ready = False
                    with self._reconcile_lock:
                        if self._reconcile_needed and not self._stop:
                            self._reconcile_needed = False
                            continue
                        self._reconcile_running = False
                        return
            finally:
                with self._reconcile_lock:
                    self._reconcile_running = False

        threading.Thread(
            target=_runner,
            name="pcapi-t3-watch-reconcile",
            daemon=True,
        ).start()

    def _reconcile_persisted_external_watches(
        self,
        watcher: T3RunEventWatcher,
        *,
        wait_ready: bool = True,
        max_retries: int = 3,
    ) -> None:
        """Re-check watched threads after pc-api/T3 restarts or SSE drops so no settlement is missed."""
        watches = (
            watcher.list_external_watches_internal()
            if hasattr(watcher, "list_external_watches_internal")
            else watcher.list_external_watches()
        )
        if not watches or self._stop:
            return
        # Wait until SSE streams cover these threads before reading (zero TOCTOU, fast when already open).
        if wait_ready and hasattr(watcher, "wait_streams_ready"):
            watcher.wait_streams_ready(list(watches.keys()), timeout=2.0)

        pending_tids = list(watches.keys())
        retry_delays = (0.5, 1.5, 3.0)
        for attempt in range(max(1, int(max_retries))):
            if self._stop or not pending_tids:
                return
            transient_failures: list[str] = []
            for tid in pending_tids:
                if self._stop:
                    return
                cur_meta = watcher.get_external_watch(tid)
                if cur_meta is None:
                    continue
                expected_wid = cur_meta.get("_watch_id")
                try:
                    try:
                        client, _, _ = self._resolve_t3_context(thread_id=tid)
                        if not hasattr(client, "call_tool"):
                            continue
                        res = client.call_tool("t3_thread_read", {"threadId": tid, "limit": 1})
                    except Exception as exc:
                        if _is_thread_missing_error(exc):
                            watcher.consume_external_watch(tid, expected_watch_id=expected_wid)
                        else:
                            transient_failures.append(tid)
                        continue
                    res = res if isinstance(res, dict) else {}
                    thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
                    status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
                    pending_count = int(thread_obj.get("pendingRequestCount") or 0)
                    if pending_count > 0:
                        claimed = watcher.consume_external_watch(tid, expected_watch_id=expected_wid)
                        if claimed is not None:
                            self._on_watched_thread_event(
                                tid,
                                "thread.needs_input",
                                {"threadId": tid, "status": status or "waiting", "pendingRequestCount": pending_count},
                                claimed,
                                _already_consumed=True,
                            )
                        continue
                    if not _is_watched_t3_thread_active(res) and status:
                        claimed = watcher.consume_external_watch(tid, expected_watch_id=expected_wid)
                        if claimed is not None:
                            self._on_watched_thread_event(
                                tid,
                                "thread.run_settled",
                                {"threadId": tid, "status": status},
                                claimed,
                                _already_consumed=True, _activity=res,
                            )
                except Exception as exc:
                    print(
                        f"chat watch reconcile error ({tid}): {type(exc).__name__}: {exc}",
                        file=sys.stderr,
                        flush=True,
                    )
            pending_tids = transient_failures
            if not pending_tids or attempt + 1 >= max(1, int(max_retries)):
                break
            delay = retry_delays[min(attempt, len(retry_delays) - 1)]
            deadline = time.monotonic() + delay
            while not self._stop and time.monotonic() < deadline:
                time.sleep(min(0.05, max(0.0, deadline - time.monotonic())))

    def _start_external_tailer(self) -> None:
        with self._lock:
            if self._stop:
                return
            if self._ext_tail_thread is not None and self._ext_tail_thread.is_alive():
                return
            self._ext_tail_stop.clear()
            self._ext_tail_thread = threading.Thread(
                target=self._external_tail_loop,
                name="pcapi-t3-ext-tail",
                daemon=True,
            )
            self._ext_tail_thread.start()

    def _wake_external_tailer(self) -> None:
        self._ext_tail_wake.set()

    def _snapshot_ext_progress(self, engine: str) -> dict[str, Any] | None:
        with self._lock:
            p = self._ext_progress.get(engine)
            if p is None:
                return None
            return {
                "engine": p["engine"],
                "started": p["started"],
                "steps": [dict(s) for s in p["steps"]],
            }

    def _snapshot_ext_stream(self, engine: str) -> dict[str, Any] | None:
        with self._lock:
            s = self._ext_stream.get(engine)
            return dict(s) if s is not None else None

    def _is_recent_duplicate_user_text(self, text: str, *, window_s: float = 120.0) -> bool:
        clean = (text or "").strip()
        if not clean:
            return True
        stripped = _REPLY_TO_BLOCK_RE.sub("", _strip_attached_job_blocks(clean)).strip()
        has_injected_job = "<attached_job" in clean.lower()
        now = float(self.clock())
        recent, _ = self.store.get_messages(limit=12)
        for m in reversed(recent):
            if m.get("role") != "user":
                continue
            stored_txt = str(m.get("text") or "").strip()
            matched = (
                stored_txt == clean
                or (stripped and stored_txt == stripped)
                or (has_injected_job and not stripped and not stored_txt and bool(m.get("job_attachments")))
            )
            if matched:
                created = float(m.get("created_at") or 0.0)
                if created <= 0.0 or abs(now - created) <= window_s:
                    return True
        return False

    def _ingest_direct_t3_user_item(
        self,
        engine: str,
        adapter: Any,
        thread_id: str,
        item: dict[str, Any],
        *,
        require_explicit: bool = False,
        running: bool = True,
    ) -> dict[str, Any] | None:
        """Mirror one user_message typed directly in T3 Code into ChatStore + SSE.

        Caller must hold `self._delivery_lock`. Skips MCP-sent prompts (PC Control Chat sends,
        wakes, other agents), internal wake/system text, already-claimed T3 message ids, and
        recent identical user bubbles. Returns the stored record, or None when skipped.
        """
        if not _is_direct_t3_user_item(item, require_explicit=require_explicit):
            return None
        all_mids = _t3_item_all_message_ids(item)
        if all_mids and self.delivery_store.has_any_message(thread_id, all_mids):
            return None
        full_u = (
            adapter._read_full_item_text(thread_id, item).strip()
            if hasattr(adapter, "_read_full_item_text")
            else str(item.get("text") or "").strip()
        )
        if (
            not full_u
            or _is_internal_prompt_text(full_u)
            or self._is_recent_duplicate_user_text(full_u)
        ):
            if all_mids:
                self.delivery_store.claim_message(thread_id, all_mids)
            return None
        if all_mids and not self.delivery_store.claim_message(thread_id, all_mids):
            return None
        # Use T3's own timestamp when it is sane, but never sort before existing bubbles.
        now = float(self.clock())
        latest = self.store.latest_timestamp()
        t3_ts = _extract_epoch_seconds(item.get("createdAt") or item.get("updatedAt"))
        created = t3_ts if t3_ts is not None and t3_ts <= now else now
        if latest > 0.0:
            created = max(created, latest + 0.001)
        u_rec = self.store.append(
            {
                "id": self._new_id(),
                "role": "user",
                "engine": engine,
                "text": full_u,
                "created_at": created,
                "status": "done",
                "error": None,
                "queued": False,
                "origin": "app",
                "channel": self._read_last_channel(),
            }
        )
        self._emit(
            "message",
            {
                "message": _public_message(u_rec),
                "running": running,
                "engine": engine,
                "ts": int(created),
            },
        )
        return u_rec

    def _tail_external_activity_once(
        self,
        engine: str,
        adapter: Any,
        client: Any,
        thread_id: str,
        active_run_id: str,
        *,
        busy_since: float | None = None,
    ) -> bool:
        """Poll `view='activity'` incrementally for an externally active T3 run.

        Streams live progress steps, streaming deltas, external user messages, and finalized
        mid-turn assistant messages into ChatStore + SSE. Returns True while the run remains active.
        """
        with self._lock:
            st = self._ext_tail_state.get(engine)
        if st is None or st.get("thread_id") != thread_id or st.get("run_id") != active_run_id:
            init_after = self.delivery_store.last_position(thread_id)
            start_ts = (
                float(busy_since)
                if isinstance(busy_since, (int, float)) and float(busy_since) > 0.0
                else float(self.clock())
            )
            st = {
                "thread_id": thread_id,
                "run_id": active_run_id,
                "after_pos": init_after,
                "phase_started_ts": start_ts,
                "raw_steps": [],
                "step_index_by_id": {},
                "seen_items": {},
                "seen_done_items": set(),
                "html_renders": [],
                "html_render_index_by_id": {},
                "seen_html_renders": {},
                "seen_finalized_messages": set(),
                "stream_id_by_key": {},
                "active_stream_key": None,
                "last_delta_text": "",
                "last_raw_delta_text": "",
                "media_cache": {},
                "quiet": _QuietTextTracker(),
                "delivered_id_by_key": {},
            }
            with self._lock:
                self._ext_tail_state[engine] = st

        hit_in_progress = False
        held_items: list[dict[str, Any]] = []
        quiet: _QuietTextTracker = st["quiet"]
        cur_after = st["after_pos"]
        page_cursor = cur_after
        steps_changed = False
        is_pcapi_submitted_run, _ = self.delivery_store.get_submitted_user_id(thread_id, active_run_id)
        last_res: dict[str, Any] | None = None

        for _page in range(5):
            args: dict[str, Any] = {
                "threadId": thread_id,
                "view": "activity",
                "limit": 50,
                "maxCharsPerItem": 20000,
            }
            if page_cursor is not None:
                args["afterPosition"] = int(page_cursor)
            try:
                res = client.call_tool("t3_thread_read", args)
            except Exception:
                return True
            if not isinstance(res, dict):
                return True
            last_res = res

            items = res.get("items") if isinstance(res.get("items"), list) else []
            if page_cursor is None and len(items) > 1 and all(
                isinstance(it, dict) and isinstance(it.get("position"), int) for it in items
            ):
                items = sorted(items, key=lambda it: int(it["position"]))

            has_more = bool(res.get("hasMore"))
            int_positions = [
                int(it["position"])
                for it in items
                if isinstance(it, dict) and isinstance(it.get("position"), int)
            ]
            max_item_pos = max(int_positions) if int_positions else -1
            page_max_pos = page_cursor

            for idx, item in enumerate(items):
                if not isinstance(item, dict):
                    continue
                pos = item.get("position")
                status = str(item.get("status") or "").strip().lower()
                item_type = str(item.get("type") or "").strip().lower()
                is_in_progress = status in _T3_IN_PROGRESS_STATUSES
                has_subsequent = has_more or (
                    (isinstance(pos, int) and max_item_pos > pos)
                    or (pos is None and idx < len(items) - 1)
                )
                if item_type == "assistant_message":
                    is_finalized_asst = _is_t3_assistant_message_finalized(
                        item, has_subsequent_item=has_subsequent
                    )
                    if not is_finalized_asst:
                        is_in_progress = True
                else:
                    is_finalized_asst = False

                if is_in_progress:
                    hit_in_progress = True
                elif not hit_in_progress and isinstance(pos, int) and (cur_after is None or pos > cur_after):
                    cur_after = pos
                if isinstance(pos, int) and (page_max_pos is None or pos > page_max_pos):
                    page_max_pos = pos

                item_run_id = item.get("runId")
                if isinstance(item_run_id, str) and item_run_id and item_run_id != active_run_id:
                    continue

                if self.run_coordinator.is_run_owned(thread_id, active_run_id):
                    return False

                if self.captains.active(thread_id):
                    item = adapter.visible_item(thread_id, item)
                    if item is None:
                        continue
                    item_type = item["type"]
                    is_finalized_asst = item_type == "assistant_message"
                if item_type == "user_message":
                    with self._delivery_lock:
                        self._ingest_direct_t3_user_item(
                            engine,
                            adapter,
                            thread_id,
                            item,
                            require_explicit=is_pcapi_submitted_run,
                            running=True,
                        )
                    continue

                if item_type == "assistant_message":
                    all_mids = _t3_item_all_message_ids(item)
                    primary_mid = _t3_item_message_id(item)
                    raw_id = item.get("itemId")
                    aid = (
                        str(raw_id).strip()
                        if isinstance(raw_id, str) and raw_id.strip()
                        else (primary_mid or (f"pos:{pos}" if isinstance(pos, int) else "assistant:0"))
                    )
                    if aid in quiet.early:
                        if quiet.should_revise(aid, item, final=is_finalized_asst):
                            new_text = (
                                adapter._read_full_item_text(thread_id, item).strip()
                                if hasattr(adapter, "_read_full_item_text")
                                else str(item.get("text") or "").strip()
                            )
                            bubble_id = st["delivered_id_by_key"].get(aid)
                            if bubble_id:
                                self._revise_delivered_message(engine, bubble_id, new_text)
                            quiet.early[aid] = str(item.get("text") or "")
                        continue
                    settled_early = False
                    if not is_finalized_asst:
                        cur_text = str(item.get("text") or "")
                        if quiet.is_quiet(aid, cur_text) and held_items:
                            # Finished text on a turn held open by a timer / background task.
                            is_finalized_asst = settled_early = True
                    if is_finalized_asst:
                        if any(m in st["seen_finalized_messages"] for m in all_mids):
                            continue
                        full_text = (
                            adapter._read_full_item_text(thread_id, item).strip()
                            if hasattr(adapter, "_read_full_item_text")
                            else str(item.get("text") or "").strip()
                        )
                        if not full_text:
                            continue
                        with self._delivery_lock:
                            if all_mids and not self.delivery_store.claim_message(thread_id, all_mids):
                                st["seen_finalized_messages"].update(all_mids)
                                continue
                        st["seen_finalized_messages"].update(all_mids)
                        reuse_id: str | None = None
                        reuse_ts: float | None = None
                        with self._lock:
                            for k in (aid, primary_mid, *all_mids):
                                if isinstance(k, str) and k in st["stream_id_by_key"]:
                                    reuse_id, reuse_ts = st["stream_id_by_key"][k]
                                    break
                        drained_steps = list(st["raw_steps"])
                        drained_renders = [dict(r) for r in st["html_renders"]]
                        prev_phase = float(st["phase_started_ts"])
                        st["raw_steps"].clear()
                        st["step_index_by_id"].clear()
                        st["html_renders"].clear()
                        st["html_render_index_by_id"].clear()
                        next_phase = max(float(self.clock()), prev_phase + 0.001)
                        st["phase_started_ts"] = next_phase
                        if st.get("active_stream_key") == aid:
                            st["active_stream_key"] = None
                            st["last_delta_text"] = ""
                            st["last_raw_delta_text"] = ""
                        steps_changed = False

                        bubble_progress = T3ThreadAdapter._build_activity_trace_from_steps(
                            [
                                {
                                    **s,
                                    "status": "done" if s.get("status") == "running" else s.get("status", "done"),
                                }
                                for s in drained_steps
                            ]
                        )
                        if bubble_progress is not None:
                            bubble_progress["started"] = prev_phase
                            bubble_progress["duration_s"] = max(
                                1, int(round(max(0.0, float(self.clock()) - prev_phase)))
                            )
                        fresh_prog = {
                            "engine": engine,
                            "started": next_phase,
                            "steps": [],
                        }
                        with self._lock:
                            cur_s = self._ext_stream.get(engine)
                            if cur_s is not None and (reuse_id is None or cur_s.get("id") == reuse_id):
                                self._ext_stream.pop(engine, None)
                            self._ext_progress[engine] = dict(fresh_prog)

                        saved, _ = self._append_and_push_standalone(
                            engine=engine,
                            text=full_text,
                            progress=bubble_progress,
                            html_renders=drained_renders or None,
                            origin="unsolicited",
                            channel=self._read_last_channel(),
                            push=True,
                            msg_id=reuse_id,
                            created_at=reuse_ts,
                            running_override=True,
                            sse_progress=fresh_prog,
                            include_sse_progress=True,
                        )
                        if settled_early:
                            quiet.early[aid] = str(item.get("text") or "")
                            st["delivered_id_by_key"][aid] = str(saved["id"])
                            self._set_held_background(engine, _held_background_items(held_items))
                        continue

                    # Non-finalized external assistant_message: stream delta without prematurely committing!
                    raw_text = str(item.get("text") or "")
                    if raw_text and not any(m in st["seen_finalized_messages"] for m in all_mids):
                        same_key = st.get("active_stream_key") == aid
                        if not same_key or st.get("last_raw_delta_text") != raw_text:
                            st["last_raw_delta_text"] = raw_text
                            display_text, _ = self._prepare_assistant_media(
                                raw_text, cache=st["media_cache"], streaming=True
                            )
                            prev_d = st["last_delta_text"] if same_key else ""
                            if same_key and display_text == prev_d:
                                continue
                            self._set_held_background(engine, [])
                            pair = st["stream_id_by_key"].get(aid)
                            if pair is None:
                                sid = self._new_id()
                                s_ts = self._monotonic_now()
                                st["stream_id_by_key"][aid] = (sid, s_ts)
                            else:
                                sid, s_ts = pair
                            delta_suffix = (
                                display_text[len(prev_d):]
                                if prev_d and display_text.startswith(prev_d)
                                else None
                            )
                            st["active_stream_key"] = aid
                            st["last_delta_text"] = display_text
                            renders_snap = [dict(r) for r in st["html_renders"]]
                            stream_snap: dict[str, Any] = {
                                "id": sid,
                                "role": "assistant",
                                "engine": engine,
                                "text": display_text,
                                "created_at": s_ts,
                                "status": "streaming",
                            }
                            if renders_snap:
                                stream_snap["htmlRenders"] = renders_snap
                            with self._lock:
                                self._ext_stream[engine] = stream_snap
                            payload_d: dict[str, Any] = {
                                "id": sid,
                                "engine": engine,
                                "text": display_text,
                                "delta": delta_suffix,
                                "created_at": s_ts,
                                "running": True,
                                "ts": int(self.clock()),
                            }
                            if renders_snap:
                                payload_d["htmlRenders"] = renders_snap
                            self._emit("delta", payload_d)
                    continue

                if is_in_progress and item_type not in ("checkpoint", "reasoning"):
                    held_items.append(item)

                raw_id = item.get("itemId")
                step_id = str(raw_id) if isinstance(raw_id, str) and raw_id else (
                    f"pos:{pos}" if isinstance(pos, int) else None
                )
                seen_done = st.setdefault("seen_done_items", set())
                if not is_in_progress and step_id is not None and step_id in seen_done:
                    continue

                parsed_json: Any = _UNSET_PARSED
                if item_type not in ("user_message", "checkpoint", "assistant_message", "reasoning", "command_execution", "file_change", "web_search", ""):
                    raw_t = str(item.get("text") or "").strip()
                    if raw_t.startswith("{"):
                        parsed_json = _parse_json_object_text(raw_t)

                render = (
                    extract_html_render_from_activity_item(item, _parsed_text=parsed_json)
                    if parsed_json is not _UNSET_PARSED
                    else extract_html_render_from_activity_item(item)
                )
                if render is not None:
                    rrid = render["id"]
                    sig = len(render["html"])
                    if st["seen_html_renders"].get(rrid) != sig:
                        st["seen_html_renders"][rrid] = sig
                        if rrid in st["html_render_index_by_id"]:
                            st["html_renders"][st["html_render_index_by_id"][rrid]] = render
                        elif len(st["html_renders"]) < MAX_HTML_RENDERS_PER_MSG:
                            st["html_render_index_by_id"][rrid] = len(st["html_renders"])
                            st["html_renders"].append(render)

                parsed_step = (
                    parse_t3_activity_step(item, _parsed_text=parsed_json)
                    if parsed_json is not _UNSET_PARSED
                    else parse_t3_activity_step(item)
                )
                if parsed_step is None:
                    if not is_in_progress and step_id is not None:
                        seen_done.add(step_id)
                    continue
                dedupe_val = (
                    f"{parsed_step['text']}|{parsed_step.get('status')}|"
                    f"{len(str(parsed_step.get('output') or ''))}|"
                    f"{len(str(parsed_step.get('fullText') or ''))}"
                )
                if step_id is not None:
                    if st["seen_items"].get(step_id) == dedupe_val:
                        if not is_in_progress:
                            seen_done.add(step_id)
                        continue
                    st["seen_items"][step_id] = dedupe_val
                now_epoch = float(self.clock())
                step_entry: dict[str, Any] = {
                    "t": float(parsed_step.get("startedAt") or now_epoch),
                    "text": parsed_step["text"],
                    "summary": parsed_step["summary"],
                    "kind": parsed_step["kind"],
                    "toolName": parsed_step["toolName"],
                    "category": parsed_step["category"],
                    "startedAt": float(parsed_step.get("startedAt") or now_epoch),
                    "status": parsed_step.get("status") or "done",
                }
                if parsed_step.get("command"):
                    step_entry["command"] = parsed_step["command"]
                if parsed_step.get("output"):
                    step_entry["output"] = parsed_step["output"]
                if parsed_step.get("fullText"):
                    step_entry["fullText"] = parsed_step["fullText"]
                if parsed_step.get("elapsedMs") is not None:
                    step_entry["elapsedMs"] = int(parsed_step["elapsedMs"])
                if step_id and step_id in st["step_index_by_id"]:
                    st["raw_steps"][st["step_index_by_id"][step_id]] = step_entry
                else:
                    st["raw_steps"].append(step_entry)
                    if step_id:
                        st["step_index_by_id"][step_id] = len(st["raw_steps"]) - 1
                if not is_in_progress and step_id is not None:
                    seen_done.add(step_id)
                steps_changed = True

            next_pos = res.get("nextPosition")
            if page_cursor is None or not has_more:
                break
            candidates = [page_cursor]
            if isinstance(page_max_pos, int):
                candidates.append(page_max_pos)
            if isinstance(next_pos, int):
                candidates.append(next_pos)
            next_cursor = max(candidates)
            if next_cursor <= page_cursor:
                break
            page_cursor = next_cursor

        res = last_res if last_res is not None else {}
        st["after_pos"] = cur_after

        if steps_changed:
            self._set_held_background(engine, [])
            snap_prog = {
                "engine": engine,
                "started": float(st["phase_started_ts"]),
                "steps": [dict(s) for s in st["raw_steps"][-MAX_PROGRESS_STEPS:]],
            }
            with self._lock:
                self._ext_progress[engine] = snap_prog
                should_emit_prog = (
                    not self._local_running_locked()
                    or bool(self._active_job and self._active_job.get("t3_queued_run_id"))
                )
            if should_emit_prog:
                self._emit(
                    "progress",
                    {
                        "running": True,
                        "progress": {
                            "engine": snap_prog["engine"],
                            "started": snap_prog["started"],
                            "steps": snap_prog["steps"],
                        },
                        "ts": int(self.clock()),
                    },
                )

        # Inspect thread state from the same t3_thread_read response (zero extra RPC).
        info = _extract_t3_thread_busy_info(self._drop_orphaned_background_tasks(client, thread_id, res))
        still_running_this = (
            bool(info.get("busy"))
            and info.get("active_run_id") == active_run_id
            and not self.delivery_store.has_run(thread_id, active_run_id)
        )
        if not still_running_this:
            should_emit_state = False
            queued_ids: list[str] = []
            with self._lock:
                self._held_background.pop(engine, None)
            info = self._resolve_waiting_info(engine, thread_id, info)
            with self._lock:
                self._ext_progress.pop(engine, None)
                self._ext_stream.pop(engine, None)
                if self._ext_tail_state.get(engine) is st:
                    self._ext_tail_state.pop(engine, None)
                old_c = self._t3_busy_cache.get(engine)
                next_busy = bool(info.get("busy")) and not (
                    isinstance(info.get("active_run_id"), str)
                    and info.get("active_run_id")
                    and int(info.get("pending_bg_tasks") or 0) == 0
                    and info.get("work_state") != "waiting_for_children"
                    and self.delivery_store.has_run(thread_id, str(info["active_run_id"]))
                )
                next_since = info.get("busy_since") if next_busy else None
                next_entry = {
                    **info,
                    "busy": next_busy,
                    "busy_kind": info.get("busy_kind") if next_busy else None,
                    "background_tasks": list(info.get("background_tasks") or []) if next_busy else [],
                    "busy_since": next_since,
                    "thread_id": thread_id,
                    "checked_at": time.monotonic(),
                }
                self._t3_busy_cache[engine] = next_entry
                if _busy_emit_sig(old_c) != _busy_emit_sig(next_entry) and not self._local_running_locked():
                    should_emit_state = True
                    queued_ids = self._queued_message_ids_locked()
            if should_emit_state:
                self._emit(
                    "state",
                    {
                        "running": next_busy,
                        "busy_kind": next_entry.get("busy_kind"),
                        "busy_reason": info.get("reason") if next_busy else None,
                        "busy_since": next_since,
                        "background_tasks": list(next_entry.get("background_tasks") or []),
                        "engine": engine,
                        "queued_ids": queued_ids,
                        "ts": int(self.clock()),
                    },
                )
            return False
        return True

    def _external_tail_loop(self) -> None:
        while not self._ext_tail_stop.is_set():
            try:
                self._ext_tail_wake.clear()
                eng = self._current_engine()
                adapter = self._adapter_for(eng)
                client = getattr(adapter, "client", None) if adapter is not None else None
                tid: str | None = None
                if adapter is not None and hasattr(adapter, "active_thread_id"):
                    try:
                        raw_tid = adapter.active_thread_id()
                        if isinstance(raw_tid, str) and raw_tid.strip():
                            tid = raw_tid.strip()
                    except Exception:
                        tid = None

                with self._lock:
                    has_subs = bool(self._subscribers or self._seq_subscribers)
                    cached_busy = dict(self._t3_busy_cache.get(eng) or {})
                    local_running = self._local_running_locked()
                    active_job_ext_rid = (
                        str(self._active_job.get("t3_active_run_id") or "").strip()
                        if (
                            self._active_job is not None
                            and self._active_job.get("t3_queued_run_id")
                            and self._active_job.get("t3_active_run_id") != self._active_job.get("t3_queued_run_id")
                        )
                        else ""
                    )

                if not tid or client is None or not hasattr(client, "call_tool"):
                    if has_subs:
                        self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval)
                    else:
                        self._ext_tail_wake.wait()
                    continue

                cached_is_busy = bool(cached_busy.get("busy"))
                cached_active_rid = (
                    str(cached_busy.get("active_run_id") or "").strip()
                    or active_job_ext_rid
                    or None
                )
                cached_pending_bg = int(cached_busy.get("pending_bg_tasks") or 0)
                cached_work_state = str(cached_busy.get("work_state") or "")

                if cached_active_rid and not self.run_coordinator.is_run_owned(tid, cached_active_rid):
                    try:
                        still_active = self._tail_external_activity_once(
                            eng,
                            adapter,
                            client,
                            tid,
                            cached_active_rid,
                            busy_since=cached_busy.get("busy_since"),
                        )
                    except Exception:
                        still_active = False
                    if still_active:
                        self._ext_tail_wake.wait(timeout=self._ext_activity_poll_interval)
                        continue
                    self._ext_tail_wake.wait(
                        timeout=self._ext_idle_probe_interval if (has_subs or cached_pending_bg > 0) else 0.25
                    )
                    continue

                if local_running and not active_job_ext_rid:
                    self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval)
                    continue

                if cached_is_busy or cached_pending_bg > 0 or cached_work_state == "waiting_for_children":
                    if self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval):
                        continue
                    if self._ext_tail_stop.is_set():
                        return
                    try:
                        probed = self._probe_t3_thread_busy(eng, force=True, emit_on_change=True)
                    except Exception:
                        probed = {"busy": False}
                    if (
                        probed.get("busy")
                        and probed.get("active_run_id")
                        and not self.run_coordinator.is_run_owned(tid, str(probed["active_run_id"]))
                    ):
                        continue
                    continue

                if has_subs and self._ext_idle_probe_interval < 1.0:
                    # Preserve fast-probe unit tests that explicitly configure a sub-second probe interval.
                    if self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval):
                        continue
                    if self._ext_tail_stop.is_set():
                        return
                    try:
                        self._probe_t3_thread_busy(eng, force=True, emit_on_change=True)
                    except Exception:
                        pass
                    continue

                # Idle (with or without SSE subscribers): zero idle RPC polling!
                # Woken immediately by thread.run_settled, thread.needs_input, local sends, or reconnects.
                self._ext_tail_wake.wait()
            except Exception as exc:
                print(
                    f"chat external tail loop error: {type(exc).__name__}: {exc}",
                    file=sys.stderr,
                    flush=True,
                )
                self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval)

    def _append_and_push_standalone(
        self,
        *,
        engine: str,
        text: str,
        progress: dict[str, Any] | None = None,
        reply_to: str | None = None,
        html_renders: list[dict[str, Any]] | None = None,
        origin: str | None = None,
        channel: str | None = None,
        push: bool = True,
        msg_id: str | None = None,
        created_at: float | None = None,
        running_override: bool | None = None,
        sse_progress: dict[str, Any] | None = None,
        include_sse_progress: bool = False,
    ) -> tuple[dict[str, Any], bool]:
        now = float(created_at) if (isinstance(created_at, (int, float)) and created_at > 0.0) else self._monotonic_now()
        eff_channel = channel if channel in VALID_CHANNELS else "app"
        clean_text, media_attachments = self._prepare_assistant_media(text, streaming=False)
        rec: dict[str, Any] = {
            "id": msg_id or self._new_id(),
            "role": "assistant",
            "engine": engine,
            "text": clean_text,
            "created_at": now,
            "status": "done",
            "error": None,
            "channel": eff_channel,
        }
        if media_attachments:
            rec["attachments"] = media_attachments
        if origin:
            rec["origin"] = origin
        if reply_to:
            rec["reply_to"] = reply_to
        if progress is not None:
            rec["progress"] = progress
        if html_renders:
            rec["htmlRenders"] = list(html_renders[:MAX_HTML_RENDERS_PER_MSG])
        msg = self.store.append(rec)
        pub = _public_message(msg)
        running_val = bool(running_override) if running_override is not None else self.is_running()
        sse_payload: dict[str, Any] = {
            "message": pub,
            "running": running_val,
            "engine": engine,
            "ts": int(now),
        }
        if include_sse_progress:
            sse_payload["progress"] = sse_progress
        self._emit("message", sse_payload)
        label = _engine_label(engine)
        push_preview = clean_text or _attachment_summary(media_attachments)
        pushed = (
            self._push_reply(
                label,
                push_preview,
                is_error=False,
                message=pub,
                running=running_val,
            )
            if push
            else False
        )
        return pub, pushed

    def deliver_unsolicited_run(
        self,
        engine: str,
        adapter: Any,
        thread_id: str,
        run_id: str,
    ) -> bool:
        """Fetch and deliver undelivered assistant messages of an unsolicited or orphaned T3 run as separate bubbles."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return False
        if not hasattr(adapter, "_fetch_run_messages_with_retries"):
            return False
        run_key = (tid, rid)
        with self._delivery_lock:
            if self.delivery_store.has_run(tid, rid) or run_key in self._delivery_inflight_runs:
                return False
            self._delivery_inflight_runs.add(run_key)
            is_pcapi_submitted, submitted_user_id = self.delivery_store.get_submitted_user_id(tid, rid)
            last_pos = self.delivery_store.last_position(tid)

        try:
            try:
                run_msgs = adapter._fetch_run_messages_with_retries(
                    tid,
                    rid,
                    last_pos,
                    allow_fallback_latest=True,
                )
            except Exception as exc:
                print(f"chat unsolicited fetch failed ({tid} {rid}): {exc}", file=sys.stderr, flush=True)
                return False

            # Respect T3 run status if recentRuns reports a non-completed outcome or still running.
            for r in run_msgs.recent_runs:
                if isinstance(r, dict) and r.get("runId") == rid:
                    r_status = str(r.get("status") or "").strip().lower()
                    if r_status in ("failed", "cancelled", "interrupted", "rolled_back"):
                        self.delivery_store.clear_submitted(tid, rid)
                        return False
                    if r_status in _T3_IN_PROGRESS_STATUSES:
                        return False
                    break

            # Mirror user messages typed directly in T3 Code for this run before its replies, so
            # runs the live tailer never observed (idle thread, quick turns) still show the prompt.
            direct_user_items = [
                it
                for it in run_msgs.all_items
                if isinstance(it, dict)
                and it.get("runId") == rid
                and str(it.get("type") or "").strip().lower() == "user_message"
            ]
            if len(direct_user_items) > 1 and all(isinstance(it.get("position"), int) for it in direct_user_items):
                direct_user_items.sort(key=lambda it: int(it["position"]))
            if direct_user_items:
                running_now = self.is_running(include_t3=False)
                with self._delivery_lock:
                    for it in direct_user_items:
                        self._ingest_direct_t3_user_item(
                            engine,
                            adapter,
                            tid,
                            it,
                            require_explicit=is_pcapi_submitted,
                            running=running_now,
                        )

            with self._delivery_lock:
                if self.delivery_store.has_run(tid, rid):
                    return False
                if not run_msgs.assistant_items:
                    self.delivery_store.record_consumed(
                        tid,
                        run_ids=[rid],
                        max_position=run_msgs.max_position,
                    )
                    return False

                # Filter to assistant_messages that have NOT already been delivered (e.g. live mid-turn).
                early_revisions: list[tuple[list[str], str]] = []
                undelivered_indexed: list[tuple[int, dict[str, Any], list[str], str]] = []
                for idx, item in enumerate(run_msgs.assistant_items):
                    it_text = str(item.get("text") or "").strip()
                    if not it_text:
                        continue
                    raw_all = item.get("all_message_ids")
                    all_mids = (
                        [str(m).strip() for m in raw_all if isinstance(m, str) and m.strip()]
                        if isinstance(raw_all, list) and raw_all
                        else ([str(item["message_id"]).strip()] if item.get("message_id") else [])
                    )
                    if all_mids and self.delivery_store.has_any_message(tid, all_mids):
                        early_revisions.append((all_mids, it_text))
                        continue
                    undelivered_indexed.append((idx, item, all_mids, it_text))

                # A reply delivered before T3 finalized it may have grown since the tailer last polled.
                with self._lock:
                    tail_st = self._ext_tail_state.get(engine) or {}
                    early_ids = (
                        dict(tail_st.get("delivered_id_by_key") or {})
                        if tail_st.get("thread_id") == tid and tail_st.get("run_id") == rid
                        else {}
                    )
                for mids, new_text in early_revisions:
                    for m in mids:
                        if m in early_ids:
                            self._revise_delivered_message(engine, early_ids[m], new_text)
                            break

                if not undelivered_indexed:
                    self.delivery_store.record_consumed(
                        tid,
                        run_ids=[rid],
                        message_ids=run_msgs.message_ids(),
                        max_position=run_msgs.max_position,
                    )
                    return False

                # Atomically claim each undelivered message and mark the run consumed in a single disk save.
                claimed_indices = self.delivery_store.claim_messages_and_consume(
                    tid,
                    [all_mids for _, _, all_mids, _ in undelivered_indexed],
                    run_ids=[rid],
                    all_message_ids=run_msgs.message_ids(),
                    max_position=run_msgs.max_position,
                )
            claimed_entries: list[tuple[int, dict[str, Any], str]] = [
                (undelivered_indexed[i][0], undelivered_indexed[i][1], undelivered_indexed[i][3])
                for i in claimed_indices
            ]
            if not claimed_entries:
                return False

            # Keep adapter's last known runId fresh so fast-path sends don't compare against a stale run.
            if hasattr(adapter, "_get_last_known_run_id") and hasattr(adapter, "_set_last_known_run_id"):
                prev_known = adapter._get_last_known_run_id(tid)
                prev_ord = T3ThreadAdapter._run_ordinal(prev_known)
                cur_ord = T3ThreadAdapter._run_ordinal(rid)
                if not prev_known or (
                    cur_ord is not None and (prev_ord is None or cur_ord > prev_ord)
                ):
                    adapter._set_last_known_run_id(tid, rid)
            else:
                last_known_map = getattr(adapter, "_last_known_run_id", None)
                if isinstance(last_known_map, dict):
                    prev_known = last_known_map.get(tid)
                    prev_ord = T3ThreadAdapter._run_ordinal(prev_known)
                    cur_ord = T3ThreadAdapter._run_ordinal(rid)
                    if not prev_known or (
                        cur_ord is not None and (prev_ord is None or cur_ord > prev_ord)
                    ):
                        last_known_map[tid] = rid

            all_positions = [
                int(it["position"]) if isinstance(it.get("position"), int) else None
                for it in run_msgs.assistant_items
            ]
            segments: list[tuple[dict[str, Any] | None, list[dict[str, Any]]]] | None = None
            if hasattr(adapter, "fetch_run_activity_segments"):
                try:
                    segments = adapter.fetch_run_activity_segments(tid, rid, all_positions, after_pos=last_pos)
                except Exception:
                    segments = None
            if segments is None:
                progress_trace: dict[str, Any] | None = None
                unsolicited_html_renders: list[dict[str, Any]] = []
                if hasattr(adapter, "fetch_run_activity_bundle"):
                    try:
                        progress_trace, unsolicited_html_renders = adapter.fetch_run_activity_bundle(tid, rid, last_pos)
                    except Exception:
                        progress_trace = None
                        unsolicited_html_renders = []
                elif hasattr(adapter, "fetch_run_activity_trace"):
                    try:
                        progress_trace = adapter.fetch_run_activity_trace(tid, rid, last_pos)
                    except Exception:
                        progress_trace = None
                segments = [(None, []) for _ in range(len(run_msgs.assistant_items))]
                if segments:
                    segments[-1] = (progress_trace, unsolicited_html_renders)

            # Reuse any live external streaming bubble ID/timestamp if the tailer was streaming this item.
            ext_stream_reuse: dict[str, tuple[str, float]] = {}
            with self._lock:
                ext_tail_state = getattr(self, "_ext_tail_state", None)
                if isinstance(ext_tail_state, dict):
                    st = ext_tail_state.get(engine)
                    if isinstance(st, dict) and st.get("thread_id") == tid:
                        reuse_map = st.get("stream_id_by_key")
                        if isinstance(reuse_map, dict):
                            ext_stream_reuse = dict(reuse_map)
                        if st.get("run_id") == rid:
                            self._ext_stream.pop(engine, None)
                            self._ext_progress.pop(engine, None)

            reply_to_id: str | None = None
            target_channel = self._read_last_channel()
            target_origin = "unsolicited"
            if is_pcapi_submitted and submitted_user_id:
                orig_user = self.store.get_by_id(submitted_user_id)
                if orig_user is not None:
                    reply_to_id = submitted_user_id
                    if orig_user.get("channel") in VALID_CHANNELS:
                        target_channel = str(orig_user["channel"])
                    if orig_user.get("origin") in VALID_ORIGINS:
                        target_origin = str(orig_user["origin"])
                    if orig_user.get("queued"):
                        cleared_u = self.store.update(submitted_user_id, queued=False)
                        if cleared_u is not None:
                            self._emit(
                                "message",
                                {
                                    "message": _public_message(cleared_u),
                                    "running": self.is_running(),
                                    "engine": engine,
                                    "ts": int(self.clock()),
                                },
                            )

            last_claimed_pos = len(claimed_entries) - 1
            for emit_idx, (orig_idx, item, it_text) in enumerate(claimed_entries):
                seg_progress, seg_renders = (
                    segments[orig_idx] if orig_idx < len(segments) else (None, [])
                )
                reuse_id: str | None = None
                reuse_ts: float | None = None
                for key in (item.get("item_id"), item.get("message_id")):
                    if isinstance(key, str) and key in ext_stream_reuse:
                        reuse_id, reuse_ts = ext_stream_reuse[key]
                        break
                is_last_bubble = emit_idx == last_claimed_pos
                self._append_and_push_standalone(
                    engine=engine,
                    text=it_text,
                    progress=seg_progress,
                    reply_to=reply_to_id,
                    html_renders=seg_renders or None,
                    origin=target_origin,
                    channel=target_channel,
                    push=is_last_bubble or self.captains.active(tid),
                    msg_id=reuse_id,
                    created_at=reuse_ts,
                )
            return True
        finally:
            with self._delivery_lock:
                self._delivery_inflight_runs.discard(run_key)

    def _dispatch_unsolicited_runs(
        self,
        engine: str,
        adapter: Any,
        thread_id: str,
        events: list[dict[str, Any]],
    ) -> None:
        for ev in events:
            if not isinstance(ev, dict):
                continue
            rid = str(ev.get("run_id") or "").strip()
            outcome = str(ev.get("outcome") or "completed").strip().lower()
            if not rid or outcome != "completed":
                continue
            if ev.get("sync") or self._event_watcher is None:
                self.deliver_unsolicited_run(engine, adapter, thread_id, rid)
            else:
                self._event_watcher.enqueue_delivery(engine, adapter, thread_id, rid)

    def _on_watched_thread_event(
        self,
        thread_id: str,
        event_name: str,
        data: dict[str, Any],
        meta: dict[str, Any],
        *,
        _already_consumed: bool = False,
        _activity: dict[str, Any] | None = None,
    ) -> None:
        watcher = self._event_watcher
        expected_wid = meta.get("_watch_id")
        if not _already_consumed and watcher is not None:
            cur_meta = watcher.get_external_watch(thread_id)
            if cur_meta is None:
                return
            if expected_wid and cur_meta.get("_watch_id") and cur_meta.get("_watch_id") != expected_wid:
                return
            meta = cur_meta
            expected_wid = cur_meta.get("_watch_id")

        status = str(data.get("status") or data.get("outcome") or "").strip()
        norm_status = status.lower()
        res = _activity or {}

        if (
            event_name == "thread.run_settled"
            and not _already_consumed
            and norm_status not in ("failed", "interrupted", "cancelled", "rolled_back")
        ):
            try:
                client, _, _ = self._resolve_t3_context(thread_id=thread_id)
                if hasattr(client, "call_tool"):
                    res = client.call_tool("t3_thread_read", {"threadId": thread_id, "limit": 1})
                    res = res if isinstance(res, dict) else {}
                    thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
                    live_status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
                    pending_count = int(thread_obj.get("pendingRequestCount") or res.get("pendingRequestCount") or 0)
                    if pending_count > 0:
                        event_name = "thread.needs_input"
                        status = live_status or "waiting"
                        norm_status = status.lower()
                    elif _is_watched_t3_thread_active(res):
                        # Thread is still waiting, running background tasks, or already active on a new run.
                        # Keep the watcher armed on the live SSE streams and suppress the premature wake.
                        return
                    elif live_status == "interrupted":
                        status = live_status
                        norm_status = live_status
                    elif live_status and not status:
                        status = live_status
                        norm_status = live_status
            except Exception as exc:
                if _is_thread_missing_error(exc):
                    if watcher is not None:
                        watcher.consume_external_watch(thread_id, expected_watch_id=expected_wid)
                    return

        if not _already_consumed and watcher is not None:
            claimed = watcher.consume_external_watch(thread_id, expected_watch_id=expected_wid)
            if claimed is None:
                return
            meta = claimed

        if event_name == "thread.run_settled":
            self._record_watched_settlement(thread_id, norm_status, meta, res)
        notify_interrupted = bool(meta.get("notify_interrupted", False))
        if event_name == "thread.run_settled" and norm_status == "interrupted" and not notify_interrupted:
            # Silently cleaned up: interrupted threads do not wake chat unless explicitly opted in.
            return

        label = str(meta.get("label") or f"t3-watch-{thread_id[:24]}").strip()
        note = str(meta.get("note") or "").strip()
        summary = f"{event_name} thread={thread_id}" + (f" status={status}" if status else "")
        if note:
            summary = f"{summary}\n{note}"
        final_status = status or ("needs_input" if event_name == "thread.needs_input" else "settled")
        watch_id_for_dedup = str(meta.get("_watch_id") or expected_wid or "").strip()
        payload: dict[str, Any] = {
            "label": label,
            "thread_id": thread_id,
            "event": event_name,
            "status": final_status,
            "note": summary,
        }
        if watch_id_for_dedup:
            payload["wake_id"] = f"watch:{thread_id}:{watch_id_for_dedup}:{event_name}:{final_status.lower()}"
        if meta.get("channel") in VALID_CHANNELS:
            payload["channel"] = meta["channel"]
        if meta.get("engine") in VALID_ENGINES:
            payload["engine"] = meta["engine"]
        self.handle_wake(payload)

    def _parse_watch_spec(
        self,
        spec: dict[str, Any],
        *,
        defaults: dict[str, Any] | None = None,
    ) -> tuple[str | None, dict[str, Any] | None, tuple[int, dict[str, Any]] | None]:
        d = defaults or {}
        raw_tid = spec.get("thread_id") if spec.get("thread_id") is not None else spec.get("threadId")
        if not isinstance(raw_tid, str) or not raw_tid.strip() or len(raw_tid.strip()) > 200:
            return None, None, (400, {"error": "thread_id is required"})
        tid = raw_tid.strip()
        if any(ch.isspace() for ch in tid):
            return None, None, (400, {"error": "invalid thread_id"})

        label = str(spec.get("label") or d.get("label") or f"t3-watch-{tid[:24]}").strip()
        note = str(spec.get("note") if spec.get("note") is not None else d.get("note", "")).strip()
        if "notify_interrupted" in spec:
            raw_notify_int = spec["notify_interrupted"]
        elif "notifyInterrupted" in spec:
            raw_notify_int = spec["notifyInterrupted"]
        elif "notify_interrupted" in d:
            raw_notify_int = d["notify_interrupted"]
        else:
            raw_notify_int = d.get("notifyInterrupted", False)
        notify_interrupted = bool(raw_notify_int)

        raw_channel = spec.get("channel") if "channel" in spec else d.get("channel")
        channel: str | None = None
        if raw_channel is not None:
            if not isinstance(raw_channel, str) or raw_channel.strip().lower() not in VALID_CHANNELS:
                return None, None, (400, {"error": "channel must be 'app'"})
            channel = raw_channel.strip().lower()

        raw_engine = spec.get("engine") if "engine" in spec else d.get("engine")
        engine: str | None = None
        if raw_engine is not None:
            if not isinstance(raw_engine, str) or raw_engine.strip().lower() not in VALID_ENGINES:
                return None, None, (400, {"error": f"engine must be one of {VALID_ENGINES}"})
            engine = raw_engine.strip().lower()

        watch_id = secrets.token_hex(8)
        meta: dict[str, Any] = {
            "label": label,
            "note": note,
            "registered_at": float(self.clock()),
            "notify_interrupted": notify_interrupted,
            "_watch_id": watch_id,
        }
        if channel:
            meta["channel"] = channel
        if engine:
            meta["engine"] = engine
        return tid, meta, None

    def _inspect_registered_watch(
        self,
        watcher: T3RunEventWatcher,
        client: Any,
        tid: str,
        meta: dict[str, Any],
    ) -> tuple[int, dict[str, Any]]:
        watch_id = str(meta.get("_watch_id") or "")
        label = str(meta.get("label") or "")
        notify_interrupted = bool(meta.get("notify_interrupted", False))
        try:
            res = client.call_tool("t3_thread_read", {"threadId": tid, "limit": 1})
        except Exception as exc:
            watcher.consume_external_watch(tid, expected_watch_id=watch_id)
            if _is_thread_missing_error(exc):
                return 404, {"ok": False, "error": "T3 thread not found", "thread_id": tid}
            return 502, {"ok": False, "error": _clip(str(exc) or "Failed to read T3 thread", 240), "thread_id": tid}

        res = res if isinstance(res, dict) else {}
        thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
        status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
        pending_count = int(thread_obj.get("pendingRequestCount") or 0)

        if pending_count > 0:
            claimed = watcher.consume_external_watch(tid, expected_watch_id=watch_id)
            if claimed is not None:
                self._on_watched_thread_event(
                    tid,
                    "thread.needs_input",
                    {"threadId": tid, "status": status or "waiting", "pendingRequestCount": pending_count},
                    claimed,
                    _already_consumed=True,
                )
            return 200, {
                "ok": True,
                "thread_id": tid,
                "label": label,
                "watching": False,
                "already_settled": True,
                "event": "thread.needs_input",
                "status": status or "waiting",
                "pending_requests": pending_count,
            }

        is_active = _is_watched_t3_thread_active(res)
        if not is_active and status:
            claimed = watcher.consume_external_watch(tid, expected_watch_id=watch_id)
            notified = False
            if claimed is not None:
                self._on_watched_thread_event(
                    tid, "thread.run_settled", {"threadId": tid, "status": status}, claimed,
                    _already_consumed=True, _activity=res,
                )
                notified = status != "interrupted" or notify_interrupted
            return 200, {
                "ok": True,
                "thread_id": tid,
                "label": label,
                "watching": False,
                "already_settled": True,
                "event": "thread.run_settled",
                "status": status,
                "notified": notified,
            }

        self._pending_poll_wake.set()
        return 200, {
            "ok": True,
            "thread_id": tid,
            "label": label,
            "watching": True,
            "already_settled": False,
            "status": status or "running",
            "notify_interrupted": notify_interrupted,
        }

    def handle_watch_thread(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/watch-thread — zero-TOCTOU watch on one or more external T3 threads."""
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}

        # Batch registration mode: single SSE stream refresh + single delivery-store disk write!
        raw_batch = body.get("threads")
        if raw_batch is not None:
            if not isinstance(raw_batch, list) or not raw_batch:
                return 400, {"error": "threads must be a non-empty list"}
            if len(raw_batch) > 50:
                return 400, {"error": "at most 50 threads per batch request"}
            to_register: dict[str, dict[str, Any]] = {}
            ordered_tids: list[str] = []
            for entry in raw_batch:
                spec = {"thread_id": entry} if isinstance(entry, str) else entry
                if not isinstance(spec, dict):
                    return 400, {"error": "each threads entry must be a thread_id string or object"}
                tid, meta, err = self._parse_watch_spec(spec, defaults=body)
                if err is not None:
                    return err
                assert tid is not None and meta is not None
                if tid not in to_register:
                    ordered_tids.append(tid)
                to_register[tid] = meta

            client, _, _ = self._resolve_t3_context(thread_id=ordered_tids[0])
            if not hasattr(client, "call_tool"):
                return 503, {"error": "T3 client unavailable"}

            watcher = self.start_event_watcher()
            watcher.register_external_watches(to_register, ready_timeout=5.0)
            results: list[dict[str, Any]] = []
            watching_count = 0
            settled_count = 0
            error_count = 0
            for tid in ordered_tids:
                code, res_body = self._inspect_registered_watch(watcher, client, tid, to_register[tid])
                row = dict(res_body)
                row["http_status"] = code
                if code >= 400:
                    error_count += 1
                elif row.get("watching"):
                    watching_count += 1
                else:
                    settled_count += 1
                results.append(row)
            return 200, {
                "ok": error_count == 0,
                "results": results,
                "watching_count": watching_count,
                "settled_count": settled_count,
                "error_count": error_count,
            }

        tid, meta, err = self._parse_watch_spec(body)
        if err is not None:
            return err
        assert tid is not None and meta is not None

        client, _, _ = self._resolve_t3_context(thread_id=tid)
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        watcher = self.start_event_watcher()
        # 1. Register on SSE streams BEFORE reading initial thread status (zero TOCTOU).
        watcher.register_external_watch(tid, meta, ready_timeout=5.0)
        # 2. Validate thread exists & inspect initial status.
        code, res_body = self._inspect_registered_watch(watcher, client, tid, meta)
        if code == 404:
            return 404, {"error": "T3 thread not found", "thread_id": tid}
        if code >= 400:
            return code, {"error": res_body.get("error") or "Failed to read T3 thread"}
        return code, res_body

    def handle_unwatch_thread(
        self,
        body: dict[str, Any] | None = None,
        *,
        qs: dict[str, list[str]] | None = None,
    ) -> tuple[int, dict[str, Any]]:
        """DELETE /pc/api/chat/watch-thread — cancel watched thread(s) and purge queued wakes."""
        body_dict = body if isinstance(body, dict) else {}
        qs_dict = qs if isinstance(qs, dict) else {}

        raw_batch = body_dict.get("thread_ids") if body_dict.get("thread_ids") is not None else body_dict.get("threadIds")
        if raw_batch is not None:
            if not isinstance(raw_batch, list) or not raw_batch:
                return 400, {"error": "thread_ids must be a non-empty list"}
            tids: list[str] = []
            seen: set[str] = set()
            for item in raw_batch:
                if not isinstance(item, str) or not item.strip() or len(item.strip()) > 200 or any(ch.isspace() for ch in item.strip()):
                    return 400, {"error": "invalid thread_id in thread_ids"}
                t = item.strip()
                if t not in seen:
                    seen.add(t)
                    tids.append(t)
            tid_set = set(tids)
            removed_watcher = set(
                self._event_watcher.unregister_external_watches(tids)
                if self._event_watcher is not None
                else []
            )
            removed_store = set(self.delivery_store.pop_external_watches(tids).keys())
            unwatched_set = removed_watcher | removed_store

            purged_by_tid: dict[str, int] = {t: 0 for t in tids}
            total_purged = 0
            still_running = False
            with self._lock:
                if self._queue:
                    kept: collections.deque[dict[str, Any]] = collections.deque()
                    for j in self._queue:
                        wt = j.get("wake_thread_id")
                        wtids = j.get("wake_thread_ids")
                        matched_tid = wt if wt in tid_set else (
                            next((t for t in wtids if t in tid_set), None)
                            if isinstance(wtids, list)
                            else None
                        )
                        if j.get("origin") == "wake" and matched_tid is not None:
                            purged_by_tid[matched_tid] += 1
                            total_purged += 1
                        else:
                            kept.append(j)
                    if total_purged:
                        self._queue = kept
                        self._in_flight = max(0, self._in_flight - total_purged)
                still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
            if total_purged and not still_running:
                self._emit(
                    "state",
                    {
                        "running": False,
                        "engine": self._current_engine(),
                        "queued_ids": [],
                        "ts": int(self.clock()),
                    },
                )
            return 200, {
                "ok": True,
                "results": [
                    {
                        "ok": True,
                        "thread_id": t,
                        "unwatched": t in unwatched_set,
                        "purged_wakes": purged_by_tid[t],
                    }
                    for t in tids
                ],
                "unwatched_count": len(unwatched_set),
                "purged_wakes": total_purged,
            }

        raw_tid = body_dict.get("thread_id") if body_dict.get("thread_id") is not None else body_dict.get("threadId")
        if raw_tid is None:
            q_vals = qs_dict.get("thread_id") or qs_dict.get("threadId") or []
            raw_tid = q_vals[0] if q_vals else None
        if not isinstance(raw_tid, str) or not raw_tid.strip() or len(raw_tid.strip()) > 200:
            return 400, {"error": "thread_id is required"}
        tid = raw_tid.strip()
        if any(ch.isspace() for ch in tid):
            return 400, {"error": "invalid thread_id"}

        removed_watcher = (
            self._event_watcher.unregister_external_watch(tid)
            if self._event_watcher is not None
            else False
        )
        removed_store = self.delivery_store.pop_external_watch(tid) is not None
        unwatched = removed_watcher or removed_store

        purged_wakes = 0
        still_running = False
        with self._lock:
            if self._queue:
                kept: collections.deque[dict[str, Any]] = collections.deque()
                for j in self._queue:
                    wtids = j.get("wake_thread_ids")
                    matches_tid = j.get("wake_thread_id") == tid or (isinstance(wtids, list) and tid in wtids)
                    if j.get("origin") == "wake" and matches_tid:
                        purged_wakes += 1
                    else:
                        kept.append(j)
                if purged_wakes:
                    self._queue = kept
                    self._in_flight = max(0, self._in_flight - purged_wakes)
            still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()

        if purged_wakes and not still_running:
            self._emit(
                "state",
                {
                    "running": False,
                    "engine": self._current_engine(),
                    "queued_ids": [],
                    "ts": int(self.clock()),
                },
            )

        return 200, {
            "ok": True,
            "thread_id": tid,
            "unwatched": unwatched,
            "purged_wakes": purged_wakes,
        }

    def handle_list_watched_threads(self) -> tuple[int, dict[str, Any]]:
        if self._event_watcher is not None:
            watches = self._event_watcher.list_external_watches()
            watcher_diag = self._event_watcher.diagnostics()
        else:
            raw_store = self.delivery_store.get_external_watches()
            watches = {
                k: {mk: mv for mk, mv in v.items() if not mk.startswith("_")}
                for k, v in raw_store.items()
            }
            watcher_diag = {"started": False, "watched_external_count": len(watches)}
        with self._lock:
            queued_wakes = sum(1 for j in self._queue if j.get("origin") == "wake")
            dedup_cache_size = len(self._seen_wake_ids)
        return 200, {
            "ok": True,
            "watches": watches,
            "diagnostics": {
                **watcher_diag,
                "queued_wakes": queued_wakes,
                "dedup_cache_size": dedup_cache_size,
                "t3_oauth": t3_oauth_status(),
            },
            "ts": int(self.clock()),
        }
