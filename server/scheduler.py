"""Persistent Agentic Scheduler for pc-api.

Manages one-shot (`once`) and recurring (`daily`, `weekly`, `interval`) agentic
wake schedules in-process, persisted atomically to
`~/.local/state/pc-control/schedules.json` (mode 0600).

A single background daemon thread sleeps on `threading.Event.wait(timeout)`
computed to the exact next `next_run_at` across enabled schedules and wakes
immediately on create/update/delete — zero busy-loop polling.
"""

from __future__ import annotations

import datetime
import json
import math
import os
import re
import secrets
import sys
import tempfile
import threading
from typing import Any, Callable
from zoneinfo import ZoneInfo

IST = ZoneInfo("Asia/Kolkata")
DEFAULT_STATE_FILE = os.path.join(
    os.path.expanduser("~"), ".local", "state", "pc-control", "schedules.json"
)
VALID_KINDS = frozenset({"once", "daily", "weekly", "interval"})
TIME_OF_DAY_RE = re.compile(r"^(\d{1,2}):(\d{2})$")
SCHEDULE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
EDITABLE_FIELDS = frozenset(
    {
        "label",
        "prompt",
        "kind",
        "run_at",
        "time_of_day",
        "weekdays",
        "every_minutes",
        "start_date",
        "end_date",
        "enabled",
        "auto_delete",
    }
)


class ScheduleError(Exception):
    """Structured validation or lookup error carrying an HTTP status code."""

    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status
        self.message = message


def _default_clock() -> datetime.datetime:
    return datetime.datetime.now(IST)


def _ensure_ist(dt: datetime.datetime) -> datetime.datetime:
    if dt.tzinfo is None:
        return dt.replace(tzinfo=IST)
    return dt.astimezone(IST)


def _parse_iso_datetime(value: Any, field_name: str = "run_at") -> datetime.datetime:
    if not isinstance(value, str) or not value.strip():
        raise ScheduleError(400, f"{field_name} must be an ISO-8601 datetime string")
    raw = value.strip()
    try:
        dt = datetime.datetime.fromisoformat(raw)
    except ValueError as exc:
        raise ScheduleError(400, f"invalid {field_name}: {exc}") from exc
    return _ensure_ist(dt)


def _parse_time_of_day(value: Any) -> tuple[int, int, str]:
    if not isinstance(value, str) or not value.strip():
        raise ScheduleError(400, "time_of_day must be HH:MM (local IST)")
    m = TIME_OF_DAY_RE.fullmatch(value.strip())
    if not m:
        raise ScheduleError(400, "time_of_day must be HH:MM (00:00..23:59)")
    hh, mm = int(m.group(1)), int(m.group(2))
    if not (0 <= hh <= 23 and 0 <= mm <= 59):
        raise ScheduleError(400, "time_of_day must be HH:MM (00:00..23:59)")
    return hh, mm, f"{hh:02d}:{mm:02d}"


def _parse_optional_date(value: Any, field_name: str) -> str | None:
    if value is None or value == "":
        return None
    if not isinstance(value, str):
        raise ScheduleError(400, f"{field_name} must be YYYY-MM-DD")
    raw = value.strip()
    try:
        parsed = datetime.date.fromisoformat(raw)
    except ValueError as exc:
        raise ScheduleError(400, f"invalid {field_name}: {exc}") from exc
    return parsed.isoformat()


def _parse_weekdays(value: Any) -> list[int]:
    if not isinstance(value, list) or not value:
        raise ScheduleError(400, "weekdays must be a non-empty list of ints (0=Mon..6=Sun)")
    out: set[int] = set()
    for item in value:
        if isinstance(item, bool) or not isinstance(item, int) or not (0 <= item <= 6):
            raise ScheduleError(400, "weekdays entries must be ints 0=Mon..6=Sun")
        out.add(item)
    return sorted(out)


def _parse_every_minutes(value: Any) -> int | float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ScheduleError(400, "every_minutes must be a positive number")
    if not math.isfinite(value) or value <= 0:
        raise ScheduleError(400, "every_minutes must be > 0")
    if isinstance(value, float) and value.is_integer():
        return int(value)
    return value


def compute_next_run(
    schedule: dict[str, Any],
    after: datetime.datetime,
    *,
    inclusive_once: bool = False,
) -> str | None:
    """Compute the next ISO-8601 (IST) run timestamp for `schedule`, or None if none remains."""
    if not schedule.get("enabled", True):
        return None

    now_ist = _ensure_ist(after)
    kind = schedule.get("kind")
    start_d = datetime.date.fromisoformat(schedule["start_date"]) if schedule.get("start_date") else None
    end_d = datetime.date.fromisoformat(schedule["end_date"]) if schedule.get("end_date") else None

    if kind == "once":
        if schedule.get("last_run_at") is not None:
            return None
        run_at_raw = schedule.get("run_at")
        if not run_at_raw:
            return None
        target = _parse_iso_datetime(run_at_raw, "run_at")
        if start_d and target.date() < start_d:
            return None
        if end_d and target.date() > end_d:
            return None
        if not inclusive_once and target <= now_ist:
            return None
        return target.isoformat()

    if kind == "daily":
        hh, mm, _ = _parse_time_of_day(schedule.get("time_of_day"))
        cand_date = now_ist.date()
        if start_d and cand_date < start_d:
            cand_date = start_d
        cand = datetime.datetime(cand_date.year, cand_date.month, cand_date.day, hh, mm, tzinfo=IST)
        if cand <= now_ist:
            cand_date = cand_date + datetime.timedelta(days=1)
            cand = datetime.datetime(cand_date.year, cand_date.month, cand_date.day, hh, mm, tzinfo=IST)
        if end_d and cand_date > end_d:
            return None
        return cand.isoformat()

    if kind == "weekly":
        hh, mm, _ = _parse_time_of_day(schedule.get("time_of_day"))
        weekdays = set(schedule.get("weekdays") or [])
        if not weekdays:
            return None
        cand_date = now_ist.date()
        if start_d and cand_date < start_d:
            cand_date = start_d
        for _ in range(8):
            if end_d and cand_date > end_d:
                return None
            if cand_date.weekday() in weekdays:
                cand = datetime.datetime(
                    cand_date.year, cand_date.month, cand_date.day, hh, mm, tzinfo=IST
                )
                if cand > now_ist:
                    return cand.isoformat()
            cand_date = cand_date + datetime.timedelta(days=1)
        return None

    if kind == "interval":
        every = schedule.get("every_minutes")
        if not every or every <= 0:
            return None
        cand = now_ist + datetime.timedelta(minutes=float(every))
        if start_d and cand.date() < start_d:
            cand = datetime.datetime(start_d.year, start_d.month, start_d.day, 0, 0, tzinfo=IST)
        if end_d and cand.date() > end_d:
            return None
        return cand.isoformat()

    return None


def _validate_and_normalize(
    raw: dict[str, Any],
    *,
    now: datetime.datetime,
    existing: dict[str, Any] | None = None,
) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise ScheduleError(400, "body must be a JSON object")

    if existing is None:
        unknown = set(raw.keys()) - EDITABLE_FIELDS
        if unknown:
            raise ScheduleError(400, f"unknown field(s): {', '.join(sorted(unknown))}")
        merged = dict(raw)
    else:
        unknown = set(raw.keys()) - EDITABLE_FIELDS
        if unknown:
            raise ScheduleError(400, f"unknown or read-only field(s): {', '.join(sorted(unknown))}")
        merged = dict(existing)
        merged.update(raw)

    label = merged.get("label")
    if not isinstance(label, str) or not label.strip():
        raise ScheduleError(400, "label is required")
    label = label.strip()[:120]

    prompt = merged.get("prompt")
    if not isinstance(prompt, str) or not prompt.strip():
        raise ScheduleError(400, "prompt is required")
    prompt = prompt.strip()[:8000]

    kind = merged.get("kind")
    if not isinstance(kind, str) or kind.strip().lower() not in VALID_KINDS:
        raise ScheduleError(400, f"kind must be one of {sorted(VALID_KINDS)}")
    kind = kind.strip().lower()

    start_date = _parse_optional_date(merged.get("start_date"), "start_date")
    end_date = _parse_optional_date(merged.get("end_date"), "end_date")
    if start_date and end_date and start_date > end_date:
        raise ScheduleError(400, "start_date must be <= end_date")

    enabled = merged.get("enabled", True)
    if not isinstance(enabled, bool):
        raise ScheduleError(400, "enabled must be true or false")

    if "auto_delete" in raw and raw["auto_delete"] is not None:
        if not isinstance(raw["auto_delete"], bool):
            raise ScheduleError(400, "auto_delete must be true or false")
        auto_delete = raw["auto_delete"]
    elif existing is not None and "auto_delete" in existing:
        auto_delete = bool(existing["auto_delete"])
    else:
        auto_delete = kind == "once" or end_date is not None

    run_at: str | None = None
    time_of_day: str | None = None
    weekdays: list[int] | None = None
    every_minutes: int | float | None = None

    if kind == "once":
        dt = _parse_iso_datetime(merged.get("run_at"), "run_at")
        run_at = dt.isoformat()
    elif kind == "daily":
        _, _, time_of_day = _parse_time_of_day(merged.get("time_of_day"))
    elif kind == "weekly":
        _, _, time_of_day = _parse_time_of_day(merged.get("time_of_day"))
        weekdays = _parse_weekdays(merged.get("weekdays"))
    elif kind == "interval":
        every_minutes = _parse_every_minutes(merged.get("every_minutes"))

    last_run_at = existing.get("last_run_at") if existing is not None else None
    if existing is not None and kind == "once" and "run_at" in raw and raw["run_at"] != existing.get("run_at"):
        last_run_at = None

    sched: dict[str, Any] = {
        "id": existing["id"] if existing is not None else f"sch-{secrets.token_hex(4)}",
        "label": label,
        "prompt": prompt,
        "kind": kind,
        "run_at": run_at,
        "time_of_day": time_of_day,
        "weekdays": weekdays,
        "every_minutes": every_minutes,
        "start_date": start_date,
        "end_date": end_date,
        "enabled": enabled,
        "auto_delete": auto_delete,
        "last_run_at": last_run_at,
        "next_run_at": None,
        "created_at": existing["created_at"] if existing is not None else _ensure_ist(now).isoformat(),
    }

    if enabled:
        sched["next_run_at"] = compute_next_run(sched, now, inclusive_once=True)
    return sched


class AgentScheduler:
    """Persistent in-process scheduler that triggers pc-api's chat wake path."""

    def __init__(
        self,
        *,
        state_file: str | None = None,
        wake_fn: Callable[[dict[str, Any]], Any] | None = None,
        clock: Callable[[], datetime.datetime] | None = None,
    ):
        self.state_file = os.path.abspath(
            os.path.expanduser(
                state_file
                or os.environ.get("PCAPI_SCHEDULES_FILE")
                or DEFAULT_STATE_FILE
            )
        )
        self._wake_fn = wake_fn
        self._clock = clock or _default_clock
        self._lock = threading.Lock()
        self._wakeup = threading.Event()
        self._stopped = False
        self._thread: threading.Thread | None = None
        self._schedules: dict[str, dict[str, Any]] = {}
        self._load()

    def _now(self) -> datetime.datetime:
        return _ensure_ist(self._clock())

    def _load(self) -> None:
        if not os.path.exists(self.state_file):
            return
        try:
            with open(self.state_file, encoding="utf-8") as fh:
                data = json.load(fh)
        except Exception as exc:
            print(f"scheduler: failed to load {self.state_file}: {exc}", file=sys.stderr)
            return

        raw_list = data.get("schedules") if isinstance(data, dict) else data
        if not isinstance(raw_list, list):
            return

        now = self._now()
        loaded: dict[str, dict[str, Any]] = {}
        for item in raw_list:
            if not isinstance(item, dict):
                continue
            sid = item.get("id")
            if not isinstance(sid, str) or not SCHEDULE_ID_RE.fullmatch(sid):
                continue
            if item.get("kind") not in VALID_KINDS:
                continue
            entry = {
                "id": sid,
                "label": str(item.get("label") or "").strip(),
                "prompt": str(item.get("prompt") or "").strip(),
                "kind": item["kind"],
                "run_at": item.get("run_at"),
                "time_of_day": item.get("time_of_day"),
                "weekdays": item.get("weekdays"),
                "every_minutes": item.get("every_minutes"),
                "start_date": item.get("start_date"),
                "end_date": item.get("end_date"),
                "enabled": bool(item.get("enabled", True)),
                "auto_delete": bool(
                    item.get(
                        "auto_delete",
                        item["kind"] == "once" or item.get("end_date") is not None,
                    )
                ),
                "last_run_at": item.get("last_run_at"),
                "next_run_at": item.get("next_run_at"),
                "created_at": item.get("created_at") or now.isoformat(),
            }
            if not entry["label"] or not entry["prompt"]:
                continue
            if entry["enabled"] and not entry["next_run_at"]:
                try:
                    entry["next_run_at"] = compute_next_run(entry, now, inclusive_once=True)
                except ScheduleError:
                    entry["next_run_at"] = None
            elif not entry["enabled"]:
                entry["next_run_at"] = None
            loaded[sid] = entry
        self._schedules = loaded

    def _save_locked(self) -> None:
        parent = os.path.dirname(self.state_file)
        os.makedirs(parent, mode=0o700, exist_ok=True)
        payload = {
            "version": 1,
            "schedules": list(self._schedules.values()),
        }
        fd, tmp_path = tempfile.mkstemp(prefix=".schedules.", suffix=".tmp", dir=parent)
        try:
            os.chmod(tmp_path, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(payload, fh, ensure_ascii=False, indent=2)
                fh.write("\n")
                fh.flush()
                os.fsync(fh.fileno())
            os.replace(tmp_path, self.state_file)
            try:
                os.chmod(self.state_file, 0o600)
            except OSError:
                pass
        except Exception:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass
            raise

    def start(self) -> AgentScheduler:
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return self
            self._stopped = False
            self._wakeup.clear()
            self._thread = threading.Thread(
                target=self._loop, name="pcapi-scheduler", daemon=True
            )
            self._thread.start()
        return self

    def stop(self, timeout: float = 2.0) -> None:
        with self._lock:
            self._stopped = True
            self._wakeup.set()
            t = self._thread
        if t is not None and t.is_alive():
            t.join(timeout=timeout)

    def _sorted_schedules_locked(self) -> list[dict[str, Any]]:
        items = [dict(s) for s in self._schedules.values()]
        items.sort(
            key=lambda s: (
                0 if s.get("next_run_at") else 1,
                s.get("next_run_at") or "",
                s.get("created_at") or "",
                s.get("id") or "",
            )
        )
        return items

    def list_schedules(self) -> list[dict[str, Any]]:
        with self._lock:
            return self._sorted_schedules_locked()

    def get_schedule(self, schedule_id: str) -> dict[str, Any]:
        with self._lock:
            item = self._schedules.get(schedule_id)
            if item is None:
                raise ScheduleError(404, f"schedule not found: {schedule_id}")
            return dict(item)

    def create_schedule(self, body: dict[str, Any]) -> dict[str, Any]:
        with self._lock:
            now = self._now()
            sched = _validate_and_normalize(body, now=now)
            while sched["id"] in self._schedules:
                sched["id"] = f"sch-{secrets.token_hex(4)}"
            self._schedules[sched["id"]] = sched
            self._save_locked()
            self._wakeup.set()
            return dict(sched)

    def update_schedule(self, schedule_id: str, body: dict[str, Any]) -> dict[str, Any]:
        with self._lock:
            existing = self._schedules.get(schedule_id)
            if existing is None:
                raise ScheduleError(404, f"schedule not found: {schedule_id}")
            now = self._now()
            updated = _validate_and_normalize(body, now=now, existing=existing)
            self._schedules[schedule_id] = updated
            self._save_locked()
            self._wakeup.set()
            return dict(updated)

    def delete_schedule(self, schedule_id: str) -> dict[str, Any]:
        with self._lock:
            removed = self._schedules.pop(schedule_id, None)
            if removed is None:
                raise ScheduleError(404, f"schedule not found: {schedule_id}")
            self._save_locked()
            self._wakeup.set()
            return {"ok": True, "deleted": True, "id": schedule_id}

    def _poll_due_locked(self) -> tuple[list[dict[str, Any]], float | None]:
        now = self._now()
        due: list[dict[str, Any]] = []
        earliest_dt: datetime.datetime | None = None
        mutated = False

        for sid in list(self._schedules.keys()):
            sched = self._schedules.get(sid)
            if not sched or not sched.get("enabled", True):
                continue
            next_raw = sched.get("next_run_at")
            if not next_raw:
                continue
            try:
                next_dt = _parse_iso_datetime(next_raw, "next_run_at")
            except ScheduleError:
                sched["next_run_at"] = None
                mutated = True
                continue

            if next_dt <= now:
                due.append(
                    {
                        "id": sched["id"],
                        "label": sched["label"],
                        "prompt": sched["prompt"],
                        "scheduled_for": next_dt.isoformat(),
                    }
                )
                sched["last_run_at"] = now.isoformat()
                after = now if now >= next_dt else next_dt
                nxt = compute_next_run(sched, after, inclusive_once=False)
                if nxt is None and sched.get("auto_delete", False):
                    del self._schedules[sid]
                else:
                    sched["next_run_at"] = nxt
                    if nxt is not None:
                        nxt_dt = _parse_iso_datetime(nxt, "next_run_at")
                        if earliest_dt is None or nxt_dt < earliest_dt:
                            earliest_dt = nxt_dt
                mutated = True
            else:
                if earliest_dt is None or next_dt < earliest_dt:
                    earliest_dt = next_dt

        if mutated:
            self._save_locked()

        if earliest_dt is None:
            return due, None
        wait_s = max(0.0, (earliest_dt - self._now()).total_seconds())
        return due, wait_s

    def _fire(self, item: dict[str, Any]) -> None:
        if self._wake_fn is None:
            return
        payload = {
            "label": item["label"],
            "note": item["prompt"],
            "schedule_id": item["id"],
        }
        try:
            self._wake_fn(payload)
        except Exception as exc:
            print(
                f"scheduler: wake failed for {item['id']} ({item['label']}): {exc}",
                file=sys.stderr,
            )

    def run_pending(self) -> int:
        """Synchronously process and fire any schedules due right now. Returns count fired."""
        with self._lock:
            due, _ = self._poll_due_locked()
        for item in due:
            self._fire(item)
        return len(due)

    def _loop(self) -> None:
        while True:
            with self._lock:
                if self._stopped:
                    return
                self._wakeup.clear()
                due, wait_s = self._poll_due_locked()
            for item in due:
                self._fire(item)
            if due:
                continue
            self._wakeup.wait(timeout=wait_s)
