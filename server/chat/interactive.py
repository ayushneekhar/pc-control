"""Interactive T3 features: pending questions/secrets, thread peek, and T3 queue controls."""

from __future__ import annotations

import json
import sys
import threading
import time
from typing import Any

from t3client import get_shared_client
from t3rpc import T3RpcError

from .activity import (
    _extract_epoch_seconds,
    _is_not_running_steer_error,
    _is_thread_missing_error,
)
from .captain import dispatch, family_inputs, visible_item
from .constants import MAX_TEXT_LEN, VALID_ENGINES
from .media import _clip, _prepend_job_context, _public_message
from .pending import (
    _SECRET_ITEM_PREFIX,
    _build_secret_answer,
    _extract_pending_background_tasks,
    _latest_activity_step,
    _pending_inputs_sig,
    _pending_secret_items,
    _question_input,
    _secret_input_from_item,
)
from .state import _filter_user_queued_items

class ChatInteractiveMixin:
    """Mixin for pending input cards (questions/secrets), thread peek, and queue actions."""

    def _resolve_t3_context(
        self,
        *,
        thread_id: str | None = None,
        engine: str | None = None,
    ) -> tuple[Any, str | None, str]:
        """Resolve `(t3_client, thread_id, engine)` for T3 MCP inspection/control endpoints."""
        eng = (
            engine.strip().lower()
            if isinstance(engine, str) and engine.strip().lower() in VALID_ENGINES
            else self._current_engine()
        )
        primary = self._adapter_for(eng)
        client = getattr(primary, "client", None)
        if client is None:
            for cand_adapter in (self.claude_adapter, self.gemini_adapter, self.kiro_adapter, self.codex_adapter):
                if cand_adapter is not primary:
                    c = getattr(cand_adapter, "client", None)
                    if c is not None:
                        client = c
                        break
        if client is None:
            client = get_shared_client()

        tid = thread_id.strip() if isinstance(thread_id, str) and thread_id.strip() else None
        if not tid:
            with self._lock:
                if self._active_job is not None and self._active_job.get("engine") == eng:
                    jt = self._active_job.get("t3_thread_id")
                    if isinstance(jt, str) and jt.strip():
                        tid = jt.strip()
        if not tid and primary is not None and hasattr(primary, "active_thread_id"):
            try:
                cand = primary.active_thread_id()
                if isinstance(cand, str) and cand.strip():
                    tid = cand.strip()
            except Exception:
                tid = None
        return client, tid, eng

    def handle_t3_thread_peek(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/chat/t3-thread?threadId=<id> — live T3 thread status & recent messages peek."""
        raw_tid = ((qs.get("threadId") or qs.get("thread_id") or [""])[0] or "").strip()
        if not raw_tid or len(raw_tid) > 400:
            return 400, {"error": "threadId is required"}

        captain = self.captains.active(raw_tid)
        client, _, _ = self._resolve_t3_context(thread_id=raw_tid)
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}
        try:
            res = client.call_tool(
                "t3_thread_read",
                {
                    "threadId": raw_tid,
                    "view": "activity" if captain else "messages",
                    "limit": 12,
                    "maxCharsPerItem": 4000,
                },
            )
        except Exception as exc:
            if _is_thread_missing_error(exc):
                return 404, {"error": "T3 thread not found", "threadId": raw_tid}
            return 502, {"error": _clip(str(exc) or "Failed to read T3 thread", 240)}

        res = res if isinstance(res, dict) else {}
        thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
        recent_runs = res.get("recentRuns") if isinstance(res.get("recentRuns"), list) else []
        raw_items = res.get("items") if isinstance(res.get("items"), list) else []

        title = str(thread_obj.get("title") or res.get("title") or "").strip()
        raw_status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
        active_run_id = thread_obj.get("activeRunId") or res.get("activeRunId")

        latest_run = recent_runs[-1] if recent_runs and isinstance(recent_runs[-1], dict) else {}
        latest_run_status = str(latest_run.get("status") or "").strip().lower()

        messages: list[dict[str, Any]] = []
        for idx, item in enumerate(raw_items):
            if not isinstance(item, dict):
                continue
            if captain:
                item = visible_item(item)
                if item is None:
                    continue
            itype = str(item.get("type") or "").strip().lower()
            if itype not in ("user_message", "assistant_message"):
                continue
            txt = str(item.get("text") or "").strip()
            if not txt:
                continue
            mid = str(item.get("itemId") or item.get("messageId") or f"m-{idx}")
            ts_val = (
                _extract_epoch_seconds(item.get("createdAt"))
                or _extract_epoch_seconds(item.get("timestamp"))
                or 0.0
            )
            messages.append(
                {
                    "id": mid,
                    "role": "user" if itype == "user_message" else "assistant",
                    "text": txt,
                    "createdAt": ts_val,
                }
            )

        last_assistant = next((m["text"] for m in reversed(messages) if m["role"] == "assistant"), "")

        if active_run_id or raw_status in ("running", "starting", "in_progress", "queued", "preparing", "waiting"):
            norm_status = "working"
        elif raw_status in ("failed", "error", "cancelled", "interrupted", "rolled_back") or (
            not raw_status and latest_run_status in ("failed", "error", "cancelled", "interrupted", "rolled_back")
        ):
            norm_status = "failed"
        elif raw_status == "completed" or latest_run_status == "completed" or bool(last_assistant):
            norm_status = "completed"
        else:
            norm_status = "idle"

        model_sel = thread_obj.get("modelSelection") if isinstance(thread_obj.get("modelSelection"), dict) else {}
        model_val = (
            model_sel.get("model")
            or thread_obj.get("model")
            or latest_run.get("model")
            or res.get("model")
        )
        provider_val = (
            model_sel.get("provider")
            or model_sel.get("instanceId")
            or thread_obj.get("provider")
            or latest_run.get("provider")
            or res.get("provider")
        )

        elapsed_ms: int | None = None
        for k in ("elapsedMs", "durationMs"):
            v = latest_run.get(k)
            if isinstance(v, (int, float)) and v >= 0:
                elapsed_ms = int(round(v))
                break
        if elapsed_ms is None:
            r_start = (
                _extract_epoch_seconds(latest_run.get("startedAt"))
                or _extract_epoch_seconds(latest_run.get("createdAt"))
                or _extract_epoch_seconds(thread_obj.get("createdAt"))
            )
            if r_start is not None:
                r_end = (
                    _extract_epoch_seconds(latest_run.get("completedAt"))
                    or _extract_epoch_seconds(latest_run.get("finishedAt"))
                    or (float(self.clock()) if norm_status == "working" else _extract_epoch_seconds(thread_obj.get("updatedAt")))
                )
                if r_end is not None and r_end >= r_start:
                    elapsed_ms = int(round((r_end - r_start) * 1000.0))

        return 200, {
            "ok": True,
            "threadId": raw_tid,
            "title": title,
            "status": norm_status,
            "rawStatus": raw_status or latest_run_status or norm_status,
            "model": str(model_val).strip() if isinstance(model_val, str) and model_val.strip() else None,
            "provider": str(provider_val).strip() if isinstance(provider_val, str) and provider_val.strip() else None,
            "elapsedMs": elapsed_ms,
            "runCount": len(recent_runs),
            "lastAssistantMessage": _clip(last_assistant, 2000) if last_assistant else "",
            "messages": messages[-8:],
            "ts": int(self.clock()),
        }

    def _start_pending_input_poller(self) -> None:
        with self._lock:
            if self._stop:
                return
            if self._pending_poll_thread is not None and self._pending_poll_thread.is_alive():
                return
            self._pending_poll_stop.clear()
            self._pending_poll_thread = threading.Thread(
                target=self._pending_input_loop, name="pcapi-pending-input", daemon=True
            )
            self._pending_poll_thread.start()

    def _on_t3_needs_input(
        self,
        thread_id: str,
        event_name: str,
        data: dict[str, Any],
    ) -> None:
        """React immediately to SEP-3415 `thread.needs_input` / `thread.input_resolved` on main chat threads."""
        self._pending_poll_wake.set()
        self._wake_external_tailer()
        try:
            self.scan_pending_inputs(force=True)
        except Exception as exc:
            print(f"chat needs_input scan failed: {type(exc).__name__}", file=sys.stderr, flush=True)
        try:
            self._emit_queue_snapshot()
        except Exception:
            pass

    def _emit_queue_snapshot(self, engine: str | None = None, *, force: bool = False) -> None:
        """Fetch current T3 queued runs and emit a `queue` SSE event when items change."""
        with self._lock:
            if not (self._subscribers or self._seq_subscribers):
                return
        try:
            code, payload = self.handle_get_queue({"engine": [engine]} if engine else {})
            if code == 200 and isinstance(payload, dict):
                items = list(payload.get("items") or [])
                sig = json.dumps(items, sort_keys=True, separators=(",", ":"))
                with self._pending_lock:
                    prev_sig = self._last_queue_sse_sig if self._last_queue_sse_sig is not None else "[]"
                    if not force and sig == prev_sig:
                        return
                    self._last_queue_sse_sig = sig
                self._emit(
                    "queue",
                    {
                        "threadId": payload.get("threadId"),
                        "engine": payload.get("engine"),
                        "items": items,
                        "ts": int(self.clock()),
                    },
                )
        except Exception:
            pass

    def _pending_input_loop(self) -> None:
        """Event-driven pending-input scanner, also tracking native Captain status while chat is open.

        Wakes immediately on `_pending_poll_wake` (from SEP-3415 `thread.needs_input` /
        `thread.input_resolved` / `thread.run_settled` / send / answer). Only keeps a slow
        reconcile timer while a turn is actively running or pending input cards are open.
        """
        while not self._pending_poll_stop.is_set():
            woke = self._pending_poll_wake.is_set()
            self._pending_poll_wake.clear()
            has_inputs = False
            running = False
            interval = 4.0
            try:
                with self._pending_lock:
                    has_inputs = bool(self._pending_inputs)
                running = self.is_running()
                if self.captains.enabled or woke or has_inputs or running or self._tracking_threads():
                    self.scan_pending_inputs(force=True)
                    with self._pending_lock:
                        has_inputs = bool(self._pending_inputs)
                        has_bg = bool(self._pending_bg_tasks)
                    running = self.is_running(include_t3=False) or has_bg
                if has_inputs or running:
                    client, _, _ = self._resolve_t3_context()
                    interval = 20.0 if getattr(client, "supports_multi_event_streams", False) else 4.0
            except Exception as exc:
                print(f"chat pending-input scan failed: {type(exc).__name__}", file=sys.stderr, flush=True)
                has_inputs = False
                running = False
            if self._pending_poll_stop.is_set():
                return
            if self.captains.enabled or self._tracking_threads():
                # MCP milestones carry neither turn items nor thread.tags-updated.
                # Refresh worker activity only during work or while chat is open.
                with self._lock:
                    watching = bool(self._subscribers or self._seq_subscribers)
                if watching or running or has_inputs:
                    self._pending_poll_wake.wait(2.0)
                    continue
            if has_inputs or running:
                # While active/pending, use a slow safety reconcile (main updates come via SEP-3415 events).
                self._pending_poll_wake.wait(interval)
            else:
                # Completely idle: sleep indefinitely with 0 wakeups!
                self._pending_poll_wake.wait()

    def _read_thread_activity(self, client: Any, thread_id: str, limit: int = 4) -> dict[str, Any] | None:
        try:
            res = client.call_tool("t3_thread_read", {"threadId": thread_id, "view": "activity", "limit": limit})
        except Exception:
            return None
        return res if isinstance(res, dict) else None

    def _child_activity(self, client: Any, thread_id: str, *, max_age: float = 3.0) -> dict[str, Any] | None:
        now = time.monotonic()
        with self._pending_lock:
            hit = self._child_cache.get(thread_id)
        if hit is not None and now - hit[0] < max_age:
            return hit[1]
        res = self._read_thread_activity(client, thread_id)
        if res is None:
            return hit[1] if hit is not None else None
        with self._pending_lock:
            self._child_cache[thread_id] = (now, res)
            if len(self._child_cache) > 64:
                oldest = sorted(self._child_cache.items(), key=lambda kv: kv[1][0])[:16]
                for k, _ in oldest:
                    self._child_cache.pop(k, None)
        return res

    def _enrich_background_tasks(self, client: Any, tasks: list[dict[str, Any]]) -> list[dict[str, Any]]:
        """Add `model`, `status`, `latest_step` from each child thread's newest activity (cached ~3s)."""
        out: list[dict[str, Any]] = []
        for idx, task in enumerate(tasks):
            t = dict(task)
            ctid = t.get("thread_id")
            if isinstance(ctid, str) and ctid and idx < 8 and hasattr(client, "call_tool"):
                res = self._child_activity(client, ctid)
                if isinstance(res, dict):
                    th = res.get("thread") if isinstance(res.get("thread"), dict) else {}
                    if not t.get("model") and isinstance(th.get("model"), str) and th["model"].strip():
                        t["model"] = th["model"].strip()
                    st = str(th.get("status") or "").strip().lower()
                    if st:
                        t["status"] = st
                    if int(th.get("pendingRequestCount") or 0) > 0:
                        t["status"] = "needs_input"
                    step = _latest_activity_step(res.get("items"))
                    if step:
                        t["latest_step"] = step
                    if not t.get("link") and isinstance(th.get("link"), str):
                        t["link"] = th["link"]
            out.append(t)
        return out

    def _question_inputs_for(self, client: Any, thread_id: str, read: dict[str, Any], *,
                             title: str | None, is_child: bool) -> list[dict[str, Any]]:
        th = read.get("thread") if isinstance(read.get("thread"), dict) else {}
        ids = th.get("pendingQuestionRequestIds") if isinstance(th.get("pendingQuestionRequestIds"), list) else None
        if ids is None:
            if int(th.get("pendingRequestCount") or 0) <= 0:
                return []
            try:
                listed = client.call_tool("t3_pending_request", {"action": "list", "threadId": thread_id})
            except Exception:
                return []
            ids = listed.get("requestIds") if isinstance(listed, dict) else None
        out: list[dict[str, Any]] = []
        for rid in (ids or [])[:6]:
            if not isinstance(rid, str) or not rid.strip():
                continue
            key = (thread_id, rid)
            with self._pending_lock:
                cached = self._question_cache.get(key, False)
            if cached is False:
                try:
                    detail = client.call_tool(
                        "t3_pending_request", {"action": "read", "threadId": thread_id, "requestId": rid}
                    )
                except Exception:
                    continue
                cached = _question_input(
                    detail if isinstance(detail, dict) else {}, thread_id, rid,
                    thread_title=title, is_child=is_child,
                )
                with self._pending_lock:
                    if len(self._question_cache) > 200:
                        self._question_cache.clear()
                    self._question_cache[key] = cached
            if cached:
                out.append(dict(cached))
        return out

    def _secret_inputs_for(self, thread_id: str, read: dict[str, Any], *, title: str | None,
                           is_child: bool) -> list[dict[str, Any]]:
        th = read.get("thread") if isinstance(read.get("thread"), dict) else {}
        items = read.get("items") if isinstance(read.get("items"), list) else []
        hinted = [
            it for it in items
            if isinstance(it, dict)
            and (it.get("type") == "secret_request" or str(it.get("itemId") or "").startswith(_SECRET_ITEM_PREFIX))
            and str(it.get("status") or "") == "waiting"
        ]
        maybe_blocked = bool(th.get("activeRunId")) and str(th.get("status") or "").lower() == "waiting"
        if not hinted and not maybe_blocked:
            with self._pending_lock:
                self._projection_cache.pop(thread_id, None)
            return []
        now = time.monotonic()
        with self._pending_lock:
            hit = self._projection_cache.get(thread_id)
        pending: list[dict[str, Any]] | None = None
        if hit is not None and now - hit[0] < 5.0:
            pending = hit[1]
        else:
            try:
                proj = self.native_client_factory().get_thread_projection(thread_id)
                pending = _pending_secret_items(proj)
                with self._pending_lock:
                    self._projection_cache[thread_id] = (now, pending)
                    if len(self._projection_cache) > 64:
                        oldest = sorted(self._projection_cache.items(), key=lambda kv: kv[1][0])[:16]
                        for k, _ in oldest:
                            self._projection_cache.pop(k, None)
            except Exception as exc:
                print(f"chat secret-request lookup failed: {type(exc).__name__}", file=sys.stderr, flush=True)
                pending = None
        if pending is None:
            # Native API unavailable: show the card from the activity summary (single masked field).
            pending = hinted
        out = []
        for it in pending:
            entry = _secret_input_from_item(it, thread_id, thread_title=title, is_child=is_child)
            if entry is not None:
                out.append(entry)
        return out

    def scan_pending_inputs(
        self, engine: str | None = None, *, force: bool = False, require_fresh: bool = False,
    ) -> dict[str, Any]:
        """Discover pending T3 questions and secret prompts for the active chat thread and its child agents."""
        if self.captains.enabled and engine in (None, self._current_engine()):
            current = self._current_engine()
            self.captains.configure(current, self._adapter_for(current), True, ensure=True)
            if self._event_watcher:
                self._event_watcher.refresh_threads()
        client, tid, eng = self._resolve_t3_context(engine=engine)
        now = time.monotonic()
        with self._pending_lock:
            if (
                not force
                and tid == self._pending_inputs_tid
                and now - self._pending_checked_at < self._pending_scan_ttl
            ):
                return {
                    "threadId": tid,
                    "engine": eng,
                    "pendingInputs": [dict(x) for x in self._pending_inputs],
                    "backgroundTasks": [dict(x) for x in self._pending_bg_tasks],
                }
        inputs: list[dict[str, Any]] = []
        bg_tasks: list[dict[str, Any]] = []
        rows = []
        scan_ok = True
        if tid and self.captains.active(tid):
            native = self.native_client_factory()
            try:
                rows = native.call_rpc("orchestration.getThreadFamily", {"threadId": tid})["threads"]
                parent = next(row for row in rows if row["id"] == tid)
                status = (parent.get("captain") or {}).get("status")
                if self.captains.set_status(tid, status):
                    self.emit_state_change(eng)
                if parent.get("activeRunId") and not self.is_running(include_t3=False):
                    self._probe_t3_thread_busy(eng, force=True, emit_on_change=True)
                    self._wake_external_tailer()
                bg_tasks = _extract_pending_background_tasks(parent.get("pendingBackgroundTasks") or [])
                inputs = family_inputs(native, tid, rows)
            except Exception as exc:
                if require_fresh:
                    raise
                scan_ok = False
                # Retain open cards across a transient reconnect.
                print(f"chat captain scan failed: {type(exc).__name__}", file=sys.stderr, flush=True)
                with self._pending_lock:
                    if self._pending_inputs_tid == tid:
                        inputs = list(self._pending_inputs)
                        bg_tasks = list(self._pending_bg_tasks)
        elif tid and hasattr(client, "call_tool"):
            read = self._read_thread_activity(client, tid)
            if read is not None:
                read = self._drop_orphaned_background_tasks(client, tid, read)
                th = read.get("thread") if isinstance(read.get("thread"), dict) else {}
                ptitle = str(th.get("title") or "").strip() or None
                inputs.extend(self._question_inputs_for(client, tid, read, title=ptitle, is_child=False))
                inputs.extend(self._secret_inputs_for(tid, read, title=ptitle, is_child=False))
                raw_bg = th.get("pendingBackgroundTasks") if isinstance(th.get("pendingBackgroundTasks"), list) else []
                bg_tasks = self._enrich_background_tasks(client, _extract_pending_background_tasks(raw_bg))
                if not bg_tasks:
                    with self._lock:
                        bg_tasks = [dict(t) for t in self._held_background.get(eng) or []]
                for task in bg_tasks:
                    ctid = task.get("thread_id")
                    if not isinstance(ctid, str) or not ctid:
                        continue
                    cread = self._child_activity(client, ctid)
                    if cread is None:
                        continue
                    ctitle = task.get("title") or None
                    inputs.extend(self._question_inputs_for(client, ctid, cread, title=ctitle, is_child=True))
                    inputs.extend(self._secret_inputs_for(ctid, cread, title=ctitle, is_child=True))
        with self._pending_lock:
            old_sig = _pending_inputs_sig(self._pending_inputs)
            old_bg = [(t.get("task_id"), t.get("status"), t.get("latest_step"), t.get("model")) for t in self._pending_bg_tasks]
            prev_ids = set(old_sig)
            self._pending_inputs = inputs
            self._pending_inputs_tid = tid
            self._pending_bg_tasks = bg_tasks
            self._pending_checked_at = time.monotonic()
            new_sig = _pending_inputs_sig(inputs)
            new_bg = [(t.get("task_id"), t.get("status"), t.get("latest_step"), t.get("model")) for t in bg_tasks]
            fresh = [i for i in inputs if i["id"] not in prev_ids and i["id"] not in self._pending_notified]
            for i in fresh:
                self._pending_notified[i["id"]] = time.time()
            while len(self._pending_notified) > 200:
                self._pending_notified.popitem(last=False)
        if old_sig != new_sig or old_bg != new_bg:
            self._emit(
                "pending_inputs",
                {
                    "threadId": tid,
                    "engine": eng,
                    "pendingInputs": [dict(x) for x in inputs],
                    "backgroundTasks": [dict(x) for x in bg_tasks],
                    "ts": int(self.clock()),
                },
            )
        if scan_ok and eng == self._current_engine():
            self._refresh_threads(client, tid, rows, bg_tasks, inputs)
        for item in fresh:
            self._push_pending_input(item)
        return {
            "threadId": tid,
            "engine": eng,
            "pendingInputs": [dict(x) for x in inputs],
            "backgroundTasks": [dict(x) for x in bg_tasks],
        }

    def _push_pending_input(self, item: dict[str, Any]) -> None:
        if self.notify is None:
            return
        who = f" · {item['threadTitle']}" if item.get("isChild") and item.get("threadTitle") else ""
        if item.get("kind") == "secret":
            title = f"🔒 Agent needs {item.get('label') or 'a secret'}{who}"
            body = item.get("reason") or "Open PC Control to enter it securely."
        else:
            qs = item.get("questions") or [{}]
            title = (f"Approval needed{who}" if item.get("nativeRequest") == "approval_request"
                     else f"Agent asked a question{who}")
            body = str(qs[0].get("question") or "Open PC Control to answer.")
        extra: dict[str, str] = {
            "chat_event": "pending_input",
            "chat_pending_kind": str(item.get("kind") or "question"),
        }
        req_id = str(item.get("requestId") or "").strip()
        if req_id:
            extra["chat_request_id"] = req_id
        tid = str(item.get("threadId") or "").strip()
        if tid:
            extra["chat_thread_id"] = tid
        try:
            self._send_notify("chat", _clip(title, 120), _clip(body, 400), extra=extra)
        except Exception as exc:
            print(f"chat pending-input notify failed: {type(exc).__name__}", file=sys.stderr, flush=True)

    def handle_get_pending_inputs(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/chat/pending-input — question & secret cards + live background agents."""
        force = ((qs.get("refresh") or [""])[0] or "").strip().lower() in ("1", "true", "yes")
        res = self.scan_pending_inputs(force=force)
        return 200, {"ok": True, **res, "ts": int(self.clock())}

    def _find_pending_input(self, kind: str, thread_id: str, request_id: str) -> dict[str, Any] | None:
        key = f"{kind}:{thread_id}:{request_id}"
        for attempt in range(2):
            with self._pending_lock:
                for item in self._pending_inputs:
                    if item.get("id") == key:
                        return dict(item)
            if attempt == 0:
                with self._pending_lock:
                    self._projection_cache.pop(thread_id, None)
                self.scan_pending_inputs(force=True)
        return None

    def handle_answer_pending_input(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/pending-input/answer — answer a question or a secret card.

        Secret values go straight to T3's `secrets.answerRequest`; they are never logged,
        stored, emitted over SSE, or echoed in the response.
        """
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}
        kind = str(body.get("kind") or "").strip().lower()
        if kind not in ("question", "secret"):
            return 400, {"error": "kind must be question or secret"}
        thread_id = body.get("threadId")
        request_id = body.get("requestId")
        if not isinstance(thread_id, str) or not thread_id.strip() or len(thread_id) > 600:
            return 400, {"error": "threadId is required"}
        if not isinstance(request_id, str) or not request_id.strip() or len(request_id) > 800:
            return 400, {"error": "requestId is required"}
        thread_id, request_id = thread_id.strip(), request_id.strip()
        entry = self._find_pending_input(kind, thread_id, request_id)
        if entry is None:
            return 410, {"error": "This request is no longer pending", "reason": "not_pending"}

        if kind == "question":
            answers = body.get("answers")
            if not isinstance(answers, dict) or not answers:
                return 400, {"error": "answers must be a non-empty object"}
            clean: dict[str, Any] = {}
            for k, v in answers.items():
                if isinstance(v, str):
                    clean[str(k)] = v
                elif isinstance(v, list) and all(isinstance(x, str) for x in v):
                    clean[str(k)] = list(v)
                else:
                    return 400, {"error": "each answer must be a string or a list of strings"}
            try:
                if entry.get("nativeRequest"):
                    if entry["nativeRequest"] == "approval_request":
                        if set(clean) != {"decision"} or clean["decision"] not in ("accept", "decline"):
                            return 400, {"error": "Choose Approve once or Deny"}
                        fields = {"decision": clean["decision"]}
                    else:
                        fields = {"answers": clean}
                    dispatch(self.native_client_factory(), thread_id, "runtime-request.respond",
                             requestId=request_id, **fields)
                else:
                    client, _, _ = self._resolve_t3_context(thread_id=thread_id)
                    client.call_tool(
                        "t3_pending_request",
                        {"action": "respond", "threadId": thread_id, "requestId": request_id, "answers": clean},
                    )
            except Exception as exc:
                return 502, {"error": _clip(str(exc) or "Failed to answer the question", 240)}
            result = {"ok": True, "kind": "question", "threadId": thread_id, "requestId": request_id}
        else:
            try:
                answer = _build_secret_answer(entry, body)
            except ValueError as exc:
                return 400, {"error": str(exc)}
            try:
                self.native_client_factory().answer_secret_request(thread_id, request_id, answer)
            except T3RpcError as exc:
                reason = exc.reason or "failed"
                code = 410 if reason in ("not_found", "already_answered", "agent_stopped") else 502
                return code, {"error": f"T3 rejected the answer: {reason}", "reason": reason}
            except Exception as exc:
                return 502, {"error": f"T3 secret answer failed: {type(exc).__name__}"}
            finally:
                answer = None  # drop the only reference to the values
            result = {
                "ok": True,
                "kind": "secret",
                "threadId": thread_id,
                "requestId": request_id,
                "action": "decline" if str(body.get("action") or "").lower() == "decline" else "save",
            }

        with self._pending_lock:
            self._projection_cache.pop(thread_id, None)
            self._child_cache.pop(thread_id, None)
            self._question_cache.pop((thread_id, request_id), None)
            self._pending_inputs = [i for i in self._pending_inputs if i.get("id") != entry["id"]]
            remaining = [dict(x) for x in self._pending_inputs]
            bg = [dict(x) for x in self._pending_bg_tasks]
            pending_tid = self._pending_inputs_tid
        self._emit(
            "pending_inputs",
            {"threadId": pending_tid, "pendingInputs": remaining, "backgroundTasks": bg,
             "ts": int(self.clock())},
        )
        self._pending_poll_wake.set()
        return 200, {**result, "pendingInputs": remaining, "ts": int(self.clock())}

    def handle_get_pending_requests(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/chat/pending-requests — list + read pending interactive user questions in T3."""
        req_tid = ((qs.get("threadId") or qs.get("thread_id") or [""])[0] or "").strip() or None
        req_eng = ((qs.get("engine") or [""])[0] or "").strip() or None
        client, tid, eng = self._resolve_t3_context(thread_id=req_tid, engine=req_eng)
        if not tid:
            return 200, {"ok": True, "threadId": None, "engine": eng, "requests": [], "ts": int(self.clock())}
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        try:
            listed = client.call_tool("t3_pending_request", {"action": "list", "threadId": tid})
        except Exception as exc:
            if _is_thread_missing_error(exc):
                return 200, {"ok": True, "threadId": tid, "engine": eng, "requests": [], "ts": int(self.clock())}
            return 502, {"error": _clip(str(exc) or "Failed to list pending requests", 240)}

        listed = listed if isinstance(listed, dict) else {}
        raw_list = (
            listed.get("requests")
            or listed.get("requestIds")
            or listed.get("items")
            or listed.get("pendingRequests")
            or []
        )
        detailed: list[dict[str, Any]] = []
        if isinstance(raw_list, list):
            for entry in raw_list[:10]:
                rid = (
                    entry.strip()
                    if isinstance(entry, str) and entry.strip()
                    else str(entry.get("requestId") or entry.get("id") or "").strip()
                    if isinstance(entry, dict)
                    else ""
                )
                if not rid:
                    continue
                if isinstance(entry, dict) and entry.get("questions"):
                    detailed.append(entry)
                    continue
                try:
                    detail = client.call_tool(
                        "t3_pending_request",
                        {"action": "read", "threadId": tid, "requestId": rid},
                    )
                    if isinstance(detail, dict):
                        item_out = dict(detail)
                        item_out.setdefault("requestId", rid)
                        detailed.append(item_out)
                except Exception:
                    detailed.append({"requestId": rid})

        return 200, {
            "ok": True,
            "threadId": tid,
            "engine": eng,
            "requests": detailed,
            "ts": int(self.clock()),
        }

    def handle_respond_pending_request(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/pending-requests/respond — answer a pending T3 user question."""
        raw_rid = body.get("requestId") or body.get("request_id")
        if not isinstance(raw_rid, str) or not raw_rid.strip():
            return 400, {"error": "requestId is required"}
        answers = body.get("answers")
        if not isinstance(answers, dict):
            return 400, {"error": "answers must be an object"}
        req_tid = body.get("threadId") or body.get("thread_id")
        req_eng = body.get("engine")
        client, tid, eng = self._resolve_t3_context(
            thread_id=req_tid if isinstance(req_tid, str) else None,
            engine=req_eng if isinstance(req_eng, str) else None,
        )
        if not tid:
            return 404, {"error": "No active T3 thread"}
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        try:
            res = client.call_tool(
                "t3_pending_request",
                {
                    "action": "respond",
                    "threadId": tid,
                    "requestId": raw_rid.strip(),
                    "answers": answers,
                },
            )
        except Exception as exc:
            return 502, {"error": _clip(str(exc) or "Failed to respond to pending request", 240)}

        with self._pending_lock:
            self._question_cache.pop((tid, raw_rid.strip()), None)
        self._pending_poll_wake.set()
        return 200, {
            "ok": True,
            "threadId": tid,
            "engine": eng,
            "requestId": raw_rid.strip(),
            "result": res if isinstance(res, dict) else {},
            "ts": int(self.clock()),
        }

    def handle_get_queue(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/chat/queue — inspect T3 queued messages for the active thread."""
        req_tid = ((qs.get("threadId") or qs.get("thread_id") or [""])[0] or "").strip() or None
        req_eng = ((qs.get("engine") or [""])[0] or "").strip() or None
        client, tid, eng = self._resolve_t3_context(thread_id=req_tid, engine=req_eng)
        if not tid:
            return 200, {"ok": True, "threadId": None, "engine": eng, "items": [], "ts": int(self.clock())}
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        try:
            res = client.call_tool("t3_queue", {"action": "list", "threadId": tid})
        except Exception as exc:
            if _is_thread_missing_error(exc):
                return 200, {"ok": True, "threadId": tid, "engine": eng, "items": [], "ts": int(self.clock())}
            return 502, {"error": _clip(str(exc) or "Failed to list T3 queue", 240)}

        res = res if isinstance(res, dict) else {}
        raw_items = res.get("items") or res.get("queuedRuns") or res.get("queue") or []
        items = _filter_user_queued_items(raw_items)
        with self._pending_lock:
            self._last_queue_items = [dict(x) if isinstance(x, dict) else x for x in items]
        return 200, {
            "ok": True,
            "threadId": tid,
            "engine": eng,
            "items": items,
            "ts": int(self.clock()),
        }

    def handle_queue_action(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/queue/action — edit, cancel, or promote_to_steer a queued T3 run."""
        action = str(body.get("action") or "").strip().lower()
        if action not in ("edit", "cancel", "promote_to_steer"):
            return 400, {"error": "action must be edit, cancel, or promote_to_steer"}
        raw_qid = body.get("queuedRunId") or body.get("queued_run_id")
        if not isinstance(raw_qid, str) or not raw_qid.strip():
            return 400, {"error": "queuedRunId is required"}

        req_tid = body.get("threadId") or body.get("thread_id")
        req_eng = body.get("engine")
        client, tid, eng = self._resolve_t3_context(
            thread_id=req_tid if isinstance(req_tid, str) else None,
            engine=req_eng if isinstance(req_eng, str) else None,
        )
        if not tid:
            return 404, {"error": "No active T3 thread"}
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        qrid = raw_qid.strip()
        call_args: dict[str, Any] = {
            "action": action,
            "threadId": tid,
            "queuedRunId": qrid,
        }
        matched_active_job: dict[str, Any] | None = None
        matched_user_id: str | None = None
        active_target_run_id: str | None = None
        with self._lock:
            if (
                self._active_job is not None
                and self._active_job.get("t3_queued_run_id") == qrid
                and (not self._active_job.get("t3_thread_id") or self._active_job.get("t3_thread_id") == tid)
            ):
                matched_active_job = self._active_job
                uid = matched_active_job.get("user_id")
                matched_user_id = str(uid) if isinstance(uid, str) and uid.strip() else None
                cand_active = matched_active_job.get("t3_active_run_id")
                if isinstance(cand_active, str) and cand_active.strip() and cand_active.strip() != qrid:
                    active_target_run_id = cand_active.strip()

        edited_clean_text: str | None = None
        edited_jobs: list[dict[str, Any]] | None = None
        if action == "edit":
            denied = self._check_chat_rbac()
            if denied is not None:
                return denied
            raw_text = body.get("text")
            if raw_text is None:
                clean_edit = ""
            elif isinstance(raw_text, str):
                clean_edit = raw_text.strip()
            else:
                return 400, {"error": "text must be a string"}
            if len(clean_edit) > MAX_TEXT_LEN:
                return 400, {"error": f"text exceeds {MAX_TEXT_LEN} characters"}
            if "job_attachments" in body:
                raw_edit_jobs = body.get("job_attachments")
            elif matched_user_id:
                existing_u = self.store.get_by_id(matched_user_id)
                raw_edit_jobs = existing_u.get("job_attachments") if isinstance(existing_u, dict) else None
            else:
                raw_edit_jobs = None
            j_code, j_err, resolved_edit_jobs, edit_job_blocks = self._parse_and_resolve_job_attachments(raw_edit_jobs)
            if j_code is not None and j_err is not None:
                return j_code, j_err
            if not clean_edit and not resolved_edit_jobs:
                return 400, {"error": "text is required for edit"}
            edited_clean_text = clean_edit
            edited_jobs = resolved_edit_jobs if ("job_attachments" in body or resolved_edit_jobs) else None
            call_args["text"] = _prepend_job_context(edit_job_blocks, clean_edit)
        elif action == "promote_to_steer":
            raw_target = body.get("targetRunId") or body.get("target_run_id")
            resolved_target = (
                raw_target.strip()
                if isinstance(raw_target, str) and raw_target.strip()
                else active_target_run_id
            )
            if not resolved_target:
                try:
                    head = client.call_tool(
                        "t3_thread_read",
                        {"threadId": tid, "view": "activity", "limit": 1},
                    )
                    head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
                    cand = head_thread.get("activeRunId") or head_thread.get("latestRunId")
                    if isinstance(cand, str) and cand.strip() and cand.strip() != qrid:
                        resolved_target = cand.strip()
                except Exception:
                    pass
            if resolved_target:
                call_args["targetRunId"] = resolved_target

        queue_op_ev: threading.Event | None = None
        if matched_active_job is not None and action in ("promote_to_steer", "cancel"):
            queue_op_ev = threading.Event()
            with self._lock:
                if (matched_user_id and matched_user_id in self._steering_ids) or (
                    self._active_job is matched_active_job
                    and isinstance(matched_active_job.get("t3_queue_op_event"), threading.Event)
                ):
                    return 409, {"error": "Queue operation already in progress"}
                if self._active_job is matched_active_job:
                    matched_active_job["t3_queue_op_event"] = queue_op_ev

        res_dict: dict[str, Any] = {}
        pub_user: dict[str, Any] | None = None
        still_running: bool | None = None
        emit_steer_payload: dict[str, Any] | None = None
        emit_cancel_state: tuple[str | None, list[str], bool] | None = None
        try:
            try:
                res = client.call_tool("t3_queue", call_args)
            except Exception as exc:
                if action == "promote_to_steer" and matched_active_job is not None and _is_not_running_steer_error(exc):
                    updated_msg: dict[str, Any] | None = None
                    with self._lock:
                        if self._active_job is matched_active_job:
                            matched_active_job["t3_queued_run_id"] = None
                    if matched_user_id:
                        updated_msg = self.store.reposition_to_end(
                            matched_user_id,
                            created_at=float(self.clock()),
                            queued=False,
                        )
                    with self._lock:
                        still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                    pub = _public_message(updated_msg) if updated_msg is not None else None
                    if pub is not None:
                        self._emit(
                            "message",
                            {
                                "message": pub,
                                "running": still_running,
                                "engine": eng,
                                "ts": int(self.clock()),
                            },
                        )
                    return 200, {
                        "ok": True,
                        "action": action,
                        "status": "already_running",
                        "threadId": tid,
                        "engine": eng,
                        "queuedRunId": qrid,
                        **({"user_message": pub} if pub is not None else {}),
                        "running": still_running,
                        "result": {},
                        "ts": int(self.clock()),
                    }
                return 502, {"error": _clip(str(exc) or f"Failed to {action} queued run", 240)}

            res_dict = res if isinstance(res, dict) else {}
            if action == "promote_to_steer" and matched_active_job is not None:
                promoted_target = (
                    str(
                        res_dict.get("targetRunId")
                        or res_dict.get("runId")
                        or call_args.get("targetRunId")
                        or ""
                    ).strip()
                    or None
                )
                removed_pending_id: str | None = None
                updated_msg = None
                with self._lock:
                    if self._active_job is matched_active_job:
                        matched_active_job["t3_queued_run_id"] = None
                        if promoted_target:
                            matched_active_job["t3_promoted_target_run_id"] = promoted_target
                        ext_since = matched_active_job.get("t3_external_busy_since")
                        if (
                            self._active_progress is not None
                            and isinstance(ext_since, (int, float))
                            and float(ext_since) > 0.0
                        ):
                            cur_started = self._active_progress.get("started")
                            if not isinstance(cur_started, (int, float)) or float(ext_since) < float(cur_started):
                                self._active_progress["started"] = float(ext_since)
                if matched_user_id:
                    updated_msg = self.store.reposition_to_end(
                        matched_user_id,
                        created_at=float(self.clock()),
                        queued=False,
                        steered=True,
                    )
                    removed_pending_id = self.store.remove_pending_assistant_for(matched_user_id)
                with self._lock:
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                if updated_msg is not None:
                    pub_user = _public_message(updated_msg)
                    emit_steer_payload = {
                        "message": pub_user,
                        "running": still_running,
                        "engine": eng,
                        "steered": True,
                        **({"removed_message_id": removed_pending_id} if removed_pending_id else {}),
                        "ts": int(self.clock()),
                    }
            elif action == "edit" and matched_user_id and edited_clean_text is not None:
                update_fields: dict[str, Any] = {"text": edited_clean_text}
                if edited_jobs is not None:
                    update_fields["job_attachments"] = edited_jobs
                updated_edit = self.store.update(matched_user_id, **update_fields)
                with self._lock:
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                if updated_edit is not None:
                    pub_user = _public_message(updated_edit)
                    emit_steer_payload = {
                        "message": pub_user,
                        "running": still_running,
                        "engine": eng,
                        "ts": int(self.clock()),
                    }
            elif action == "cancel" and matched_active_job is not None:
                self.delivery_store.clear_submitted(tid, qrid)
                with self._lock:
                    matched_active_job["cancelled"] = True
                    matched_active_job["stopped"] = True
                    matched_active_job["t3_queued_run_id"] = None
                if matched_user_id:
                    self.store.delete_message(matched_user_id, include_pending=True, remove_uploads=self._remove_uploads)
                self.run_coordinator.wake_thread(tid)
                with self._lock:
                    queued_ids = self._queued_message_ids_locked()
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                emit_cancel_state = (matched_user_id, queued_ids, bool(still_running))
        finally:
            if queue_op_ev is not None and matched_active_job is not None:
                with self._lock:
                    if matched_active_job.get("t3_queue_op_event") is queue_op_ev:
                        matched_active_job.pop("t3_queue_op_event", None)
                queue_op_ev.set()

        if emit_steer_payload is not None:
            self._emit("message", emit_steer_payload)
        if emit_cancel_state is not None:
            del_uid, queued_ids, sr_val = emit_cancel_state
            now_ts = int(self.clock())
            if del_uid:
                self._emit_deletion(del_uid)
            self._emit(
                "state",
                {
                    "running": sr_val,
                    "engine": eng,
                    "queued_ids": queued_ids,
                    "ts": now_ts,
                },
            )

        self._emit_queue_snapshot(engine=eng, force=True)
        return 200, {
            "ok": True,
            "action": action,
            "threadId": tid,
            "engine": eng,
            "queuedRunId": qrid,
            **({"user_message": pub_user} if pub_user is not None else {}),
            **({"running": still_running} if still_running is not None else {}),
            "result": res_dict,
            "ts": int(self.clock()),
        }
