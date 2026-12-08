#!/usr/bin/env -S uv run --quiet --script
# /// script
# requires-python = ">=3.11"
# dependencies = [
#   "mcp>=1.2.0,<2",
# ]
# ///
"""MCP server for reading and writing Ayush's Apex fitness database.

Reads from ~/.local/share/apex/apex.db (override with APEX_DATA_DIR or APEX_DB_PATH)
using read-only SQLite connections with PRAGMA query_only=ON, a strict SELECT/READ/FUNCTION
authorizer, a row limit, and a progress-handler timeout.

Writes enqueue validated, idempotent operations into ~/.local/share/apex/ops.db (shared with
pc-api.service). The Apex phone app pulls and applies ops on its next sync, stamps agent
provenance, records lossless before/after undo snapshots, acknowledges per-op results, and
uploads the updated snapshot.
"""

from __future__ import annotations

import datetime
import json
import os
import re
import sqlite3
import sys
import time
import urllib.parse
from collections import defaultdict
from typing import Any

_SERVER_DIR = os.path.dirname(os.path.abspath(__file__))
if _SERVER_DIR not in sys.path:
    sys.path.insert(0, _SERVER_DIR)

import apex_ops  # noqa: E402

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
            "active_workout_session.updated_at, agent_modified_at, agent_change_log.created_at) are UTC "
            "Unix epoch milliseconds (JS Date.now()). workout_sessions.duration_ms is session duration in ms (nullable)."
        ),
        "provenance": (
            "workouts, workout_exercises, workout_sessions, workout_session_sets, and "
            "workout_session_exercise_notes carry provenance columns: "
            "source ('user' | 'agent', default 'user'), agent_name (nullable text), and "
            "agent_modified_at (nullable epoch ms). Editing a user-made row as an agent preserves "
            "source='user' and stamps agent_name + agent_modified_at."
        ),
    },
    "relationships": [
        "workouts (1) -> workout_exercises (many) via workout_exercises.workout_id = workouts.id.",
        "workouts (1) -> workout_sessions (many) via workout_sessions.workout_id = workouts.id.",
        "workout_sessions (1) -> workout_session_sets (many) via workout_session_sets.session_id = workout_sessions.id.",
        "workout_sessions (1) -> workout_session_exercise_notes (many) via workout_session_exercise_notes.session_id = workout_sessions.id.",
        (
            "IMPORTANT: User template edits in the app recreate workout_exercises rows with new IDs, "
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
        (
            "agent_change_log records every applied agent op with lossless before_json/after_json snapshots "
            "so Ayush or an agent can undo any single change or batch."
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
        "agent_applied_ops": (
            "Phone-side idempotency ledger of processed PC -> phone op_ids with status, error, and applied_at."
        ),
        "agent_change_log": (
            "Phone-side undoable history of applied agent changes with before_json/after_json snapshots, "
            "optional batch_id, and undone_at timestamp."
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


_OPS_STORE_CACHE: dict[str, apex_ops.ApexOpsStore] = {}


def _ops_store() -> apex_ops.ApexOpsStore:
    data_dir = os.path.dirname(_db_path())
    store = _OPS_STORE_CACHE.get(data_dir)
    if store is None:
        store = apex_ops.ApexOpsStore(data_dir=data_dir)
        if len(_OPS_STORE_CACHE) >= 16:
            _OPS_STORE_CACHE.clear()
        _OPS_STORE_CACHE[data_dir] = store
    return store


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
    conn.execute("PRAGMA temp_store = MEMORY")
    conn.execute("PRAGMA cache_size = -8000")
    conn.execute("PRAGMA mmap_size = 67108864")
    deadline = time.monotonic() + timeout_sec
    conn.set_progress_handler(lambda: 1 if time.monotonic() > deadline else 0, 10_000)
    if apply_authorizer:
        conn.set_authorizer(_ro_authorizer)
    return conn


def _table_columns(conn: sqlite3.Connection, table: str) -> set[str]:
    if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", table):
        return set()
    try:
        rows = conn.execute(f'PRAGMA table_info("{table}")').fetchall()
        return {str(r["name"]) for r in rows}
    except sqlite3.Error:
        return set()


def _match_exercise_names(query: str, available: list[str]) -> list[str]:
    return apex_ops.match_exercise_names(query, available)


def _provenance_dict(row: sqlite3.Row) -> dict[str, Any]:
    keys = row.keys()
    source = row["source"] if "source" in keys and row["source"] else "user"
    agent_name = row["agent_name"] if "agent_name" in keys else None
    agent_mod_at = row["agent_modified_at"] if "agent_modified_at" in keys else None
    out: dict[str, Any] = {"source": source}
    if agent_name is not None:
        out["agentName"] = agent_name
    if agent_mod_at is not None:
        out["agentModifiedAt"] = agent_mod_at
        out["agentModifiedAtIso"] = _ms_to_iso(agent_mod_at)
    return out


def _enqueue_write(
    op_type: str,
    payload: dict[str, Any],
    *,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    try:
        op = _ops_store().enqueue(
            op_type,
            payload,
            agent_name=agent_name,
            op_id=op_id,
            batch_id=batch_id,
            reason=reason,
            strict_exercise_match=strict_exercise_match,
        )
        res: dict[str, Any] = {
            "ok": True,
            "opId": op["opId"],
            "type": op["type"],
            "status": op["status"],
            "agentName": op["agentName"],
            "batchId": op["batchId"],
            "deduplicated": op.get("deduplicated", False),
            "payload": op["payload"],
            "warnings": op.get("warnings", []),
            "note": "Queued for phone sync. Will be applied on the phone's next Apex sync.",
        }
        if "createdEntityId" in op:
            res["createdEntityId"] = op["createdEntityId"]
        return res
    except ValueError as e:
        return {"ok": False, "error": str(e)}
    except sqlite3.Error as e:
        return {"ok": False, "error": f"Ops queue database error: {e}"}


# ---------------------------------------------------------------- Read Tools


def apex_status() -> dict[str, Any]:
    """Return last Apex DB sync time, snapshot age, metadata, basic DB counts, and pending write ops counts."""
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

    ops_counts = _ops_store().counts()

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
        "pendingOpsCount": ops_counts["pending"],
        "opsCounts": ops_counts,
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
    """Return Apex SQLite tables, columns, and semantic notes (units, assisted weights, warm-ups, provenance)."""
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


def list_templates(include_archived: bool = False) -> dict[str, Any]:
    """List workout templates and their exercises (with provenance metadata) from the latest synced snapshot."""
    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=False)
        w_cols = _table_columns(conn, "workouts")
        ex_cols = _table_columns(conn, "workout_exercises")
        w_prov = ", source, agent_name, agent_modified_at" if "source" in w_cols else ""
        ex_prov = ", source, agent_name, agent_modified_at" if "source" in ex_cols else ""

        where = "WHERE id != ?" if include_archived else "WHERE archived_at IS NULL AND id != ?"
        w_rows = conn.execute(
            f"""
            SELECT id, name, template_order, created_at, weeks_completed, archived_at{w_prov}
            FROM workouts
            {where}
            ORDER BY (archived_at IS NOT NULL) ASC, template_order ASC, created_at DESC
            """,
            (apex_ops.QUICK_WORKOUT_ID,),
        ).fetchall()

        ex_rows = conn.execute(
            f"""
            SELECT id, workout_id, name, sets, reps, rest_seconds, start_weight_kg,
                   overload_increment_kg, sort_order, superset_with_exercise_id{ex_prov}
            FROM workout_exercises
            ORDER BY sort_order ASC
            """
        ).fetchall()

        ex_by_w: dict[str, list[dict[str, Any]]] = defaultdict(list)
        for er in ex_rows:
            ex_by_w[er["workout_id"]].append(
                {
                    "exerciseId": er["id"],
                    "name": er["name"],
                    "sets": int(er["sets"]),
                    "reps": int(er["reps"]),
                    "restSeconds": int(er["rest_seconds"]),
                    "startWeightKg": float(er["start_weight_kg"]),
                    "overloadIncrementKg": float(er["overload_increment_kg"]),
                    "sortOrder": int(er["sort_order"]),
                    "supersetWithExerciseId": er["superset_with_exercise_id"],
                    **_provenance_dict(er),
                }
            )

        templates = []
        for wr in w_rows:
            templates.append(
                {
                    "workoutId": wr["id"],
                    "name": wr["name"],
                    "templateOrder": int(wr["template_order"]),
                    "createdAt": wr["created_at"],
                    "createdAtIso": _ms_to_iso(wr["created_at"]),
                    "weeksCompleted": int(wr["weeks_completed"]),
                    "archivedAt": wr["archived_at"],
                    "archivedAtIso": _ms_to_iso(wr["archived_at"]),
                    **_provenance_dict(wr),
                    "exercises": ex_by_w.get(wr["id"], []),
                }
            )
        return {"templates": templates, "count": len(templates)}
    except FileNotFoundError as e:
        return {"error": str(e)}
    except sqlite3.Error as e:
        return {"error": f"SQL error: {e}"}
    finally:
        if conn is not None:
            conn.close()


def recent_sessions(limit: int = 10) -> dict[str, Any]:
    """Return the most recent workout sessions with exercise summaries, sets, notes, and provenance."""
    sess_limit = max(1, min(int(limit), 100))
    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=False)
        ws_cols = _table_columns(conn, "workout_sessions")
        set_cols = _table_columns(conn, "workout_session_sets")
        ws_prov = ", ws.source, ws.agent_name, ws.agent_modified_at" if "source" in ws_cols else ""
        set_prov = ", source, agent_name, agent_modified_at" if "source" in set_cols else ""

        sess_rows = conn.execute(
            f"""
            SELECT
                ws.id,
                ws.workout_id,
                COALESCE(w.name, 'Unknown Workout') AS workout_name,
                ws.performed_at,
                ws.duration_ms,
                ws.bodyweight_kg
                {ws_prov}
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
                id,
                session_id,
                workout_exercise_id,
                exercise_name,
                set_number,
                reps,
                weight_kg,
                is_warmup
                {set_prov}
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
                        "setId": sr["id"],
                        "setNumber": int(sr["set_number"]),
                        "reps": reps,
                        "weightKg": w,
                        "isWarmup": is_warmup,
                        "assisted": assisted,
                        **_provenance_dict(sr),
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
                    **_provenance_dict(s),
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
            WITH working AS (
                SELECT
                    wss.exercise_name,
                    CAST(wss.weight_kg AS REAL) AS weight_kg,
                    CAST(wss.reps AS INTEGER) AS reps,
                    ws.id AS session_id,
                    ws.performed_at,
                    COALESCE(w.name, 'Unknown Workout') AS workout_name,
                    CASE
                        WHEN wss.weight_kg > 0 THEN
                            CASE WHEN wss.reps = 1 THEN CAST(wss.weight_kg AS REAL)
                                 ELSE CAST(wss.weight_kg AS REAL) * (1.0 + CAST(wss.reps AS REAL) / 30.0)
                            END
                        ELSE NULL
                    END AS est_1rm,
                    CASE
                        WHEN wss.weight_kg > 0 THEN CAST(wss.weight_kg AS REAL) * wss.reps
                        ELSE NULL
                    END AS set_vol
                FROM workout_session_sets wss
                JOIN workout_sessions ws ON ws.id = wss.session_id
                LEFT JOIN workouts w ON w.id = ws.workout_id
                WHERE {' AND '.join(where)}
            ),
            ranked AS (
                SELECT
                    exercise_name,
                    weight_kg,
                    reps,
                    session_id,
                    performed_at,
                    workout_name,
                    est_1rm,
                    set_vol,
                    COUNT(*) OVER (PARTITION BY exercise_name) AS total_working_sets,
                    MAX(performed_at) OVER (PARTITION BY exercise_name) AS last_performed_at,
                    ROW_NUMBER() OVER (
                        PARTITION BY exercise_name
                        ORDER BY weight_kg DESC, reps DESC, performed_at DESC
                    ) AS rn_w,
                    ROW_NUMBER() OVER (
                        PARTITION BY exercise_name
                        ORDER BY (est_1rm IS NULL) ASC, est_1rm DESC, weight_kg DESC, reps DESC, performed_at DESC
                    ) AS rn_e1rm,
                    ROW_NUMBER() OVER (
                        PARTITION BY exercise_name
                        ORDER BY (set_vol IS NULL) ASC, set_vol DESC, weight_kg DESC, reps DESC, performed_at DESC
                    ) AS rn_vol
                FROM working
            )
            SELECT
                exercise_name,
                weight_kg,
                reps,
                session_id,
                performed_at,
                workout_name,
                est_1rm,
                set_vol,
                total_working_sets,
                last_performed_at,
                rn_w,
                rn_e1rm,
                rn_vol
            FROM ranked
            WHERE rn_w = 1 OR (est_1rm IS NOT NULL AND rn_e1rm = 1) OR (set_vol IS NOT NULL AND rn_vol = 1)
            ORDER BY exercise_name ASC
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
                last_ts = int(r["last_performed_at"])
                rec = {
                    "exerciseName": ex,
                    "totalWorkingSets": int(r["total_working_sets"]),
                    "lastPerformedAtIso": _ms_to_iso(last_ts),
                    "bestWeight": None,
                    "bestEstimated1rm": None,
                    "bestVolumeSet": None,
                }
                per_ex[ex] = rec

            if r["rn_w"] == 1:
                rec["bestWeight"] = {
                    "weightKg": w,
                    "reps": reps,
                    "assisted": w < 0,
                    "performedAtIso": _ms_to_iso(ts),
                    "sessionId": sid,
                    "workoutName": wname,
                }

            if r["est_1rm"] is not None and r["rn_e1rm"] == 1:
                est = _epley_1rm(w, reps)
                if est is not None:
                    rec["bestEstimated1rm"] = {
                        "estimated1rmKg": est,
                        "weightKg": w,
                        "reps": reps,
                        "performedAtIso": _ms_to_iso(ts),
                        "sessionId": sid,
                        "workoutName": wname,
                    }

            if r["set_vol"] is not None and r["rn_vol"] == 1:
                rec["bestVolumeSet"] = {
                    "volumeKg": round(w * reps, 2),
                    "weightKg": w,
                    "reps": reps,
                    "performedAtIso": _ms_to_iso(ts),
                    "sessionId": sid,
                    "workoutName": wname,
                }

        records: list[dict[str, Any]] = [per_ex[ex] for ex in sorted(per_ex.keys())[:DEFAULT_ROW_LIMIT]]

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


def list_agent_changes(limit: int = 50, include_undone: bool = False) -> dict[str, Any]:
    """List recent applied agent changes from the phone's synced agent_change_log (for inspection or undo)."""
    lim = max(1, min(int(limit), 200))
    conn = None
    try:
        conn = _open_ro_db(apply_authorizer=True)
        has_table = conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='agent_change_log'"
        ).fetchone()
        if not has_table:
            return {"changes": [], "count": 0, "note": "No agent_change_log table in snapshot yet."}
        where = "" if include_undone else "WHERE undone_at IS NULL"
        rows = conn.execute(
            f"""
            SELECT id, op_id, batch_id, op_type, agent_name, entity_type, entity_id,
                   summary, created_at, undone_at
            FROM agent_change_log
            {where}
            ORDER BY created_at DESC, rowid DESC
            LIMIT ?
            """,
            (lim,),
        ).fetchall()
        changes = [
            {
                "changeId": r["id"],
                "opId": r["op_id"],
                "batchId": r["batch_id"],
                "opType": r["op_type"],
                "agentName": r["agent_name"],
                "entityType": r["entity_type"],
                "entityId": r["entity_id"],
                "summary": r["summary"],
                "createdAt": r["created_at"],
                "createdAtIso": _ms_to_iso(r["created_at"]),
                "undoneAt": r["undone_at"],
                "undoneAtIso": _ms_to_iso(r["undone_at"]),
            }
            for r in rows
        ]
        return {"changes": changes, "count": len(changes)}
    except FileNotFoundError as e:
        return {"error": str(e)}
    except sqlite3.Error as e:
        return {"error": f"SQL error: {e}"}
    finally:
        if conn is not None:
            conn.close()


# ---------------------------------------------------------------- Write Tools (Templates)


def create_template(
    name: str,
    exercises: list[dict[str, Any]],
    template_order: int | None = None,
    weeks_completed: int = 0,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue creation of a new workout template.

    Each exercise item in `exercises` requires:
      - name (str): exercise name (auto-canonicalized to existing casing when matched)
      - sets (int >= 1)
      - reps (int >= 1)
      - startWeightKg (float, kg; 0 = bodyweight, negative = assisted counterweight)
    Optional per-exercise fields: restSeconds (15-600, default 90), overloadIncrementKg (>0, default 2.5),
    supersetWithNext (bool, default false).
    """
    payload: dict[str, Any] = {
        "name": name,
        "exercises": exercises,
        "weeksCompleted": weeks_completed,
    }
    if template_order is not None:
        payload["templateOrder"] = template_order
    return _enqueue_write(
        "create_template",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def update_template(
    workout_id: str,
    name: str | None = None,
    template_order: int | None = None,
    weeks_completed: int | None = None,
    exercises: list[dict[str, Any]] | None = None,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue an update to a workout template's name, order, weeksCompleted, and/or full exercises list."""
    payload: dict[str, Any] = {"workoutId": workout_id}
    if name is not None:
        payload["name"] = name
    if template_order is not None:
        payload["templateOrder"] = template_order
    if weeks_completed is not None:
        payload["weeksCompleted"] = weeks_completed
    if exercises is not None:
        payload["exercises"] = exercises
    return _enqueue_write(
        "update_template",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def archive_template(
    workout_id: str,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue archiving a workout template (hides from active list; keeps session history)."""
    return _enqueue_write(
        "archive_template",
        {"workoutId": workout_id},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


def unarchive_template(
    workout_id: str,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue restoring an archived workout template back to the active templates list."""
    return _enqueue_write(
        "unarchive_template",
        {"workoutId": workout_id},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


def delete_template(
    workout_id: str,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue deleting a workout template (undoable via full phone-side change log snapshot)."""
    return _enqueue_write(
        "delete_template",
        {"workoutId": workout_id},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


def reorder_templates(
    workout_ids: list[str],
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue reordering active workout templates according to the given ordered list of workout_ids."""
    return _enqueue_write(
        "reorder_templates",
        {"workoutIds": workout_ids},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


# ---------------------------------------------------------------- Write Tools (Template Exercises)


def add_template_exercise(
    workout_id: str,
    name: str,
    sets: int,
    reps: int,
    start_weight_kg: float,
    overload_increment_kg: float = 2.5,
    rest_seconds: int = 90,
    insert_at: int | None = None,
    superset_with_exercise_id: str | None = None,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue adding an exercise to an existing workout template (weights in kg; negative = assisted)."""
    payload: dict[str, Any] = {
        "workoutId": workout_id,
        "name": name,
        "sets": sets,
        "reps": reps,
        "startWeightKg": start_weight_kg,
        "overloadIncrementKg": overload_increment_kg,
        "restSeconds": rest_seconds,
    }
    if insert_at is not None:
        payload["insertAt"] = insert_at
    if superset_with_exercise_id is not None:
        payload["supersetWithExerciseId"] = superset_with_exercise_id
    return _enqueue_write(
        "add_template_exercise",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def update_template_exercise(
    workout_id: str,
    exercise_id: str,
    name: str | None = None,
    sets: int | None = None,
    reps: int | None = None,
    start_weight_kg: float | None = None,
    overload_increment_kg: float | None = None,
    rest_seconds: int | None = None,
    superset_with_exercise_id: str | None = None,
    clear_superset: bool = False,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue updating one exercise inside a workout template in place (preserves ID and provenance)."""
    payload: dict[str, Any] = {"workoutId": workout_id, "exerciseId": exercise_id}
    if name is not None:
        payload["name"] = name
    if sets is not None:
        payload["sets"] = sets
    if reps is not None:
        payload["reps"] = reps
    if start_weight_kg is not None:
        payload["startWeightKg"] = start_weight_kg
    if overload_increment_kg is not None:
        payload["overloadIncrementKg"] = overload_increment_kg
    if rest_seconds is not None:
        payload["restSeconds"] = rest_seconds
    if clear_superset:
        payload["supersetWithExerciseId"] = None
    elif superset_with_exercise_id is not None:
        payload["supersetWithExerciseId"] = superset_with_exercise_id
    return _enqueue_write(
        "update_template_exercise",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def remove_template_exercise(
    workout_id: str,
    exercise_id: str,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue removing an exercise from a workout template (undoable)."""
    return _enqueue_write(
        "remove_template_exercise",
        {"workoutId": workout_id, "exerciseId": exercise_id},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


def reorder_template_exercises(
    workout_id: str,
    exercise_ids: list[str],
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue reordering the exercises inside a workout template."""
    return _enqueue_write(
        "reorder_template_exercises",
        {"workoutId": workout_id, "exerciseIds": exercise_ids},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


# ---------------------------------------------------------------- Write Tools (Sessions, Sets, Notes)


def log_session(
    sets: list[dict[str, Any]],
    workout_id: str | None = None,
    performed_at: int | str | None = None,
    duration_ms: int | None = None,
    bodyweight_kg: float | None = None,
    notes: list[dict[str, Any]] | None = None,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue logging a completed workout session with sets and optional per-exercise notes.

    - workout_id: template ID, or omit to log under Quick Workout ('workout_quick').
    - performed_at: UTC ISO-8601 string (e.g. '2026-12-02T14:30:00Z') or Unix epoch ms (defaults to now).
    - sets: list of { exerciseName, setNumber (1-based), reps (>=0), weightKg (kg; 0=bw, <0=assisted), isWarmup? (bool) }.
    - notes: optional list of { exerciseName, note }.
    """
    payload: dict[str, Any] = {"sets": sets}
    if workout_id is not None:
        payload["workoutId"] = workout_id
    if performed_at is not None:
        payload["performedAt"] = performed_at
    if duration_ms is not None:
        payload["durationMs"] = duration_ms
    if bodyweight_kg is not None:
        payload["bodyweightKg"] = bodyweight_kg
    if notes is not None:
        payload["notes"] = notes
    return _enqueue_write(
        "log_session",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def update_session(
    session_id: str,
    workout_id: str | None = None,
    performed_at: int | str | None = None,
    duration_ms: int | None = None,
    bodyweight_kg: float | None = None,
    clear_duration: bool = False,
    clear_bodyweight: bool = False,
    sets: list[dict[str, Any]] | None = None,
    notes: list[dict[str, Any]] | None = None,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue updating a logged session's metadata and/or replacing its sets or notes."""
    payload: dict[str, Any] = {"sessionId": session_id}
    if workout_id is not None:
        payload["workoutId"] = workout_id
    if performed_at is not None:
        payload["performedAt"] = performed_at
    if clear_duration:
        payload["durationMs"] = None
    elif duration_ms is not None:
        payload["durationMs"] = duration_ms
    if clear_bodyweight:
        payload["bodyweightKg"] = None
    elif bodyweight_kg is not None:
        payload["bodyweightKg"] = bodyweight_kg
    if sets is not None:
        payload["sets"] = sets
    if notes is not None:
        payload["notes"] = notes
    return _enqueue_write(
        "update_session",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def delete_session(
    session_id: str,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue deleting a logged workout session and its sets/notes (undoable)."""
    return _enqueue_write(
        "delete_session",
        {"sessionId": session_id},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


def add_session_set(
    session_id: str,
    exercise_name: str,
    reps: int,
    weight_kg: float,
    set_number: int | None = None,
    is_warmup: bool = False,
    workout_exercise_id: str | None = None,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue adding a single set to an existing workout session (weights in kg; negative = assisted)."""
    payload: dict[str, Any] = {
        "sessionId": session_id,
        "exerciseName": exercise_name,
        "reps": reps,
        "weightKg": weight_kg,
        "isWarmup": is_warmup,
    }
    if set_number is not None:
        payload["setNumber"] = set_number
    if workout_exercise_id is not None:
        payload["workoutExerciseId"] = workout_exercise_id
    return _enqueue_write(
        "add_session_set",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def update_session_set(
    set_id: str,
    exercise_name: str | None = None,
    set_number: int | None = None,
    reps: int | None = None,
    weight_kg: float | None = None,
    is_warmup: bool | None = None,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue editing an existing logged set by set_id (weights in kg; negative = assisted)."""
    payload: dict[str, Any] = {"setId": set_id}
    if exercise_name is not None:
        payload["exerciseName"] = exercise_name
    if set_number is not None:
        payload["setNumber"] = set_number
    if reps is not None:
        payload["reps"] = reps
    if weight_kg is not None:
        payload["weightKg"] = weight_kg
    if is_warmup is not None:
        payload["isWarmup"] = is_warmup
    return _enqueue_write(
        "update_session_set",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def delete_session_set(
    set_id: str,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue deleting a logged set by set_id (undoable)."""
    return _enqueue_write(
        "delete_session_set",
        {"setId": set_id},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


def upsert_session_note(
    session_id: str,
    exercise_name: str,
    note: str,
    workout_exercise_id: str | None = None,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
    strict_exercise_match: bool = False,
) -> dict[str, Any]:
    """Queue creating or updating a per-exercise note on a logged workout session."""
    payload: dict[str, Any] = {
        "sessionId": session_id,
        "exerciseName": exercise_name,
        "note": note,
    }
    if workout_exercise_id is not None:
        payload["workoutExerciseId"] = workout_exercise_id
    return _enqueue_write(
        "upsert_session_note",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
        strict_exercise_match=strict_exercise_match,
    )


def delete_session_note(
    note_id: str | None = None,
    session_id: str | None = None,
    exercise_name: str | None = None,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue deleting a per-exercise session note (by note_id, or by session_id + exercise_name)."""
    payload: dict[str, Any] = {}
    if note_id is not None:
        payload["noteId"] = note_id
    if session_id is not None:
        payload["sessionId"] = session_id
    if exercise_name is not None:
        payload["exerciseName"] = exercise_name
    return _enqueue_write(
        "delete_session_note",
        payload,
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


def update_setting(
    key: str,
    value: str,
    agent_name: str | None = None,
    batch_id: str | None = None,
    op_id: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Queue updating an Apex preference ('weight_unit': 'kg'|'lb', or 'theme_id': 'neon-noir'|'electric-ocean'|'laser-sunset')."""
    return _enqueue_write(
        "update_setting",
        {"key": key, "value": value},
        agent_name=agent_name,
        batch_id=batch_id,
        op_id=op_id,
        reason=reason,
    )


# ---------------------------------------------------------------- Ops Queue & Undo Tools


def undo_change(
    change_id: str | None = None,
    op_id: str | None = None,
    batch_id: str | None = None,
    agent_name: str | None = None,
    reason: str | None = None,
) -> dict[str, Any]:
    """Undo an agent change (single change_id/op_id or an entire batch_id).

    If op_id refers to an operation that is still pending in the queue (not yet synced to the phone),
    it is cancelled immediately on the PC. Otherwise, an `undo_change` op is queued so the phone
    restores the exact pre-change snapshot from `agent_change_log` on its next sync.
    """
    store = _ops_store()
    if op_id and not change_id and not batch_id:
        existing = store.get_op(op_id)
        if existing is not None and existing["status"] == "pending":
            ok, msg, cancelled = store.cancel_op(op_id)
            return {
                "ok": ok,
                "action": "cancelled_pending_op",
                "message": msg,
                "op": cancelled,
            }

    payload: dict[str, Any] = {}
    if change_id is not None:
        payload["changeId"] = change_id
    if op_id is not None:
        payload["opId"] = op_id
    if batch_id is not None:
        payload["batchId"] = batch_id
    return _enqueue_write(
        "undo_change",
        payload,
        agent_name=agent_name,
        reason=reason,
    )


def list_pending_ops(
    limit: int = 100,
    status: str = "pending",
    batch_id: str | None = None,
) -> dict[str, Any]:
    """List queued PC -> phone operations (status='pending' by default, or 'applied'|'error'|'cancelled'|'all')."""
    try:
        store = _ops_store()
        ops = store.list_ops(status=status, batch_id=batch_id, limit=limit)
        counts = store.counts()
        return {
            "ok": True,
            "status": status,
            "ops": ops,
            "count": len(ops),
            "counts": counts,
        }
    except ValueError as e:
        return {"ok": False, "error": str(e)}
    except sqlite3.Error as e:
        return {"ok": False, "error": f"Ops queue error: {e}"}


def cancel_pending_op(op_id: str) -> dict[str, Any]:
    """Cancel a pending PC -> phone op before the phone syncs and applies it."""
    ok, msg, op = _ops_store().cancel_op(op_id)
    return {"ok": ok, "message": msg, "op": op}


def op_status(op_id: str) -> dict[str, Any]:
    """Check the current status, error, and result of a queued/applied op by op_id."""
    op = _ops_store().get_op(op_id)
    if op is None:
        return {"ok": False, "error": f"Operation '{op_id}' not found."}
    return {"ok": True, "op": op}


def _build_mcp_server():
    from mcp.server.fastmcp import FastMCP

    server = FastMCP(
        "apex",
        instructions=(
            "Read & write access to Ayush's Apex fitness workout database. "
            "Call apex_status first to check snapshot freshness and pending ops, and apex_schema for "
            "table/unit/provenance details (all weights are in kg; negative weights are assisted; "
            "is_warmup=1 marks warm-up sets). Write tools enqueue validated, idempotent operations "
            "stamped with agent_name that the phone applies and logs with full undo snapshots on next sync."
        ),
    )

    # Read tools
    server.tool()(apex_status)
    server.tool()(apex_schema)
    server.tool()(apex_query)
    server.tool()(list_templates)
    server.tool()(recent_sessions)
    server.tool()(exercise_history)
    server.tool()(personal_records)
    server.tool()(weekly_summary)
    server.tool()(list_agent_changes)

    # Write tools: templates
    server.tool()(create_template)
    server.tool()(update_template)
    server.tool()(archive_template)
    server.tool()(unarchive_template)
    server.tool()(delete_template)
    server.tool()(reorder_templates)

    # Write tools: template exercises
    server.tool()(add_template_exercise)
    server.tool()(update_template_exercise)
    server.tool()(remove_template_exercise)
    server.tool()(reorder_template_exercises)

    # Write tools: sessions, sets, notes, settings
    server.tool()(log_session)
    server.tool()(update_session)
    server.tool()(delete_session)
    server.tool()(add_session_set)
    server.tool()(update_session_set)
    server.tool()(delete_session_set)
    server.tool()(upsert_session_note)
    server.tool()(delete_session_note)
    server.tool()(update_setting)

    # Queue & undo tools
    server.tool()(undo_change)
    server.tool()(list_pending_ops)
    server.tool()(cancel_pending_op)
    server.tool()(op_status)

    return server


if __name__ == "__main__":
    _build_mcp_server().run(transport="stdio")
