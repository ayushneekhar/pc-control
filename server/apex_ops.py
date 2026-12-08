"""Persistent PC -> phone operation queue and schema validator for Apex fitness writes.

Shared by pcapi.py (HTTP endpoints for the Apex phone app) and apex_mcp.py (MCP write tools
for AI agents). Backed by SQLite in WAL mode at <APEX_DATA_DIR>/ops.db so multiple MCP
processes and pc-api.service can safely enqueue, inspect, and acknowledge ops concurrently.
"""

from __future__ import annotations

import datetime
import difflib
import json
import math
import os
import re
import secrets
import sqlite3
import threading
import time
import urllib.parse
from collections import defaultdict
from typing import Any

_OPS_INIT_LOCK = threading.Lock()
_INITIALIZED_OPS_DBS: dict[str, tuple[int, int]] = {}
_SNAPSHOT_CACHE_LOCK = threading.Lock()
# Maps real snapshot db_path -> (stat_sig, base_data_tuple)
_BASE_SNAPSHOT_CACHE: dict[str, tuple[tuple[int, int, int, int], tuple[Any, ...]]] = {}
# Maps (data_dir, snapshot_db_path) -> (combined_sig, SnapshotContext)
_FULL_SNAPSHOT_CACHE: dict[tuple[str, str], tuple[tuple[Any, ...], "SnapshotContext"]] = {}
_MAX_SNAPSHOT_CACHE_ENTRIES = 16

DEFAULT_APEX_DATA_DIR = os.path.expanduser("~/.local/share/apex")

QUICK_WORKOUT_ID = "workout_quick"
DEFAULT_REST_SECONDS = 90
MIN_REST_SECONDS = 15
MAX_REST_SECONDS = 600
DEFAULT_OVERLOAD_INCREMENT_KG = 2.5

MIN_WEIGHT_KG = -500.0
MAX_WEIGHT_KG = 2000.0
MIN_BODYWEIGHT_KG = 20.0
MAX_BODYWEIGHT_KG = 400.0
MAX_OVERLOAD_INCREMENT_KG = 200.0

VALID_THEME_IDS = frozenset({"neon-noir", "electric-ocean", "laser-sunset"})
VALID_WEIGHT_UNITS = frozenset({"kg", "lb"})

EXERCISE_LIBRARY: tuple[str, ...] = (
    "Barbell Back Squat",
    "Bench Press",
    "Deadlift",
    "Overhead Press",
    "Romanian Deadlift",
    "Barbell Row",
    "Incline Dumbbell Press",
    "Pull Up",
    "Lat Pulldown",
    "Leg Press",
    "Walking Lunges",
    "Hip Thrust",
    "Seated Cable Row",
    "Lateral Raise",
    "Biceps Curl",
    "Triceps Pushdown",
    "Calf Raise",
    "Plank",
)

VALID_OP_TYPES = frozenset(
    {
        "create_template",
        "update_template",
        "archive_template",
        "unarchive_template",
        "delete_template",
        "reorder_templates",
        "add_template_exercise",
        "update_template_exercise",
        "remove_template_exercise",
        "reorder_template_exercises",
        "log_session",
        "update_session",
        "delete_session",
        "add_session_set",
        "update_session_set",
        "delete_session_set",
        "upsert_session_note",
        "delete_session_note",
        "update_setting",
        "undo_change",
    }
)

VALID_STATUSES = frozenset({"pending", "applied", "error", "cancelled"})


def _utc_now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _new_id(prefix: str) -> str:
    return f"{prefix}_{secrets.token_hex(8)}"


def normalize_agent_name(agent_name: str | None) -> str:
    raw = (
        agent_name
        or os.environ.get("APEX_AGENT_NAME")
        or os.environ.get("AGENT_NAME")
        or "ai-agent"
    )
    cleaned = re.sub(r"\s+", " ", str(raw)).strip()
    if not cleaned:
        cleaned = "ai-agent"
    return cleaned[:64]


def _parse_int(value: Any, field: str, *, min_val: int | None = None, max_val: int | None = None) -> int:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(f"{field} must be an integer.")
    if isinstance(value, float):
        if not math.isfinite(value) or not value.is_integer():
            raise ValueError(f"{field} must be an integer.")
        iv = int(value)
    else:
        iv = int(value)
    if min_val is not None and iv < min_val:
        raise ValueError(f"{field} must be >= {min_val}.")
    if max_val is not None and iv > max_val:
        raise ValueError(f"{field} must be <= {max_val}.")
    return iv


def _parse_float(
    value: Any,
    field: str,
    *,
    min_val: float | None = None,
    max_val: float | None = None,
    gt_zero: bool = False,
) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(f"{field} must be a number (in kg).")
    fv = float(value)
    if not math.isfinite(fv):
        raise ValueError(f"{field} must be a finite number.")
    if gt_zero and fv <= 0:
        raise ValueError(f"{field} must be > 0.")
    if min_val is not None and fv < min_val:
        raise ValueError(f"{field} must be >= {min_val}.")
    if max_val is not None and fv > max_val:
        raise ValueError(f"{field} must be <= {max_val}.")
    return round(fv, 4)


def _parse_bool(value: Any, field: str) -> bool:
    if isinstance(value, bool):
        return value
    if value in (0, 1):
        return bool(value)
    raise ValueError(f"{field} must be a boolean.")


def _parse_non_empty_str(value: Any, field: str, *, max_len: int = 200) -> str:
    if not isinstance(value, str):
        raise ValueError(f"{field} must be a string.")
    cleaned = value.strip()
    if not cleaned:
        raise ValueError(f"{field} must not be empty.")
    if len(cleaned) > max_len:
        raise ValueError(f"{field} exceeds maximum length of {max_len}.")
    return cleaned


def _parse_timestamp_ms(value: Any, field: str) -> int:
    if isinstance(value, bool):
        raise ValueError(f"{field} must be an ISO-8601 timestamp or Unix epoch milliseconds.")
    if isinstance(value, (int, float)):
        if not math.isfinite(float(value)):
            raise ValueError(f"{field} must be finite.")
        ms = int(value)
        # Guard against accidentally passing Unix seconds instead of milliseconds
        if 946_684_800 <= ms < 10_000_000_000:
            raise ValueError(
                f"{field} looks like Unix seconds ({ms}); pass UTC Unix epoch milliseconds or an ISO-8601 string."
            )
        if ms < 946_684_800_000 or ms > 4_102_444_800_000:
            raise ValueError(f"{field} must be a valid epoch millisecond timestamp (between 2000 and 2100).")
        return ms
    if isinstance(value, str):
        raw = value.strip()
        if not raw:
            raise ValueError(f"{field} must not be empty.")
        try:
            iso = raw.replace("Z", "+00:00")
            dt = datetime.datetime.fromisoformat(iso)
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=datetime.timezone.utc)
            return int(dt.timestamp() * 1000)
        except ValueError as exc:
            raise ValueError(f"{field} is not a valid ISO-8601 timestamp: {exc}") from exc
    raise ValueError(f"{field} must be an ISO-8601 timestamp or Unix epoch milliseconds.")


def match_exercise_names(query: str, available: list[str]) -> list[str]:
    """Find exact, substring, or fuzzy matches for an exercise name."""
    cleaned = query.strip()
    if not cleaned:
        return []
    q_low = cleaned.lower()

    exact = [name for name in available if name.lower() == q_low]
    if exact:
        return exact

    tokens = [t for t in re.split(r"\s+", q_low) if t]
    sub_or_tokens = [
        name
        for name in available
        if q_low in name.lower() or (len(tokens) > 1 and all(tok in name.lower() for tok in tokens))
    ]
    if sub_or_tokens:
        return sub_or_tokens

    lower_to_names: dict[str, list[str]] = defaultdict(list)
    for name in available:
        lower_to_names[name.lower()].append(name)

    matched: list[str] = []
    seen: set[str] = set()
    for low_match in difflib.get_close_matches(q_low, list(lower_to_names.keys()), n=6, cutoff=0.5):
        for orig in lower_to_names[low_match]:
            if orig not in seen:
                seen.add(orig)
                matched.append(orig)

    if not matched and tokens:
        q_set = set(tokens)
        scored: list[tuple[float, str]] = []
        for name in available:
            name_tokens = set(re.findall(r"[a-z0-9]+", name.lower()))
            if not name_tokens:
                continue
            overlap = len(q_set & name_tokens) / max(len(q_set), 1)
            if overlap >= 0.5:
                scored.append((overlap, name))
        scored.sort(key=lambda item: (-item[0], item[1]))
        matched = [name for _, name in scored[:6]]

    return matched


class SnapshotContext:
    """Read-only snapshot + pending-op view used for validating write ops before enqueueing."""

    def __init__(
        self,
        *,
        db_loaded: bool = False,
        exercise_names: list[str] | None = None,
        workout_ids: set[str] | None = None,
        archived_workout_ids: set[str] | None = None,
        exercises_by_workout: dict[str, dict[str, str]] | None = None,
        session_ids: set[str] | None = None,
        set_ids: set[str] | None = None,
        note_ids: set[str] | None = None,
    ):
        self.db_loaded = db_loaded
        self.exercise_names: list[str] = list(exercise_names or [])
        self.exercise_by_lower: dict[str, str] = {}
        for name in self.exercise_names:
            self.exercise_by_lower.setdefault(name.lower(), name)
        self.workout_ids: set[str] = set(workout_ids or set())
        self.archived_workout_ids: set[str] = set(archived_workout_ids or set())
        self.exercises_by_workout: dict[str, dict[str, str]] = {
            k: dict(v) for k, v in (exercises_by_workout or {}).items()
        }
        self.session_ids: set[str] = set(session_ids or set())
        self.set_ids: set[str] = set(set_ids or set())
        self.note_ids: set[str] = set(note_ids or set())

    @classmethod
    def _load_base_db(
        cls, db_path: str | None
    ) -> tuple[
        bool,
        dict[str, str],
        set[str],
        set[str],
        dict[str, dict[str, str]],
        set[str],
        set[str],
        set[str],
    ]:
        if not db_path or not os.path.exists(db_path):
            return False, {}, {QUICK_WORKOUT_ID}, {QUICK_WORKOUT_ID}, {}, set(), set(), set()

        try:
            real_path = os.path.realpath(db_path)
            st = os.stat(real_path)
            sig = (st.st_dev, st.st_ino, st.st_mtime_ns, st.st_size)
        except OSError:
            return False, {}, {QUICK_WORKOUT_ID}, {QUICK_WORKOUT_ID}, {}, set(), set(), set()

        with _SNAPSHOT_CACHE_LOCK:
            cached = _BASE_SNAPSHOT_CACHE.get(real_path)
            if cached is not None and cached[0] == sig:
                (
                    db_loaded,
                    ex_names,
                    w_ids,
                    arch_w_ids,
                    ex_by_w,
                    s_ids,
                    st_ids,
                    n_ids,
                ) = cached[1]
                return (
                    db_loaded,
                    dict(ex_names),
                    set(w_ids),
                    set(arch_w_ids),
                    {k: dict(v) for k, v in ex_by_w.items()},
                    set(s_ids),
                    set(st_ids),
                    set(n_ids),
                )

        exercise_names_seen: dict[str, str] = {}
        workout_ids: set[str] = {QUICK_WORKOUT_ID}
        archived_workout_ids: set[str] = {QUICK_WORKOUT_ID}
        exercises_by_workout: dict[str, dict[str, str]] = defaultdict(dict)
        session_ids: set[str] = set()
        set_ids: set[str] = set()
        note_ids: set[str] = set()
        db_loaded = False

        conn = None
        try:
            uri = f"file:{urllib.parse.quote(real_path)}?mode=ro&immutable=1"
            conn = sqlite3.connect(uri, uri=True, timeout=3.0)
            conn.row_factory = sqlite3.Row
            conn.execute("PRAGMA query_only = ON")
            db_loaded = True

            for r in conn.execute("SELECT id, archived_at FROM workouts").fetchall():
                wid = str(r["id"])
                workout_ids.add(wid)
                if r["archived_at"] is not None:
                    archived_workout_ids.add(wid)

            for r in conn.execute("SELECT id, workout_id, name FROM workout_exercises").fetchall():
                eid, wid, name = str(r["id"]), str(r["workout_id"]), str(r["name"])
                exercises_by_workout[wid][eid] = name
                exercise_names_seen.setdefault(name.lower(), name)

            for r in conn.execute("SELECT id FROM workout_sessions").fetchall():
                session_ids.add(str(r["id"]))

            for r in conn.execute("SELECT id, exercise_name FROM workout_session_sets").fetchall():
                set_ids.add(str(r["id"]))
                ename = str(r["exercise_name"])
                exercise_names_seen.setdefault(ename.lower(), ename)

            tables = {
                row[0]
                for row in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type = 'table'"
                ).fetchall()
            }
            if "workout_session_exercise_notes" in tables:
                for r in conn.execute("SELECT id FROM workout_session_exercise_notes").fetchall():
                    note_ids.add(str(r["id"]))
        except sqlite3.Error:
            db_loaded = False
        finally:
            if conn is not None:
                conn.close()

        frozen_ex_by_w = {k: dict(v) for k, v in exercises_by_workout.items()}
        if db_loaded:
            with _SNAPSHOT_CACHE_LOCK:
                if len(_BASE_SNAPSHOT_CACHE) >= _MAX_SNAPSHOT_CACHE_ENTRIES:
                    _BASE_SNAPSHOT_CACHE.clear()
                _BASE_SNAPSHOT_CACHE[real_path] = (
                    sig,
                    (
                        db_loaded,
                        dict(exercise_names_seen),
                        frozenset(workout_ids),
                        frozenset(archived_workout_ids),
                        {k: dict(v) for k, v in frozen_ex_by_w.items()},
                        frozenset(session_ids),
                        frozenset(set_ids),
                        frozenset(note_ids),
                    ),
                )

        return (
            db_loaded,
            exercise_names_seen,
            workout_ids,
            archived_workout_ids,
            frozen_ex_by_w,
            session_ids,
            set_ids,
            note_ids,
        )

    @classmethod
    def load(cls, db_path: str | None, pending_ops: list[dict[str, Any]] | None = None) -> "SnapshotContext":
        (
            db_loaded,
            exercise_names_seen,
            workout_ids,
            archived_workout_ids,
            raw_ex_by_w,
            session_ids,
            set_ids,
            note_ids,
        ) = cls._load_base_db(db_path)
        exercises_by_workout: dict[str, dict[str, str]] = defaultdict(dict, raw_ex_by_w)

        # Include built-in Apex exercise library names (lower priority than user's own casing)
        for lib_name in EXERCISE_LIBRARY:
            exercise_names_seen.setdefault(lib_name.lower(), lib_name)

        # Overlay pending ops so chained/batched operations see IDs created earlier in the queue
        for op in pending_ops or []:
            otype = op.get("type")
            payload = op.get("payload") or {}
            if otype == "create_template":
                wid = payload.get("id")
                if isinstance(wid, str) and wid:
                    workout_ids.add(wid)
                    archived_workout_ids.discard(wid)
                    for ex in payload.get("exercises") or []:
                        if isinstance(ex, dict) and ex.get("id") and ex.get("name"):
                            exercises_by_workout[wid][str(ex["id"])] = str(ex["name"])
                            exercise_names_seen.setdefault(str(ex["name"]).lower(), str(ex["name"]))
            elif otype == "delete_template":
                wid = payload.get("workoutId")
                if isinstance(wid, str):
                    workout_ids.discard(wid)
                    archived_workout_ids.discard(wid)
                    exercises_by_workout.pop(wid, None)
            elif otype == "archive_template":
                wid = payload.get("workoutId")
                if isinstance(wid, str) and wid in workout_ids:
                    archived_workout_ids.add(wid)
            elif otype == "unarchive_template":
                wid = payload.get("workoutId")
                if isinstance(wid, str):
                    archived_workout_ids.discard(wid)
            elif otype == "add_template_exercise":
                wid = payload.get("workoutId")
                eid = payload.get("id")
                ename = payload.get("name")
                if isinstance(wid, str) and isinstance(eid, str) and isinstance(ename, str):
                    exercises_by_workout[wid][eid] = ename
                    exercise_names_seen.setdefault(ename.lower(), ename)
            elif otype == "remove_template_exercise":
                wid = payload.get("workoutId")
                eid = payload.get("exerciseId")
                if isinstance(wid, str) and isinstance(eid, str):
                    exercises_by_workout.get(wid, {}).pop(eid, None)
            elif otype == "log_session":
                sid = payload.get("id")
                if isinstance(sid, str) and sid:
                    session_ids.add(sid)
                    for st in payload.get("sets") or []:
                        if isinstance(st, dict) and st.get("id"):
                            set_ids.add(str(st["id"]))
                        if isinstance(st, dict) and st.get("exerciseName"):
                            ename = str(st["exerciseName"])
                            exercise_names_seen.setdefault(ename.lower(), ename)
                    for nt in payload.get("notes") or []:
                        if isinstance(nt, dict) and nt.get("id"):
                            note_ids.add(str(nt["id"]))
            elif otype == "delete_session":
                sid = payload.get("sessionId")
                if isinstance(sid, str):
                    session_ids.discard(sid)
            elif otype == "add_session_set":
                stid = payload.get("id")
                if isinstance(stid, str) and stid:
                    set_ids.add(stid)
            elif otype == "delete_session_set":
                stid = payload.get("setId")
                if isinstance(stid, str):
                    set_ids.discard(stid)
            elif otype == "upsert_session_note":
                nid = payload.get("id")
                if isinstance(nid, str) and nid:
                    note_ids.add(nid)
            elif otype == "delete_session_note":
                nid = payload.get("noteId")
                if isinstance(nid, str):
                    note_ids.discard(nid)

        return cls(
            db_loaded=db_loaded,
            exercise_names=sorted(exercise_names_seen.values()),
            workout_ids=workout_ids,
            archived_workout_ids=archived_workout_ids,
            exercises_by_workout=exercises_by_workout,
            session_ids=session_ids,
            set_ids=set_ids,
            note_ids=note_ids,
        )

    def resolve_exercise_name(
        self,
        raw_name: str,
        *,
        strict: bool = False,
        warnings: list[str] | None = None,
    ) -> str:
        cleaned = _parse_non_empty_str(raw_name, "exerciseName", max_len=120)
        exact = self.exercise_by_lower.get(cleaned.lower())
        if exact is not None:
            return exact

        matches = match_exercise_names(cleaned, self.exercise_names)
        if strict:
            hint = f" Closest existing exercises: {matches[:5]}." if matches else ""
            raise ValueError(f"Unknown exercise '{cleaned}'.{hint}")
        if matches and warnings is not None:
            warnings.append(
                f"Exercise '{cleaned}' is new (not an exact match). Closest existing exercises: {matches[:5]}"
            )
        return cleaned

    def lookup_workout_exercise_id(self, workout_id: str | None, exercise_name: str) -> str | None:
        if not workout_id:
            return None
        ex_map = self.exercises_by_workout.get(workout_id, {})
        low = exercise_name.lower()
        for eid, ename in ex_map.items():
            if ename.lower() == low:
                return eid
        return None


def _validate_template_exercise_item(
    raw: Any,
    index: int,
    ctx: SnapshotContext,
    *,
    strict_exercise_match: bool,
    warnings: list[str],
) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise ValueError(f"exercises[{index}] must be an object.")
    name = ctx.resolve_exercise_name(
        raw.get("name"),
        strict=strict_exercise_match,
        warnings=warnings,
    )
    sets = _parse_int(raw.get("sets"), f"exercises[{index}].sets", min_val=1, max_val=50)
    reps = _parse_int(raw.get("reps"), f"exercises[{index}].reps", min_val=1, max_val=500)
    rest_raw = raw.get("restSeconds", raw.get("rest_seconds", DEFAULT_REST_SECONDS))
    rest_seconds = _parse_int(
        rest_raw if rest_raw is not None else DEFAULT_REST_SECONDS,
        f"exercises[{index}].restSeconds",
        min_val=MIN_REST_SECONDS,
        max_val=MAX_REST_SECONDS,
    )
    start_weight_raw = raw.get("startWeightKg", raw.get("start_weight_kg"))
    if start_weight_raw is None:
        raise ValueError(f"exercises[{index}].startWeightKg is required (use 0 for bodyweight, negative for assisted).")
    start_weight_kg = _parse_float(
        start_weight_raw,
        f"exercises[{index}].startWeightKg",
        min_val=MIN_WEIGHT_KG,
        max_val=MAX_WEIGHT_KG,
    )
    inc_raw = raw.get("overloadIncrementKg", raw.get("overload_increment_kg", DEFAULT_OVERLOAD_INCREMENT_KG))
    overload_increment_kg = _parse_float(
        inc_raw if inc_raw is not None else DEFAULT_OVERLOAD_INCREMENT_KG,
        f"exercises[{index}].overloadIncrementKg",
        gt_zero=True,
        max_val=MAX_OVERLOAD_INCREMENT_KG,
    )
    ss_raw = raw.get("supersetWithNext", raw.get("superset_with_next", False))
    superset_with_next = _parse_bool(bool(ss_raw) if ss_raw is not None else False, f"exercises[{index}].supersetWithNext")
    ex_id = raw.get("id")
    if ex_id is not None:
        ex_id = _parse_non_empty_str(ex_id, f"exercises[{index}].id", max_len=100)
    else:
        ex_id = _new_id("exercise")

    return {
        "id": ex_id,
        "name": name,
        "sets": sets,
        "reps": reps,
        "restSeconds": rest_seconds,
        "startWeightKg": start_weight_kg,
        "overloadIncrementKg": overload_increment_kg,
        "supersetWithNext": superset_with_next,
    }


def _validate_session_set_item(
    raw: Any,
    index: int,
    ctx: SnapshotContext,
    workout_id: str | None,
    *,
    strict_exercise_match: bool,
    warnings: list[str],
) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise ValueError(f"sets[{index}] must be an object.")
    ename_raw = raw.get("exerciseName", raw.get("exercise_name"))
    exercise_name = ctx.resolve_exercise_name(
        ename_raw,
        strict=strict_exercise_match,
        warnings=warnings,
    )
    set_num_raw = raw.get("setNumber", raw.get("set_number"))
    if set_num_raw is None:
        raise ValueError(f"sets[{index}].setNumber is required.")
    set_number = _parse_int(set_num_raw, f"sets[{index}].setNumber", min_val=1, max_val=200)
    reps = _parse_int(raw.get("reps"), f"sets[{index}].reps", min_val=0, max_val=1000)
    w_raw = raw.get("weightKg", raw.get("weight_kg"))
    if w_raw is None:
        raise ValueError(f"sets[{index}].weightKg is required (in kg; 0 = bodyweight, negative = assisted).")
    weight_kg = _parse_float(w_raw, f"sets[{index}].weightKg", min_val=MIN_WEIGHT_KG, max_val=MAX_WEIGHT_KG)
    wu_raw = raw.get("isWarmup", raw.get("is_warmup", False))
    is_warmup = _parse_bool(wu_raw if wu_raw is not None else False, f"sets[{index}].isWarmup")
    weid = raw.get("workoutExerciseId", raw.get("workout_exercise_id"))
    if weid is not None:
        weid = _parse_non_empty_str(weid, f"sets[{index}].workoutExerciseId", max_len=100)
    else:
        weid = ctx.lookup_workout_exercise_id(workout_id, exercise_name) or _new_id("exref")
    set_id = raw.get("id")
    if set_id is not None:
        set_id = _parse_non_empty_str(set_id, f"sets[{index}].id", max_len=100)
    else:
        set_id = _new_id("session_set")

    return {
        "id": set_id,
        "workoutExerciseId": weid,
        "exerciseName": exercise_name,
        "setNumber": set_number,
        "reps": reps,
        "weightKg": weight_kg,
        "isWarmup": is_warmup,
    }


def _validate_session_note_item(
    raw: Any,
    index: int,
    ctx: SnapshotContext,
    workout_id: str | None,
    *,
    strict_exercise_match: bool,
    warnings: list[str],
) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise ValueError(f"notes[{index}] must be an object.")
    ename_raw = raw.get("exerciseName", raw.get("exercise_name"))
    exercise_name = ctx.resolve_exercise_name(
        ename_raw,
        strict=strict_exercise_match,
        warnings=warnings,
    )
    note = _parse_non_empty_str(raw.get("note"), f"notes[{index}].note", max_len=2000)
    weid = raw.get("workoutExerciseId", raw.get("workout_exercise_id"))
    if weid is not None:
        weid = _parse_non_empty_str(weid, f"notes[{index}].workoutExerciseId", max_len=100)
    else:
        weid = ctx.lookup_workout_exercise_id(workout_id, exercise_name) or _new_id("exref")
    note_id = raw.get("id")
    if note_id is not None:
        note_id = _parse_non_empty_str(note_id, f"notes[{index}].id", max_len=100)
    else:
        note_id = _new_id("session_note")

    return {
        "id": note_id,
        "workoutExerciseId": weid,
        "exerciseName": exercise_name,
        "note": note,
    }


def validate_and_normalize_op(
    op_type: str,
    payload: dict[str, Any],
    ctx: SnapshotContext,
    *,
    strict_exercise_match: bool = False,
) -> tuple[dict[str, Any], list[str], str | None]:
    """Validate and canonicalize an op payload.

    Returns (normalized_payload, warnings, created_entity_id).
    Raises ValueError on validation failure.
    """
    if op_type not in VALID_OP_TYPES:
        raise ValueError(f"Unsupported op type: {op_type}")
    if not isinstance(payload, dict):
        raise ValueError("Op payload must be a JSON object.")

    warnings: list[str] = []
    created_id: str | None = None

    if op_type == "create_template":
        name = _parse_non_empty_str(payload.get("name"), "name", max_len=120)
        raw_exercises = payload.get("exercises")
        if not isinstance(raw_exercises, list) or len(raw_exercises) == 0:
            raise ValueError("exercises must be a non-empty list.")
        exercises = [
            _validate_template_exercise_item(
                ex, idx, ctx, strict_exercise_match=strict_exercise_match, warnings=warnings
            )
            for idx, ex in enumerate(raw_exercises)
        ]
        # Sanitize supersetWithNext on last exercise
        if exercises:
            exercises[-1]["supersetWithNext"] = False
        wid = payload.get("id")
        wid = _parse_non_empty_str(wid, "id", max_len=100) if wid is not None else _new_id("workout")
        if wid == QUICK_WORKOUT_ID:
            raise ValueError(f"Cannot use reserved workout id '{QUICK_WORKOUT_ID}'.")
        order_raw = payload.get("templateOrder", payload.get("template_order"))
        template_order = _parse_int(order_raw, "templateOrder", min_val=1, max_val=1000) if order_raw is not None else None
        weeks_raw = payload.get("weeksCompleted", payload.get("weeks_completed", 0))
        weeks_completed = _parse_int(weeks_raw if weeks_raw is not None else 0, "weeksCompleted", min_val=0, max_val=10000)
        created_id = wid
        norm: dict[str, Any] = {
            "id": wid,
            "name": name,
            "weeksCompleted": weeks_completed,
            "exercises": exercises,
        }
        if template_order is not None:
            norm["templateOrder"] = template_order
        return norm, warnings, created_id

    if op_type == "update_template":
        wid = _parse_non_empty_str(payload.get("workoutId", payload.get("workout_id")), "workoutId", max_len=100)
        if wid == QUICK_WORKOUT_ID:
            raise ValueError(f"Cannot modify reserved workout '{QUICK_WORKOUT_ID}'.")
        if ctx.db_loaded and wid not in ctx.workout_ids:
            raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
        norm = {"workoutId": wid}
        if payload.get("name") is not None:
            norm["name"] = _parse_non_empty_str(payload.get("name"), "name", max_len=120)
        order_raw = payload.get("templateOrder", payload.get("template_order"))
        if order_raw is not None:
            norm["templateOrder"] = _parse_int(order_raw, "templateOrder", min_val=1, max_val=1000)
        weeks_raw = payload.get("weeksCompleted", payload.get("weeks_completed"))
        if weeks_raw is not None:
            norm["weeksCompleted"] = _parse_int(weeks_raw, "weeksCompleted", min_val=0, max_val=10000)
        if "exercises" in payload and payload["exercises"] is not None:
            raw_exercises = payload["exercises"]
            if not isinstance(raw_exercises, list) or len(raw_exercises) == 0:
                raise ValueError("exercises must be a non-empty list when provided.")
            exercises = [
                _validate_template_exercise_item(
                    ex, idx, ctx, strict_exercise_match=strict_exercise_match, warnings=warnings
                )
                for idx, ex in enumerate(raw_exercises)
            ]
            exercises[-1]["supersetWithNext"] = False
            norm["exercises"] = exercises
        if len(norm) == 1:
            raise ValueError("update_template requires at least one field to update (name, templateOrder, weeksCompleted, or exercises).")
        return norm, warnings, None

    if op_type in ("archive_template", "unarchive_template", "delete_template"):
        wid = _parse_non_empty_str(payload.get("workoutId", payload.get("workout_id")), "workoutId", max_len=100)
        if wid == QUICK_WORKOUT_ID:
            raise ValueError(f"Cannot {op_type} reserved workout '{QUICK_WORKOUT_ID}'.")
        if ctx.db_loaded and wid not in ctx.workout_ids:
            raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
        return {"workoutId": wid}, warnings, None

    if op_type == "reorder_templates":
        raw_ids = payload.get("workoutIds", payload.get("workout_ids"))
        if not isinstance(raw_ids, list) or len(raw_ids) == 0:
            raise ValueError("workoutIds must be a non-empty list of template IDs.")
        seen: set[str] = set()
        workout_ids: list[str] = []
        for idx, item in enumerate(raw_ids):
            wid = _parse_non_empty_str(item, f"workoutIds[{idx}]", max_len=100)
            if wid == QUICK_WORKOUT_ID:
                raise ValueError(f"Cannot include reserved workout '{QUICK_WORKOUT_ID}' in reorder_templates.")
            if wid in seen:
                raise ValueError(f"Duplicate workoutId '{wid}' in workoutIds.")
            if ctx.db_loaded and wid not in ctx.workout_ids:
                raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
            seen.add(wid)
            workout_ids.append(wid)
        return {"workoutIds": workout_ids}, warnings, None

    if op_type == "add_template_exercise":
        wid = _parse_non_empty_str(payload.get("workoutId", payload.get("workout_id")), "workoutId", max_len=100)
        if wid == QUICK_WORKOUT_ID:
            raise ValueError(f"Cannot add exercises to reserved workout '{QUICK_WORKOUT_ID}'.")
        if ctx.db_loaded and wid not in ctx.workout_ids:
            raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
        ex = _validate_template_exercise_item(
            payload, 0, ctx, strict_exercise_match=strict_exercise_match, warnings=warnings
        )
        ex.pop("supersetWithNext", None)
        norm = {"workoutId": wid, **ex}
        insert_at = payload.get("insertAt", payload.get("insert_at"))
        if insert_at is not None:
            norm["insertAt"] = _parse_int(insert_at, "insertAt", min_val=0, max_val=200)
        ss_id = payload.get("supersetWithExerciseId", payload.get("superset_with_exercise_id"))
        if ss_id is not None:
            norm["supersetWithExerciseId"] = _parse_non_empty_str(ss_id, "supersetWithExerciseId", max_len=100)
        return norm, warnings, ex["id"]

    if op_type == "update_template_exercise":
        wid = _parse_non_empty_str(payload.get("workoutId", payload.get("workout_id")), "workoutId", max_len=100)
        eid = _parse_non_empty_str(payload.get("exerciseId", payload.get("exercise_id")), "exerciseId", max_len=100)
        if ctx.db_loaded and wid not in ctx.workout_ids:
            raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
        if ctx.db_loaded and eid not in ctx.exercises_by_workout.get(wid, {}):
            raise ValueError(f"Exercise '{eid}' not found in template '{wid}'.")
        norm = {"workoutId": wid, "exerciseId": eid}
        if payload.get("name") is not None:
            norm["name"] = ctx.resolve_exercise_name(
                payload["name"], strict=strict_exercise_match, warnings=warnings
            )
        if payload.get("sets") is not None:
            norm["sets"] = _parse_int(payload["sets"], "sets", min_val=1, max_val=50)
        if payload.get("reps") is not None:
            norm["reps"] = _parse_int(payload["reps"], "reps", min_val=1, max_val=500)
        rest_raw = payload.get("restSeconds", payload.get("rest_seconds"))
        if rest_raw is not None:
            norm["restSeconds"] = _parse_int(
                rest_raw, "restSeconds", min_val=MIN_REST_SECONDS, max_val=MAX_REST_SECONDS
            )
        sw_raw = payload.get("startWeightKg", payload.get("start_weight_kg"))
        if sw_raw is not None:
            norm["startWeightKg"] = _parse_float(
                sw_raw, "startWeightKg", min_val=MIN_WEIGHT_KG, max_val=MAX_WEIGHT_KG
            )
        inc_raw = payload.get("overloadIncrementKg", payload.get("overload_increment_kg"))
        if inc_raw is not None:
            norm["overloadIncrementKg"] = _parse_float(
                inc_raw, "overloadIncrementKg", gt_zero=True, max_val=MAX_OVERLOAD_INCREMENT_KG
            )
        if "supersetWithExerciseId" in payload or "superset_with_exercise_id" in payload:
            ss_val = payload.get("supersetWithExerciseId", payload.get("superset_with_exercise_id"))
            if ss_val is None or ss_val == "":
                norm["supersetWithExerciseId"] = None
            else:
                ss_clean = _parse_non_empty_str(ss_val, "supersetWithExerciseId", max_len=100)
                if ss_clean == eid:
                    raise ValueError("An exercise cannot be supersetted with itself.")
                norm["supersetWithExerciseId"] = ss_clean
        if len(norm) == 2:
            raise ValueError("update_template_exercise requires at least one field to update.")
        return norm, warnings, None

    if op_type == "remove_template_exercise":
        wid = _parse_non_empty_str(payload.get("workoutId", payload.get("workout_id")), "workoutId", max_len=100)
        eid = _parse_non_empty_str(payload.get("exerciseId", payload.get("exercise_id")), "exerciseId", max_len=100)
        if ctx.db_loaded and wid not in ctx.workout_ids:
            raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
        if ctx.db_loaded and eid not in ctx.exercises_by_workout.get(wid, {}):
            raise ValueError(f"Exercise '{eid}' not found in template '{wid}'.")
        return {"workoutId": wid, "exerciseId": eid}, warnings, None

    if op_type == "reorder_template_exercises":
        wid = _parse_non_empty_str(payload.get("workoutId", payload.get("workout_id")), "workoutId", max_len=100)
        if ctx.db_loaded and wid not in ctx.workout_ids:
            raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
        raw_ids = payload.get("exerciseIds", payload.get("exercise_ids"))
        if not isinstance(raw_ids, list) or len(raw_ids) == 0:
            raise ValueError("exerciseIds must be a non-empty list.")
        seen = set()
        ex_ids: list[str] = []
        known_exs = ctx.exercises_by_workout.get(wid, {})
        for idx, item in enumerate(raw_ids):
            eid = _parse_non_empty_str(item, f"exerciseIds[{idx}]", max_len=100)
            if eid in seen:
                raise ValueError(f"Duplicate exerciseId '{eid}' in exerciseIds.")
            if ctx.db_loaded and known_exs and eid not in known_exs:
                raise ValueError(f"Exercise '{eid}' not found in template '{wid}'.")
            seen.add(eid)
            ex_ids.append(eid)
        return {"workoutId": wid, "exerciseIds": ex_ids}, warnings, None

    if op_type == "log_session":
        wid_raw = payload.get("workoutId", payload.get("workout_id"))
        wid = _parse_non_empty_str(wid_raw, "workoutId", max_len=100) if wid_raw else QUICK_WORKOUT_ID
        if ctx.db_loaded and wid != QUICK_WORKOUT_ID and wid not in ctx.workout_ids:
            raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
        perf_raw = payload.get("performedAt", payload.get("performed_at"))
        performed_at = _parse_timestamp_ms(perf_raw, "performedAt") if perf_raw is not None else int(time.time() * 1000)
        dur_raw = payload.get("durationMs", payload.get("duration_ms"))
        duration_ms = _parse_int(dur_raw, "durationMs", min_val=0, max_val=86_400_000) if dur_raw is not None else None
        bw_raw = payload.get("bodyweightKg", payload.get("bodyweight_kg"))
        bodyweight_kg = (
            _parse_float(bw_raw, "bodyweightKg", min_val=MIN_BODYWEIGHT_KG, max_val=MAX_BODYWEIGHT_KG)
            if bw_raw is not None
            else None
        )
        raw_sets = payload.get("sets")
        if not isinstance(raw_sets, list) or len(raw_sets) == 0:
            raise ValueError("sets must be a non-empty list.")
        sets = [
            _validate_session_set_item(
                st, idx, ctx, wid, strict_exercise_match=strict_exercise_match, warnings=warnings
            )
            for idx, st in enumerate(raw_sets)
        ]
        # Keep consistent workoutExerciseId across sets of the same exerciseName in this session
        ex_name_to_weid: dict[str, str] = {}
        for st in sets:
            key = st["exerciseName"].lower()
            if key in ex_name_to_weid:
                st["workoutExerciseId"] = ex_name_to_weid[key]
            else:
                ex_name_to_weid[key] = st["workoutExerciseId"]

        raw_notes = payload.get("notes") or []
        if not isinstance(raw_notes, list):
            raise ValueError("notes must be a list when provided.")
        notes = [
            _validate_session_note_item(
                nt, idx, ctx, wid, strict_exercise_match=strict_exercise_match, warnings=warnings
            )
            for idx, nt in enumerate(raw_notes)
        ]
        for nt in notes:
            key = nt["exerciseName"].lower()
            if key in ex_name_to_weid:
                nt["workoutExerciseId"] = ex_name_to_weid[key]

        sid = payload.get("id")
        sid = _parse_non_empty_str(sid, "id", max_len=100) if sid is not None else _new_id("session")
        norm = {
            "id": sid,
            "workoutId": wid,
            "performedAt": performed_at,
            "durationMs": duration_ms,
            "bodyweightKg": bodyweight_kg,
            "sets": sets,
            "notes": notes,
        }
        return norm, warnings, sid

    if op_type == "update_session":
        sid = _parse_non_empty_str(payload.get("sessionId", payload.get("session_id")), "sessionId", max_len=100)
        if ctx.db_loaded and sid not in ctx.session_ids:
            raise ValueError(f"Session '{sid}' not found in latest synced snapshot.")
        norm = {"sessionId": sid}
        wid_raw = payload.get("workoutId", payload.get("workout_id"))
        if wid_raw is not None:
            wid = _parse_non_empty_str(wid_raw, "workoutId", max_len=100)
            if ctx.db_loaded and wid != QUICK_WORKOUT_ID and wid not in ctx.workout_ids:
                raise ValueError(f"Workout template '{wid}' not found in latest synced snapshot.")
            norm["workoutId"] = wid
        perf_raw = payload.get("performedAt", payload.get("performed_at"))
        if perf_raw is not None:
            norm["performedAt"] = _parse_timestamp_ms(perf_raw, "performedAt")
        if "durationMs" in payload or "duration_ms" in payload:
            dur_raw = payload.get("durationMs", payload.get("duration_ms"))
            norm["durationMs"] = (
                None if dur_raw is None else _parse_int(dur_raw, "durationMs", min_val=0, max_val=86_400_000)
            )
        if "bodyweightKg" in payload or "bodyweight_kg" in payload:
            bw_raw = payload.get("bodyweightKg", payload.get("bodyweight_kg"))
            norm["bodyweightKg"] = (
                None
                if bw_raw is None
                else _parse_float(bw_raw, "bodyweightKg", min_val=MIN_BODYWEIGHT_KG, max_val=MAX_BODYWEIGHT_KG)
            )
        if "sets" in payload and payload["sets"] is not None:
            raw_sets = payload["sets"]
            if not isinstance(raw_sets, list):
                raise ValueError("sets must be a list when provided.")
            norm["sets"] = [
                _validate_session_set_item(
                    st, idx, ctx, norm.get("workoutId"), strict_exercise_match=strict_exercise_match, warnings=warnings
                )
                for idx, st in enumerate(raw_sets)
            ]
        if "notes" in payload and payload["notes"] is not None:
            raw_notes = payload["notes"]
            if not isinstance(raw_notes, list):
                raise ValueError("notes must be a list when provided.")
            norm["notes"] = [
                _validate_session_note_item(
                    nt, idx, ctx, norm.get("workoutId"), strict_exercise_match=strict_exercise_match, warnings=warnings
                )
                for idx, nt in enumerate(raw_notes)
            ]
        if len(norm) == 1:
            raise ValueError("update_session requires at least one field to update.")
        return norm, warnings, None

    if op_type == "delete_session":
        sid = _parse_non_empty_str(payload.get("sessionId", payload.get("session_id")), "sessionId", max_len=100)
        if ctx.db_loaded and sid not in ctx.session_ids:
            raise ValueError(f"Session '{sid}' not found in latest synced snapshot.")
        return {"sessionId": sid}, warnings, None

    if op_type == "add_session_set":
        sid = _parse_non_empty_str(payload.get("sessionId", payload.get("session_id")), "sessionId", max_len=100)
        if ctx.db_loaded and sid not in ctx.session_ids:
            raise ValueError(f"Session '{sid}' not found in latest synced snapshot.")
        ename_raw = payload.get("exerciseName", payload.get("exercise_name"))
        exercise_name = ctx.resolve_exercise_name(
            ename_raw, strict=strict_exercise_match, warnings=warnings
        )
        reps = _parse_int(payload.get("reps"), "reps", min_val=0, max_val=1000)
        w_raw = payload.get("weightKg", payload.get("weight_kg"))
        if w_raw is None:
            raise ValueError("weightKg is required (in kg; 0 = bodyweight, negative = assisted).")
        weight_kg = _parse_float(w_raw, "weightKg", min_val=MIN_WEIGHT_KG, max_val=MAX_WEIGHT_KG)
        wu_raw = payload.get("isWarmup", payload.get("is_warmup", False))
        is_warmup = _parse_bool(wu_raw if wu_raw is not None else False, "isWarmup")
        set_num_raw = payload.get("setNumber", payload.get("set_number"))
        set_number = _parse_int(set_num_raw, "setNumber", min_val=1, max_val=200) if set_num_raw is not None else None
        weid_raw = payload.get("workoutExerciseId", payload.get("workout_exercise_id"))
        weid = _parse_non_empty_str(weid_raw, "workoutExerciseId", max_len=100) if weid_raw is not None else None
        set_id = payload.get("id")
        set_id = _parse_non_empty_str(set_id, "id", max_len=100) if set_id is not None else _new_id("session_set")
        norm = {
            "id": set_id,
            "sessionId": sid,
            "exerciseName": exercise_name,
            "reps": reps,
            "weightKg": weight_kg,
            "isWarmup": is_warmup,
        }
        if set_number is not None:
            norm["setNumber"] = set_number
        if weid is not None:
            norm["workoutExerciseId"] = weid
        return norm, warnings, set_id

    if op_type == "update_session_set":
        stid = _parse_non_empty_str(payload.get("setId", payload.get("set_id")), "setId", max_len=100)
        if ctx.db_loaded and stid not in ctx.set_ids:
            raise ValueError(f"Session set '{stid}' not found in latest synced snapshot.")
        norm = {"setId": stid}
        ename_raw = payload.get("exerciseName", payload.get("exercise_name"))
        if ename_raw is not None:
            norm["exerciseName"] = ctx.resolve_exercise_name(
                ename_raw, strict=strict_exercise_match, warnings=warnings
            )
        sn_raw = payload.get("setNumber", payload.get("set_number"))
        if sn_raw is not None:
            norm["setNumber"] = _parse_int(sn_raw, "setNumber", min_val=1, max_val=200)
        if payload.get("reps") is not None:
            norm["reps"] = _parse_int(payload["reps"], "reps", min_val=0, max_val=1000)
        w_raw = payload.get("weightKg", payload.get("weight_kg"))
        if w_raw is not None:
            norm["weightKg"] = _parse_float(w_raw, "weightKg", min_val=MIN_WEIGHT_KG, max_val=MAX_WEIGHT_KG)
        if "isWarmup" in payload or "is_warmup" in payload:
            wu_raw = payload.get("isWarmup", payload.get("is_warmup"))
            if wu_raw is not None:
                norm["isWarmup"] = _parse_bool(wu_raw, "isWarmup")
        if len(norm) == 1:
            raise ValueError("update_session_set requires at least one field to update.")
        return norm, warnings, None

    if op_type == "delete_session_set":
        stid = _parse_non_empty_str(payload.get("setId", payload.get("set_id")), "setId", max_len=100)
        if ctx.db_loaded and stid not in ctx.set_ids:
            raise ValueError(f"Session set '{stid}' not found in latest synced snapshot.")
        return {"setId": stid}, warnings, None

    if op_type == "upsert_session_note":
        sid = _parse_non_empty_str(payload.get("sessionId", payload.get("session_id")), "sessionId", max_len=100)
        if ctx.db_loaded and sid not in ctx.session_ids:
            raise ValueError(f"Session '{sid}' not found in latest synced snapshot.")
        ename_raw = payload.get("exerciseName", payload.get("exercise_name"))
        exercise_name = ctx.resolve_exercise_name(
            ename_raw, strict=strict_exercise_match, warnings=warnings
        )
        note = _parse_non_empty_str(payload.get("note"), "note", max_len=2000)
        weid_raw = payload.get("workoutExerciseId", payload.get("workout_exercise_id"))
        weid = _parse_non_empty_str(weid_raw, "workoutExerciseId", max_len=100) if weid_raw is not None else None
        note_id = payload.get("id")
        note_id = _parse_non_empty_str(note_id, "id", max_len=100) if note_id is not None else _new_id("session_note")
        norm = {
            "id": note_id,
            "sessionId": sid,
            "exerciseName": exercise_name,
            "note": note,
        }
        if weid is not None:
            norm["workoutExerciseId"] = weid
        return norm, warnings, note_id

    if op_type == "delete_session_note":
        nid_raw = payload.get("noteId", payload.get("note_id"))
        sid_raw = payload.get("sessionId", payload.get("session_id"))
        ename_raw = payload.get("exerciseName", payload.get("exercise_name"))
        if nid_raw:
            nid = _parse_non_empty_str(nid_raw, "noteId", max_len=100)
            if ctx.db_loaded and ctx.note_ids and nid not in ctx.note_ids:
                raise ValueError(f"Session note '{nid}' not found in latest synced snapshot.")
            return {"noteId": nid}, warnings, None
        if sid_raw and ename_raw:
            sid = _parse_non_empty_str(sid_raw, "sessionId", max_len=100)
            if ctx.db_loaded and sid not in ctx.session_ids:
                raise ValueError(f"Session '{sid}' not found in latest synced snapshot.")
            ename = ctx.resolve_exercise_name(ename_raw, strict=False, warnings=None)
            return {"sessionId": sid, "exerciseName": ename}, warnings, None
        raise ValueError("delete_session_note requires noteId, or both sessionId and exerciseName.")

    if op_type == "update_setting":
        key = _parse_non_empty_str(payload.get("key"), "key", max_len=64)
        value = _parse_non_empty_str(payload.get("value"), "value", max_len=64)
        if key == "weight_unit":
            if value not in VALID_WEIGHT_UNITS:
                raise ValueError(f"weight_unit must be one of {sorted(VALID_WEIGHT_UNITS)}.")
        elif key == "theme_id":
            if value not in VALID_THEME_IDS:
                raise ValueError(f"theme_id must be one of {sorted(VALID_THEME_IDS)}.")
        else:
            raise ValueError("Only 'weight_unit' and 'theme_id' settings can be updated by agents.")
        return {"key": key, "value": value}, warnings, key

    if op_type == "undo_change":
        change_id = payload.get("changeId", payload.get("change_id"))
        target_op_id = payload.get("opId", payload.get("op_id"))
        target_batch_id = payload.get("batchId", payload.get("batch_id"))
        provided = [x for x in (change_id, target_op_id, target_batch_id) if x]
        if len(provided) != 1:
            raise ValueError("undo_change requires exactly one of changeId, opId, or batchId.")
        norm = {}
        if change_id:
            norm["changeId"] = _parse_non_empty_str(change_id, "changeId", max_len=100)
        elif target_op_id:
            norm["opId"] = _parse_non_empty_str(target_op_id, "opId", max_len=100)
        elif target_batch_id:
            norm["batchId"] = _parse_non_empty_str(target_batch_id, "batchId", max_len=100)
        return norm, warnings, None

    raise ValueError(f"Unhandled op type: {op_type}")


class ApexOpsStore:
    """SQLite-backed PC -> phone op queue stored at <data_dir>/ops.db."""

    def __init__(self, data_dir: str | None = None):
        self._data_dir = data_dir

    @property
    def data_dir(self) -> str:
        if self._data_dir is not None:
            return self._data_dir
        return os.environ.get("APEX_DATA_DIR") or os.environ.get("PCAPI_APEX_DATA") or DEFAULT_APEX_DATA_DIR

    @property
    def ops_db_path(self) -> str:
        return os.path.join(self.data_dir, "ops.db")

    @property
    def snapshot_db_path(self) -> str:
        override = os.environ.get("APEX_DB_PATH")
        if override and self._data_dir is None:
            return override
        return os.path.join(self.data_dir, "apex.db")

    def _connect(self) -> sqlite3.Connection:
        path = self.ops_db_path
        need_init = True
        try:
            st = os.stat(path)
            inode_key = (st.st_dev, st.st_ino)
            with _OPS_INIT_LOCK:
                if _INITIALIZED_OPS_DBS.get(path) == inode_key:
                    need_init = False
        except OSError:
            need_init = True

        if not need_init:
            conn = sqlite3.connect(path, timeout=5.0)
            conn.row_factory = sqlite3.Row
            conn.execute("PRAGMA busy_timeout = 5000")
            conn.execute("PRAGMA synchronous = NORMAL")
            conn.execute("PRAGMA temp_store = MEMORY")
            conn.execute("PRAGMA cache_size = -4000")
            conn.execute("PRAGMA mmap_size = 33554432")
            return conn

        with _OPS_INIT_LOCK:
            os.makedirs(self.data_dir, mode=0o700, exist_ok=True)
            is_new = not os.path.exists(path)
            conn = sqlite3.connect(path, timeout=5.0)
            conn.row_factory = sqlite3.Row
            conn.execute("PRAGMA journal_mode = WAL")
            conn.execute("PRAGMA synchronous = NORMAL")
            conn.execute("PRAGMA busy_timeout = 5000")
            conn.execute("PRAGMA temp_store = MEMORY")
            conn.execute("PRAGMA cache_size = -4000")
            conn.execute("PRAGMA mmap_size = 33554432")
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS apex_ops (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    op_id TEXT UNIQUE NOT NULL,
                    op_type TEXT NOT NULL,
                    agent_name TEXT NOT NULL,
                    batch_id TEXT,
                    reason TEXT,
                    payload_json TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'pending',
                    error TEXT,
                    result_json TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    acked_at TEXT
                );
                """
            )
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_apex_ops_status_seq ON apex_ops(status, seq ASC);"
            )
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_apex_ops_batch_id ON apex_ops(batch_id);"
            )
            conn.commit()
            if is_new:
                try:
                    os.chmod(path, 0o600)
                except OSError:
                    pass
            try:
                st = os.stat(path)
                if len(_INITIALIZED_OPS_DBS) >= 64:
                    _INITIALIZED_OPS_DBS.clear()
                _INITIALIZED_OPS_DBS[path] = (st.st_dev, st.st_ino)
            except OSError:
                pass
            return conn

    @staticmethod
    def _row_to_dict(row: sqlite3.Row) -> dict[str, Any]:
        try:
            payload = json.loads(row["payload_json"])
        except (TypeError, ValueError):
            payload = {}
        result: Any = None
        if row["result_json"]:
            try:
                result = json.loads(row["result_json"])
            except (TypeError, ValueError):
                result = row["result_json"]
        return {
            "seq": int(row["seq"]),
            "opId": str(row["op_id"]),
            "type": str(row["op_type"]),
            "agentName": str(row["agent_name"]),
            "batchId": row["batch_id"],
            "reason": row["reason"],
            "payload": payload,
            "status": str(row["status"]),
            "error": row["error"],
            "result": result,
            "createdAt": str(row["created_at"]),
            "updatedAt": str(row["updated_at"]),
            "ackedAt": row["acked_at"],
        }

    def _pending_signature(self) -> tuple[int, int, str]:
        if not os.path.exists(self.ops_db_path):
            return (0, 0, "")
        conn = self._connect()
        try:
            row = conn.execute(
                "SELECT COUNT(*) AS cnt, COALESCE(MAX(seq), 0) AS max_seq, COALESCE(MAX(updated_at), '') AS max_upd "
                "FROM apex_ops WHERE status = 'pending'"
            ).fetchone()
            return (int(row["cnt"]), int(row["max_seq"]), str(row["max_upd"]))
        finally:
            conn.close()

    def snapshot_context(self) -> SnapshotContext:
        db_path = self.snapshot_db_path
        db_sig: tuple[Any, ...] | None = None
        if db_path and os.path.exists(db_path):
            try:
                real_path = os.path.realpath(db_path)
                st = os.stat(real_path)
                db_sig = (real_path, st.st_dev, st.st_ino, st.st_mtime_ns, st.st_size)
            except OSError:
                db_sig = None

        pending_sig = self._pending_signature()
        cache_key = (self.data_dir, db_path)
        combined_sig = (db_sig, pending_sig)

        with _SNAPSHOT_CACHE_LOCK:
            cached = _FULL_SNAPSHOT_CACHE.get(cache_key)
            if cached is not None and cached[0] == combined_sig:
                return cached[1]

        pending = self.list_pending(limit=500) if pending_sig[0] > 0 else []
        ctx = SnapshotContext.load(db_path, pending_ops=pending)

        with _SNAPSHOT_CACHE_LOCK:
            if len(_FULL_SNAPSHOT_CACHE) >= _MAX_SNAPSHOT_CACHE_ENTRIES:
                _FULL_SNAPSHOT_CACHE.clear()
            _FULL_SNAPSHOT_CACHE[cache_key] = (combined_sig, ctx)
        return ctx

    def enqueue(
        self,
        op_type: str,
        payload: dict[str, Any],
        agent_name: str | None = None,
        *,
        op_id: str | None = None,
        batch_id: str | None = None,
        reason: str | None = None,
        strict_exercise_match: bool = False,
        validate: bool = True,
    ) -> dict[str, Any]:
        """Validate and enqueue an operation. Idempotent when the same op_id is retried."""
        clean_agent = normalize_agent_name(agent_name)
        clean_batch = _parse_non_empty_str(batch_id, "batchId", max_len=100) if batch_id else None
        clean_reason = _parse_non_empty_str(reason, "reason", max_len=500) if reason else None
        clean_op_id = _parse_non_empty_str(op_id, "opId", max_len=100) if op_id else None

        # Fast idempotency check before validation so retries of already-enqueued ops succeed
        if clean_op_id is not None:
            existing = self.get_op(clean_op_id)
            if existing is not None:
                if existing["type"] != op_type:
                    raise ValueError(
                        f"opId '{clean_op_id}' already exists with type '{existing['type']}', not '{op_type}'."
                    )
                return {**existing, "deduplicated": True, "warnings": []}

        warnings: list[str] = []
        created_entity_id: str | None = None
        if validate:
            ctx = self.snapshot_context()
            normalized_payload, warnings, created_entity_id = validate_and_normalize_op(
                op_type,
                payload,
                ctx,
                strict_exercise_match=strict_exercise_match,
            )
        else:
            if op_type not in VALID_OP_TYPES:
                raise ValueError(f"Unsupported op type: {op_type}")
            normalized_payload = dict(payload)

        final_op_id = clean_op_id or _new_id("op")
        now_iso = _utc_now_iso()
        payload_json = json.dumps(normalized_payload, separators=(",", ":"), sort_keys=True)

        conn = self._connect()
        try:
            try:
                conn.execute(
                    """
                    INSERT INTO apex_ops (
                        op_id, op_type, agent_name, batch_id, reason,
                        payload_json, status, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, 'pending', ?, ?)
                    """,
                    (
                        final_op_id,
                        op_type,
                        clean_agent,
                        clean_batch,
                        clean_reason,
                        payload_json,
                        now_iso,
                        now_iso,
                    ),
                )
                conn.commit()
            except sqlite3.IntegrityError:
                row = conn.execute("SELECT * FROM apex_ops WHERE op_id = ?", (final_op_id,)).fetchone()
                if row is not None and row["op_type"] == op_type:
                    return {**self._row_to_dict(row), "deduplicated": True, "warnings": []}
                raise ValueError(f"Conflicting opId '{final_op_id}'.")

            row = conn.execute("SELECT * FROM apex_ops WHERE op_id = ?", (final_op_id,)).fetchone()
            out = self._row_to_dict(row)
            out["deduplicated"] = False
            out["warnings"] = warnings
            if created_entity_id is not None:
                out["createdEntityId"] = created_entity_id
            return out
        finally:
            conn.close()

    def list_pending(self, limit: int = 200) -> list[dict[str, Any]]:
        lim = max(1, min(int(limit), 500))
        if not os.path.exists(self.ops_db_path):
            return []
        conn = self._connect()
        try:
            rows = conn.execute(
                "SELECT * FROM apex_ops WHERE status = 'pending' ORDER BY seq ASC LIMIT ?",
                (lim,),
            ).fetchall()
            return [self._row_to_dict(r) for r in rows]
        finally:
            conn.close()

    def list_ops(
        self,
        *,
        status: str | None = None,
        batch_id: str | None = None,
        limit: int = 100,
    ) -> list[dict[str, Any]]:
        lim = max(1, min(int(limit), 500))
        if not os.path.exists(self.ops_db_path):
            return []
        where: list[str] = []
        params: list[Any] = []
        if status and status != "all":
            if status not in VALID_STATUSES:
                raise ValueError(f"Invalid status '{status}'. Must be one of {sorted(VALID_STATUSES)} or 'all'.")
            where.append("status = ?")
            params.append(status)
        if batch_id:
            where.append("batch_id = ?")
            params.append(batch_id)
        clause = f"WHERE {' AND '.join(where)}" if where else ""
        order = "seq ASC" if status == "pending" else "seq DESC"
        params.append(lim)
        conn = self._connect()
        try:
            rows = conn.execute(
                f"SELECT * FROM apex_ops {clause} ORDER BY {order} LIMIT ?",
                params,
            ).fetchall()
            return [self._row_to_dict(r) for r in rows]
        finally:
            conn.close()

    def get_op(self, op_id: str) -> dict[str, Any] | None:
        if not op_id or not os.path.exists(self.ops_db_path):
            return None
        conn = self._connect()
        try:
            row = conn.execute("SELECT * FROM apex_ops WHERE op_id = ?", (op_id,)).fetchone()
            return self._row_to_dict(row) if row is not None else None
        finally:
            conn.close()

    def cancel_op(self, op_id: str) -> tuple[bool, str, dict[str, Any] | None]:
        clean = (op_id or "").strip()
        if not clean:
            return False, "opId is required.", None
        if not os.path.exists(self.ops_db_path):
            return False, f"Operation '{clean}' not found.", None
        conn = self._connect()
        try:
            now_iso = _utc_now_iso()
            cur = conn.execute(
                """
                UPDATE apex_ops
                SET status = 'cancelled', updated_at = ?
                WHERE op_id = ? AND status = 'pending'
                """,
                (now_iso, clean),
            )
            conn.commit()
            row = conn.execute("SELECT * FROM apex_ops WHERE op_id = ?", (clean,)).fetchone()
            if row is None:
                return False, f"Operation '{clean}' not found.", None
            op_dict = self._row_to_dict(row)
            if cur.rowcount == 1:
                return True, "Cancelled pending operation.", op_dict
            return False, f"Cannot cancel operation in status '{op_dict['status']}'.", op_dict
        finally:
            conn.close()

    def ack_ops(self, acks: list[dict[str, Any]]) -> dict[str, Any]:
        if not isinstance(acks, list):
            raise ValueError("acks must be a list.")
        conn = self._connect()
        acked: list[str] = []
        unknown: list[str] = []
        now_iso = _utc_now_iso()
        try:
            for item in acks:
                if not isinstance(item, dict):
                    raise ValueError("Each ack entry must be an object.")
                op_id = _parse_non_empty_str(item.get("opId", item.get("op_id")), "ack.opId", max_len=100)
                status = str(item.get("status") or "").strip().lower()
                if status not in ("applied", "error"):
                    raise ValueError(f"ack status for '{op_id}' must be 'applied' or 'error'.")
                err = item.get("error")
                err_str = str(err)[:1000] if err is not None and str(err).strip() else None
                res_obj = item.get("result")
                res_json = json.dumps(res_obj, separators=(",", ":")) if res_obj is not None else None

                row = conn.execute("SELECT status FROM apex_ops WHERE op_id = ?", (op_id,)).fetchone()
                if row is None:
                    unknown.append(op_id)
                    continue

                # Only transition from pending (or allow idempotent re-ack of same terminal state)
                if row["status"] == "pending":
                    conn.execute(
                        """
                        UPDATE apex_ops
                        SET status = ?, error = ?, result_json = ?, updated_at = ?, acked_at = ?
                        WHERE op_id = ?
                        """,
                        (status, err_str, res_json, now_iso, now_iso, op_id),
                    )
                acked.append(op_id)

            conn.commit()
            pending_count = int(
                conn.execute("SELECT COUNT(*) FROM apex_ops WHERE status = 'pending'").fetchone()[0]
            )
            return {
                "ok": True,
                "acked": acked,
                "unknown": unknown,
                "pendingCount": pending_count,
            }
        finally:
            conn.close()

    def counts(self) -> dict[str, int]:
        out = {"pending": 0, "applied": 0, "error": 0, "cancelled": 0, "total": 0}
        if not os.path.exists(self.ops_db_path):
            return out
        conn = self._connect()
        try:
            rows = conn.execute(
                "SELECT status, COUNT(*) AS cnt FROM apex_ops GROUP BY status"
            ).fetchall()
            for r in rows:
                st = str(r["status"])
                cnt = int(r["cnt"])
                if st in out:
                    out[st] = cnt
                out["total"] += cnt
            return out
        finally:
            conn.close()
