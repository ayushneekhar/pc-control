"""Persistent T3 Code thread adapters (Gemini, Claude, Kiro, Codex) and activity polling."""

from __future__ import annotations

import dataclasses
import os
import sys
import threading
import time
from typing import Any, Callable

from t3client import T3Client, get_shared_client

from .activity import (
    _callback_accepts_kwarg,
    _callback_accepts_step_id,
    _is_thread_missing_error,
    _parse_json_object_text,
    _UNSET_PARSED,
    extract_html_render_from_activity_item,
    parse_t3_activity_step,
)
from .captain import CaptainMode, visible_item
from .constants import (
    _MAX_CONTINUATION_RUNS,
    _RUN_ORDINAL_RE,
    _T3_IN_PROGRESS_STATUSES,
    _T3_TERMINAL_STATUSES,
    AGENT_WORKDIR,
    CLAUDE_SETTINGS_FILE,
    CLAUDE_T3_BOOTSTRAP,
    CODEX_SETTINGS_FILE,
    CODEX_T3_BOOTSTRAP,
    DEFAULT_ACTIVITY_POLL_INTERVAL_S,
    DEFAULT_CONTINUATION_GRACE_S,
    DEFAULT_T3_POLL_WAIT_MS,
    DISPATCH_TIMEOUT,
    GEMINI_SETTINGS_FILE,
    KIRO_SETTINGS_FILE,
    KIRO_T3_BOOTSTRAP,
    MAX_HTML_RENDERS_PER_MSG,
    MAX_PROGRESS_STEPS,
    MAX_REPLY_TIMEOUT_S,
)
from .delivery import (
    T3DeliveryStateStore,
    T3RunCoordinator,
    _ActiveSendSession,
    _is_t3_assistant_message_finalized,
    _QuietTextTracker,
    _t3_item_all_message_ids,
    _t3_item_message_id,
)
from .media import _append_attachment_paths
from .pending import _held_background_items
from .state import (
    _read_json_dict,
    _write_json_dict_atomic,
    build_claude_model_selection,
    build_codex_model_selection,
    build_gemini_model_selection,
    build_kiro_model_selection,
    read_engine_thread_state,
    record_configured_selection,
    write_engine_thread_state,
)

@dataclasses.dataclass
class _T3RunMessages:
    assistant_items: list[dict[str, Any]]
    has_user_message: bool
    max_position: int | None
    thread: dict[str, Any]
    recent_runs: list[dict[str, Any]]
    all_items: list[dict[str, Any]]

    def joined_text(self) -> str:
        return "\n\n".join(it["text"] for it in self.assistant_items if it.get("text"))

    def message_ids(self) -> list[str]:
        out: list[str] = []
        seen: set[str] = set()
        for it in self.assistant_items:
            raw_all = it.get("all_message_ids")
            cands = raw_all if isinstance(raw_all, list) and raw_all else ([it["message_id"]] if it.get("message_id") else [])
            for mid in cands:
                if isinstance(mid, str) and mid.strip() and mid.strip() not in seen:
                    seen.add(mid.strip())
                    out.append(mid.strip())
        return out


class T3ThreadAdapter:
    """Shared persistent T3 Code thread adapter with incremental `view='activity'` progress polling."""

    _WAIT_RETRY_DELAY = 0.4
    _EMPTY_REPLY_RETRIES = 3
    captains: CaptainMode | None = None
    engine_key: str = "gemini"
    engine_label: str = "Agent"
    thread_title: str = "PC Agent (App)"
    bootstrap_prompt: str = ""
    default_settings_file: str = GEMINI_SETTINGS_FILE

    def __init__(
        self,
        *,
        client: T3Client | None = None,
        thread_file: str | None = None,
        threads_file: str | None = None,
        settings_file: str | None = None,
        workdir: str = AGENT_WORKDIR,
        timeout: float = DISPATCH_TIMEOUT,
        max_timeout: float | None = None,
        poll_wait_ms: int = DEFAULT_T3_POLL_WAIT_MS,
        activity_poll_interval_s: float = DEFAULT_ACTIVITY_POLL_INTERVAL_S,
        retry_delay: float | None = None,
        continuation_grace_s: float | None = None,
    ) -> None:
        self.client = client or get_shared_client()
        self.thread_file = thread_file
        self.threads_file = threads_file
        self.settings_file = self.default_settings_file if settings_file is None else settings_file
        self.workdir = workdir
        self.timeout = float(timeout)
        self.max_timeout = (
            max(self.timeout, float(max_timeout))
            if max_timeout is not None
            else max(self.timeout, MAX_REPLY_TIMEOUT_S)
        )
        self.poll_wait_ms = max(50, int(poll_wait_ms))
        self.activity_poll_interval_s = max(0.0, float(activity_poll_interval_s))
        self.retry_delay = self._WAIT_RETRY_DELAY if retry_delay is None else float(retry_delay)
        self.continuation_grace_s = (
            max(0.0, float(continuation_grace_s))
            if continuation_grace_s is not None
            else DEFAULT_CONTINUATION_GRACE_S
        )
        self._run_id_lock = threading.Lock()
        self._last_known_run_id: dict[str, str] = {}

    def _get_last_known_run_id(self, thread_id: str) -> str | None:
        with self._run_id_lock:
            return self._last_known_run_id.get(thread_id)

    def _set_last_known_run_id(self, thread_id: str, run_id: str) -> None:
        if not thread_id or not run_id:
            return
        with self._run_id_lock:
            self._last_known_run_id[thread_id] = run_id
            if len(self._last_known_run_id) > 64:
                oldest = next(iter(self._last_known_run_id))
                if oldest != thread_id:
                    self._last_known_run_id.pop(oldest, None)

    def _pop_last_known_run_id(self, thread_id: str) -> None:
        with self._run_id_lock:
            self._last_known_run_id.pop(thread_id, None)

    def _read_thread_state(self) -> dict[str, Any]:
        if self.thread_file is not None:
            return _read_json_dict(self.thread_file)
        return read_engine_thread_state(self.engine_key, threads_file=self.threads_file)

    def active_thread_id(self) -> str | None:
        state = self._read_thread_state()
        raw_tid = state.get("thread_id")
        if isinstance(raw_tid, str) and raw_tid.strip():
            return raw_tid.strip()
        return None

    def _write_thread_state(self, data: dict[str, Any]) -> None:
        if self.thread_file is not None:
            _write_json_dict_atomic(self.thread_file, data)
            return
        write_engine_thread_state(self.engine_key, data, threads_file=self.threads_file)

    def _model_selection(self) -> dict[str, Any]:
        raise NotImplementedError

    def _sync_model_selection(self, thread_id: str, state: dict[str, Any]) -> None:
        """Best-effort: apply the desired modelSelection before a send if T3 has not accepted it yet.

        T3 refuses a provider switch while a turn is active, so a settings change can fail when it is
        made; retrying here keeps it from being silently ignored on later turns.
        """
        try:
            desired = self._model_selection()
            if state.get("configured_selection") == desired:
                return
            self.client.call_tool("t3_thread_configure", {"threadId": thread_id, "modelSelection": desired})
        except Exception as exc:
            print(
                f"chat t3_thread_configure failed ({self.engine_key}, {thread_id}): {type(exc).__name__}: {exc}",
                file=sys.stderr,
                flush=True,
            )
            return
        state["instance_id"] = desired.get("instanceId")
        state["configured_selection"] = desired
        try:
            record_configured_selection(
                self.engine_key,
                thread_id,
                desired,
                threads_file=self.threads_file,
                thread_file=self.thread_file,
            )
        except OSError as exc:
            print(f"chat thread state write failed ({self.engine_key}): {exc}", file=sys.stderr, flush=True)

    def _apply_bootstrap(self, text: str) -> str:
        if not self.bootstrap_prompt:
            return text
        return f"{self.bootstrap_prompt}\n\n{text}" if text else self.bootstrap_prompt

    def rotate_thread(self, *, archive_old: bool = True) -> dict[str, Any]:
        """Create a fresh idle T3 thread on /chat/new and best-effort archive the previous one."""
        state = self._read_thread_state()
        old_tid = state.get("thread_id")
        old_tid_str = old_tid.strip() if isinstance(old_tid, str) and old_tid.strip() else None
        project_id = (
            state.get("project_id")
            if isinstance(state.get("project_id"), str) and state.get("project_id")
            else self._find_or_create_project()
        )
        model_sel = self._model_selection()
        launched = self.client.call_tool(
            "t3_thread_launch",
            {
                "projectId": project_id,
                "title": self.thread_title,
                "modelSelection": model_sel,
                "runtimeMode": "full-access",
                "interactionMode": "default",
            },
        )
        thread_obj = launched.get("thread") if isinstance(launched.get("thread"), dict) else {}
        new_tid = launched.get("threadId") or thread_obj.get("threadId")
        if not isinstance(new_tid, str) or not new_tid.strip():
            raise RuntimeError("t3_thread_launch returned no threadId")
        new_tid_str = new_tid.strip()
        new_state = dict(state)
        new_state.update(
            {
                "thread_id": new_tid_str,
                "project_id": project_id,
                "title": self.thread_title,
                "instance_id": model_sel.get("instanceId"),
                "configured_selection": model_sel,
                "needs_bootstrap": bool(self.bootstrap_prompt),
            }
        )
        self._write_thread_state(new_state)
        self._pop_last_known_run_id(new_tid_str)
        if old_tid_str and old_tid_str != new_tid_str:
            self._pop_last_known_run_id(old_tid_str)
            if archive_old:
                def _archive() -> None:
                    try:
                        self.client.call_tool(
                            "t3_thread_organize",
                            {"threadId": old_tid_str, "action": "archive"},
                        )
                    except Exception:
                        pass

                t = threading.Thread(target=_archive, name="pcapi-t3-archive", daemon=True)
                t.start()
        return {"thread_id": new_tid_str, "previous_thread_id": old_tid_str, "project_id": project_id}

    def prewarm(self, delivery_store: T3DeliveryStateStore | None = None) -> dict[str, Any]:
        """Pre-warm T3 HTTP keep-alive session and cache thread position without any LLM turn."""
        warmed_client = bool(getattr(self.client, "prewarm", lambda: False)())
        tid = self.active_thread_id()
        primed_pos = False
        if tid and delivery_store is not None and delivery_store.last_position(tid) is None:
            try:
                head = self.client.call_tool(
                    "t3_thread_read",
                    {"threadId": tid, "view": "activity", "limit": 1},
                )
                head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
                prev_rid = head_thread.get("latestRunId")
                if isinstance(prev_rid, str) and prev_rid.strip():
                    self._set_last_known_run_id(tid, prev_rid.strip())
                items = head.get("items") if isinstance(head.get("items"), list) else []
                pos: int | None = None
                if items and isinstance(items[0], dict) and isinstance(items[0].get("position"), int):
                    pos = int(items[0]["position"])
                elif isinstance(head.get("nextPosition"), int):
                    pos = max(-1, int(head["nextPosition"]))
                elif isinstance(head_thread.get("itemCount"), int):
                    pos = int(head_thread["itemCount"]) - 1
                if pos is not None:
                    delivery_store.record_consumed(tid, max_position=pos)
                    primed_pos = True
            except Exception:
                pass
        return {"warmed_client": warmed_client, "thread_id": tid, "primed_pos": primed_pos}

    def _find_or_create_project(self) -> str:
        target_real = os.path.realpath(os.path.expanduser(self.workdir))
        listing = self.client.call_tool("t3_project_list", {"limit": 100})
        for proj in listing.get("projects") or []:
            if not isinstance(proj, dict) or proj.get("deletedAt"):
                continue
            ws = proj.get("workspaceRoot")
            if isinstance(ws, str) and ws and os.path.realpath(ws) == target_real:
                pid = proj.get("id")
                if pid:
                    return str(pid)
        created = self.client.call_tool(
            "t3_project_create",
            {"title": "PC Agent", "workspaceRoot": target_real, "createWorkspaceRootIfMissing": True},
        )
        pid = created.get("id") or (
            created.get("project", {}).get("id") if isinstance(created.get("project"), dict) else None
        )
        if not pid:
            raise RuntimeError("Could not resolve or create T3 project for PC Agent")
        return str(pid)

    def is_captain(self, tid: str) -> bool:
        return self.captains is not None and self.captains.active(tid)

    def visible_item(self, tid: str, item: dict) -> dict | None:
        if not self.is_captain(tid):
            return item
        return visible_item(item, lambda: self._read_full_item_text(tid, item))

    def _read_full_item_text(self, thread_id: str, item: dict[str, Any]) -> str:
        text = str(item.get("text") or "")
        item_id = item.get("itemId")
        truncated = bool(item.get("textTruncated"))
        next_offset = item.get("nextTextOffset")
        chunks = 0
        while truncated and isinstance(next_offset, int) and item_id and chunks < 50:
            chunks += 1
            more = self.client.call_tool(
                "t3_thread_read",
                {
                    "threadId": thread_id,
                    "view": "activity" if item.get("type") == "dynamic_tool" else "messages",
                    "itemId": str(item_id),
                    "textOffset": next_offset,
                    "maxCharsPerItem": 20000,
                },
            )
            more_items = more.get("items") if isinstance(more.get("items"), list) else []
            matched = next(
                (m for m in more_items if isinstance(m, dict) and m.get("itemId") == item_id),
                more_items[0] if more_items and isinstance(more_items[0], dict) else None,
            )
            if not matched:
                break
            chunk_text = str(matched.get("text") or "")
            if not chunk_text:
                break
            text += chunk_text
            truncated = bool(matched.get("textTruncated"))
            new_offset = matched.get("nextTextOffset")
            if not isinstance(new_offset, int) or new_offset <= next_offset:
                break
            next_offset = new_offset
        return text

    def _fetch_run_messages_once(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None,
        *,
        page_limit: int = 100,
        strict_run_id: bool = False,
    ) -> _T3RunMessages:
        assistant_items: list[dict[str, Any]] = []
        all_items: list[dict[str, Any]] = []
        has_user_message = False
        max_position: int | None = None
        last_thread: dict[str, Any] = {}
        last_recent_runs: list[dict[str, Any]] = []
        cur_after = after_pos
        for _ in range(20):
            args: dict[str, Any] = {
                "threadId": thread_id,
                "view": "activity" if self.is_captain(thread_id) else "messages",
                "limit": page_limit,
                "maxCharsPerItem": 20000,
            }
            if cur_after is not None:
                args["afterPosition"] = cur_after
            res = self.client.call_tool("t3_thread_read", args)
            if isinstance(res.get("thread"), dict):
                last_thread = res["thread"]
            if isinstance(res.get("recentRuns"), list):
                last_recent_runs = [r for r in res["recentRuns"] if isinstance(r, dict)]
            items = res.get("items") if isinstance(res.get("items"), list) else []
            for item in items:
                if not isinstance(item, dict):
                    continue
                pos = item.get("position")
                if isinstance(pos, int) and (max_position is None or pos > max_position):
                    max_position = pos
                item = self.visible_item(thread_id, item)
                if item is None:
                    continue
                all_items.append(item)
                item_type = item.get("type")
                item_run_id = item.get("runId")
                if strict_run_id and run_id:
                    run_matches = item_run_id == run_id
                else:
                    run_matches = not run_id or not item_run_id or item_run_id == run_id
                if item_type == "user_message" and run_matches:
                    has_user_message = True
                    continue
                if item_type != "assistant_message" or not run_matches:
                    continue
                text = self._read_full_item_text(thread_id, item).strip()
                if text:
                    raw_item_id = item.get("itemId")
                    assistant_items.append(
                        {
                            "message_id": _t3_item_message_id(item),
                            "all_message_ids": _t3_item_all_message_ids(item),
                            "item_id": str(raw_item_id).strip()
                            if isinstance(raw_item_id, str) and raw_item_id.strip()
                            else None,
                            "text": text,
                            "position": pos if isinstance(pos, int) else None,
                            "run_id": str(item_run_id).strip()
                            if isinstance(item_run_id, str) and item_run_id.strip()
                            else run_id,
                        }
                    )

            has_more = bool(res.get("hasMore"))
            next_pos = res.get("nextPosition")
            if isinstance(next_pos, int) and (max_position is None or next_pos > max_position):
                max_position = next_pos
            if cur_after is None:
                # Without afterPosition, t3_thread_read returns newest-first; page 1 has the latest items.
                break
            if not has_more or not isinstance(next_pos, int):
                break
            if next_pos <= cur_after:
                break
            cur_after = next_pos
        if len(assistant_items) > 1 and all(isinstance(it.get("position"), int) for it in assistant_items):
            assistant_items.sort(key=lambda it: int(it["position"]))
        return _T3RunMessages(
            assistant_items=assistant_items,
            has_user_message=has_user_message,
            max_position=max_position,
            thread=last_thread,
            recent_runs=last_recent_runs,
            all_items=all_items,
        )

    def _fetch_run_messages(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None,
        *,
        allow_fallback_latest: bool = False,
    ) -> _T3RunMessages:
        res = self._fetch_run_messages_once(thread_id, run_id, after_pos)
        if after_pos is not None and not res.assistant_items and not res.has_user_message:
            if allow_fallback_latest:
                res = self._fetch_run_messages_once(thread_id, run_id, None, page_limit=50)
            elif run_id:
                fb = self._fetch_run_messages_once(
                    thread_id, run_id, None, page_limit=50, strict_run_id=True
                )
                if fb.assistant_items or fb.has_user_message:
                    res = fb
        return res

    def _fetch_run_messages_with_retries(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None,
        *,
        allow_fallback_latest: bool = False,
        is_stopped: Callable[[], bool] | None = None,
    ) -> _T3RunMessages:
        res = self._fetch_run_messages(
            thread_id, run_id, after_pos, allow_fallback_latest=allow_fallback_latest
        )
        for _ in range(self._EMPTY_REPLY_RETRIES):
            if self.is_captain(thread_id) or res.assistant_items or (is_stopped is not None and is_stopped()):
                break
            if self.retry_delay > 0:
                time.sleep(self.retry_delay)
            if is_stopped is not None and is_stopped():
                break
            res = self._fetch_run_messages(
                thread_id, run_id, after_pos, allow_fallback_latest=allow_fallback_latest
            )
        return res

    @staticmethod
    def _run_ordinal(run_id: str | None) -> int | None:
        if not isinstance(run_id, str) or not run_id:
            return None
        m = _RUN_ORDINAL_RE.search(run_id.strip())
        return int(m.group(1)) if m else None

    @classmethod
    def _find_next_run(
        cls,
        current_run_id: str | None,
        seen_run_ids: set[str],
        *,
        thread_obj: dict[str, Any] | None = None,
        recent_runs: list[dict[str, Any]] | None = None,
        items: list[dict[str, Any]] | None = None,
        deferred_runs: list[dict[str, Any]] | None = None,
        min_position: int | None = None,
    ) -> tuple[str | None, str]:
        """Find the next unseen run chronologically after `current_run_id`."""
        cur_ord = cls._run_ordinal(current_run_id)
        skipped_run_ids: set[str] = set()
        runs = [r for r in (recent_runs or []) if isinstance(r, dict)]
        if runs:
            cur_idx: int | None = None
            if current_run_id:
                for i, r in enumerate(runs):
                    if r.get("runId") == current_run_id:
                        cur_idx = i
                        break
            # recentRuns is ordered newest-first; walk from oldest unseen newer run forward.
            candidates = reversed(runs[:cur_idx]) if cur_idx is not None else reversed(runs)
            for r in candidates:
                rid = r.get("runId")
                if not isinstance(rid, str) or not rid.strip():
                    continue
                rid_s = rid.strip()
                if rid_s in seen_run_ids:
                    continue
                r_ord = r.get("ordinal") if isinstance(r.get("ordinal"), int) else cls._run_ordinal(rid_s)
                if cur_ord is not None and isinstance(r_ord, int) and r_ord <= cur_ord:
                    continue
                r_status = str(r.get("status") or "").strip().lower()
                if r_status in ("cancelled", "queued", "pending"):
                    # Queued/pending runs belong to separate queued user prompts, never continuations.
                    skipped_run_ids.add(rid_s)
                    continue
                return rid_s, r_status

        for ev in deferred_runs or []:
            if not isinstance(ev, dict):
                continue
            rid = ev.get("run_id")
            if not isinstance(rid, str) or not rid.strip():
                continue
            rid_s = rid.strip()
            if rid_s in seen_run_ids or rid_s in skipped_run_ids:
                continue
            r_ord = cls._run_ordinal(rid_s)
            if cur_ord is not None and isinstance(r_ord, int) and r_ord <= cur_ord:
                continue
            outcome = str(ev.get("outcome") or "").strip().lower()
            if outcome == "cancelled":
                continue
            return rid_s, outcome or "completed"

        th = thread_obj if isinstance(thread_obj, dict) else {}
        for key, fallback_status in (
            ("activeRunId", "running"),
            ("latestRunId", str(th.get("status") or "").strip().lower()),
        ):
            cand = th.get(key)
            if (
                isinstance(cand, str)
                and cand.strip()
                and cand.strip() not in seen_run_ids
                and cand.strip() not in skipped_run_ids
            ):
                cand_s = cand.strip()
                c_ord = cls._run_ordinal(cand_s)
                if cur_ord is not None and isinstance(c_ord, int) and c_ord <= cur_ord:
                    continue
                return cand_s, fallback_status

        past_current = current_run_id is None
        for item in items or []:
            if not isinstance(item, dict):
                continue
            irid = item.get("runId")
            pos = item.get("position")
            if current_run_id and irid == current_run_id:
                past_current = True
                continue
            if not past_current and (min_position is None or not isinstance(pos, int) or pos <= min_position):
                continue
            if min_position is not None and isinstance(pos, int) and pos <= min_position:
                continue
            if (
                isinstance(irid, str)
                and irid.strip()
                and irid.strip() not in seen_run_ids
                and irid.strip() not in skipped_run_ids
            ):
                irid_s = irid.strip()
                i_ord = cls._run_ordinal(irid_s)
                if cur_ord is not None and isinstance(i_ord, int) and i_ord <= cur_ord:
                    continue
                return irid_s, ""

        return None, ""

    def _poll_activity(
        self,
        thread_id: str,
        *,
        after_pos: int,
        run_id: str | None,
        prev_latest_run_id: str | None,
        seen_items: dict[str, str],
        on_step: Callable[..., None] | None,
        accepts_kw: bool,
        accepts_pos3: bool,
        on_delta: Callable[..., None] | None = None,
        stream_state: dict[str, Any] | None = None,
        on_html_render: Callable[[dict[str, Any]], None] | None = None,
        seen_html_renders: dict[str, int] | None = None,
        accepts_meta: bool = False,
        on_assistant_message: Callable[[dict[str, Any]], Any] | None = None,
        seen_finalized_messages: set[str] | None = None,
        allow_finalize_assistant: bool = True,
        accepts_delta_key: bool = False,
        seen_done_items: set[str] | None = None,
        change_counter: list[int] | None = None,
        stop_event: threading.Event | None = None,
    ) -> int:
        """Fetch incremental T3 activity items and forward steps, html_renders, deltas & finalized mid-turn messages.

        Returns the updated `after_pos` cursor (advancing only past completed/finalized items so
        `in_progress` items are re-checked on the next poll and updated in place).
        """
        return_after = after_pos
        page_cursor = after_pos
        hit_in_progress = False
        held_items: list[dict[str, Any]] = []
        quiet: _QuietTextTracker | None = None
        if stream_state is not None and on_assistant_message is not None:
            quiet = stream_state.setdefault("quiet", _QuietTextTracker())
        for _ in range(5):
            if stop_event is not None and stop_event.is_set():
                return return_after
            try:
                res = self.client.call_tool(
                    "t3_thread_read",
                    {
                        "threadId": thread_id,
                        "view": "activity",
                        "afterPosition": page_cursor,
                        "limit": 50,
                        "maxCharsPerItem": 20000,
                    },
                )
            except Exception:
                return return_after

            items = res.get("items") if isinstance(res.get("items"), list) else []
            if not items:
                break

            has_more = bool(res.get("hasMore"))
            int_positions = [
                int(it["position"])
                for it in items
                if isinstance(it, dict) and isinstance(it.get("position"), int)
            ]
            max_item_pos = max(int_positions) if int_positions else -1

            page_max_pos = page_cursor
            for idx, item in enumerate(items):
                if stop_event is not None and stop_event.is_set():
                    return return_after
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
                elif not hit_in_progress and isinstance(pos, int) and pos > return_after:
                    return_after = pos
                if isinstance(pos, int) and pos > page_max_pos:
                    page_max_pos = pos

                item_run_id = item.get("runId")
                if run_id:
                    if isinstance(item_run_id, str) and item_run_id and item_run_id != run_id:
                        continue
                elif prev_latest_run_id and item_run_id == prev_latest_run_id:
                    continue

                if self.is_captain(thread_id):
                    item = self.visible_item(thread_id, item)
                    if item is None:
                        continue
                    item_type = item["type"]
                    is_finalized_asst = item_type == "assistant_message"
                if item_type == "assistant_message":
                    all_mids = _t3_item_all_message_ids(item)
                    primary_mid = _t3_item_message_id(item)
                    raw_id = item.get("itemId")
                    aid = (
                        str(raw_id).strip()
                        if isinstance(raw_id, str) and raw_id.strip()
                        else (primary_mid or (f"pos:{pos}" if isinstance(pos, int) else "assistant:0"))
                    )
                    if quiet is not None and on_assistant_message is not None:
                        if aid in quiet.early:
                            final = is_finalized_asst or not allow_finalize_assistant
                            if quiet.should_revise(aid, item, final=final):
                                on_assistant_message(
                                    {
                                        "thread_id": thread_id,
                                        "message_id": primary_mid,
                                        "all_message_ids": all_mids,
                                        "item_id": aid,
                                        "text": self._read_full_item_text(thread_id, item).strip(),
                                        "revision": True,
                                    }
                                )
                                quiet.early[aid] = str(item.get("text") or "")
                                if change_counter is not None:
                                    change_counter[0] += 1
                            continue
                        if not is_finalized_asst:
                            cur_text = str(item.get("text") or "")
                            if quiet.is_quiet(aid, cur_text) and held_items and allow_finalize_assistant:
                                # Finished text on a turn held open by a timer / background task.
                                is_finalized_asst = True
                                quiet.early[aid] = cur_text
                    if is_finalized_asst and on_assistant_message is not None and allow_finalize_assistant:
                        already_sent = seen_finalized_messages is not None and any(
                            m in seen_finalized_messages for m in all_mids
                        )
                        if already_sent:
                            continue
                        full_text = self._read_full_item_text(thread_id, item).strip()
                        if full_text:
                            if stream_state is not None and stream_state.get("active_key") == aid:
                                stream_state["active_key"] = None
                                stream_state["last_emitted"] = ""
                            try:
                                on_assistant_message(
                                    {
                                        "thread_id": thread_id,
                                        "run_id": str(item_run_id).strip()
                                        if isinstance(item_run_id, str) and item_run_id.strip()
                                        else run_id,
                                        "message_id": primary_mid,
                                        "all_message_ids": all_mids,
                                        "item_id": str(raw_id).strip()
                                        if isinstance(raw_id, str) and raw_id.strip()
                                        else None,
                                        "position": pos if isinstance(pos, int) else None,
                                        "text": full_text,
                                        "push_fcm": True,
                                        "held_tasks": _held_background_items(held_items)
                                        if quiet is not None and aid in quiet.early
                                        else [],
                                    }
                                )
                                if seen_finalized_messages is not None:
                                    seen_finalized_messages.update(all_mids)
                                if change_counter is not None:
                                    change_counter[0] += 1
                            except Exception as exc:
                                if quiet is not None:
                                    quiet.early.pop(aid, None)
                                print(
                                    f"chat mid-turn assistant callback error: {type(exc).__name__}: {exc}",
                                    file=sys.stderr,
                                    flush=True,
                                )
                        continue

                    # Non-finalized (or no mid-turn delivery callback): emit live streaming delta for this item.
                    if on_delta is not None and stream_state is not None:
                        if seen_finalized_messages is not None and any(
                            m in seen_finalized_messages for m in all_mids
                        ):
                            continue
                        raw_text = str(item.get("text") or "")
                        if raw_text:
                            if on_assistant_message is not None:
                                # Per-bubble streaming: emit only this active assistant_message's text.
                                if stream_state.get("active_key") != aid or stream_state.get("last_emitted") != raw_text:
                                    stream_state["active_key"] = aid
                                    stream_state["last_emitted"] = raw_text
                                    if change_counter is not None:
                                        change_counter[0] += 1
                                    try:
                                        if accepts_delta_key:
                                            on_delta(raw_text, item_key=aid)
                                        else:
                                            on_delta(raw_text)
                                    except Exception as exc:
                                        print(
                                            f"chat delta callback error: {type(exc).__name__}: {exc}",
                                            file=sys.stderr,
                                            flush=True,
                                        )
                            else:
                                texts_map: dict[str, str] = stream_state.setdefault("texts", {})
                                if texts_map.get(aid) != raw_text:
                                    texts_map[aid] = raw_text
                                    combined = "\n\n".join(v for v in texts_map.values() if v)
                                    if combined and combined != stream_state.get("last_emitted"):
                                        stream_state["last_emitted"] = combined
                                        if change_counter is not None:
                                            change_counter[0] += 1
                                        try:
                                            on_delta(combined)
                                        except Exception as exc:
                                            print(
                                                f"chat delta callback error: {type(exc).__name__}: {exc}",
                                                file=sys.stderr,
                                                flush=True,
                                            )
                    continue

                if is_in_progress and item_type not in ("user_message", "checkpoint", "reasoning"):
                    held_items.append(item)

                raw_id = item.get("itemId")
                item_id = str(raw_id) if isinstance(raw_id, str) and raw_id else (
                    f"pos:{pos}" if isinstance(pos, int) else None
                )
                if not is_in_progress and seen_done_items is not None and item_id is not None and item_id in seen_done_items:
                    continue

                # Parse JSON body at most once per item when both html_render and step parsers inspect it.
                parsed_json: Any = _UNSET_PARSED
                if item_type not in ("user_message", "checkpoint", "assistant_message", "reasoning", "command_execution", "file_change", "web_search", ""):
                    raw_item_text = str(item.get("text") or "").strip()
                    if raw_item_text.startswith("{"):
                        parsed_json = _parse_json_object_text(raw_item_text)

                if on_html_render is not None:
                    render = (
                        extract_html_render_from_activity_item(item, _parsed_text=parsed_json)
                        if parsed_json is not _UNSET_PARSED
                        else extract_html_render_from_activity_item(item)
                    )
                    if render is not None:
                        rid = render["id"]
                        sig = len(render["html"])
                        if seen_html_renders is None or seen_html_renders.get(rid) != sig:
                            if seen_html_renders is not None:
                                seen_html_renders[rid] = sig
                            if change_counter is not None:
                                change_counter[0] += 1
                            try:
                                on_html_render(render)
                            except Exception as exc:
                                print(
                                    f"chat html_render callback error: {type(exc).__name__}: {exc}",
                                    file=sys.stderr,
                                    flush=True,
                                )

                if on_step is None:
                    if not is_in_progress and seen_done_items is not None and item_id is not None:
                        seen_done_items.add(item_id)
                    continue
                parsed_step = (
                    parse_t3_activity_step(item, _parsed_text=parsed_json)
                    if parsed_json is not _UNSET_PARSED
                    else parse_t3_activity_step(item)
                )
                if parsed_step is None:
                    if not is_in_progress and seen_done_items is not None and item_id is not None:
                        seen_done_items.add(item_id)
                    continue
                kind = str(parsed_step["kind"])
                step_text = str(parsed_step["text"])
                dedupe_val = (
                    f"{step_text}|{parsed_step.get('status')}|"
                    f"{len(str(parsed_step.get('output') or ''))}|"
                    f"{len(str(parsed_step.get('fullText') or ''))}"
                )
                if item_id is not None:
                    if seen_items.get(item_id) == dedupe_val:
                        if not is_in_progress and seen_done_items is not None:
                            seen_done_items.add(item_id)
                        continue
                    seen_items[item_id] = dedupe_val
                if change_counter is not None:
                    change_counter[0] += 1

                try:
                    if accepts_meta and accepts_kw:
                        on_step(step_text, kind, step_id=item_id, meta=parsed_step)
                    elif accepts_kw:
                        on_step(step_text, kind, step_id=item_id)
                    elif accepts_pos3:
                        on_step(step_text, kind, item_id)
                    else:
                        on_step(step_text, kind)
                except Exception as exc:
                    print(
                        f"chat step callback error: {type(exc).__name__}: {exc}",
                        file=sys.stderr,
                        flush=True,
                    )
                if not is_in_progress and seen_done_items is not None and item_id is not None:
                    seen_done_items.add(item_id)

            next_pos = res.get("nextPosition")
            next_cursor = max(page_max_pos, next_pos) if isinstance(next_pos, int) else page_max_pos
            if not has_more or next_cursor <= page_cursor:
                break
            page_cursor = next_cursor
        if quiet is not None and stream_state is not None:
            stream_state["held"] = bool(quiet.early and held_items)
        return return_after

    @staticmethod
    def _build_activity_trace_from_steps(steps: list[dict[str, Any]]) -> dict[str, Any] | None:
        if not steps:
            return None
        tool_count = sum(1 for s in steps if s.get("kind") == "tool")
        reasoning_count = sum(1 for s in steps if s.get("kind") == "reasoning")
        ts_list = [s["t"] for s in steps if s["t"] > 0.0]
        started = min(ts_list) if ts_list else 0.0
        duration_s: int | None = None
        if len(ts_list) >= 2 and max(ts_list) > min(ts_list):
            duration_s = max(1, int(round(max(ts_list) - min(ts_list))))
        out: dict[str, Any] = {
            "started": started,
            "step_count": len(steps),
            "tool_count": tool_count,
            "reasoning_count": reasoning_count,
            "steps": steps[-MAX_PROGRESS_STEPS:],
        }
        if duration_s is not None:
            out["duration_s"] = duration_s
        return out

    @staticmethod
    def _build_step_entry(parsed_step: dict[str, Any]) -> dict[str, Any]:
        ts_val = parsed_step.get("startedAt") or 0.0
        step_entry: dict[str, Any] = {
            "t": float(ts_val),
            "text": parsed_step["text"],
            "kind": parsed_step["kind"],
            "toolName": parsed_step["toolName"],
            "category": parsed_step["category"],
            "summary": parsed_step["summary"],
            "status": "done" if parsed_step.get("status") == "running" else parsed_step.get("status", "done"),
        }
        if parsed_step.get("command"):
            step_entry["command"] = parsed_step["command"]
        if parsed_step.get("output"):
            step_entry["output"] = parsed_step["output"]
        if parsed_step.get("fullText"):
            step_entry["fullText"] = parsed_step["fullText"]
        if ts_val > 0.0:
            step_entry["startedAt"] = float(ts_val)
        if parsed_step.get("elapsedMs") is not None:
            step_entry["elapsedMs"] = int(parsed_step["elapsedMs"])
        return step_entry

    def fetch_run_activity_segments(
        self,
        thread_id: str,
        run_id: str | None,
        message_positions: list[int | None],
        after_pos: int | None = None,
    ) -> list[tuple[dict[str, Any] | None, list[dict[str, Any]]]]:
        """Partition a run's activity steps & html_renders across distinct assistant_message positions."""
        bucket_count = max(1, len(message_positions))
        empty_res: list[tuple[dict[str, Any] | None, list[dict[str, Any]]]] = [
            (None, []) for _ in range(bucket_count)
        ]
        if not thread_id or not run_id or self.is_captain(thread_id):
            return empty_res
        items: list[dict[str, Any]] = []
        cursor = after_pos
        for _ in range(5):
            try:
                args: dict[str, Any] = {
                    "threadId": thread_id,
                    "view": "activity",
                    "limit": 100,
                    "maxCharsPerItem": 20000,
                }
                if cursor is not None:
                    args["afterPosition"] = cursor
                res = self.client.call_tool("t3_thread_read", args)
            except Exception as exc:
                if not items:
                    print(
                        f"chat fetch_run_activity_segments failed ({thread_id}): {type(exc).__name__}: {exc}",
                        file=sys.stderr,
                        flush=True,
                    )
                    return empty_res
                break
            page = res.get("items") if isinstance(res.get("items"), list) else []
            if not page:
                break
            items.extend(it for it in page if isinstance(it, dict))
            next_pos = res.get("nextPosition")
            if not res.get("hasMore") or not isinstance(next_pos, int) or (cursor is not None and next_pos <= cursor):
                break
            cursor = next_pos
        if not items:
            return empty_res
        if len(items) > 1 and all(isinstance(it.get("position"), int) for it in items):
            items = sorted(items, key=lambda it: int(it["position"]))

        step_buckets: list[list[dict[str, Any]]] = [[] for _ in range(bucket_count)]
        render_buckets: list[list[dict[str, Any]]] = [[] for _ in range(bucket_count)]
        seen_ids: set[str] = set()
        seen_render_ids: set[str] = set()

        def _bucket_for(pos: Any) -> int:
            if bucket_count == 1 or not isinstance(pos, int):
                return bucket_count - 1
            for idx, mpos in enumerate(message_positions):
                if isinstance(mpos, int) and pos <= mpos:
                    return idx
            return bucket_count - 1

        for item in items:
            item_run_id = item.get("runId")
            if isinstance(item_run_id, str) and item_run_id and item_run_id != run_id:
                continue
            pos = item.get("position")
            bidx = _bucket_for(pos)
            itype = str(item.get("type") or "").strip().lower()
            parsed_json: Any = _UNSET_PARSED
            if itype not in ("user_message", "checkpoint", "assistant_message", "reasoning", "command_execution", "file_change", "web_search", ""):
                raw_t = str(item.get("text") or "").strip()
                if raw_t.startswith("{"):
                    parsed_json = _parse_json_object_text(raw_t)
            render = (
                extract_html_render_from_activity_item(item, _parsed_text=parsed_json)
                if parsed_json is not _UNSET_PARSED
                else extract_html_render_from_activity_item(item)
            )
            if (
                render is not None
                and render["id"] not in seen_render_ids
                and len(render_buckets[bidx]) < MAX_HTML_RENDERS_PER_MSG
            ):
                seen_render_ids.add(render["id"])
                render_buckets[bidx].append(render)
            parsed_step = (
                parse_t3_activity_step(item, _parsed_text=parsed_json)
                if parsed_json is not _UNSET_PARSED
                else parse_t3_activity_step(item)
            )
            if parsed_step is None:
                continue
            raw_id = item.get("itemId")
            item_id = str(raw_id) if isinstance(raw_id, str) and raw_id else (
                f"pos:{pos}" if isinstance(pos, int) else None
            )
            if item_id is not None:
                if item_id in seen_ids:
                    continue
                seen_ids.add(item_id)
            step_buckets[bidx].append(self._build_step_entry(parsed_step))

        return [
            (self._build_activity_trace_from_steps(step_buckets[i]), render_buckets[i])
            for i in range(bucket_count)
        ]

    def fetch_run_activity_bundle(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None = None,
    ) -> tuple[dict[str, Any] | None, list[dict[str, Any]]]:
        """Best-effort: build `(progress_trace, html_renders)` for a completed T3 run."""
        segments = self.fetch_run_activity_segments(thread_id, run_id, [None], after_pos=after_pos)
        return segments[0]

    def fetch_run_activity_trace(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None = None,
    ) -> dict[str, Any] | None:
        """Best-effort: build a persisted progress trace dict for a completed T3 run."""
        trace, _ = self.fetch_run_activity_bundle(thread_id, run_id, after_pos)
        return trace

    @staticmethod
    def _extract_wait_state(
        waited: dict[str, Any],
        target_run_id: str | None,
        prev_latest_run_id: str | None,
    ) -> tuple[str | None, str, bool, str, bool]:
        """Return (resolved_run_id, status, timed_out, error_detail, is_stale)."""
        run_obj = waited.get("run") if isinstance(waited.get("run"), dict) else {}
        thread_obj = waited.get("thread") if isinstance(waited.get("thread"), dict) else {}

        resolved_run_id = target_run_id
        reported_run_id: str | None = None
        for cand in (
            waited.get("runId"),
            run_obj.get("runId"),
            thread_obj.get("activeRunId"),
            thread_obj.get("latestRunId"),
        ):
            if isinstance(cand, str) and cand.strip():
                cand_s = cand.strip()
                if reported_run_id is None:
                    reported_run_id = cand_s
                if not resolved_run_id and cand_s != prev_latest_run_id:
                    resolved_run_id = cand_s

        err_detail = ""
        for err_val in (
            waited.get("error"),
            waited.get("errorMessage"),
            run_obj.get("error"),
            run_obj.get("errorMessage"),
        ):
            if isinstance(err_val, str) and err_val.strip():
                err_detail = err_val.strip()
                break
            if isinstance(err_val, dict):
                msg = err_val.get("message")
                if isinstance(msg, str) and msg.strip():
                    err_detail = msg.strip()
                    break

        timed_out = bool(waited.get("timedOut") or waited.get("timed_out"))
        raw_status = str(
            run_obj.get("status")
            or waited.get("status")
            or thread_obj.get("status")
            or ""
        ).strip().lower()
        if timed_out or raw_status in ("timeout", "timed_out"):
            return resolved_run_id, "running", True, err_detail, False

        if not resolved_run_id:
            if prev_latest_run_id and reported_run_id == prev_latest_run_id:
                return None, "running", False, "", True
            if raw_status == "idle":
                return None, "running", False, "", True

        if (
            resolved_run_id
            and prev_latest_run_id
            and reported_run_id == prev_latest_run_id
            and resolved_run_id != prev_latest_run_id
        ):
            return resolved_run_id, "running", False, "", True

        recent_runs = waited.get("recentRuns") if isinstance(waited.get("recentRuns"), list) else []
        if resolved_run_id:
            for run in recent_runs:
                if isinstance(run, dict) and run.get("runId") == resolved_run_id:
                    r_status = str(run.get("status") or "").strip().lower()
                    if r_status:
                        return resolved_run_id, r_status, False, err_detail, False

        return resolved_run_id, raw_status, False, err_detail, False

    def _upload_t3_attachments(
        self, attachments: list[dict[str, Any]] | None
    ) -> tuple[list[dict[str, Any]], list[str]]:
        t3_atts: list[dict[str, Any]] = []
        fallback_paths: list[str] = []
        for att in attachments or []:
            if not isinstance(att, dict):
                continue
            path = att.get("path")
            if not isinstance(path, str) or not path:
                continue
            try:
                uploaded = self.client.upload_attachment(
                    path,
                    name=att.get("name") if isinstance(att.get("name"), str) else None,
                    mime_type=att.get("mime_type") if isinstance(att.get("mime_type"), str) else None,
                    kind=att.get("kind") if isinstance(att.get("kind"), str) else None,
                )
                t3_atts.append(uploaded)
            except Exception:
                fallback_paths.append(path)
        return t3_atts, fallback_paths

    def steer(
        self,
        text: str,
        *,
        attachments: list[dict[str, Any]] | None = None,
        thread_id: str | None = None,
    ) -> dict[str, Any]:
        """Deliver a mid-turn steering update to the active persistent T3 thread."""
        tid = (thread_id or "").strip()
        if not tid:
            state = self._read_thread_state()
            raw_tid = state.get("thread_id")
            tid = raw_tid.strip() if isinstance(raw_tid, str) else ""
        if not tid:
            raise RuntimeError(f"No active {self.engine_label} thread to steer")

        all_paths = [
            str(a["path"])
            for a in (attachments or [])
            if isinstance(a, dict) and isinstance(a.get("path"), str) and a["path"]
        ]
        steer_text = _append_attachment_paths(text, all_paths)
        if not steer_text.strip():
            raise RuntimeError("Cannot steer with empty message")

        if self.is_captain(tid):
            return self.captains.send_user(tid, steer_text, [], steer=True)
        res = self.client.call_tool(
            "t3_thread_send",
            {
                "threadId": tid,
                "message": steer_text,
                "mode": "steer",
            },
        )
        return res if isinstance(res, dict) else {}

    def interrupt(
        self,
        *,
        thread_id: str | None = None,
        reason: str = "Stopped by user from PC Control Chat",
    ) -> dict[str, Any]:
        """Interrupt the active run on the persistent T3 thread."""
        tid = (thread_id or "").strip() or (self.active_thread_id() or "")
        if not tid:
            return {"interrupted": False, "threadId": None}
        args: dict[str, Any] = {"threadId": tid}
        if reason:
            args["reason"] = reason
        res = self.client.call_tool("t3_thread_interrupt", args)
        return res if isinstance(res, dict) else {}

    def promote_queued_run(
        self,
        *,
        thread_id: str,
        queued_run_id: str,
        target_run_id: str | None = None,
    ) -> dict[str, Any]:
        """Promote an already-submitted T3 queued run to steer the currently active run."""
        tid = thread_id.strip()
        qrid = queued_run_id.strip()
        trid = (target_run_id or "").strip()
        if not tid or not qrid:
            raise RuntimeError("thread_id and queued_run_id are required")
        if not trid:
            try:
                head = self.client.call_tool(
                    "t3_thread_read",
                    {"threadId": tid, "view": "activity", "limit": 1},
                )
                head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
                cand = head_thread.get("activeRunId") or head_thread.get("latestRunId")
                if isinstance(cand, str) and cand.strip() and cand.strip() != qrid:
                    trid = cand.strip()
            except Exception:
                pass
        args: dict[str, Any] = {
            "action": "promote_to_steer",
            "threadId": tid,
            "queuedRunId": qrid,
        }
        if trid:
            args["targetRunId"] = trid
        res = self.client.call_tool("t3_queue", args)
        return res if isinstance(res, dict) else {}

    def cancel_queued_run(
        self,
        *,
        thread_id: str,
        queued_run_id: str,
    ) -> dict[str, Any]:
        """Cancel an already-submitted T3 queued run before it starts running."""
        tid = thread_id.strip()
        qrid = queued_run_id.strip()
        if not tid or not qrid:
            raise RuntimeError("thread_id and queued_run_id are required")
        res = self.client.call_tool(
            "t3_queue",
            {
                "action": "cancel",
                "threadId": tid,
                "queuedRunId": qrid,
            },
        )
        return res if isinstance(res, dict) else {}

    def _find_absorbing_run(
        self,
        thread_id: str,
        *,
        cancelled_run_id: str | None,
        candidate_run_id: str | None,
        expected_texts: tuple[str, ...],
        after_pos: int | None,
    ) -> str | None:
        """Detect when a cancelled T3 queued run was steered/absorbed into another active run."""
        norm_targets = {t.strip() for t in expected_texts if isinstance(t, str) and t.strip()}
        if not thread_id or not norm_targets:
            return None
        for cur_after in ((after_pos, None) if after_pos is not None else (None,)):
            try:
                args: dict[str, Any] = {
                    "threadId": thread_id,
                    "view": "messages",
                    "limit": 50,
                    "maxCharsPerItem": 20000,
                }
                if cur_after is not None:
                    args["afterPosition"] = cur_after
                res = self.client.call_tool("t3_thread_read", args)
            except Exception:
                return None
            items = res.get("items") if isinstance(res.get("items"), list) else []
            if not items:
                continue
            matched_other: str | None = None
            for item in reversed(items):
                if not isinstance(item, dict):
                    continue
                if str(item.get("type") or "").strip().lower() != "user_message":
                    continue
                irid = str(item.get("runId") or "").strip()
                if not irid or irid == cancelled_run_id:
                    continue
                itext = str(item.get("text") or "").strip()
                if not itext:
                    continue
                if itext in norm_targets or any(t in itext or itext in t for t in norm_targets if len(t) >= 4):
                    if candidate_run_id and irid == candidate_run_id:
                        return irid
                    if matched_other is None:
                        matched_other = irid
            if matched_other:
                return matched_other
        return None

    def _wait_for_run_settle(
        self,
        thread_id: str,
        *,
        run_id: str | None,
        prev_latest_run_id: str | None,
        queued_run_id: str | None,
        active_run_id: str | None,
        is_t3_queued: bool,
        activity_pos: int,
        seen_activity_items: dict[str, str],
        deadline: float,
        on_step: Callable[..., None] | None,
        accepts_kw: bool,
        accepts_pos3: bool,
        notify_t3_state: Callable[..., None],
        get_promoted_run_id: Callable[[], str | None] | None,
        is_stopped: Callable[[], bool] | None,
        coordinator: T3RunCoordinator | None,
        session: _ActiveSendSession | None,
        on_unsolicited_runs: Callable[[str, list[dict[str, Any]]], None] | None,
        is_primary: bool,
        on_delta: Callable[..., None] | None = None,
        stream_state: dict[str, Any] | None = None,
        record_submitted: Callable[[str | None], None] | None = None,
        on_html_render: Callable[[dict[str, Any]], None] | None = None,
        seen_html_renders: dict[str, int] | None = None,
        accepts_meta: bool = False,
        on_assistant_message: Callable[[dict[str, Any]], Any] | None = None,
        seen_finalized_messages: set[str] | None = None,
        accepts_delta_key: bool = False,
        wait_pending_queue_op: Callable[[], None] | None = None,
        expected_user_texts: tuple[str, ...] = (),
        start_pos: int | None = None,
        hard_deadline: float | None = None,
        has_pending_input: Callable[[], bool] | None = None,
    ) -> tuple[str | None, str, dict[str, Any], int]:
        """Block via `t3_thread_wait` with decoupled 100-250ms activity/delta/mid-turn polling until `run_id` settles."""
        last_waited: dict[str, Any] = {}
        poll_lock = threading.RLock()
        eff_hard_deadline = (
            float(hard_deadline)
            if hard_deadline is not None
            else max(float(deadline), time.monotonic() + self.max_timeout)
        )
        prev_t3_active_run_id: str | None = (
            active_run_id if (is_t3_queued and active_run_id and active_run_id != run_id) else None
        )

        def _redirect_to_run(new_rid: str, *, steered: bool = False, old_rid: str | None = None) -> None:
            nonlocal run_id, queued_run_id, active_run_id, prev_t3_active_run_id, is_t3_queued, prev_latest_run_id
            if old_rid and old_rid != new_rid and coordinator is not None:
                coordinator.delivery_store.clear_submitted(thread_id, old_rid)
            run_id = new_rid
            queued_run_id = None
            active_run_id = new_rid
            prev_t3_active_run_id = None
            is_t3_queued = False
            if prev_latest_run_id == run_id:
                prev_latest_run_id = None
            with poll_lock:
                shared_state["run_id"] = run_id
                shared_state["prev_latest_run_id"] = prev_latest_run_id
            if record_submitted is not None:
                record_submitted(run_id)
            if coordinator is not None and session is not None:
                pre = coordinator.register_run(session, run_id, is_primary=is_primary)
                if pre and on_unsolicited_runs is not None:
                    on_unsolicited_runs(thread_id, pre)
            notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued, steered=steered)

        def _recover_prev_active_before_unqueue(waited_payload: dict[str, Any]) -> None:
            nonlocal prev_t3_active_run_id
            prev_rid = prev_t3_active_run_id
            prev_t3_active_run_id = None
            if not prev_rid or prev_rid == run_id or coordinator is None or on_unsolicited_runs is None:
                return
            is_sub, _ = coordinator.delivery_store.get_submitted_user_id(thread_id, prev_rid)
            if not is_sub or coordinator.delivery_store.has_run(thread_id, prev_rid):
                return
            w_runs = waited_payload.get("recentRuns") if isinstance(waited_payload.get("recentRuns"), list) else []
            for r in w_runs:
                if isinstance(r, dict) and r.get("runId") == prev_rid:
                    st = str(r.get("status") or "").strip().lower()
                    if st in ("failed", "cancelled", "interrupted", "rolled_back"):
                        coordinator.delivery_store.clear_submitted(thread_id, prev_rid)
                        return
                    if st in _T3_IN_PROGRESS_STATUSES:
                        return
                    break
            on_unsolicited_runs(
                thread_id,
                [{"thread_id": thread_id, "run_id": prev_rid, "outcome": "completed", "sync": True}],
            )

        shared_state: dict[str, Any] = {
            "activity_pos": activity_pos,
            "run_id": run_id,
            "prev_latest_run_id": prev_latest_run_id,
            "allow_poll": True,
            "deadline": min(eff_hard_deadline, float(deadline)),
        }

        def _extend_deadline_locked(now_mono: float | None = None) -> float:
            now_m = time.monotonic() if now_mono is None else now_mono
            nxt = min(eff_hard_deadline, max(float(shared_state["deadline"]), now_m + self.timeout))
            shared_state["deadline"] = nxt
            return nxt

        def _is_waiting_for_user_input(waited_payload: dict[str, Any] | None = None) -> bool:
            if has_pending_input is not None:
                try:
                    if has_pending_input():
                        return True
                except Exception:
                    pass
            if isinstance(waited_payload, dict) and waited_payload:
                if waited_payload.get("needsInput") or waited_payload.get("pendingInput") or waited_payload.get("pendingInputs"):
                    return True
                w_thread = waited_payload.get("thread")
                if isinstance(w_thread, dict) and (
                    w_thread.get("pendingInputs") or w_thread.get("needsInput") or w_thread.get("pendingInput")
                ):
                    return True
                w_run = waited_payload.get("run")
                if isinstance(w_run, dict):
                    rst = str(w_run.get("status") or "").strip().lower()
                    if rst in ("waiting_for_input", "needs_input", "paused_for_input", "awaiting_input"):
                        return True
            return False

        seen_done_activity_items: set[str] = set()
        activity_changes = [0]
        poll_exec_lock = threading.Lock()
        stop_poller = threading.Event()
        poller_thread: threading.Thread | None = None

        has_activity_consumers = (
            on_step is not None
            or on_delta is not None
            or on_html_render is not None
            or on_assistant_message is not None
        )
        use_bg_poller = (
            has_activity_consumers
            and self.activity_poll_interval_s > 0.0
            and self.poll_wait_ms >= 500
        )

        if use_bg_poller:
            def _bg_poll_loop() -> None:
                # Short initial wait lets fast mock/already-settled calls finish without an extra RPC.
                base_delay = self.activity_poll_interval_s
                cur_delay = base_delay
                max_delay = max(base_delay, 1.0)
                first_delay = min(0.18, base_delay)
                if stop_poller.wait(first_delay):
                    return
                while not stop_poller.is_set():
                    try:
                        if is_stopped is not None and is_stopped():
                            return
                        with poll_lock:
                            cur_deadline = float(shared_state["deadline"])
                            allow = bool(shared_state["allow_poll"])
                            cur_pos = int(shared_state["activity_pos"])
                            cur_rid = shared_state["run_id"]
                            cur_prev = shared_state["prev_latest_run_id"]
                        if time.monotonic() >= cur_deadline and not _is_waiting_for_user_input():
                            return
                        if allow:
                            with poll_exec_lock:
                                if stop_poller.is_set():
                                    return
                                with poll_lock:
                                    cur_pos = int(shared_state["activity_pos"])
                                    cur_rid = shared_state["run_id"]
                                    cur_prev = shared_state["prev_latest_run_id"]
                                prev_changes = activity_changes[0]
                                new_pos = self._poll_activity(
                                    thread_id,
                                    after_pos=cur_pos,
                                    run_id=cur_rid,
                                    prev_latest_run_id=cur_prev,
                                    seen_items=seen_activity_items,
                                    on_step=on_step,
                                    accepts_kw=accepts_kw,
                                    accepts_pos3=accepts_pos3,
                                    on_delta=on_delta,
                                    stream_state=stream_state,
                                    on_html_render=on_html_render,
                                    seen_html_renders=seen_html_renders,
                                    accepts_meta=accepts_meta,
                                    on_assistant_message=on_assistant_message,
                                    seen_finalized_messages=seen_finalized_messages,
                                    allow_finalize_assistant=True,
                                    accepts_delta_key=accepts_delta_key,
                                    seen_done_items=seen_done_activity_items,
                                    change_counter=activity_changes,
                                    stop_event=stop_poller,
                                )
                                advanced = (new_pos > cur_pos) or (activity_changes[0] > prev_changes)
                            with poll_lock:
                                if new_pos > shared_state["activity_pos"]:
                                    shared_state["activity_pos"] = new_pos
                                if stream_state is not None and stream_state.get("held"):
                                    # Answered and only waiting on a timer / background task: not a stall.
                                    _extend_deadline_locked()
                                if advanced:
                                    _extend_deadline_locked()
                                    cur_delay = base_delay
                                else:
                                    cur_delay = min(max_delay, cur_delay * 1.5)
                    except Exception as exc:
                        print(
                            f"chat bg activity poll error: {type(exc).__name__}: {exc}",
                            file=sys.stderr,
                            flush=True,
                        )
                        cur_delay = min(max_delay, cur_delay * 1.5)
                    if stop_poller.wait(cur_delay):
                        return

            poller_thread = threading.Thread(
                target=_bg_poll_loop,
                name="pcapi-t3-act-poll",
                daemon=True,
            )
            poller_thread.start()

        try:
            while True:
                if is_stopped is not None and is_stopped():
                    with poll_lock:
                        activity_pos = int(shared_state["activity_pos"])
                    return run_id, "interrupted", last_waited, activity_pos

                promoted_id = get_promoted_run_id() if (is_primary and get_promoted_run_id is not None) else None
                if promoted_id and promoted_id != run_id:
                    _redirect_to_run(promoted_id, old_rid=run_id)

                waiting_input = _is_waiting_for_user_input(last_waited)
                with poll_lock:
                    if waiting_input:
                        _extend_deadline_locked()
                    cur_deadline = float(shared_state["deadline"])
                remaining_ms = int((cur_deadline - time.monotonic()) * 1000)
                if remaining_ms <= 0:
                    raise RuntimeError(f"Timed out waiting for {self.engine_label} reply")
                effective_wait_ms = max(self.poll_wait_ms, 5000) if use_bg_poller else self.poll_wait_ms
                wait_args: dict[str, Any] = {
                    "threadId": thread_id,
                    "timeoutMs": min(effective_wait_ms, remaining_ms),
                }
                if run_id:
                    wait_args["runId"] = run_id
                waited = self.client.call_tool("t3_thread_wait", wait_args)
                last_waited = waited if isinstance(waited, dict) else {}

                if is_stopped is not None and is_stopped():
                    with poll_lock:
                        activity_pos = int(shared_state["activity_pos"])
                    return run_id, "interrupted", last_waited, activity_pos

                # Check again in case promote_to_steer redirected us while t3_thread_wait was blocking.
                promoted_after = get_promoted_run_id() if (is_primary and get_promoted_run_id is not None) else None
                if promoted_after and promoted_after != run_id:
                    _redirect_to_run(promoted_after, old_rid=run_id)
                    continue

                waited_thread = last_waited.get("thread") if isinstance(last_waited.get("thread"), dict) else {}
                waited_run = last_waited.get("run") if isinstance(last_waited.get("run"), dict) else {}
                was_t3_queued_before = is_t3_queued
                prev_active_before = prev_t3_active_run_id or (
                    active_run_id if (active_run_id and active_run_id != run_id) else None
                )
                waited_active_rid = waited_thread.get("activeRunId")
                if isinstance(waited_active_rid, str) and waited_active_rid.strip():
                    waited_active_str = waited_active_rid.strip()
                    if waited_active_str != run_id:
                        active_run_id = waited_active_str
                        prev_active_before = waited_active_str
                        if is_t3_queued:
                            prev_t3_active_run_id = waited_active_str
                    elif is_t3_queued:
                        _recover_prev_active_before_unqueue(last_waited)
                        is_t3_queued = False
                        queued_run_id = None
                        active_run_id = run_id
                        notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)

                prev_run_id = run_id
                run_id, status, timed_out, err_detail, is_stale = self._extract_wait_state(
                    last_waited, run_id, prev_latest_run_id
                )
                with poll_lock:
                    shared_state["run_id"] = run_id
                    shared_state["allow_poll"] = not is_stale
                if run_id and run_id != prev_run_id:
                    if is_primary and record_submitted is not None:
                        record_submitted(run_id)
                    if coordinator is not None and session is not None:
                        pre = coordinator.register_run(session, run_id, is_primary=is_primary)
                        if pre and on_unsolicited_runs is not None:
                            on_unsolicited_runs(thread_id, pre)
                waited_run_status = str(waited_run.get("status") or last_waited.get("status") or "").strip().lower()
                if waited_run_status == "queued" and run_id:
                    if not is_t3_queued or queued_run_id != run_id:
                        is_t3_queued = True
                        queued_run_id = run_id
                        if active_run_id and active_run_id != run_id:
                            prev_t3_active_run_id = active_run_id
                        notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)
                elif is_t3_queued and status != "cancelled" and (
                    waited_run_status in ("running", "starting", "in_progress")
                    or status in _T3_TERMINAL_STATUSES
                    or status == "idle"
                ):
                    _recover_prev_active_before_unqueue(last_waited)
                    is_t3_queued = False
                    queued_run_id = None
                    active_run_id = run_id
                    notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)

                # If a queued run was cancelled, check for an in-flight steer/cancel op OR
                # external steer/absorption into an active run before treating it as an error.
                if status == "cancelled" and not timed_out and not is_stale and is_primary:
                    if wait_pending_queue_op is not None:
                        try:
                            wait_pending_queue_op()
                        except Exception:
                            pass
                    if is_stopped is not None and is_stopped():
                        with poll_lock:
                            activity_pos = int(shared_state["activity_pos"])
                        return run_id, "interrupted", last_waited, activity_pos
                    promoted_now = get_promoted_run_id() if get_promoted_run_id is not None else None
                    if promoted_now and promoted_now != run_id:
                        _redirect_to_run(promoted_now, old_rid=run_id)
                        continue
                    explicit_target: str | None = None
                    for raw_target in (
                        last_waited.get("promotedToRunId"),
                        last_waited.get("steeredToRunId"),
                        last_waited.get("absorbedIntoRunId"),
                        last_waited.get("targetRunId"),
                        waited_run.get("promotedToRunId"),
                        waited_run.get("steeredToRunId"),
                        waited_run.get("absorbedIntoRunId"),
                        waited_run.get("targetRunId"),
                    ):
                        if isinstance(raw_target, str) and raw_target.strip() and raw_target.strip() != run_id:
                            explicit_target = raw_target.strip()
                            break
                    if explicit_target:
                        _redirect_to_run(explicit_target, steered=True, old_rid=run_id)
                        continue
                    never_started = waited_run.get("startedAt") is None
                    if was_t3_queued_before or never_started:
                        absorbing = self._find_absorbing_run(
                            thread_id,
                            cancelled_run_id=run_id,
                            candidate_run_id=prev_active_before,
                            expected_texts=expected_user_texts,
                            after_pos=start_pos,
                        )
                        if absorbing and absorbing != run_id:
                            already_delivered = (
                                coordinator is not None
                                and coordinator.delivery_store.has_run(thread_id, absorbing)
                            )
                            _redirect_to_run(absorbing, steered=True, old_rid=run_id)
                            if already_delivered:
                                with poll_lock:
                                    activity_pos = int(shared_state["activity_pos"])
                                return absorbing, "absorbed_delivered", last_waited, activity_pos
                            continue

                run_settled_now = (
                    (not timed_out)
                    and (not is_stale)
                    and (not status or status in _T3_TERMINAL_STATUSES or status == "idle")
                )
                if run_settled_now and poller_thread is not None:
                    stop_poller.set()
                    if poller_thread.is_alive():
                        poller_thread.join(timeout=1.0)
                should_main_poll = (
                    has_activity_consumers
                    and not is_stale
                    and (
                        run_settled_now
                        or not timed_out
                        or not use_bg_poller
                        or poller_thread is None
                        or not poller_thread.is_alive()
                    )
                )
                if should_main_poll:
                    with poll_exec_lock:
                        with poll_lock:
                            cur_pos = int(shared_state["activity_pos"])
                        prev_changes = activity_changes[0]
                        polled_pos = self._poll_activity(
                            thread_id,
                            after_pos=cur_pos,
                            run_id=run_id,
                            prev_latest_run_id=prev_latest_run_id,
                            seen_items=seen_activity_items,
                            on_step=on_step,
                            accepts_kw=accepts_kw,
                            accepts_pos3=accepts_pos3,
                            on_delta=on_delta,
                            stream_state=stream_state,
                            on_html_render=on_html_render,
                            seen_html_renders=seen_html_renders,
                            accepts_meta=accepts_meta,
                            on_assistant_message=on_assistant_message,
                            seen_finalized_messages=seen_finalized_messages,
                            allow_finalize_assistant=(not run_settled_now),
                            accepts_delta_key=accepts_delta_key,
                            seen_done_items=seen_done_activity_items,
                            change_counter=activity_changes,
                        )
                        advanced = (polled_pos > cur_pos) or (activity_changes[0] > prev_changes)
                    with poll_lock:
                        if advanced:
                            _extend_deadline_locked()
                        if polled_pos > shared_state["activity_pos"]:
                            shared_state["activity_pos"] = polled_pos
                        activity_pos = int(shared_state["activity_pos"])
                if _is_waiting_for_user_input(last_waited):
                    with poll_lock:
                        _extend_deadline_locked()
                if timed_out:
                    continue
                if is_stale:
                    if self.retry_delay > 0:
                        with poll_lock:
                            cur_dl = float(shared_state["deadline"])
                        wait_s = min(self.retry_delay, max(0.0, cur_dl - time.monotonic()))
                        if wait_s > 0.0:
                            if session is not None:
                                session.wake_event.wait(timeout=wait_s)
                            else:
                                time.sleep(wait_s)
                    continue
                if status in ("failed", "cancelled", "interrupted", "rolled_back"):
                    raise RuntimeError(f"{self.engine_label} run {status}: {err_detail or status}")
                if not status or status in _T3_TERMINAL_STATUSES or status == "idle":
                    with poll_lock:
                        activity_pos = int(shared_state["activity_pos"])
                    return run_id, status, last_waited, activity_pos
        finally:
            stop_poller.set()
            if poller_thread is not None and poller_thread.is_alive():
                poller_thread.join(timeout=1.0)

    def _probe_next_run(
        self,
        thread_id: str,
        *,
        current_run_id: str | None,
        seen_run_ids: set[str],
        cur_msgs: _T3RunMessages,
        last_waited: dict[str, Any],
        deadline: float,
        coordinator: T3RunCoordinator | None,
        session: _ActiveSendSession | None,
        is_stopped: Callable[[], bool] | None,
    ) -> tuple[str | None, str]:
        """Check whether a follow-up run started after `current_run_id` settled."""
        deferred = coordinator.peek_deferred_runs(session) if (coordinator is not None and session is not None) else []
        waited_thread = last_waited.get("thread") if isinstance(last_waited.get("thread"), dict) else {}
        waited_runs = last_waited.get("recentRuns") if isinstance(last_waited.get("recentRuns"), list) else []

        cur_min_pos = cur_msgs.max_position
        cand, status = self._find_next_run(
            current_run_id,
            seen_run_ids,
            thread_obj=cur_msgs.thread or waited_thread,
            recent_runs=cur_msgs.recent_runs or waited_runs,
            items=cur_msgs.all_items,
            deferred_runs=deferred,
            min_position=cur_min_pos,
        )
        if cand:
            return cand, status

        if self.continuation_grace_s <= 0.0:
            return None, ""
        if is_stopped is not None and is_stopped():
            return None, ""

        grace = min(self.continuation_grace_s, max(0.0, deadline - time.monotonic()))
        if grace > 0.0:
            if session is not None:
                session.wake_event.wait(timeout=grace)
            else:
                time.sleep(grace)
        if is_stopped is not None and is_stopped():
            return None, ""

        deferred = coordinator.peek_deferred_runs(session) if (coordinator is not None and session is not None) else []
        cand, status = self._find_next_run(
            current_run_id,
            seen_run_ids,
            deferred_runs=deferred,
            min_position=cur_min_pos,
        )
        if cand:
            return cand, status

        try:
            head = self.client.call_tool(
                "t3_thread_read",
                {"threadId": thread_id, "view": "activity", "limit": 1},
            )
        except Exception:
            return None, ""
        head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
        head_runs = head.get("recentRuns") if isinstance(head.get("recentRuns"), list) else []
        head_items = head.get("items") if isinstance(head.get("items"), list) else []
        return self._find_next_run(
            current_run_id,
            seen_run_ids,
            thread_obj=head_thread,
            recent_runs=head_runs,
            items=head_items,
            deferred_runs=deferred,
            min_position=cur_min_pos,
        )

    def send(
        self,
        text: str,
        *,
        fresh: bool = False,
        attachments: list[dict[str, Any]] | None = None,
        on_step: Callable[..., None] | None = None,
        on_delta: Callable[..., None] | None = None,
        on_t3_state: Callable[[dict[str, Any]], None] | None = None,
        get_promoted_run_id: Callable[[], str | None] | None = None,
        coordinator: T3RunCoordinator | None = None,
        is_stopped: Callable[[], bool] | None = None,
        on_unsolicited_runs: Callable[[str, list[dict[str, Any]]], None] | None = None,
        user_id: str | None = None,
        on_html_render: Callable[[dict[str, Any]], None] | None = None,
        on_assistant_message: Callable[[dict[str, Any]], Any] | None = None,
        on_final_item: Callable[[dict[str, Any]], None] | None = None,
        wait_pending_queue_op: Callable[[], None] | None = None,
        has_pending_input: Callable[[], bool] | None = None,
    ) -> str:
        if self.captains and self.captains.enabled:
            self.captains.configure(self.engine_key, self, True, ensure=True)
        state = self._read_thread_state()
        thread_id = state.get("thread_id") if isinstance(state.get("thread_id"), str) else None
        needs_bootstrap = bool(state.get("needs_bootstrap"))
        start_pos: int | None = None
        prev_latest_run_id: str | None = None
        run_id: str | None = None
        send_returned_run_id: str | None = None
        queued_run_id: str | None = None
        active_run_id: str | None = None
        is_t3_queued = False
        session: _ActiveSendSession | None = None

        def _record_submitted(rid: str | None) -> None:
            if coordinator is not None and thread_id and rid:
                coordinator.delivery_store.record_submitted(thread_id, rid, user_id=user_id)

        def _notify_t3_state(
            rid: str | None = None,
            qrid: str | None = None,
            arid: str | None = None,
            queued: bool = False,
            *,
            steered: bool = False,
        ) -> None:
            if on_t3_state is None or not thread_id:
                return
            try:
                on_t3_state(
                    {
                        "thread_id": thread_id,
                        "run_id": rid,
                        "queued_run_id": qrid if queued else None,
                        "active_run_id": arid or (rid if not queued else None),
                        "queued": queued,
                        "steered": steered,
                    }
                )
            except Exception:
                pass

        all_paths = [
            str(a["path"])
            for a in (attachments or [])
            if isinstance(a, dict) and isinstance(a.get("path"), str) and a["path"]
        ]
        t3_attachments, fallback_paths = self._upload_t3_attachments(attachments)
        effective_text = _append_attachment_paths(text, fallback_paths)
        expected_user_texts = tuple(dict.fromkeys(t for t in (text.strip(), effective_text.strip()) if t))

        consumed_run_ids: list[str] = []
        consumed_message_ids: list[str] = []
        released_unsolicited_runs: list[str] = []
        observed_recent_runs: list[dict[str, Any]] = []
        chain_max_pos: int | None = None

        def _merge_recent_runs(runs: Any) -> None:
            if not isinstance(runs, list):
                return
            by_id: dict[str, dict[str, Any]] = {
                str(r.get("runId")).strip(): r
                for r in observed_recent_runs
                if isinstance(r, dict) and isinstance(r.get("runId"), str) and r.get("runId").strip()
            }
            for r in runs:
                if isinstance(r, dict) and isinstance(r.get("runId"), str) and r.get("runId").strip():
                    by_id[str(r["runId"]).strip()] = r
            observed_recent_runs[:] = list(by_id.values())

        try:
            if thread_id:
                if coordinator is not None:
                    session = coordinator.begin_send(thread_id)
                try:
                    cached_pos = (
                        coordinator.delivery_store.last_position(thread_id)
                        if coordinator is not None
                        else None
                    )
                    head_active_run_id: str | None = None
                    head_status = ""
                    if cached_pos is not None and not fresh:
                        # Fast path: reuse cached thread position and last known runId to skip a blocking pre-send read.
                        start_pos = int(cached_pos)
                        prev_latest_run_id = self._get_last_known_run_id(thread_id)
                        if not prev_latest_run_id and coordinator is not None:
                            prev_latest_run_id = coordinator.delivery_store.last_delivered_run_id(thread_id)
                    else:
                        head = self.client.call_tool(
                            "t3_thread_read",
                            {"threadId": thread_id, "view": "activity", "limit": 1},
                        )
                        head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
                        prev_rid = head_thread.get("latestRunId")
                        prev_latest_run_id = (
                            str(prev_rid).strip() if isinstance(prev_rid, str) and prev_rid.strip() else None
                        )
                        head_active = head_thread.get("activeRunId")
                        head_active_run_id = (
                            str(head_active).strip() if isinstance(head_active, str) and head_active.strip() else None
                        )
                        head_status = str(head_thread.get("status") or "").strip().lower()
                        items = head.get("items") if isinstance(head.get("items"), list) else []
                        if items and isinstance(items[0], dict) and isinstance(items[0].get("position"), int):
                            start_pos = int(items[0]["position"])
                        elif isinstance(head.get("nextPosition"), int):
                            start_pos = max(-1, int(head["nextPosition"]))
                        elif isinstance(head_thread.get("itemCount"), int):
                            start_pos = int(head_thread["itemCount"]) - 1

                    self._sync_model_selection(thread_id, state)

                    apply_boot = fresh or needs_bootstrap
                    if self.is_captain(thread_id) and user_id:
                        sent = self.captains.send_user(thread_id, effective_text, t3_attachments, fresh=fresh)
                    elif t3_attachments and not apply_boot:
                        att_args: dict[str, Any] = {
                            "threadId": thread_id,
                            "attachments": t3_attachments,
                        }
                        if effective_text:
                            att_args["message"] = effective_text
                        try:
                            sent = self.client.call_tool("t3_thread_send_attachments", att_args)
                        except RuntimeError as att_exc:
                            if _is_thread_missing_error(att_exc):
                                raise
                            # Fall back cleanly to plain message with [attachment: /abs/path].
                            fallback_msg = _append_attachment_paths(text, all_paths)
                            sent = self.client.call_tool(
                                "t3_thread_send",
                                {"threadId": thread_id, "message": fallback_msg, "mode": "queue"},
                            )
                    else:
                        msg_text = (
                            _append_attachment_paths(text, all_paths)
                            if (t3_attachments and apply_boot)
                            else effective_text
                        )
                        if apply_boot:
                            msg_text = self._apply_bootstrap(msg_text)
                        send_args: dict[str, Any] = {
                            "threadId": thread_id,
                            "message": msg_text,
                            "mode": "queue",
                        }
                        if fresh:
                            send_args["freshContext"] = True
                        sent = self.client.call_tool("t3_thread_send", send_args)
                        if needs_bootstrap:
                            state.pop("needs_bootstrap", None)
                            try:
                                self._write_thread_state(state)
                            except OSError:
                                pass

                    run_obj = sent.get("run") if isinstance(sent.get("run"), dict) else {}
                    raw_qrid = sent.get("queuedRunId") or run_obj.get("queuedRunId")
                    sent_queued_run_id = (
                        str(raw_qrid).strip() if isinstance(raw_qrid, str) and raw_qrid.strip() else None
                    )
                    raw_rid = sent.get("runId") or run_obj.get("runId")
                    sent_run_id = str(raw_rid).strip() if isinstance(raw_rid, str) and raw_rid.strip() else None
                    run_id = sent_run_id or sent_queued_run_id
                    send_returned_run_id = run_id
                    sent_status = str(sent.get("status") or run_obj.get("status") or "").strip().lower()
                    cand_active = sent.get("activeRunId") or sent.get("targetRunId") or head_active_run_id
                    active_run_id = (
                        str(cand_active).strip() if isinstance(cand_active, str) and cand_active.strip() else None
                    )
                    if (
                        not active_run_id
                        and head_status in _T3_IN_PROGRESS_STATUSES
                        and prev_latest_run_id
                        and prev_latest_run_id != run_id
                    ):
                        active_run_id = prev_latest_run_id
                    effective_qrid = sent_queued_run_id or (
                        sent_run_id if (sent_status == "queued" or bool(sent.get("queued"))) else None
                    )
                    if effective_qrid and (
                        sent_status == "queued"
                        or bool(sent.get("queued"))
                        or (
                            sent_queued_run_id is not None
                            and sent_status not in ("running", "in_progress", "completed", "done")
                        )
                        or (active_run_id is not None and active_run_id != effective_qrid)
                    ):
                        queued_run_id = effective_qrid
                        is_t3_queued = True
                    if coordinator is not None and session is not None and run_id:
                        _record_submitted(run_id)
                        pre = coordinator.register_run(session, run_id, is_primary=True)
                        if pre and on_unsolicited_runs is not None:
                            on_unsolicited_runs(thread_id, pre)
                    _notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)
                except RuntimeError as exc:
                    if _is_thread_missing_error(exc) and not self.is_captain(thread_id):
                        if coordinator is not None and session is not None:
                            coordinator.end_send(session)
                            session = None
                        thread_id = None
                        start_pos = None
                        prev_latest_run_id = None
                        run_id = None
                        send_returned_run_id = None
                        queued_run_id = None
                        active_run_id = None
                        is_t3_queued = False
                    else:
                        raise

            if not thread_id:
                project_id = (
                    state.get("project_id")
                    if isinstance(state.get("project_id"), str) and state.get("project_id")
                    else self._find_or_create_project()
                )
                model_sel = self._model_selection()
                launch_msg = self._apply_bootstrap(effective_text or "See attached file(s).")
                launch_args: dict[str, Any] = {
                    "projectId": project_id,
                    "title": self.thread_title,
                    "message": launch_msg,
                    "modelSelection": model_sel,
                    "runtimeMode": "full-access",
                    "interactionMode": "default",
                }
                if t3_attachments:
                    launch_args["attachments"] = t3_attachments
                launched = self.client.call_tool("t3_thread_launch", launch_args)
                thread_obj = launched.get("thread") if isinstance(launched.get("thread"), dict) else {}
                tid = launched.get("threadId") or thread_obj.get("threadId")
                if not tid:
                    raise RuntimeError("t3_thread_launch returned no threadId")
                thread_id = str(tid)
                run_obj = launched.get("run") if isinstance(launched.get("run"), dict) else {}
                rid = (
                    launched.get("runId")
                    or launched.get("queuedRunId")
                    or run_obj.get("runId")
                    or thread_obj.get("latestRunId")
                )
                run_id = str(rid) if rid else None
                send_returned_run_id = run_id
                active_run_id = run_id
                start_pos = -1
                prev_latest_run_id = None
                state.update(
                    {
                        "thread_id": thread_id,
                        "project_id": project_id,
                        "title": self.thread_title,
                        "instance_id": model_sel.get("instanceId"),
                        "configured_selection": model_sel,
                    }
                )
                try:
                    self._write_thread_state(state)
                except OSError:
                    pass
                if coordinator is not None:
                    session = coordinator.begin_send(thread_id)
                    if run_id:
                        _record_submitted(run_id)
                        coordinator.register_run(session, run_id, is_primary=True)
                _notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)

            accepts_kw, accepts_pos3 = _callback_accepts_step_id(on_step)
            accepts_meta = _callback_accepts_kwarg(on_step, "meta")
            accepts_delta_key = _callback_accepts_kwarg(on_delta, "item_key") if on_delta is not None else False
            activity_pos = start_pos if start_pos is not None else -1
            seen_activity_items: dict[str, str] = {}
            seen_html_renders: dict[str, int] = {}
            seen_finalized_messages: set[str] = set()
            stream_state: dict[str, Any] = {"texts": {}, "last_emitted": "", "active_key": None}
            start_mono = time.monotonic()
            hard_deadline = start_mono + self.max_timeout
            deadline = min(hard_deadline, start_mono + self.timeout)
            delivered_midturn_any = [False]

            def _item_all_mids(it: dict[str, Any]) -> list[str]:
                raw_all = it.get("all_message_ids")
                if isinstance(raw_all, list) and raw_all:
                    return [str(m).strip() for m in raw_all if isinstance(m, str) and m.strip()]
                mid = it.get("message_id")
                return [str(mid).strip()] if isinstance(mid, str) and mid.strip() else []

            def _is_item_already_delivered(it: dict[str, Any]) -> bool:
                mids = _item_all_mids(it)
                if not mids:
                    return False
                if any(m in seen_finalized_messages for m in mids):
                    return True
                if coordinator is not None and thread_id and coordinator.delivery_store.has_any_message(thread_id, mids):
                    return True
                return False

            def _emit_midturn_callback(info: dict[str, Any]) -> None:
                if on_assistant_message is None:
                    return
                delivered = on_assistant_message(info)
                if delivered is not False:
                    delivered_midturn_any[0] = True

            def _flush_items_midturn(items_to_flush: list[dict[str, Any]], *, push_fcm: bool = True) -> None:
                if on_assistant_message is None or not thread_id:
                    return
                for it in items_to_flush:
                    if _is_item_already_delivered(it):
                        continue
                    it_text = str(it.get("text") or "").strip()
                    if not it_text:
                        continue
                    mids = _item_all_mids(it)
                    seen_finalized_messages.update(mids)
                    _emit_midturn_callback(
                        {
                            "thread_id": thread_id,
                            "run_id": it.get("run_id"),
                            "message_id": it.get("message_id"),
                            "all_message_ids": mids,
                            "item_id": it.get("item_id"),
                            "position": it.get("position"),
                            "text": it_text,
                            "push_fcm": push_fcm,
                        }
                    )

            run_id, wait_status, last_waited, activity_pos = self._wait_for_run_settle(
                thread_id,
                run_id=run_id,
                prev_latest_run_id=prev_latest_run_id,
                queued_run_id=queued_run_id,
                active_run_id=active_run_id,
                is_t3_queued=is_t3_queued,
                activity_pos=activity_pos,
                seen_activity_items=seen_activity_items,
                deadline=deadline,
                on_step=on_step,
                accepts_kw=accepts_kw,
                accepts_pos3=accepts_pos3,
                notify_t3_state=_notify_t3_state,
                get_promoted_run_id=get_promoted_run_id,
                is_stopped=is_stopped,
                coordinator=coordinator,
                session=session,
                on_unsolicited_runs=on_unsolicited_runs,
                is_primary=True,
                on_delta=on_delta,
                stream_state=stream_state,
                record_submitted=_record_submitted,
                on_html_render=on_html_render,
                seen_html_renders=seen_html_renders,
                accepts_meta=accepts_meta,
                on_assistant_message=_emit_midturn_callback if on_assistant_message is not None else None,
                seen_finalized_messages=seen_finalized_messages,
                accepts_delta_key=accepts_delta_key,
                wait_pending_queue_op=wait_pending_queue_op,
                expected_user_texts=expected_user_texts,
                start_pos=start_pos,
                hard_deadline=hard_deadline,
                has_pending_input=has_pending_input,
            )
            deadline = min(hard_deadline, max(deadline, time.monotonic() + self.timeout))
            _merge_recent_runs(last_waited.get("recentRuns"))
            if is_stopped is not None and is_stopped():
                return "(no response)"
            if wait_status == "absorbed_delivered":
                return ""

            if coordinator is not None and session is not None:
                coordinator.set_checking_continuation(session)

            cur_msgs = self._fetch_run_messages_with_retries(thread_id, run_id, start_pos)
            _merge_recent_runs(cur_msgs.recent_runs)
            seen_run_ids: set[str] = set()
            if prev_latest_run_id:
                seen_run_ids.add(prev_latest_run_id)
            if run_id:
                seen_run_ids.add(run_id)
                consumed_run_ids.append(run_id)
            consumed_message_ids.extend(cur_msgs.message_ids())
            chain_texts: list[str] = []
            primary_text = cur_msgs.joined_text()
            if primary_text:
                chain_texts.append(primary_text)
            pending_bubble_items: list[dict[str, Any]] = [
                it for it in cur_msgs.assistant_items if not _is_item_already_delivered(it)
            ]
            chain_max_pos = cur_msgs.max_position

            cur_run_id = run_id
            can_detect_unsolicited_race = (
                send_returned_run_id is None
                and bool(cur_run_id)
                and not cur_msgs.has_user_message
            )

            for _ in range(_MAX_CONTINUATION_RUNS):
                if is_stopped is not None and is_stopped():
                    break
                if coordinator is not None and session is not None:
                    coordinator.set_checking_continuation(session)

                next_run_id, next_status = self._probe_next_run(
                    thread_id,
                    current_run_id=cur_run_id,
                    seen_run_ids=seen_run_ids,
                    cur_msgs=cur_msgs,
                    last_waited=last_waited,
                    deadline=deadline,
                    coordinator=coordinator,
                    session=session,
                    is_stopped=is_stopped,
                )
                if not next_run_id:
                    break

                if coordinator is not None and coordinator.delivery_store.is_submitted_for_other_user(
                    thread_id, next_run_id, user_id
                ):
                    break

                probe_after = chain_max_pos if chain_max_pos is not None else start_pos
                next_msgs = self._fetch_run_messages(
                    thread_id, next_run_id, probe_after, allow_fallback_latest=False
                )
                _merge_recent_runs(next_msgs.recent_runs)

                if next_msgs.has_user_message:
                    if can_detect_unsolicited_race and cur_run_id:
                        # Our send returned no runId and the first run we observed had no
                        # user_message, while the immediately following run has one: the first
                        # run was a racing unsolicited run and next_run_id is our real user turn.
                        can_detect_unsolicited_race = False
                        racing_rid = cur_run_id
                        consumed_run_ids = [r for r in consumed_run_ids if r != racing_rid]
                        consumed_message_ids.clear()
                        chain_texts.clear()
                        pending_bubble_items.clear()
                        released_unsolicited_runs.append(racing_rid)
                        if coordinator is not None and session is not None:
                            coordinator.delivery_store.clear_submitted(thread_id, racing_rid)
                            coordinator.release_run(session, racing_rid)
                        if on_unsolicited_runs is not None:
                            on_unsolicited_runs(
                                thread_id,
                                [{"thread_id": thread_id, "run_id": racing_rid, "outcome": "completed"}],
                            )
                        seen_run_ids.add(next_run_id)
                        consumed_run_ids.append(next_run_id)
                        _record_submitted(next_run_id)
                        if coordinator is not None and session is not None:
                            coordinator.register_run(session, next_run_id, is_primary=True)
                        _notify_t3_state(next_run_id, None, next_run_id, False)
                        if next_status not in _T3_TERMINAL_STATUSES:
                            next_run_id, next_status, last_waited, activity_pos = self._wait_for_run_settle(
                                thread_id,
                                run_id=next_run_id,
                                prev_latest_run_id=racing_rid,
                                queued_run_id=None,
                                active_run_id=next_run_id,
                                is_t3_queued=False,
                                activity_pos=activity_pos,
                                seen_activity_items=seen_activity_items,
                                deadline=deadline,
                                on_step=on_step,
                                accepts_kw=accepts_kw,
                                accepts_pos3=accepts_pos3,
                                notify_t3_state=_notify_t3_state,
                                get_promoted_run_id=None,
                                is_stopped=is_stopped,
                                coordinator=coordinator,
                                session=session,
                                on_unsolicited_runs=on_unsolicited_runs,
                                is_primary=True,
                                on_delta=on_delta,
                                stream_state=stream_state,
                                record_submitted=_record_submitted,
                                on_html_render=on_html_render,
                                seen_html_renders=seen_html_renders,
                                accepts_meta=accepts_meta,
                                on_assistant_message=_emit_midturn_callback if on_assistant_message is not None else None,
                                seen_finalized_messages=seen_finalized_messages,
                                accepts_delta_key=accepts_delta_key,
                                hard_deadline=hard_deadline,
                                has_pending_input=has_pending_input,
                            )
                            deadline = min(hard_deadline, max(deadline, time.monotonic() + self.timeout))
                            _merge_recent_runs(last_waited.get("recentRuns"))
                            if is_stopped is not None and is_stopped():
                                break
                            next_msgs = self._fetch_run_messages_with_retries(
                                thread_id, next_run_id, probe_after
                            )
                            _merge_recent_runs(next_msgs.recent_runs)
                        else:
                            last_waited = {}
                            if not next_msgs.assistant_items:
                                next_msgs = self._fetch_run_messages_with_retries(
                                    thread_id, next_run_id, probe_after
                                )
                                _merge_recent_runs(next_msgs.recent_runs)
                        next_text = next_msgs.joined_text()
                        if next_text:
                            chain_texts.append(next_text)
                        pending_bubble_items.extend(
                            it for it in next_msgs.assistant_items if not _is_item_already_delivered(it)
                        )
                        consumed_message_ids.extend(next_msgs.message_ids())
                        if next_msgs.max_position is not None and (
                            chain_max_pos is None or next_msgs.max_position > chain_max_pos
                        ):
                            chain_max_pos = next_msgs.max_position
                        cur_run_id = next_run_id
                        cur_msgs = next_msgs
                        continue
                    # Next run belongs to a separate user message, not a continuation of ours.
                    break

                # Candidate continuation run (no user_message seen yet): deliver any finalized
                # bubbles from the completed run immediately so Ayush sees them live while the
                # continuation run works, then wait for the continuation to settle.
                if on_assistant_message is not None and pending_bubble_items:
                    _flush_items_midturn(pending_bubble_items, push_fcm=True)
                    pending_bubble_items.clear()

                can_detect_unsolicited_race = False
                seen_run_ids.add(next_run_id)
                if coordinator is not None and session is not None:
                    coordinator.consume_deferred_run(session, next_run_id)
                _notify_t3_state(next_run_id, None, next_run_id, False)

                if next_status in ("failed", "cancelled", "interrupted", "rolled_back"):
                    consumed_run_ids.append(next_run_id)
                    if not chain_texts and not delivered_midturn_any[0]:
                        raise RuntimeError(f"{self.engine_label} run {next_status}: {next_status}")
                    break
                if next_status not in _T3_TERMINAL_STATUSES:
                    next_run_id, next_status, last_waited, activity_pos = self._wait_for_run_settle(
                        thread_id,
                        run_id=next_run_id,
                        prev_latest_run_id=cur_run_id,
                        queued_run_id=None,
                        active_run_id=next_run_id,
                        is_t3_queued=False,
                        activity_pos=activity_pos,
                        seen_activity_items=seen_activity_items,
                        deadline=deadline,
                        on_step=on_step,
                        accepts_kw=accepts_kw,
                        accepts_pos3=accepts_pos3,
                        notify_t3_state=_notify_t3_state,
                        get_promoted_run_id=None,
                        is_stopped=is_stopped,
                        coordinator=coordinator,
                        session=session,
                        on_unsolicited_runs=on_unsolicited_runs,
                        is_primary=False,
                        on_delta=on_delta,
                        stream_state=stream_state,
                        on_html_render=on_html_render,
                        seen_html_renders=seen_html_renders,
                        accepts_meta=accepts_meta,
                        hard_deadline=hard_deadline,
                        has_pending_input=has_pending_input,
                        on_assistant_message=_emit_midturn_callback if on_assistant_message is not None else None,
                        seen_finalized_messages=seen_finalized_messages,
                        accepts_delta_key=accepts_delta_key,
                    )
                    _merge_recent_runs(last_waited.get("recentRuns"))
                    deadline = min(hard_deadline, max(deadline, time.monotonic() + self.timeout))
                    if is_stopped is not None and is_stopped():
                        break
                    next_msgs = self._fetch_run_messages_with_retries(
                        thread_id, next_run_id, probe_after, is_stopped=is_stopped
                    )
                    _merge_recent_runs(next_msgs.recent_runs)
                else:
                    last_waited = {}
                    if not next_msgs.assistant_items:
                        next_msgs = self._fetch_run_messages_with_retries(
                            thread_id, next_run_id, probe_after
                        )
                        _merge_recent_runs(next_msgs.recent_runs)

                if next_msgs.has_user_message:
                    # A separate queued user turn materialized its user_message right after we probed:
                    # do NOT swallow it into this reply; release it for its own delivery.
                    if next_run_id:
                        if coordinator is not None and session is not None:
                            coordinator.release_run(session, next_run_id)
                        released_unsolicited_runs.append(next_run_id)
                    break

                if next_run_id:
                    consumed_run_ids.append(next_run_id)
                next_text = next_msgs.joined_text()
                if next_text:
                    chain_texts.append(next_text)
                pending_bubble_items.extend(
                    it for it in next_msgs.assistant_items if not _is_item_already_delivered(it)
                )
                consumed_message_ids.extend(next_msgs.message_ids())
                if next_msgs.max_position is not None and (
                    chain_max_pos is None or next_msgs.max_position > chain_max_pos
                ):
                    chain_max_pos = next_msgs.max_position
                cur_run_id = next_run_id
                cur_msgs = next_msgs

            if cur_run_id and thread_id:
                self._set_last_known_run_id(thread_id, cur_run_id)

            if self.is_captain(thread_id) and not chain_texts:
                return ""
            if on_assistant_message is not None:
                undelivered = [it for it in pending_bubble_items if not _is_item_already_delivered(it)]
                if not undelivered:
                    return "" if delivered_midturn_any[0] or self.is_captain(thread_id) else "(no response)"
                if len(undelivered) > 1:
                    _flush_items_midturn(undelivered[:-1], push_fcm=False)
                final_it = undelivered[-1]
                if on_final_item is not None:
                    try:
                        on_final_item(final_it)
                    except Exception:
                        pass
                return str(final_it.get("text") or "").strip() or ("" if delivered_midturn_any[0] else "(no response)")

            return "\n\n".join(chain_texts) or "(no response)"
        finally:
            if coordinator is not None and session is not None and thread_id:
                consumed_set_final = {
                    r.strip() for r in consumed_run_ids if isinstance(r, str) and r.strip()
                }
                pending_sub = coordinator.delivery_store.list_pending_submitted_runs(thread_id)
                if pending_sub and observed_recent_runs:
                    recent_by_id = {
                        str(r.get("runId")).strip(): str(r.get("status") or "").strip().lower()
                        for r in observed_recent_runs
                        if isinstance(r, dict) and isinstance(r.get("runId"), str) and r.get("runId").strip()
                    }
                    for sub_rid in pending_sub:
                        if sub_rid in consumed_set_final:
                            continue
                        st = recent_by_id.get(sub_rid)
                        if st == "completed":
                            if sub_rid not in released_unsolicited_runs:
                                released_unsolicited_runs.append(sub_rid)
                        elif st in ("failed", "cancelled", "interrupted", "rolled_back"):
                            coordinator.delivery_store.clear_submitted(thread_id, sub_rid)
                leftover = coordinator.end_send(
                    session,
                    consumed_run_ids=consumed_run_ids,
                    consumed_message_ids=consumed_message_ids,
                    max_position=chain_max_pos,
                    release_unsolicited_runs=released_unsolicited_runs,
                )
                if leftover and on_unsolicited_runs is not None:
                    on_unsolicited_runs(thread_id, leftover)


class T3GeminiAdapter(T3ThreadAdapter):
    """Dispatches chat turns to the active persistent Gemini T3 Code thread."""

    engine_key = "gemini"
    engine_label = "Gemini"
    thread_title = "PC Agent (App)"
    bootstrap_prompt = ""
    default_settings_file = GEMINI_SETTINGS_FILE

    def _model_selection(self) -> dict[str, Any]:
        return build_gemini_model_selection(self.settings_file)


class T3ClaudeAdapter(T3ThreadAdapter):
    """Dispatches chat turns to a persistent Claude T3 Code thread (claudeAgent)."""

    engine_key = "claude"
    engine_label = "Claude"
    thread_title = "PC Agent (Claude Chat)"
    bootstrap_prompt = CLAUDE_T3_BOOTSTRAP
    default_settings_file = CLAUDE_SETTINGS_FILE

    def _model_selection(self) -> dict[str, Any]:
        return build_claude_model_selection(self.settings_file)


class T3KiroAdapter(T3ThreadAdapter):
    """Dispatches chat turns to a persistent Kiro T3 Code thread (kiro / kiro-*)."""

    engine_key = "kiro"
    engine_label = "Kiro"
    thread_title = "PC Agent (Kiro Chat)"
    bootstrap_prompt = KIRO_T3_BOOTSTRAP
    default_settings_file = KIRO_SETTINGS_FILE

    def _model_selection(self) -> dict[str, Any]:
        return build_kiro_model_selection(self.settings_file)


class T3CodexAdapter(T3ThreadAdapter):
    """Dispatches chat turns to a persistent Codex T3 Code thread (codex / codex-*)."""

    engine_key = "codex"
    engine_label = "Codex"
    thread_title = "PC Agent (Codex Chat)"
    bootstrap_prompt = CODEX_T3_BOOTSTRAP
    default_settings_file = CODEX_SETTINGS_FILE

    def _model_selection(self) -> dict[str, Any]:
        return build_codex_model_selection(self.settings_file)

