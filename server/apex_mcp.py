#!/usr/bin/env -S uv run --quiet --script
# /// script
# requires-python = ">=3.11"
# dependencies = [
#   "mcp>=1.2.0,<2",
# ]
# ///
"""Read-only MCP server for querying synced Apex fitness SQLite snapshots.

Reads from ~/.local/share/apex/apex.db (override with APEX_DATA_DIR or APEX_DB_PATH).
Every query opens a fresh read-only connection with PRAGMA query_only=ON, a strict
SELECT/READ/FUNCTION authorizer, a row limit, and a progress-handler timeout.
"""

from __future__ import annotations

import datetime
import difflib
import json
import os
import re
import sqlite3
import time
import urllib.parse
from collections import defaultdict
from typing import Any

APEX_DATA_DIR = os.environ.get("APEX_DATA_DIR", os.path.expanduser("~/.local/share/apex"))
DEFAULT_ROW_LIMIT = 500
MAX_ROW_LIMIT = 5000
QUERY_TIMEOUT_SEC = 5.0

_ALLOWED_SQLITE_ACTIONS = frozenset(
    {
        sqlite3.SQLITE_SELECT,
        sqlite3.SQLITE_READ,
        sqlite3.SQLITE_FUNCTION,
    }
)

_SCHEMA_NOTES: dict[str, Any] = {
    "units": {
        "weights": (
            "All weight columns (weight_kg, start_weight_kg, overload_increment_kg, bodyweight_kg) "
            "are stored in kilograms (kg). Conversion factor used by Apex: 1 kg = 2.2046226218 lb. "
            "The user's display preference ('kg' or 'lb') is stored in app_settings under key='weight_unit'."
        ),
        "assistedWeights": (
            "Negative weight_kg (< 0) represents assisted weight (counterweight assistance in kg, e.g., "
            "-20.0 = 20 kg of assistance on assisted pull-ups/dips; see isAssistedWeightKg in lib/weight.ts). "
            "Zero (0) represents unweighted / bodyweight-only sets. Exclude weight_kg <= 0 from Epley 1RM "
            "and standard external-load volume sums."
        ),
        "warmupFlag": (
            "workout_session_sets.is_warmup (mapped to isWarmup in the app) is an integer boolean: "
            "0 = working set, 1 = warm-up set. Filter WHERE is_warmup = 0 for normal volume, "
            "progression, and PR analysis."
        ),
        "timestamps": (
            "All timestamps (workouts.created_at, workouts.archived_at, workout_sessions.performed_at, "
            "active_workout_session.updated_at) are UTC Unix epoch milliseconds (JS Date.now()). "
            "workout_sessions.duration_ms is session duration in milliseconds (nullable)."
        ),
    },
    "relationships": [
        "workouts (1) -> workout_exercises (many) via workout_exercises.workout_id = workouts.id.",
        "workouts (1) -> workout_sessions (many) via workout_sessions.workout_id = workouts.id.",
        "workout_sessions (1) -> workout_session_sets (many) via workout_session_sets.session_id = workout_sessions.id.",
        "workout_sessions (1) -> workout_session_exercise_notes (many) via workout_session_exercise_notes.session_id = workout_sessions.id.",
        (
            "IMPORTANT: Editing a workout template deletes and recreates workout_exercises rows with new IDs, "
            "so historical workout_session_sets.workout_exercise_id may not match current workout_exercises.id. "
            "Always group/filter exercise history by workout_session_sets.exercise_name."
        ),
        (
            "workouts.id = 'workout_quick' ('Quick Workout') is a hidden archived template row "
            "(archived_at IS NOT NULL, template_order = 0) that owns ad-hoc sessions started without a template."
        ),
        (
            "workout_exercises.superset_with_exercise_id optionally links two exercises in the same template "
            "as a superset pair."
        ),
    ],
    "tableNotes": {
        "workouts": (
            "Workout templates. Active templates have archived_at IS NULL and are ordered by template_order ASC. "
            "weeks_completed tracks progressive-overload week progression."
        ),
        "workout_exercises": (
            "Planned exercises within a workout template: target sets, reps, rest_seconds, start_weight_kg, "
            "overload_increment_kg, sort_order, and optional superset_with_exercise_id."
        ),
        "workout_sessions": (
            "Completed workout sessions with performed_at (epoch ms), optional duration_ms, and optional bodyweight_kg."
        ),
        "workout_session_sets": (
            "Individual logged sets in a session: denormalized exercise_name, set_number (1-based), reps, "
            "weight_kg (negative = assisted, 0 = bodyweight), and is_warmup (0 = working, 1 = warm-up)."
        ),
        "workout_session_exercise_notes": (
            "Per-exercise free-text notes recorded during a completed workout session."
        ),
        "app_settings": "Key-value app preferences (keys: 'theme_id', 'weight_unit').",
        "active_workout_session": (
            "Singleton (id = 1) holding JSON payload and updated_at (epoch ms) if a workout was in progress "
            "when the snapshot was exported."
        ),
    },
}


def _data_dir() -> str:
    return os.environ.get("APEX_DATA_DIR", APEX_DATA_DIR)


def _db_path() -> str:
    override = os.environ.get("APEX_DB_PATH")
    if override:
        return override
    return os.path.join(_data_dir(), "apex.db")


def _meta_path() -> str:
    override = os.environ.get("APEX_META_PATH")
    if override:
        return override
    return os.path.join(os.path.dirname(_db_path()), "meta.json")


def _snapshots_dir() -> str:
    return os.path.join(os.path.dirname(_db_path()), "snapshots")


def _ms_to_iso(ms: int | float | None) -> str | None:
    if ms is None:
        return None
    try:
        dt = datetime.datetime.fromtimestamp(float(ms) / 1000.0, tz=datetime.timezone.utc)
        return dt.isoformat(timespec="seconds").replace("+00:00", "Z")
    except (ValueError, OSError, OverflowError):
        return None


def _format_age(seconds: float) -> str:
    total = max(0, int(seconds))
    days, rem = divmod(total, 86400)
    hours, rem = divmod(rem, 3600)
    minutes, secs = divmod(rem, 60)
    parts: list[str] = []
    if days:
        parts.append(f"{days}d")
    if hours:
        parts.append(f"{hours}h")
    if minutes and not days:
        parts.append(f"{minutes}m")
    if not parts:
        parts.append(f"{secs}s")
    return " ".join(parts)


def _epley_1rm(weight_kg: float, reps: int) -> float | None:
    if weight_kg <= 0 or reps < 1:
        return None
    if reps == 1:
        return round(weight_kg, 2)
    return round(weight_kg * (1.0 + reps / 30.0), 2)


def _ro_authorizer(action: int, _arg1: Any, _arg2: Any, _dbname: Any, _source: Any) -> int:
    if action in _ALLOWED_SQLITE_ACTIONS:
        return sqlite3.SQLITE_OK
    return sqlite3.SQLITE_DENY


def _open_ro_db(*, apply_authorizer: bool = True, timeout_sec: float = QUERY_TIMEOUT_SEC) -> sqlite3.Connection:
    db_path = _db_path()
    if not os.path.exists(db_path):
        raise FileNotFoundError(f"Apex database snapshot not found at {db_path}")
    real_path = os.path.realpath(db_path)
    uri = f"file:{urllib.parse.quote(real_path)}?mode=ro&immutable=1"
    conn = sqlite3.connect(uri, uri=True, timeout=timeout_sec)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA query_only = ON")
    deadline = time.monotonic() + timeout_sec
    conn.set_progress_handler(lambda: 1 if time.monotonic() > deadline else 0, 10_000)
    if apply_authorizer:
        conn.set_authorizer(_ro_authorizer)
    return conn


def _match_exercise_names(query: str, available: list[str]) -> list[str]:
    cleaned = query.strip()
    if not cleaned:
        return []
    q_low = cleaned.lower()

    # 1. Exact case-insensitive match
    exact = [name for name in available if name.lower() == q_low]
    if exact:
        return exact

    # 2. Substring match or all whitespace tokens match
    tokens = [t for t in re.split(r"\s+", q_low) if t]
    sub_or_tokens = [
        name
        for name in available
        if q_low in name.lower() or (len(tokens) > 1 and all(tok in name.lower() for tok in tokens))
    ]
    if sub_or_tokens:
        return sub_or_tokens

    # 3. Close fuzzy match via difflib + token overlap
    lower_to_names: dict[str, list[str]] = defaultdict(list)
    for name in available:
        lower_to_names[name.lower()].append(name)

    matched: list[str] = []
    seen: set[str] = set()

    for low_match in difflib.get_close_matches(q_low, list(lower_to_names.keys()), n=8, cutoff=0.45):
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
        matched = [name for _, name in scored]

    return matched


def apex_status() -> dict[str, Any]:
    """Return last Apex DB sync time, snapshot age, metadata, and basic DB counts."""
    db_path = _db_path()
    meta_path = _meta_path()
    snap_dir = _snapshots_dir()

    meta: dict[str, Any] = {}
    if os.path.exists(meta_path):
        try:
            with open(meta_path, encoding="utf-8") as f:
                loaded = json.load(f)
                if isinstance(loaded, dict):
                    meta = loaded
        except (OSError, ValueError):
            meta = {}

    db_exists = os.path.exists(db_path)
    snapshot_count = 0
    if os.path.isdir(snap_dir):
        try:
            snapshot_count = sum(
                1 for name in os.listdir(snap_dir) if name.startswith("apex-") and name.endswith(".db")
            )
        except OSError:
            snapshot_count = 0

    received_at = meta.get("receivedAt")
    age_seconds: float | None = None
    age_human: str | None = None
    stale: bool | None = None
    warning: str | None = None

    if isinstance(received_at, str) and received_at:
        try:
            dt = datetime.datetime.fromisoformat(received_at.replace("Z", "+00:00"))
            age_seconds = max(0.0, (datetime.datetime.now(datetime.timezone.utc) - dt).total_seconds())
            age_human = _format_age(age_seconds)
            stale = age_seconds > 48 * 3600
            if age_seconds > 7 * 86400:
                warning = f"Apex snapshot is {age_human} old (>7 days). Data may be significantly outdated."
            elif stale:
                warning = f"Apex snapshot is {age_human} old (>48 hours). Consider syncing from the Apex app."
        except ValueError:
            pass

    result: dict[str, Any] = {
        "synced": bool(db_exists and received_at),
        "dbExists": db_exists,
        "dbPath": db_path,
        "snapshotCount": snapshot_count,
        "receivedAt": received_at,
        "ageSeconds": round(age_seconds, 1) if age_seconds is not None else None,
        "ageHuman": age_human,
        "stale": stale,
        "warning": warning,
        "sizeBytes": meta.get("sizeBytes"),
        "clientTime": meta.get("clientTime"),
        "appVersion": meta.get("appVersion"),
        "sha256": meta.get("sha256"),
    }

    if not db_exists:
        result["warning"] = "No Apex snapshot has been uploaded yet."
        return result

    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=True)
        workouts = conn.execute("SELECT COUNT(*) FROM workouts").fetchone()[0]
        sessions = conn.execute("SELECT COUNT(*) FROM workout_sessions").fetchone()[0]
        sets_count = conn.execute("SELECT COUNT(*) FROM workout_session_sets").fetchone()[0]
        latest_ms = conn.execute("SELECT MAX(performed_at) FROM workout_sessions").fetchone()[0]
        result["counts"] = {
            "workouts": workouts,
            "sessions": sessions,
            "sets": sets_count,
            "latestSessionAt": latest_ms,
            "latestSessionAtIso": _ms_to_iso(latest_ms),
        }
    except sqlite3.Error as e:
        result["dbError"] = str(e)
    finally:
        if conn is not None:
            conn.close()

    return result


def apex_schema() -> dict[str, Any]:
    """Return Apex SQLite tables, columns, and semantic notes (units, assisted weights, warm-ups, timestamps)."""
    tables: dict[str, Any] = {}
    db_loaded = False
    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=False)
        db_loaded = True
        tbl_rows = conn.execute(
            "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name"
        ).fetchall()
        for row in tbl_rows:
            name = str(row["name"])
            if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", name):
                continue
            cols = conn.execute(f'PRAGMA table_info("{name}")').fetchall()
            tables[name] = {
                "note": _SCHEMA_NOTES["tableNotes"].get(name, ""),
                "columns": [
                    {
                        "name": c["name"],
                        "type": c["type"],
                        "notNull": bool(c["notnull"]),
                        "default": c["dflt_value"],
                        "primaryKey": bool(c["pk"]),
                    }
                    for c in cols
                ],
                "createSql": row["sql"],
            }
    except FileNotFoundError:
        # Provide documented schema even before the first snapshot arrives
        for name, note in _SCHEMA_NOTES["tableNotes"].items():
            tables[name] = {"note": note, "columns": []}
    except sqlite3.Error as e:
        return {"error": f"Failed to inspect Apex schema: {e}", "notes": _SCHEMA_NOTES}
    finally:
        if conn is not None:
            conn.close()

    return {
        "dbLoaded": db_loaded,
        "units": _SCHEMA_NOTES["units"],
        "relationships": _SCHEMA_NOTES["relationships"],
        "tables": tables,
    }


def apex_query(sql: str, limit: int = DEFAULT_ROW_LIMIT) -> dict[str, Any]:
    """Run a read-only SQL SELECT query against the Apex SQLite snapshot."""
    query = (sql or "").strip()
    if not query:
        return {"error": "SQL query must not be empty."}
    if query.endswith(";"):
        query = query[:-1].rstrip()

    row_limit = max(1, min(int(limit), MAX_ROW_LIMIT))

    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=True)
        cur = conn.execute(query)
        if cur.description is None:
            return {"error": "Only SELECT queries returning rows are allowed."}
        columns = [col[0] for col in cur.description]
        fetched = cur.fetchmany(row_limit + 1)
        truncated = len(fetched) > row_limit
        rows = [dict(r) for r in fetched[:row_limit]]
        return {
            "columns": columns,
            "rows": rows,
            "rowCount": len(rows),
            "truncated": truncated,
            "limit": row_limit,
        }
    except FileNotFoundError as e:
        return {"error": str(e)}
    except sqlite3.OperationalError as e:
        msg = str(e)
        if "interrupted" in msg.lower():
            return {"error": f"Query timed out after {QUERY_TIMEOUT_SEC:.0f}s."}
        return {"error": f"SQL error: {msg}"}
    except sqlite3.Error as e:
        return {"error": f"SQL error: {e}"}
    finally:
        if conn is not None:
            conn.close()


def recent_sessions(limit: int = 10) -> dict[str, Any]:
    """Return the most recent workout sessions with exercise summaries, sets, and notes."""
    sess_limit = max(1, min(int(limit), 100))
    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=True)
        sess_rows = conn.execute(
            """
            SELECT
                ws.id,
                ws.workout_id,
                COALESCE(w.name, 'Unknown Workout') AS workout_name,
                ws.performed_at,
                ws.duration_ms,
                ws.bodyweight_kg
            FROM workout_sessions ws
            LEFT JOIN workouts w ON w.id = ws.workout_id
            ORDER BY ws.performed_at DESC
            LIMIT ?
            """,
            (sess_limit,),
        ).fetchall()

        if not sess_rows:
            return {"sessions": [], "count": 0}

        session_ids = [r["id"] for r in sess_rows]
        placeholders = ",".join("?" for _ in session_ids)

        set_rows = conn.execute(
            f"""
            SELECT
                session_id,
                workout_exercise_id,
                exercise_name,
                set_number,
                reps,
                weight_kg,
                is_warmup
            FROM workout_session_sets
            WHERE session_id IN ({placeholders})
            ORDER BY rowid ASC, set_number ASC
            """,
            session_ids,
        ).fetchall()

        note_rows = conn.execute(
            f"""
            SELECT session_id, exercise_name, note
            FROM workout_session_exercise_notes
            WHERE session_id IN ({placeholders})
            """,
            session_ids,
        ).fetchall()

        notes_by_sess_ex: dict[tuple[str, str], str] = {}
        for nr in note_rows:
            notes_by_sess_ex[(nr["session_id"], nr["exercise_name"])] = nr["note"]

        sets_by_sess: dict[str, list[sqlite3.Row]] = defaultdict(list)
        for sr in set_rows:
            sets_by_sess[sr["session_id"]].append(sr)

        sessions_out: list[dict[str, Any]] = []
        for s in sess_rows:
            sid = s["id"]
            ex_order: list[str] = []
            ex_sets: dict[str, list[dict[str, Any]]] = {}
            working_sets = 0
            warmup_sets = 0
            assisted_working_sets = 0
            total_working_reps = 0
            volume_kg = 0.0

            for sr in sets_by_sess.get(sid, []):
                ex_name = sr["exercise_name"]
                if ex_name not in ex_sets:
                    ex_order.append(ex_name)
                    ex_sets[ex_name] = []
                is_warmup = bool(sr["is_warmup"])
                w = float(sr["weight_kg"])
                reps = int(sr["reps"])
                assisted = w < 0
                if is_warmup:
                    warmup_sets += 1
                else:
                    working_sets += 1
                    total_working_reps += reps
                    if assisted:
                        assisted_working_sets += 1
                    elif w > 0 and reps > 0:
                        volume_kg += w * reps
                ex_sets[ex_name].append(
                    {
                        "setNumber": int(sr["set_number"]),
                        "reps": reps,
                        "weightKg": w,
                        "isWarmup": is_warmup,
                        "assisted": assisted,
                    }
                )

            exercises_out: list[dict[str, Any]] = []
            for ex_name in ex_order:
                slist = ex_sets[ex_name]
                work_s = [x for x in slist if not x["isWarmup"]]
                ex_vol = sum(x["weightKg"] * x["reps"] for x in work_s if x["weightKg"] > 0 and x["reps"] > 0)
                top_kg = max((x["weightKg"] for x in work_s), default=None)
                ex_entry: dict[str, Any] = {
                    "exerciseName": ex_name,
                    "workingSets": len(work_s),
                    "warmupSets": len(slist) - len(work_s),
                    "topWeightKg": top_kg,
                    "volumeKg": round(ex_vol, 2),
                    "sets": slist,
                }
                note = notes_by_sess_ex.get((sid, ex_name))
                if note:
                    ex_entry["note"] = note
                exercises_out.append(ex_entry)

            dur_ms = s["duration_ms"]
            sessions_out.append(
                {
                    "sessionId": sid,
                    "workoutId": s["workout_id"],
                    "workoutName": s["workout_name"],
                    "performedAt": s["performed_at"],
                    "performedAtIso": _ms_to_iso(s["performed_at"]),
                    "durationMs": dur_ms,
                    "durationMin": round(dur_ms / 60000.0, 1) if dur_ms is not None else None,
                    "bodyweightKg": s["bodyweight_kg"],
                    "workingSets": working_sets,
                    "warmupSets": warmup_sets,
                    "assistedWorkingSets": assisted_working_sets,
                    "totalWorkingReps": total_working_reps,
                    "volumeKg": round(volume_kg, 2),
                    "exercises": exercises_out,
                }
            )

        return {"sessions": sessions_out, "count": len(sessions_out)}
    except FileNotFoundError as e:
        return {"error": str(e)}
    except sqlite3.Error as e:
        return {"error": f"SQL error: {e}"}
    finally:
        if conn is not None:
            conn.close()


def exercise_history(
    exercise_name: str,
    days: int = 90,
    include_warmups: bool = False,
) -> dict[str, Any]:
    """Return recent set history for an exercise (fuzzy name match, working sets only by default)."""
    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=True)
        all_names = [
            r[0]
            for r in conn.execute(
                "SELECT DISTINCT exercise_name FROM workout_session_sets ORDER BY exercise_name ASC"
            ).fetchall()
        ]
        matched = _match_exercise_names(exercise_name, all_names)
        if not matched:
            return {
                "query": exercise_name,
                "days": days,
                "includeWarmups": include_warmups,
                "matchedExercises": [],
                "sessions": [],
                "availableExercises": all_names[:100],
            }

        placeholders = ",".join("?" for _ in matched)
        params: list[Any] = list(matched)
        where_clauses = [f"wss.exercise_name IN ({placeholders})"]
        if not include_warmups:
            where_clauses.append("wss.is_warmup = 0")
        if days > 0:
            cutoff_ms = int((time.time() - days * 86400) * 1000)
            where_clauses.append("ws.performed_at >= ?")
            params.append(cutoff_ms)

        params.append(DEFAULT_ROW_LIMIT + 1)
        rows = conn.execute(
            f"""
            SELECT
                ws.id AS session_id,
                ws.performed_at,
                ws.bodyweight_kg,
                COALESCE(w.name, 'Unknown Workout') AS workout_name,
                wss.exercise_name,
                wss.set_number,
                wss.reps,
                wss.weight_kg,
                wss.is_warmup
            FROM workout_session_sets wss
            JOIN workout_sessions ws ON ws.id = wss.session_id
            LEFT JOIN workouts w ON w.id = ws.workout_id
            WHERE {' AND '.join(where_clauses)}
            ORDER BY ws.performed_at DESC, wss.exercise_name ASC, wss.set_number ASC
            LIMIT ?
            """,
            params,
        ).fetchall()

        truncated = len(rows) > DEFAULT_ROW_LIMIT
        rows = rows[:DEFAULT_ROW_LIMIT]

        sess_ids = sorted({r["session_id"] for r in rows})
        notes_map: dict[tuple[str, str], str] = {}
        if sess_ids:
            s_ph = ",".join("?" for _ in sess_ids)
            e_ph = ",".join("?" for _ in matched)
            note_rows = conn.execute(
                f"""
                SELECT session_id, exercise_name, note
                FROM workout_session_exercise_notes
                WHERE session_id IN ({s_ph}) AND exercise_name IN ({e_ph})
                """,
                [*sess_ids, *matched],
            ).fetchall()
            for nr in note_rows:
                notes_map[(nr["session_id"], nr["exercise_name"])] = nr["note"]

        grouped: dict[tuple[str, str], dict[str, Any]] = {}
        order: list[tuple[str, str]] = []
        for r in rows:
            key = (r["session_id"], r["exercise_name"])
            if key not in grouped:
                order.append(key)
                entry: dict[str, Any] = {
                    "sessionId": r["session_id"],
                    "exerciseName": r["exercise_name"],
                    "workoutName": r["workout_name"],
                    "performedAt": r["performed_at"],
                    "performedAtIso": _ms_to_iso(r["performed_at"]),
                    "bodyweightKg": r["bodyweight_kg"],
                    "sets": [],
                }
                note = notes_map.get(key)
                if note:
                    entry["note"] = note
                grouped[key] = entry

            is_warmup = bool(r["is_warmup"])
            w = float(r["weight_kg"])
            reps = int(r["reps"])
            grouped[key]["sets"].append(
                {
                    "setNumber": int(r["set_number"]),
                    "reps": reps,
                    "weightKg": w,
                    "isWarmup": is_warmup,
                    "assisted": w < 0,
                    "estimated1rmKg": None if is_warmup else _epley_1rm(w, reps),
                }
            )

        sessions = [grouped[k] for k in order]
        return {
            "query": exercise_name,
            "days": days,
            "includeWarmups": include_warmups,
            "matchedExercises": matched,
            "sessions": sessions,
            "sessionCount": len(sessions),
            "truncated": truncated,
        }
    except FileNotFoundError as e:
        return {"error": str(e)}
    except sqlite3.Error as e:
        return {"error": f"SQL error: {e}"}
    finally:
        if conn is not None:
            conn.close()


def personal_records(exercise_name: str | None = None) -> dict[str, Any]:
    """Return personal records (best weight, best Epley estimated 1RM, best volume set) for working sets."""
    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=True)
        matched: list[str] | None = None
        if exercise_name and exercise_name.strip():
            all_names = [
                r[0]
                for r in conn.execute(
                    "SELECT DISTINCT exercise_name FROM workout_session_sets ORDER BY exercise_name ASC"
                ).fetchall()
            ]
            matched = _match_exercise_names(exercise_name, all_names)
            if not matched:
                return {
                    "query": exercise_name,
                    "matchedExercises": [],
                    "records": [],
                    "availableExercises": all_names[:100],
                }

        where = ["wss.is_warmup = 0", "wss.reps > 0"]
        params: list[Any] = []
        if matched is not None:
            placeholders = ",".join("?" for _ in matched)
            where.append(f"wss.exercise_name IN ({placeholders})")
            params.extend(matched)

        rows = conn.execute(
            f"""
            SELECT
                wss.exercise_name,
                wss.weight_kg,
                wss.reps,
                ws.id AS session_id,
                ws.performed_at,
                COALESCE(w.name, 'Unknown Workout') AS workout_name
            FROM workout_session_sets wss
            JOIN workout_sessions ws ON ws.id = wss.session_id
            LEFT JOIN workouts w ON w.id = ws.workout_id
            WHERE {' AND '.join(where)}
            ORDER BY wss.exercise_name ASC, ws.performed_at DESC
            """,
            params,
        ).fetchall()

        per_ex: dict[str, dict[str, Any]] = {}
        for r in rows:
            ex = r["exercise_name"]
            w = float(r["weight_kg"])
            reps = int(r["reps"])
            ts = int(r["performed_at"])
            sid = r["session_id"]
            wname = r["workout_name"]

            rec = per_ex.get(ex)
            if rec is None:
                rec = {
                    "exerciseName": ex,
                    "totalWorkingSets": 0,
                    "lastPerformedAt": ts,
                    "lastPerformedAtIso": _ms_to_iso(ts),
                    "_bestWeightKey": None,
                    "bestWeight": None,
                    "_best1rmKey": None,
                    "bestEstimated1rm": None,
                    "_bestVolKey": None,
                    "bestVolumeSet": None,
                }
                per_ex[ex] = rec

            rec["totalWorkingSets"] += 1
            if ts > rec["lastPerformedAt"]:
                rec["lastPerformedAt"] = ts
                rec["lastPerformedAtIso"] = _ms_to_iso(ts)

            w_key = (w, reps, ts)
            if rec["_bestWeightKey"] is None or w_key > rec["_bestWeightKey"]:
                rec["_bestWeightKey"] = w_key
                rec["bestWeight"] = {
                    "weightKg": w,
                    "reps": reps,
                    "assisted": w < 0,
                    "performedAtIso": _ms_to_iso(ts),
                    "sessionId": sid,
                    "workoutName": wname,
                }

            est = _epley_1rm(w, reps)
            if est is not None:
                e_key = (est, w, reps, ts)
                if rec["_best1rmKey"] is None or e_key > rec["_best1rmKey"]:
                    rec["_best1rmKey"] = e_key
                    rec["bestEstimated1rm"] = {
                        "estimated1rmKg": est,
                        "weightKg": w,
                        "reps": reps,
                        "performedAtIso": _ms_to_iso(ts),
                        "sessionId": sid,
                        "workoutName": wname,
                    }

            if w > 0:
                vol = round(w * reps, 2)
                v_key = (vol, w, reps, ts)
                if rec["_bestVolKey"] is None or v_key > rec["_bestVolKey"]:
                    rec["_bestVolKey"] = v_key
                    rec["bestVolumeSet"] = {
                        "volumeKg": vol,
                        "weightKg": w,
                        "reps": reps,
                        "performedAtIso": _ms_to_iso(ts),
                        "sessionId": sid,
                        "workoutName": wname,
                    }

        records: list[dict[str, Any]] = []
        for ex in sorted(per_ex.keys())[:DEFAULT_ROW_LIMIT]:
            rec = per_ex[ex]
            records.append(
                {
                    "exerciseName": rec["exerciseName"],
                    "totalWorkingSets": rec["totalWorkingSets"],
                    "lastPerformedAtIso": rec["lastPerformedAtIso"],
                    "bestWeight": rec["bestWeight"],
                    "bestEstimated1rm": rec["bestEstimated1rm"],
                    "bestVolumeSet": rec["bestVolumeSet"],
                }
            )

        out: dict[str, Any] = {"records": records, "count": len(records)}
        if exercise_name is not None:
            out["query"] = exercise_name
            out["matchedExercises"] = matched or []
        return out
    except FileNotFoundError as e:
        return {"error": str(e)}
    except sqlite3.Error as e:
        return {"error": f"SQL error: {e}"}
    finally:
        if conn is not None:
            conn.close()


def weekly_summary(weeks: int = 8) -> dict[str, Any]:
    """Return weekly totals (sessions, working sets, volume in kg) for the past N ISO weeks (UTC)."""
    num_weeks = max(1, min(int(weeks), 104))
    now_utc = datetime.datetime.now(datetime.timezone.utc)
    today = now_utc.date()
    current_monday = today - datetime.timedelta(days=today.weekday())
    oldest_monday = current_monday - datetime.timedelta(weeks=num_weeks - 1)
    start_dt = datetime.datetime(
        oldest_monday.year, oldest_monday.month, oldest_monday.day, tzinfo=datetime.timezone.utc
    )
    start_ms = int(start_dt.timestamp() * 1000)

    buckets: dict[datetime.date, dict[str, Any]] = {}
    week_dates: list[datetime.date] = []
    for i in range(num_weeks):
        wk_start = current_monday - datetime.timedelta(weeks=i)
        iso_year, iso_wk, _ = wk_start.isocalendar()
        week_dates.append(wk_start)
        buckets[wk_start] = {
            "isoWeek": f"{iso_year}-W{iso_wk:02d}",
            "weekStart": wk_start.isoformat(),
            "sessions": 0,
            "workingSets": 0,
            "warmupSets": 0,
            "assistedWorkingSets": 0,
            "totalWorkingReps": 0,
            "volumeKg": 0.0,
            "totalDurationMs": 0,
            "_bwValues": [],
            "workouts": defaultdict(int),
        }

    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=True)
        sess_rows = conn.execute(
            """
            SELECT
                ws.id,
                ws.performed_at,
                ws.duration_ms,
                ws.bodyweight_kg,
                COALESCE(w.name, 'Unknown Workout') AS workout_name
            FROM workout_sessions ws
            LEFT JOIN workouts w ON w.id = ws.workout_id
            WHERE ws.performed_at >= ?
            ORDER BY ws.performed_at DESC
            """,
            (start_ms,),
        ).fetchall()

        sess_to_week: dict[str, datetime.date] = {}
        for s in sess_rows:
            dt = datetime.datetime.fromtimestamp(float(s["performed_at"]) / 1000.0, tz=datetime.timezone.utc)
            d = dt.date()
            wk_start = d - datetime.timedelta(days=d.weekday())
            if wk_start not in buckets:
                continue
            b = buckets[wk_start]
            b["sessions"] += 1
            b["workouts"][s["workout_name"]] += 1
            if s["duration_ms"] is not None:
                b["totalDurationMs"] += int(s["duration_ms"])
            if s["bodyweight_kg"] is not None:
                b["_bwValues"].append(float(s["bodyweight_kg"]))
            sess_to_week[s["id"]] = wk_start

        if sess_to_week:
            sess_ids = list(sess_to_week.keys())
            # Chunk IN-clause to stay well below SQLite's parameter limit
            for offset in range(0, len(sess_ids), 400):
                chunk = sess_ids[offset : offset + 400]
                ph = ",".join("?" for _ in chunk)
                set_rows = conn.execute(
                    f"""
                    SELECT session_id, reps, weight_kg, is_warmup
                    FROM workout_session_sets
                    WHERE session_id IN ({ph})
                    """,
                    chunk,
                ).fetchall()
                for sr in set_rows:
                    wk_start = sess_to_week[sr["session_id"]]
                    b = buckets[wk_start]
                    if sr["is_warmup"]:
                        b["warmupSets"] += 1
                        continue
                    b["workingSets"] += 1
                    reps = int(sr["reps"])
                    w = float(sr["weight_kg"])
                    b["totalWorkingReps"] += reps
                    if w < 0:
                        b["assistedWorkingSets"] += 1
                    elif w > 0 and reps > 0:
                        b["volumeKg"] += w * reps

        weeks_out: list[dict[str, Any]] = []
        tot_sessions = 0
        tot_working_sets = 0
        tot_volume = 0.0

        for wk_start in week_dates:
            b = buckets[wk_start]
            vol = round(b["volumeKg"], 2)
            bw_vals = b["_bwValues"]
            avg_bw = round(sum(bw_vals) / len(bw_vals), 2) if bw_vals else None
            tot_sessions += b["sessions"]
            tot_working_sets += b["workingSets"]
            tot_volume += b["volumeKg"]
            weeks_out.append(
                {
                    "isoWeek": b["isoWeek"],
                    "weekStart": b["weekStart"],
                    "sessions": b["sessions"],
                    "workingSets": b["workingSets"],
                    "warmupSets": b["warmupSets"],
                    "assistedWorkingSets": b["assistedWorkingSets"],
                    "totalWorkingReps": b["totalWorkingReps"],
                    "volumeKg": vol,
                    "totalDurationMin": round(b["totalDurationMs"] / 60000.0, 1),
                    "avgBodyweightKg": avg_bw,
                    "workouts": dict(b["workouts"]),
                }
            )

        return {
            "weeksRequested": num_weeks,
            "weeks": weeks_out,
            "totals": {
                "sessions": tot_sessions,
                "workingSets": tot_working_sets,
                "volumeKg": round(tot_volume, 2),
            },
        }
    except FileNotFoundError as e:
        return {"error": str(e)}
    except sqlite3.Error as e:
        return {"error": f"SQL error: {e}"}
    finally:
        if conn is not None:
            conn.close()


def _build_mcp_server():
    from mcp.server.fastmcp import FastMCP

    server = FastMCP(
        "apex",
        instructions=(
            "Read-only access to Ayush's Apex fitness workout database snapshots. "
            "Call apex_status first to check snapshot freshness, and apex_schema for table/unit details "
            "(all weights are in kg; negative weights are assisted; is_warmup=1 marks warm-up sets)."
        ),
    )

    server.tool()(apex_status)
    server.tool()(apex_schema)
    server.tool()(apex_query)
    server.tool()(recent_sessions)
    server.tool()(exercise_history)
    server.tool()(personal_records)
    server.tool()(weekly_summary)
    return server


if __name__ == "__main__":
    _build_mcp_server().run(transport="stdio")
