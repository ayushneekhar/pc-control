"""Pending interactive input (questions & secrets) and T3 busy-state extraction."""

from __future__ import annotations

import re
from typing import Any

from .activity import _extract_epoch_seconds
from .constants import _HTTP_URL_RE, _T3_IN_PROGRESS_STATUSES
from .media import _clip

# ---------------------------------------------------------------- T3 Run Event Watcher


_TIMER_TASK_RE = re.compile(
    r"^(?:run schedule|schedule|scheduled? (?:wakeup|job|timer|task)\b.*|timer|wait timer)$", re.IGNORECASE
)
_TIMER_KINDS = {"timer", "schedule", "scheduled_task", "scheduled_wakeup", "wakeup", "cron"}
_COMMAND_KINDS = {"command", "background_command", "command_execution", "shell"}
_GENERIC_TASK_TITLES = {"ran command", "run command", "run_command", "run schedule", "schedule", "scheduled wakeup"}
_DEFAULT_TASK_TITLES = {
    "subagent": "Background agent",
    "command": "Background command",
    "timer": "Scheduled timer",
}


def _background_task_kind(raw_kind: Any, title: str, task_id: str | None, thread_id: str | None) -> str | None:
    """Normalize a T3 background task kind to `subagent`, `command`, `timer`, or the raw kind.

    T3 has no timer kind: scheduled wakeups arrive as `background_task` or `command`, so they are
    recognized by task id or title.
    """
    kind = str(raw_kind or "").strip().lower()
    if kind == "subagent":
        return kind
    tid = task_id or ""
    if (
        kind in _TIMER_KINDS
        or tid == "claude-scheduled-wakeup"
        or tid.startswith("claude-session-cron:")
        or _TIMER_TASK_RE.match(title.strip())
    ):
        return "timer"
    if kind in _COMMAND_KINDS:
        return "command"
    if not kind and thread_id:
        return "subagent"
    return kind or None


def _waiting_label(kinds: list[str | None], count: int) -> str:
    """`Waiting on …` header for `count` tasks (kept in step with ChatLogic.backgroundWaitLabel)."""
    known = set(kinds) if len(kinds) == count else set(kinds) | {None}
    only = next(iter(known)) if len(known) == 1 else None
    if count > 1:
        noun = {"subagent": "background agents", "timer": "scheduled timers"}.get(only or "", "background tasks")
        return f"Waiting on {count} {noun}"
    noun = {
        "subagent": "background agent",
        "command": "background command",
        "timer": "scheduled timer",
    }.get(only or "", "background task")
    return f"Waiting on {noun}"


def _held_background_items(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Convert still-running activity items into pendingBackgroundTasks-shaped entries."""
    out: list[dict[str, Any]] = []
    for it in items:
        itype = str(it.get("type") or "").strip().lower()
        title = str(it.get("title") or "").strip()
        if itype == "command_execution":
            title = _first_line(it.get("text")).removeprefix("$ ").strip() or title
        out.append(
            {
                "taskId": it.get("itemId"),
                "kind": {"command_execution": "command", "subagent": "subagent"}.get(itype, "background_task"),
                "description": title,
                "childThreadId": it.get("childThreadId"),
            }
        )
    return out


def _extract_pending_background_tasks(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []
    for item in items:
        if not isinstance(item, dict):
            continue
        task_id = str(item.get("taskId") or item.get("id") or "").strip() or None
        raw_title = (
            item.get("description")
            or item.get("title")
            or item.get("label")
            or item.get("name")
            or item.get("command")
            or ""
        )
        title = _clip(str(raw_title).strip(), 120) if raw_title else ""
        thread_id = str(
            item.get("childThreadId") or item.get("threadId") or item.get("thread_id") or ""
        ).strip() or None
        kind = _background_task_kind(item.get("kind") or item.get("type"), title, task_id, thread_id)
        link = str(item.get("link") or item.get("url") or "").strip() or None
        model = str(item.get("model") or "").strip() or None
        started_at = None
        for k in ("startedAt", "createdAt", "requestedAt", "t"):
            ts = _extract_epoch_seconds(item.get(k))
            if ts is not None:
                started_at = ts
                break
        if not title and not task_id and not thread_id:
            continue
        if title.lower() in _GENERIC_TASK_TITLES:
            title = ""
        out.append(
            {
                "task_id": task_id,
                "title": title or _DEFAULT_TASK_TITLES.get(kind or "", "Background task"),
                "kind": kind,
                "thread_id": thread_id,
                "link": link,
                "model": model,
                "started_at": started_at,
            }
        )
    return out


# T3 returns at most this many `recentRuns` per `t3_thread_read`.
_T3_MAX_RECENT_RUNS = 50


def _older_run_task_ids(res: Any) -> set[str]:
    """Run ids of pending commands/timers that were started before the thread's current run.

    Subagents are skipped: T3 tracks them as threads of their own, whatever the parent does.
    """
    thread = res.get("thread") if isinstance(res, dict) else None
    tasks = thread.get("pendingBackgroundTasks") if isinstance(thread, dict) else None
    if not isinstance(tasks, list):
        return set()
    current = {thread.get("activeRunId"), thread.get("latestRunId")}
    return {
        t["runId"]
        for t in tasks
        if isinstance(t, dict)
        and isinstance(t.get("runId"), str)
        and t["runId"]
        and t["runId"] not in current
        and not t.get("childThreadId")
        and str(t.get("kind") or "").strip().lower() != "subagent"
    }


def _is_orphaned_run(run_id: str, recent_runs: list[dict[str, Any]]) -> bool:
    """True when work started by `run_id` can no longer report back to the thread.

    T3 leaves a command `running` forever if the chat moves to another provider instance before it
    ends. `recent_runs` is newest first; a run pushed out of a full window is too old to wait on.
    """
    newer_instances: set[str] = set()
    for run in recent_runs:
        instance = str(run.get("providerInstanceId") or "")
        if run.get("runId") == run_id:
            return bool(instance) and bool(newer_instances - {instance})
        if instance:
            newer_instances.add(instance)
    return len(recent_runs) >= _T3_MAX_RECENT_RUNS


def _without_run_tasks(res: dict[str, Any], run_ids: set[str]) -> dict[str, Any]:
    """Copy of a `t3_thread_read` payload without the commands/timers started by `run_ids`."""
    thread = dict(res["thread"])
    kept = [
        t
        for t in thread["pendingBackgroundTasks"]
        if not (
            isinstance(t, dict)
            and t.get("runId") in run_ids
            and not t.get("childThreadId")
            and str(t.get("kind") or "").strip().lower() != "subagent"
        )
    ]
    thread["pendingBackgroundTasks"] = kept
    if "pendingBackgroundTaskCount" in thread:
        thread["pendingBackgroundTaskCount"] = len(kept)
    if not kept and thread.get("workState") == "waiting_for_children":
        thread["workState"] = "idle"
    return {**res, "thread": thread}


# ---------------------------------------------------------------- Pending input (questions & secrets)

_TERMINAL_RUN_STATUSES = {"completed", "failed", "cancelled", "interrupted", "rolled_back", "superseded"}
_SECRET_ITEM_PREFIX = "turn-item:secret-request:"
_MAX_SECRET_VALUE_LEN = 16 * 1024


def _first_line(text: Any, limit: int = 140) -> str:
    if not isinstance(text, str):
        return ""
    for line in text.splitlines():
        s = line.strip()
        if s:
            return _clip(s, limit)
    return ""


def _latest_activity_step(items: Any) -> str | None:
    """1-line summary of a thread's newest activity item (for background agent rows)."""
    if not isinstance(items, list):
        return None
    cands = [it for it in items if isinstance(it, dict)]
    if not cands:
        return None
    cands.sort(key=lambda it: it.get("position") if isinstance(it.get("position"), int) else -1)
    it = cands[-1]
    itype = str(it.get("type") or "").strip().lower()
    title = str(it.get("title") or "").strip()
    text = it.get("text") if isinstance(it.get("text"), str) else ""
    if itype == "secret_request":
        return _clip(f"Waiting for secret: {title or 'value'}", 140)
    if itype == "user_input_request":
        return "Waiting for your answer"
    if itype == "command_execution":
        cmd = _first_line(it.get("input") if isinstance(it.get("input"), str) else text, 140)
        if cmd.startswith("$ "):
            cmd = cmd[2:].strip()
        return _clip(f"$ {cmd}", 140) if cmd else (title or "Running command")
    if itype in ("assistant_message", "reasoning"):
        line = _first_line(text, 140)
        return line or ("Thinking…" if itype == "reasoning" else None)
    line = _first_line(text, 140)
    if title and line and line.lower() != title.lower():
        return _clip(f"{title}: {line}", 140)
    return title or line or None


def _question_input(detail: dict[str, Any], thread_id: str, request_id: str, *, thread_title: str | None,
                    is_child: bool) -> dict[str, Any] | None:
    raw_qs = detail.get("questions") if isinstance(detail.get("questions"), list) else []
    questions: list[dict[str, Any]] = []
    for idx, q in enumerate(raw_qs):
        if not isinstance(q, dict):
            continue
        text = str(q.get("question") or q.get("prompt") or "").strip()
        if not text:
            continue
        opts: list[dict[str, Any]] = []
        for o in q.get("options") if isinstance(q.get("options"), list) else []:
            if isinstance(o, dict) and str(o.get("label") or "").strip():
                label = str(o["label"]).strip()
                opt: dict[str, Any] = {"label": label}
                if str(o.get("description") or "").strip():
                    opt["description"] = str(o["description"]).strip()
                if isinstance(o.get("value"), str) and o["value"].strip():
                    opt["value"] = o["value"].strip()
                opts.append(opt)
            elif isinstance(o, str) and o.strip():
                opts.append({"label": o.strip()})
        entry: dict[str, Any] = {
            "id": str(q.get("id") or idx),
            "header": str(q.get("header") or "").strip() or None,
            "question": text,
            "options": opts,
            "multiSelect": bool(q.get("multiSelect")),
            "allowCustomAnswer": q.get("allowCustomAnswer") is not False,
            "required": q.get("required") is not False,
        }
        if isinstance(q.get("minSelections"), int):
            entry["minSelections"] = q["minSelections"]
        questions.append(entry)
    if not questions:
        return None
    return {
        "id": f"question:{thread_id}:{request_id}",
        "kind": "question",
        "threadId": thread_id,
        "requestId": request_id,
        "threadTitle": thread_title,
        "isChild": is_child,
        "questions": questions,
    }


def _secret_input_from_item(item: dict[str, Any], thread_id: str, *, thread_title: str | None,
                            is_child: bool) -> dict[str, Any] | None:
    tid = str(item.get("id") or item.get("itemId") or "").strip()
    if not tid:
        return None
    fields_out: list[dict[str, Any]] = []
    for f in item.get("fields") if isinstance(item.get("fields"), list) else []:
        if not isinstance(f, dict) or not str(f.get("name") or "").strip():
            continue
        fields_out.append(
            {
                "name": str(f["name"]).strip(),
                "label": str(f.get("label") or f["name"]).strip(),
                "placeholder": str(f.get("placeholder") or "").strip() or None,
                "secret": f.get("secret") is not False,
                "optional": f.get("optional") is True,
            }
        )
    url = str(item.get("url") or "").strip()
    if url and not _HTTP_URL_RE.match(url):
        url = ""
    label = str(item.get("label") or item.get("title") or "").strip() or "Secret"
    reason = item.get("reason")
    if not isinstance(reason, str):
        txt = str(item.get("text") or "")
        reason = "" if txt.startswith("Asked the user for") else txt
    return {
        "id": f"secret:{thread_id}:{tid}",
        "kind": "secret",
        "threadId": thread_id,
        "requestId": tid,
        "threadTitle": thread_title,
        "isChild": is_child,
        "label": _clip(label, 200),
        "reason": _clip(reason.strip(), 2000) if reason else "",
        "url": url or None,
        "placeholder": str(item.get("placeholder") or "").strip() or None,
        "fields": fields_out,
        "createdAt": _extract_epoch_seconds(item.get("startedAt") or item.get("updatedAt")),
    }


def _pending_secret_items(projection: dict[str, Any]) -> list[dict[str, Any]]:
    """Secret cards still waiting on the user: pending + waiting + owning run not terminal."""
    runs = projection.get("runs") if isinstance(projection.get("runs"), list) else []
    run_status = {
        str(r.get("id")): str(r.get("status") or "").strip().lower()
        for r in runs
        if isinstance(r, dict)
    }
    out: list[dict[str, Any]] = []
    for it in projection.get("turnItems") if isinstance(projection.get("turnItems"), list) else []:
        if not isinstance(it, dict) or it.get("type") != "secret_request":
            continue
        if it.get("secretStatus") != "pending" or it.get("status") != "waiting":
            continue
        rid = str(it.get("runId") or "")
        if not rid or run_status.get(rid, "running") in _TERMINAL_RUN_STATUSES:
            continue
        out.append(it)
    return out


def _build_secret_answer(entry: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
    """Validate a phone secret answer against the card and build T3's `SecretRequestAnswerInput.answer`.

    Raises ValueError with a message that never includes the submitted values.
    """
    action = str(body.get("action") or body.get("type") or "save").strip().lower()
    if action == "decline":
        return {"type": "decline"}
    if action != "save":
        raise ValueError("action must be save or decline")
    fields = entry.get("fields") if isinstance(entry.get("fields"), list) else []
    if not fields:
        secret = body.get("secret")
        if not isinstance(secret, str) or not secret:
            raise ValueError("secret is required")
        if len(secret) > _MAX_SECRET_VALUE_LEN:
            raise ValueError("secret is too long")
        return {"type": "save", "secret": secret}
    raw_values = body.get("values")
    if not isinstance(raw_values, dict):
        raise ValueError("values must be an object")
    known = {str(f.get("name")): f for f in fields if isinstance(f, dict)}
    for k in raw_values:
        if k not in known:
            raise ValueError("values has an unknown field")
    values: dict[str, str] = {}
    for name, f in known.items():
        v = raw_values.get(name)
        if v is None or v == "":
            if not f.get("optional"):
                raise ValueError(f"{f.get('label') or name} is required")
            continue
        if not isinstance(v, str):
            raise ValueError(f"{f.get('label') or name} must be text")
        if len(v) > _MAX_SECRET_VALUE_LEN:
            raise ValueError(f"{f.get('label') or name} is too long")
        values[name] = v
    if not values:
        raise ValueError("at least one value is required")
    return {"type": "save", "values": values}


def _pending_inputs_sig(inputs: list[dict[str, Any]]) -> tuple[str, ...]:
    return tuple(sorted(str(i.get("id")) for i in inputs if isinstance(i, dict)))


def _busy_emit_sig(info: dict[str, Any] | None) -> tuple[Any, ...]:
    if not isinstance(info, dict) or not info.get("busy"):
        return (False, None, None, ())
    tasks = info.get("background_tasks") if isinstance(info.get("background_tasks"), list) else []
    task_sig = tuple(
        (t.get("task_id"), t.get("title"), t.get("thread_id"))
        for t in tasks
        if isinstance(t, dict)
    )
    return (True, info.get("busy_kind"), info.get("reason"), task_sig)


def _background_wait_reason(tasks: list[dict[str, Any]], count: int | None = None) -> str:
    total = max(1, len(tasks) if count is None else count)
    label = _waiting_label([t.get("kind") for t in tasks], total)
    default_titles = {*_DEFAULT_TASK_TITLES.values(), "Background task"}
    named = [t for t in tasks if t.get("title") and t["title"] not in default_titles]
    if not named:
        return f"{label}…"
    if total == 1 and named[0].get("kind") == "subagent":
        return f"Waiting on {named[0]['title']}"
    return f"{label} · {named[0]['title']}"


def _extract_t3_thread_busy_info(res: Any) -> dict[str, Any]:
    """Parse a `t3_thread_read` payload into external T3 busy state, reason, and start epoch."""
    if not isinstance(res, dict):
        return {
            "busy": False,
            "busy_kind": None,
            "reason": None,
            "active_run_id": None,
            "latest_run_id": None,
            "pending_bg_tasks": 0,
            "background_tasks": [],
            "busy_since": None,
        }
    thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
    raw_status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
    raw_work_state = str(thread_obj.get("workState") or res.get("workState") or "").strip().lower()
    active_run_id = str(thread_obj.get("activeRunId") or res.get("activeRunId") or "").strip() or None
    latest_run_id = str(thread_obj.get("latestRunId") or res.get("latestRunId") or "").strip() or None

    pending_bg_count = 0
    pending_bg_items: list[dict[str, Any]] = []
    for cand in (
        thread_obj.get("pendingBackgroundTasks"),
        res.get("pendingBackgroundTasks"),
        thread_obj.get("pendingBackgroundTaskCount"),
        res.get("pendingBackgroundTaskCount"),
    ):
        if isinstance(cand, list):
            pending_bg_count = max(pending_bg_count, len(cand))
            if not pending_bg_items:
                pending_bg_items = [x for x in cand if isinstance(x, dict)]
        elif isinstance(cand, int) and not isinstance(cand, bool) and cand > 0:
            pending_bg_count = max(pending_bg_count, cand)

    busy = (
        bool(active_run_id)
        or raw_status in _T3_IN_PROGRESS_STATUSES
        or raw_work_state in ("working", "waiting_for_children")
        or pending_bg_count > 0
    )
    if not busy:
        return {
            "busy": False,
            "busy_kind": None,
            "reason": None,
            "active_run_id": None,
            "latest_run_id": latest_run_id,
            "pending_bg_tasks": 0,
            "background_tasks": [],
            "work_state": raw_work_state,
            "busy_since": None,
        }

    bg_tasks = _extract_pending_background_tasks(pending_bg_items)

    recent_runs_raw = res.get("recentRuns")
    if not isinstance(recent_runs_raw, list):
        recent_runs_raw = thread_obj.get("recentRuns")
    recent_runs = [r for r in recent_runs_raw if isinstance(r, dict)] if isinstance(recent_runs_raw, list) else []

    def _find_run(target_id: str | None) -> dict[str, Any] | None:
        if target_id:
            for r in recent_runs:
                if str(r.get("runId") or r.get("id") or "").strip() == target_id:
                    return r
        return recent_runs[0] if recent_runs else None

    def _first_ts(obj: dict[str, Any] | None, keys: tuple[str, ...]) -> float | None:
        if not isinstance(obj, dict):
            return None
        for k in keys:
            ts = _extract_epoch_seconds(obj.get(k))
            if ts is not None:
                return ts
        return None

    busy_since: float | None = None
    busy_kind: str
    bg_tasks_out: list[dict[str, Any]]
    if active_run_id:
        busy_kind = "running"
        reason = "Agent is working…"
        # Keep background agents visible while the main agent is also streaming its own turn.
        bg_tasks_out = bg_tasks
        active_run = _find_run(active_run_id)
        busy_since = (
            _first_ts(active_run, ("startedAt", "requestedAt", "createdAt"))
            or _first_ts(thread_obj, ("updatedAt",))
            or _first_ts(res, ("updatedAt",))
        )
    elif pending_bg_count > 0 or raw_work_state == "waiting_for_children":
        busy_kind = "waiting_for_children"
        bg_tasks_out = bg_tasks
        reason = _background_wait_reason(bg_tasks, pending_bg_count)
        task_starts = [
            ts
            for item in pending_bg_items
            for ts in (_first_ts(item, ("startedAt", "createdAt", "requestedAt", "t")),)
            if ts is not None
        ]
        if task_starts:
            busy_since = min(task_starts)
        else:
            latest_run = _find_run(latest_run_id)
            busy_since = (
                _first_ts(latest_run, ("completedAt", "finishedAt", "updatedAt", "startedAt", "requestedAt"))
                or _first_ts(thread_obj, ("updatedAt",))
                or _first_ts(res, ("updatedAt",))
            )
    elif raw_status == "waiting":
        busy_kind = "waiting_for_input"
        reason = "Waiting for input…"
        bg_tasks_out = []
        latest_run = _find_run(latest_run_id)
        busy_since = (
            _first_ts(latest_run, ("completedAt", "finishedAt", "updatedAt", "startedAt", "requestedAt"))
            or _first_ts(thread_obj, ("updatedAt",))
            or _first_ts(res, ("updatedAt",))
        )
    else:
        busy_kind = "running"
        reason = "Agent is working…"
        bg_tasks_out = []
        active_run = _find_run(active_run_id)
        busy_since = (
            _first_ts(active_run, ("startedAt", "requestedAt", "createdAt"))
            or _first_ts(thread_obj, ("updatedAt",))
            or _first_ts(res, ("updatedAt",))
        )

    return {
        "busy": True,
        "busy_kind": busy_kind,
        "reason": reason,
        "active_run_id": active_run_id,
        "latest_run_id": latest_run_id,
        "pending_bg_tasks": pending_bg_count,
        "background_tasks": bg_tasks_out,
        "work_state": raw_work_state,
        "busy_since": busy_since,
    }


def _is_watched_t3_thread_active(res: Any) -> bool:
    """Return True if a watched T3 thread is still running, preparing, waiting, or has pending background tasks."""
    if not isinstance(res, dict):
        return False
    thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
    status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
    work_state = str(thread_obj.get("workState") or res.get("workState") or "").strip().lower()
    active_run_id = str(thread_obj.get("activeRunId") or res.get("activeRunId") or "").strip()
    if (
        active_run_id
        or status in _T3_IN_PROGRESS_STATUSES
        or status == "waiting"
        or work_state in ("working", "waiting_for_children")
    ):
        return True
    for cand in (
        thread_obj.get("pendingBackgroundTasks"),
        res.get("pendingBackgroundTasks"),
        thread_obj.get("pendingBackgroundTaskCount"),
        res.get("pendingBackgroundTaskCount"),
    ):
        if isinstance(cand, list) and len(cand) > 0:
            return True
        if isinstance(cand, int) and not isinstance(cand, bool) and cand > 0:
            return True
    return False


