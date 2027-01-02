"""Phone-visible T3 workers and watches, independent of the main turn's busy flag."""

from __future__ import annotations

import threading
from collections import deque
from typing import Any

from .activity import _extract_epoch_seconds
from .captain import dispatch, family_workers
from .pending import _is_watched_t3_thread_active, _latest_activity_step

_MAX_THREADS = 20
_RECENT_LIMIT = 8
_RETENTION = 6 * 3600
_ACTIVE = ("needs_input", "running")
_STOP_REASON = "Stopped from PC Control"


def _terminal(status):
    if status in ("interrupted", "cancelled", "canceled", "rolled_back", "stopped"):
        return "stopped"
    return "failed" if status in ("failed", "error") else "completed"


def _time(*values):
    return next((ts for v in values if (ts := _extract_epoch_seconds(v)) is not None), None)


def _row(tid, source, family, task, watch, activity, request_id):
    thread = activity.get("thread") or {}
    runs = activity.get("recentRuns") or []
    run = runs[-1] if runs else {}
    selection = family.get("modelSelection") or thread.get("modelSelection") or {}
    status = str(family.get("status") or thread.get("status") or task.get("status") or "running").lower()
    if (request_id or family.get("pendingRuntimeRequest") or thread.get("pendingRequestCount")
            or status == "needs_input"):
        state = "needs_input"
    elif _is_watched_t3_thread_active({"thread": family or thread, "status": status}):
        state = "running"
    else:
        state = _terminal(status)
    updated = _time(family.get("updatedAt"), thread.get("updatedAt"), run.get("completedAt"))
    started = _time(family.get("latestRunStartedAt"), run.get("startedAt"), task.get("started_at"),
                    family.get("createdAt"), thread.get("createdAt"), watch.get("registered_at"))
    settled = None if state in _ACTIVE else _time(
        family.get("latestRunCompletedAt"), run.get("completedAt"), family.get("settledAt"),
        thread.get("settledAt"), updated)
    return {
        "thread_id": tid, "task_id": task.get("task_id"), "source": source,
        "title": family.get("title") or thread.get("title") or task.get("title") or watch.get("label") or tid,
        "project": (family.get("projectName") or thread.get("projectName") or family.get("projectId")
                    or thread.get("projectId") or task.get("project")),
        "provider": (family.get("providerInstanceId") or selection.get("instanceId") or thread.get("providerInstanceId")
                     or thread.get("provider") or run.get("providerInstanceId") or task.get("provider")),
        "model": (selection.get("model") or family.get("model") or thread.get("model")
                  or task.get("model") or run.get("model")),
        "state": state, "latest_step": _latest_activity_step(activity.get("items")) or task.get("latest_step"),
        "needs_input_id": request_id, "started_at": started, "settled_at": settled, "updated_at": updated or started,
        "link": family.get("link") or thread.get("link") or task.get("link"),
        "can_stop": state == "running", "can_unwatch": bool(watch),
    }


class ChatThreadsMixin:
    def _init_threads(self):
        self._threads_lock = threading.Lock()
        self._threads = []
        self._threads_rev = 0
        self._recent_threads = deque(maxlen=_RECENT_LIMIT)
        self._recent_cleared_at = 0
        self._threads_parent = None

    def _watches(self):
        return self._event_watcher.list_external_watches() if self._event_watcher else {}

    def _tracking_threads(self):
        with self._threads_lock:
            return bool(self._threads and self._threads[0]["state"] in _ACTIVE) or bool(self._watches())

    def _publish_threads_locked(self, active, recent, parent):
        """Keep the most recent outcome per id. Never re-add cleared, historical family rows."""
        cutoff = max(self.clock() - _RETENTION, self._recent_cleared_at)
        by_id = {r["thread_id"]: r for r in [*self._recent_threads, *recent]
                 if (r["settled_at"] or 0) > cutoff and r["thread_id"] != parent}
        active.sort(key=lambda r: (_ACTIVE.index(r["state"]), r["started_at"] or 0, r["thread_id"]))
        for row in active:
            by_id.pop(row["thread_id"], None)
        newest = sorted(by_id.values(), key=lambda r: -r["settled_at"])[:_RECENT_LIMIT]
        self._recent_threads.clear()
        self._recent_threads.extend(newest)
        rows = (active + newest)[:_MAX_THREADS]
        self._threads_parent = parent
        if self._threads == rows:
            return

        def signature(items):
            return [(r["thread_id"], r["state"], r["latest_step"], r["needs_input_id"]) for r in items]

        changed = signature(self._threads) != signature(rows)
        self._threads = rows
        self._threads_rev += 1
        if changed:
            self._emit("threads", {"threads": rows, "threads_rev": self._threads_rev, "ts": int(self.clock())})

    def _record_watched_settlement(self, tid, status, meta, activity):
        _, parent, _ = self._resolve_t3_context()
        if tid == parent or self.captains.active(tid):
            return
        now = self.clock()
        with self._threads_lock:
            previous = next((r for r in self._threads if r["thread_id"] == tid), None)
            row = previous or _row(tid, "watch", {}, {}, meta, activity, None)
            settled = {**row, "state": _terminal(status), "settled_at": now, "updated_at": now,
                       "can_stop": False, "can_unwatch": False, "needs_input_id": None}
            active = [r for r in self._threads if r["state"] in _ACTIVE and r["thread_id"] != tid]
            self._publish_threads_locked(active, [settled], parent)
        self._pending_poll_wake.set()

    def _refresh_threads(self, client, parent, family, tasks, inputs):
        watches = self._watches()
        workers = {row["id"]: row for row in family_workers(parent, family)}
        delegates = {t["thread_id"]: t for t in tasks if t.get("thread_id") and t.get("kind") == "subagent"}
        requests = {i["threadId"]: i["id"] for i in reversed(inputs)}
        active, recent = [], []
        with self._threads_lock:
            cutoff = max(self.clock() - _RETENTION, self._recent_cleared_at)
            previous = {r["thread_id"]: r for r in self._threads} if parent == self._threads_parent else {}
        for tid in dict.fromkeys((*workers, *delegates, *watches)):
            if tid == parent or self.captains.active(tid):
                continue
            native = workers.get(tid, {})
            if native.get("archivedAt") or native.get("deletedAt"):
                continue
            source = "captain" if native else "delegate" if tid in delegates else "watch"
            # Large families include every historical worker. Skip expired ones before activity RPCs.
            if native and not native.get("pendingRuntimeRequest") and not _is_watched_t3_thread_active({"thread": native}):
                end = _time(native.get("latestRunCompletedAt"), native.get("settledAt"), native.get("updatedAt"))
                if end and end <= cutoff:
                    continue
                old = previous.get(tid)
                if old and end and old["settled_at"] == end and old["link"] and tid not in watches:
                    # Final activity was already fetched. The deque retains this outcome.
                    continue
            read = self._child_activity(client, tid) or {}
            row = _row(tid, source, native, delegates.get(tid, {}), watches.get(tid, {}), read, requests.get(tid))
            old = previous.get(tid, {})
            if row["state"] in _ACTIVE:
                active.append(row)
            else:
                if not row["settled_at"] and self._recent_cleared_at and not old:
                    continue
                row["settled_at"] = row["settled_at"] or old.get("settled_at") or self.clock()
                recent.append(row)
        # Delegates disappear from pendingBackgroundTasks on completion. Verify their final outcome once.
        for tid, old in previous.items():
            if (old["source"] != "delegate" or old["state"] not in _ACTIVE
                    or tid in delegates or tid in watches or tid in workers):
                continue
            read = self._child_activity(client, tid, max_age=0) or {}
            row = _row(tid, "delegate", {}, old, {}, read, None)
            if row["state"] not in _ACTIVE:
                row["settled_at"] = row["settled_at"] or self.clock()
                recent.append(row)
        with self._threads_lock:
            # A watch can be consumed while activity reads are in flight.
            current = self._watches()
            active = [r for r in active if r["source"] != "watch" or r["thread_id"] in current]
            for row in active:
                row["can_unwatch"] = row["thread_id"] in current
            self._publish_threads_locked(active, recent, parent)

    def _live_threads(self, live):
        # Cold /messages and SSE subscribers can arrive before the pending-input poller.
        if self.captains.enabled or self._tracking_threads() or any(
            t.get("thread_id") and t.get("kind") == "subagent" for t in live["background_tasks"]
        ):
            try:
                self.scan_pending_inputs()
            except Exception:
                # A T3 reconnect must not block chat history or the SSE handshake.
                self._pending_poll_wake.set()
        return self._threads_snapshot()

    def _threads_snapshot(self):
        with self._threads_lock:
            if self._recent_threads and self._recent_threads[-1]["settled_at"] <= self.clock() - _RETENTION:
                self._publish_threads_locked([r for r in self._threads if r["state"] in _ACTIVE], [], self._threads_parent)
            return {"threads": self._threads, "threads_rev": self._threads_rev}

    def handle_get_threads(self, qs):
        self.scan_pending_inputs(force=(qs.get("force") or [""])[0] == "1")
        return 200, {**self._threads_snapshot(), "ts": int(self.clock())}

    def handle_clear_recent(self):
        with self._threads_lock:
            self._recent_cleared_at = self.clock()
            self._publish_threads_locked([r for r in self._threads if r["state"] in _ACTIVE], [], self._threads_parent)
        return 200, {"ok": True, **self._threads_snapshot(), "ts": int(self.clock())}

    def handle_thread_action(self, body: dict[str, Any], *, unwatch=False):
        tid = body.get("thread_id") if isinstance(body, dict) else None
        if not isinstance(tid, str) or not tid.strip():
            return 400, {"error": "thread_id is required"}
        if unwatch:
            result = self.handle_unwatch_thread({"thread_id": tid})
            with self._threads_lock:
                active = [{**r, "can_unwatch": False} if r["thread_id"] == tid else r
                          for r in self._threads if r["state"] in _ACTIVE
                          and not (r["thread_id"] == tid and r["source"] == "watch")]
                self._publish_threads_locked(active, [], self._threads_parent)
            self._pending_poll_wake.set()
            return result
        with self._pending_lock:
            self._child_cache.pop(tid, None)
        try:
            self.scan_pending_inputs(force=True, require_fresh=True)
        except Exception:
            return 503, {"error": "Could not verify background thread"}
        client, parent, _ = self._resolve_t3_context()
        with self._threads_lock:
            row = next((r for r in self._threads if r["thread_id"] == tid), None)
            same_parent = self._threads_parent == parent
        if not row or not same_parent or tid == parent or self.captains.active(tid):
            return 404, {"error": "Unknown background thread"}
        if not row["can_stop"]:
            return 409, {"error": "Thread is not running"}
        try:
            if row["task_id"]:
                # The standalone PC API MCP session may lack caller-scoped task_cancel.
                # Native Stop enforces parent ownership even if the child moved since the scan.
                if hasattr(client, "list_tools") and not any(t["name"] == "task_cancel" for t in client.list_tools()):
                    if not parent:
                        return 409, {"error": "No active parent thread"}
                    dispatch(self.native_client_factory(), tid, "thread.stop",
                             expectedParentThreadId=parent, reason=_STOP_REASON)
                else:
                    client.call_tool("task_cancel", {"taskId": row["task_id"], "reason": _STOP_REASON})
            else:
                client.call_tool("t3_thread_interrupt", {"threadId": tid, "reason": _STOP_REASON})
        except Exception:
            return 502, {"error": "Could not stop background thread"}
        with self._pending_lock:
            self._child_cache.pop(tid, None)
        self._pending_poll_wake.set()
        return 200, {"ok": True, "state": "stopping"}
