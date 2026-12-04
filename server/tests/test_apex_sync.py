"""Unit tests for Apex SQLite sync endpoints (/pc/api/apex/*) and apex_mcp read-only tools."""

import datetime
import gzip
import hashlib
import json
import os
import sqlite3
import stat
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import apex_mcp  # noqa: E402
import pcapi  # noqa: E402


def _build_apex_db_bytes(extra_session=None, include_all_tables=True, populate_sample=False):
    """Create a real SQLite database matching the Apex schema and return its raw bytes."""
    with tempfile.TemporaryDirectory() as d:
        db_path = os.path.join(d, "sample.db")
        conn = sqlite3.connect(db_path)
        conn.executescript(
            """
            PRAGMA foreign_keys = ON;

            CREATE TABLE app_settings (
              key TEXT PRIMARY KEY NOT NULL,
              value TEXT NOT NULL
            );

            CREATE TABLE workouts (
              id TEXT PRIMARY KEY NOT NULL,
              name TEXT NOT NULL,
              template_order INTEGER NOT NULL DEFAULT 1,
              created_at INTEGER NOT NULL,
              weeks_completed INTEGER NOT NULL DEFAULT 0,
              archived_at INTEGER
            );

            CREATE TABLE workout_exercises (
              id TEXT PRIMARY KEY NOT NULL,
              workout_id TEXT NOT NULL,
              name TEXT NOT NULL,
              sets INTEGER NOT NULL,
              reps INTEGER NOT NULL,
              rest_seconds INTEGER NOT NULL DEFAULT 90,
              start_weight_kg REAL NOT NULL,
              overload_increment_kg REAL NOT NULL,
              sort_order INTEGER NOT NULL,
              superset_with_exercise_id TEXT,
              FOREIGN KEY (workout_id) REFERENCES workouts(id) ON DELETE CASCADE
            );

            CREATE TABLE workout_sessions (
              id TEXT PRIMARY KEY NOT NULL,
              workout_id TEXT NOT NULL,
              performed_at INTEGER NOT NULL,
              duration_ms INTEGER,
              bodyweight_kg REAL,
              FOREIGN KEY (workout_id) REFERENCES workouts(id) ON DELETE CASCADE
            );
            """
        )
        if include_all_tables:
            conn.executescript(
                """
                CREATE TABLE workout_session_sets (
                  id TEXT PRIMARY KEY NOT NULL,
                  session_id TEXT NOT NULL,
                  workout_exercise_id TEXT NOT NULL,
                  exercise_name TEXT NOT NULL,
                  set_number INTEGER NOT NULL,
                  reps INTEGER NOT NULL,
                  weight_kg REAL NOT NULL,
                  is_warmup INTEGER NOT NULL DEFAULT 0,
                  FOREIGN KEY (session_id) REFERENCES workout_sessions(id) ON DELETE CASCADE
                );

                CREATE TABLE workout_session_exercise_notes (
                  id TEXT PRIMARY KEY NOT NULL,
                  session_id TEXT NOT NULL,
                  workout_exercise_id TEXT NOT NULL,
                  exercise_name TEXT NOT NULL,
                  note TEXT NOT NULL,
                  FOREIGN KEY (session_id) REFERENCES workout_sessions(id) ON DELETE CASCADE
                );

                CREATE TABLE active_workout_session (
                  id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1),
                  payload TEXT NOT NULL,
                  updated_at INTEGER NOT NULL
                );
                """
            )

        if populate_sample and include_all_tables:
            now_ms = int(time.time() * 1000)
            week_ago_ms = now_ms - 8 * 86400 * 1000
            old_ms = now_ms - 120 * 86400 * 1000

            conn.execute("INSERT INTO app_settings VALUES ('weight_unit', 'kg')")
            conn.execute(
                "INSERT INTO workouts VALUES ('w1', 'Push A', 1, ?, 3, NULL)",
                (old_ms,),
            )
            conn.execute(
                "INSERT INTO workouts VALUES ('w2', 'Pull A', 2, ?, 3, NULL)",
                (old_ms,),
            )
            conn.execute(
                "INSERT INTO workout_sessions VALUES ('s1', 'w1', ?, 3600000, 75.5)",
                (now_ms - 3600 * 1000,),
            )
            conn.execute(
                "INSERT INTO workout_sessions VALUES ('s2', 'w2', ?, 2700000, 75.0)",
                (week_ago_ms,),
            )
            conn.execute(
                "INSERT INTO workout_sessions VALUES ('s3', 'w1', ?, 3000000, 74.0)",
                (old_ms,),
            )
            # Push A recent session: warm-up + working sets for Incline Dumbbell Bench Press
            conn.executemany(
                "INSERT INTO workout_session_sets VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                [
                    ("set1", "s1", "ex1", "Incline Dumbbell Bench Press", 1, 10, 40.0, 1),
                    ("set2", "s1", "ex1", "Incline Dumbbell Bench Press", 2, 8, 60.0, 0),
                    ("set3", "s1", "ex1", "Incline Dumbbell Bench Press", 3, 5, 70.0, 0),
                    # Assisted pull-up (negative weight)
                    ("set4", "s2", "ex2", "Assisted Pull-Up", 1, 8, -20.0, 0),
                    ("set5", "s2", "ex2", "Assisted Pull-Up", 2, 8, -15.0, 0),
                    # Old Push A session (outside 90-day window)
                    ("set6", "s3", "ex1", "Incline Dumbbell Bench Press", 1, 10, 50.0, 0),
                ],
            )
            conn.execute(
                "INSERT INTO workout_session_exercise_notes VALUES ('n1', 's1', 'ex1', 'Incline Dumbbell Bench Press', 'Felt strong')"
            )

        if extra_session is not None and include_all_tables:
            now_ms = int(time.time() * 1000)
            conn.execute(
                "INSERT OR IGNORE INTO workouts VALUES ('w_extra', 'Extra', 1, ?, 0, NULL)",
                (now_ms,),
            )
            conn.execute(
                "INSERT INTO workout_sessions VALUES (?, 'w_extra', ?, 1800000, NULL)",
                (extra_session, now_ms),
            )

        conn.commit()
        conn.close()
        with open(db_path, "rb") as f:
            return f.read()


class ApexSyncEndpointTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

        self.local_tok_file = os.path.join(self.tmp.name, "local-token")
        self.api_tok_file = os.path.join(self.tmp.name, "api-token")
        self.apex_tok_file = os.path.join(self.tmp.name, "apex-sync-token")
        self.apex_data_dir = os.path.join(self.tmp.name, "apex-data")

        self.api_token = "main-api-token-" + "a" * 32
        with open(self.api_tok_file, "w", encoding="utf-8") as f:
            f.write(self.api_token + "\n")

        self.apex_sync = pcapi.ApexSync(data_dir=self.apex_data_dir)
        self.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        self.base = f"http://127.0.0.1:{self.srv.server_address[1]}"

        self.patches = [
            mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", self.local_tok_file),
            mock.patch.object(pcapi, "API_TOKEN_FILE", self.api_tok_file),
            mock.patch.object(pcapi, "APEX_SYNC_TOKEN_FILE", self.apex_tok_file),
            mock.patch.object(pcapi, "APEX_DATA_DIR", self.apex_data_dir),
            mock.patch.object(pcapi, "APEX_SYNC", self.apex_sync),
            mock.patch.object(pcapi, "ALLOWED_LOGINS", {"owner@example.com"}),
            mock.patch.dict(os.environ, {}, clear=False),
        ]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)
        os.environ.pop("PCAPI_API_TOKEN", None)

        self.apex_token = pcapi.apex_sync_token()

    def _req(self, method, path, data=None, headers=None):
        req = urllib.request.Request(
            f"{self.base}{path}",
            data=data,
            headers=headers or {},
            method=method,
        )
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            try:
                raw = e.read().decode("utf-8", errors="replace")
            finally:
                e.close()
            try:
                body = json.loads(raw)
            except ValueError:
                body = {"raw": raw}
            return e.code, body

    def test_token_auto_generated_with_mode_600(self):
        self.assertTrue(os.path.exists(self.apex_tok_file))
        self.assertGreaterEqual(len(self.apex_token), 32)
        mode = stat.S_IMODE(os.stat(self.apex_tok_file).st_mode)
        self.assertEqual(mode, 0o600)

    def test_good_upload_and_status(self):
        db_bytes = _build_apex_db_bytes(populate_sample=True)
        expected_sha = hashlib.sha256(db_bytes).hexdigest()

        # Status before upload
        code, st_empty = self._req(
            "GET",
            "/pc/api/apex/status",
            headers={"Authorization": f"Bearer {self.apex_token}"},
        )
        self.assertEqual(code, 200)
        self.assertIsNone(st_empty["receivedAt"])

        code, body = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=db_bytes,
            headers={
                "Authorization": f"Bearer {self.apex_token}",
                "Content-Type": "application/vnd.sqlite3",
                "X-Apex-Client-Time": "2026-11-30T13:00:00Z",
                "X-Apex-App-Version": "1.4.2",
            },
        )
        self.assertEqual(code, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["sizeBytes"], len(db_bytes))
        self.assertTrue(body["receivedAt"].endswith("Z"))

        # Verify symlink and snapshot
        link_path = os.path.join(self.apex_data_dir, "apex.db")
        self.assertTrue(os.path.islink(link_path))
        self.assertTrue(os.path.exists(link_path))
        snaps = [
            f
            for f in os.listdir(os.path.join(self.apex_data_dir, "snapshots"))
            if f.startswith("apex-") and f.endswith(".db")
        ]
        self.assertEqual(len(snaps), 1)

        # Verify status returns meta.json
        code, meta = self._req(
            "GET",
            "/pc/api/apex/status",
            headers={"Authorization": f"Bearer {self.apex_token}"},
        )
        self.assertEqual(code, 200)
        self.assertEqual(meta["receivedAt"], body["receivedAt"])
        self.assertEqual(meta["sizeBytes"], len(db_bytes))
        self.assertEqual(meta["clientTime"], "2026-11-30T13:00:00Z")
        self.assertEqual(meta["appVersion"], "1.4.2")
        self.assertEqual(meta["sha256"], expected_sha)

    def test_gzip_upload_and_cross_dedupe_with_raw(self):
        db_bytes = _build_apex_db_bytes(populate_sample=True)
        expected_sha = hashlib.sha256(db_bytes).hexdigest()
        gz_bytes = gzip.compress(db_bytes, compresslevel=6)
        self.assertLess(len(gz_bytes), len(db_bytes))

        code, body = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=gz_bytes,
            headers={
                "Authorization": f"Bearer {self.apex_token}",
                "Content-Type": "application/vnd.sqlite3",
                "Content-Encoding": "gzip",
                "X-Apex-Client-Time": "2026-12-04T10:00:00Z",
                "X-Apex-App-Version": "1.1.1",
            },
        )
        self.assertEqual(code, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["sizeBytes"], len(db_bytes))

        # Re-uploading raw identical DB should dedupe against the gzip-uploaded snapshot
        code2, body2 = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=db_bytes,
            headers={
                "Authorization": f"Bearer {self.apex_token}",
                "Content-Type": "application/vnd.sqlite3",
            },
        )
        self.assertEqual(code2, 200)
        self.assertTrue(body2["ok"])
        snaps = [
            f
            for f in os.listdir(os.path.join(self.apex_data_dir, "snapshots"))
            if f.startswith("apex-") and f.endswith(".db")
        ]
        self.assertEqual(len(snaps), 1)

        code_st, meta = self._req(
            "GET",
            "/pc/api/apex/status",
            headers={"Authorization": f"Bearer {self.apex_token}"},
        )
        self.assertEqual(code_st, 200)
        self.assertEqual(meta["sha256"], expected_sha)
        self.assertEqual(meta["sizeBytes"], len(db_bytes))

        # Corrupt gzip rejected with 400
        code_bad, bad_body = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=b"not gzip bytes at all",
            headers={
                "Authorization": f"Bearer {self.apex_token}",
                "Content-Type": "application/vnd.sqlite3",
                "Content-Encoding": "gzip",
            },
        )
        self.assertEqual(code_bad, 400)
        self.assertIn("gzip", bad_body["error"].lower())

        # Unsupported Content-Encoding rejected with 415
        code_enc, enc_body = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=db_bytes,
            headers={
                "Authorization": f"Bearer {self.apex_token}",
                "Content-Type": "application/vnd.sqlite3",
                "Content-Encoding": "br",
            },
        )
        self.assertEqual(code_enc, 415)
        self.assertIn("unsupported", enc_body["error"].lower())

    def test_bad_magic_rejected(self):
        code, body = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=b"not a sqlite database at all" * 10,
            headers={
                "Authorization": f"Bearer {self.apex_token}",
                "Content-Type": "application/vnd.sqlite3",
            },
        )
        self.assertEqual(code, 400)
        self.assertIn("error", body)
        self.assertFalse(os.path.exists(os.path.join(self.apex_data_dir, "apex.db")))
        snap_dir = os.path.join(self.apex_data_dir, "snapshots")
        if os.path.isdir(snap_dir):
            self.assertEqual(os.listdir(snap_dir), [])

    def test_corrupt_sqlite_and_missing_tables_rejected(self):
        # Valid magic, garbage body
        corrupt = b"SQLite format 3\x00" + os.urandom(4096)
        code, body = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=corrupt,
            headers={
                "Authorization": f"Bearer {self.apex_token}",
                "Content-Type": "application/vnd.sqlite3",
            },
        )
        self.assertEqual(code, 400)
        self.assertIn("error", body)

        # Valid SQLite DB but missing workout_session_sets
        incomplete = _build_apex_db_bytes(include_all_tables=False)
        code, body = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=incomplete,
            headers={
                "Authorization": f"Bearer {self.apex_token}",
                "Content-Type": "application/vnd.sqlite3",
            },
        )
        self.assertEqual(code, 400)
        self.assertIn("workout_session_sets", body["error"])

    def test_bad_token_and_missing_token_rejected(self):
        db_bytes = _build_apex_db_bytes()
        for hdrs in (
            {},
            {"Authorization": "Bearer wrong-token"},
            {"Authorization": "Basic dXNlcjpwYXNz"},
        ):
            code, body = self._req("POST", "/pc/api/apex/sync", data=db_bytes, headers=hdrs)
            self.assertEqual(code, 401)
            self.assertIn("error", body)
            code, body = self._req("GET", "/pc/api/apex/status", headers=hdrs)
            self.assertEqual(code, 401)
            self.assertIn("error", body)

    def test_main_api_token_rejected_and_apex_token_scoped(self):
        db_bytes = _build_apex_db_bytes()
        # Main api-token must NOT work on apex endpoints
        code, _ = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=db_bytes,
            headers={"Authorization": f"Bearer {self.api_token}"},
        )
        self.assertEqual(code, 401)
        code, _ = self._req(
            "GET",
            "/pc/api/apex/status",
            headers={"Authorization": f"Bearer {self.api_token}"},
        )
        self.assertEqual(code, 401)

        # Tailscale login alone must NOT bypass apex-token auth
        code, _ = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=db_bytes,
            headers={"Tailscale-User-Login": "owner@example.com"},
        )
        self.assertEqual(code, 401)

        # Apex token must NOT be accepted on other /pc/api/* endpoints
        for other_path in ("/pc/api/info", "/pc/api/whoami", "/pc/api/crash"):
            code, _ = self._req(
                "GET",
                other_path,
                headers={"Authorization": f"Bearer {self.apex_token}"},
            )
            self.assertEqual(code, 403, f"apex token unexpectedly allowed on {other_path}")

    def test_oversize_rejected_with_413(self):
        db_bytes = _build_apex_db_bytes()
        with mock.patch.object(pcapi, "APEX_MAX_UPLOAD_BYTES", len(db_bytes) - 1):
            code, body = self._req(
                "POST",
                "/pc/api/apex/sync",
                data=db_bytes,
                headers={
                    "Authorization": f"Bearer {self.apex_token}",
                    "Content-Type": "application/vnd.sqlite3",
                },
            )
        self.assertEqual(code, 413)
        self.assertIn("error", body)

    def test_dedupe_refreshes_received_at_without_duplicate_snapshot(self):
        db_bytes = _build_apex_db_bytes()
        hdrs = {
            "Authorization": f"Bearer {self.apex_token}",
            "Content-Type": "application/vnd.sqlite3",
            "X-Apex-Client-Time": "2026-11-30T13:00:00Z",
            "X-Apex-App-Version": "1.0.0",
        }
        code1, body1 = self._req("POST", "/pc/api/apex/sync", data=db_bytes, headers=hdrs)
        self.assertEqual(code1, 200)
        snaps_after_1 = os.listdir(os.path.join(self.apex_data_dir, "snapshots"))
        self.assertEqual(len(snaps_after_1), 1)

        time.sleep(0.02)
        hdrs2 = {**hdrs, "X-Apex-Client-Time": "2026-11-30T13:05:00Z"}
        code2, body2 = self._req("POST", "/pc/api/apex/sync", data=db_bytes, headers=hdrs2)
        self.assertEqual(code2, 200)
        self.assertNotEqual(body1["receivedAt"], body2["receivedAt"])
        snaps_after_2 = os.listdir(os.path.join(self.apex_data_dir, "snapshots"))
        self.assertEqual(snaps_after_2, snaps_after_1)

        code_st, meta = self._req(
            "GET",
            "/pc/api/apex/status",
            headers={"Authorization": f"Bearer {self.apex_token}"},
        )
        self.assertEqual(code_st, 200)
        self.assertEqual(meta["receivedAt"], body2["receivedAt"])
        self.assertEqual(meta["clientTime"], "2026-11-30T13:05:00Z")

    def test_keeps_only_newest_10_snapshots(self):
        hdrs = {
            "Authorization": f"Bearer {self.apex_token}",
            "Content-Type": "application/vnd.sqlite3",
        }
        for i in range(12):
            db_bytes = _build_apex_db_bytes(extra_session=f"sess_{i}")
            code, _ = self._req("POST", "/pc/api/apex/sync", data=db_bytes, headers=hdrs)
            self.assertEqual(code, 200)
            time.sleep(0.002)

        snaps = sorted(os.listdir(os.path.join(self.apex_data_dir, "snapshots")))
        self.assertEqual(len(snaps), 10)
        link_target = os.readlink(os.path.join(self.apex_data_dir, "apex.db"))
        self.assertEqual(link_target, os.path.join("snapshots", snaps[-1]))


class ApexMcpToolsTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

        self.db_bytes = _build_apex_db_bytes(populate_sample=True)
        self.snap_dir = os.path.join(self.tmp.name, "snapshots")
        os.makedirs(self.snap_dir, exist_ok=True)
        self.snap_path = os.path.join(self.snap_dir, "apex-20261130T120000_000000Z.db")
        with open(self.snap_path, "wb") as f:
            f.write(self.db_bytes)
        os.symlink(
            os.path.join("snapshots", os.path.basename(self.snap_path)),
            os.path.join(self.tmp.name, "apex.db"),
        )
        now_iso = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
        with open(os.path.join(self.tmp.name, "meta.json"), "w", encoding="utf-8") as f:
            json.dump(
                {
                    "receivedAt": now_iso,
                    "sizeBytes": len(self.db_bytes),
                    "clientTime": now_iso,
                    "appVersion": "1.4.2",
                    "sha256": hashlib.sha256(self.db_bytes).hexdigest(),
                },
                f,
            )

        self.p = mock.patch.dict(os.environ, {"APEX_DATA_DIR": self.tmp.name}, clear=False)
        self.p.start()
        self.addCleanup(self.p.stop)

    def test_status_and_schema(self):
        st = apex_mcp.apex_status()
        self.assertTrue(st["synced"])
        self.assertTrue(st["dbExists"])
        self.assertFalse(st["stale"])
        self.assertEqual(st["counts"]["sessions"], 3)
        self.assertEqual(st["counts"]["sets"], 6)

        sch = apex_mcp.apex_schema()
        self.assertTrue(sch["dbLoaded"])
        self.assertIn("workouts", sch["tables"])
        self.assertIn("workout_session_sets", sch["tables"])
        self.assertIn("kilograms", sch["units"]["weights"])
        self.assertIn("Negative weight_kg", sch["units"]["assistedWeights"])
        self.assertIn("is_warmup", sch["units"]["warmupFlag"])

    def test_query_readonly_enforcement_and_limit(self):
        res = apex_mcp.apex_query("SELECT id, name FROM workouts ORDER BY id", limit=1)
        self.assertEqual(res["rowCount"], 1)
        self.assertTrue(res["truncated"])
        self.assertEqual(res["rows"][0]["id"], "w1")

        for forbidden in (
            "INSERT INTO workouts VALUES ('x', 'Bad', 1, 0, 0, NULL)",
            "UPDATE workouts SET name = 'Hacked'",
            "DELETE FROM workouts",
            "DROP TABLE workouts",
            "PRAGMA query_only = OFF",
            "ATTACH DATABASE ':memory:' AS extra",
        ):
            err = apex_mcp.apex_query(forbidden)
            self.assertIn("error", err, f"expected error for {forbidden}")

    def test_recent_sessions_and_helpers(self):
        rec = apex_mcp.recent_sessions(limit=2)
        self.assertEqual(rec["count"], 2)
        latest = rec["sessions"][0]
        self.assertEqual(latest["sessionId"], "s1")
        self.assertEqual(latest["workingSets"], 2)
        self.assertEqual(latest["warmupSets"], 1)
        self.assertEqual(latest["volumeKg"], 60.0 * 8 + 70.0 * 5)
        self.assertEqual(latest["exercises"][0]["note"], "Felt strong")

        # Fuzzy exercise_history excludes warmups and old (>90d) sets by default
        hist = apex_mcp.exercise_history("incline bench", days=90)
        self.assertEqual(hist["matchedExercises"], ["Incline Dumbbell Bench Press"])
        self.assertEqual(hist["sessionCount"], 1)
        self.assertEqual(len(hist["sessions"][0]["sets"]), 2)

        hist_wu = apex_mcp.exercise_history("incline bench", days=90, include_warmups=True)
        self.assertEqual(len(hist_wu["sessions"][0]["sets"]), 3)

        # Personal records
        prs = apex_mcp.personal_records("incline bench")
        self.assertEqual(prs["count"], 1)
        pr = prs["records"][0]
        self.assertEqual(pr["bestWeight"]["weightKg"], 70.0)
        self.assertEqual(pr["bestVolumeSet"]["volumeKg"], 500.0)  # 50kg x 10 reps from s3
        self.assertEqual(pr["bestEstimated1rm"]["estimated1rmKg"], round(70.0 * (1 + 5 / 30.0), 2))

        # Assisted exercise PR: least assistance (-15 > -20), no Epley 1RM or positive volume
        pr_assisted = apex_mcp.personal_records("pull-up")
        self.assertEqual(pr_assisted["count"], 1)
        pa = pr_assisted["records"][0]
        self.assertEqual(pa["bestWeight"]["weightKg"], -15.0)
        self.assertTrue(pa["bestWeight"]["assisted"])
        self.assertIsNone(pa["bestEstimated1rm"])
        self.assertIsNone(pa["bestVolumeSet"])

        # Weekly summary
        ws = apex_mcp.weekly_summary(weeks=4)
        self.assertEqual(len(ws["weeks"]), 4)
        self.assertEqual(ws["totals"]["sessions"], 2)
        self.assertEqual(ws["totals"]["workingSets"], 4)
        self.assertEqual(ws["totals"]["volumeKg"], 60.0 * 8 + 70.0 * 5)


class ApexOpsEndpointTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

        self.local_tok_file = os.path.join(self.tmp.name, "local-token")
        self.api_tok_file = os.path.join(self.tmp.name, "api-token")
        self.apex_tok_file = os.path.join(self.tmp.name, "apex-sync-token")
        self.apex_data_dir = os.path.join(self.tmp.name, "apex-data")

        self.api_token = "main-api-token-" + "b" * 32
        with open(self.api_tok_file, "w", encoding="utf-8") as f:
            f.write(self.api_token + "\n")

        self.apex_sync = pcapi.ApexSync(data_dir=self.apex_data_dir)
        self.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        self.base = f"http://127.0.0.1:{self.srv.server_address[1]}"

        self.patches = [
            mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", self.local_tok_file),
            mock.patch.object(pcapi, "API_TOKEN_FILE", self.api_tok_file),
            mock.patch.object(pcapi, "APEX_SYNC_TOKEN_FILE", self.apex_tok_file),
            mock.patch.object(pcapi, "APEX_DATA_DIR", self.apex_data_dir),
            mock.patch.object(pcapi, "APEX_SYNC", self.apex_sync),
            mock.patch.object(pcapi, "ALLOWED_LOGINS", {"owner@example.com"}),
            mock.patch.dict(os.environ, {}, clear=False),
        ]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)
        os.environ.pop("PCAPI_API_TOKEN", None)

        self.apex_token = pcapi.apex_sync_token()
        self.auth_hdr = {"Authorization": f"Bearer {self.apex_token}"}

        # Seed a snapshot so validation has known templates/sessions
        db_bytes = _build_apex_db_bytes(populate_sample=True)
        code, _ = self._req(
            "POST",
            "/pc/api/apex/sync",
            data=db_bytes,
            headers={**self.auth_hdr, "Content-Type": "application/vnd.sqlite3"},
        )
        self.assertEqual(code, 200)

    def _req(self, method, path, data=None, headers=None):
        req = urllib.request.Request(
            f"{self.base}{path}",
            data=data,
            headers=headers or {},
            method=method,
        )
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            try:
                raw = e.read().decode("utf-8", errors="replace")
            finally:
                e.close()
            try:
                body = json.loads(raw)
            except ValueError:
                body = {"raw": raw}
            return e.code, body

    def test_ops_endpoints_require_apex_token(self):
        for method, path, body in (
            ("GET", "/pc/api/apex/ops", None),
            ("POST", "/pc/api/apex/ops", b"{}"),
            ("POST", "/pc/api/apex/ops/ack", b'{"acks":[]}'),
            ("POST", "/pc/api/apex/ops/cancel", b'{"opId":"x"}'),
        ):
            for hdrs in ({}, {"Authorization": f"Bearer {self.api_token}"}):
                code, _ = self._req(method, path, data=body, headers=hdrs)
                self.assertEqual(code, 401, f"{method} {path} should require apex token")

    def test_enqueue_list_ack_and_cancel_flow(self):
        # Enqueue two ops via POST /pc/api/apex/ops
        op1_body = json.dumps({
            "type": "archive_template",
            "agentName": "claude-test",
            "opId": "op_fixed_1",
            "payload": {"workoutId": "w1"},
        }).encode()
        code, res1 = self._req(
            "POST", "/pc/api/apex/ops", data=op1_body,
            headers={**self.auth_hdr, "Content-Type": "application/json"},
        )
        self.assertEqual(code, 200)
        self.assertTrue(res1["ok"])
        self.assertEqual(res1["op"]["opId"], "op_fixed_1")

        # Duplicate opId is idempotent
        code_dup, res_dup = self._req(
            "POST", "/pc/api/apex/ops", data=op1_body,
            headers={**self.auth_hdr, "Content-Type": "application/json"},
        )
        self.assertEqual(code_dup, 200)
        self.assertTrue(res_dup["op"]["deduplicated"])

        op2_body = json.dumps({
            "type": "archive_template",
            "agentName": "gemini-test",
            "opId": "op_fixed_2",
            "payload": {"workoutId": "w2"},
        }).encode()
        code, _ = self._req(
            "POST", "/pc/api/apex/ops", data=op2_body,
            headers={**self.auth_hdr, "Content-Type": "application/json"},
        )
        self.assertEqual(code, 200)

        # GET /pc/api/apex/ops returns FIFO order
        code, listed = self._req("GET", "/pc/api/apex/ops", headers=self.auth_hdr)
        self.assertEqual(code, 200)
        self.assertEqual(listed["pendingCount"], 2)
        self.assertEqual([o["opId"] for o in listed["ops"]], ["op_fixed_1", "op_fixed_2"])

        # Status reflects pending count
        code, st = self._req("GET", "/pc/api/apex/status", headers=self.auth_hdr)
        self.assertEqual(code, 200)
        self.assertEqual(st["pendingOpsCount"], 2)

        # Ack op1 as applied and op2 as error + unknown op
        ack_body = json.dumps({
            "acks": [
                {"opId": "op_fixed_1", "status": "applied", "result": {"changeId": "chg_1"}},
                {"opId": "op_fixed_2", "status": "error", "error": "Template already archived"},
                {"opId": "op_unknown", "status": "applied"},
            ]
        }).encode()
        code, ack_res = self._req(
            "POST", "/pc/api/apex/ops/ack", data=ack_body,
            headers={**self.auth_hdr, "Content-Type": "application/json"},
        )
        self.assertEqual(code, 200)
        self.assertEqual(ack_res["acked"], ["op_fixed_1", "op_fixed_2"])
        self.assertEqual(ack_res["unknown"], ["op_unknown"])
        self.assertEqual(ack_res["pendingCount"], 0)

        # Cancel on already-applied op fails cleanly
        code, cancel_res = self._req(
            "POST",
            "/pc/api/apex/ops/cancel",
            data=json.dumps({"opId": "op_fixed_1"}).encode(),
            headers={**self.auth_hdr, "Content-Type": "application/json"},
        )
        self.assertEqual(code, 400)
        self.assertFalse(cancel_res["ok"])


class ApexMcpWriteToolsTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

        self.db_bytes = _build_apex_db_bytes(populate_sample=True)
        self.snap_dir = os.path.join(self.tmp.name, "snapshots")
        os.makedirs(self.snap_dir, exist_ok=True)
        self.snap_path = os.path.join(self.snap_dir, "apex-20261130T120000_000000Z.db")
        with open(self.snap_path, "wb") as f:
            f.write(self.db_bytes)
        os.symlink(
            os.path.join("snapshots", os.path.basename(self.snap_path)),
            os.path.join(self.tmp.name, "apex.db"),
        )
        now_iso = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
        with open(os.path.join(self.tmp.name, "meta.json"), "w", encoding="utf-8") as f:
            json.dump(
                {
                    "receivedAt": now_iso,
                    "sizeBytes": len(self.db_bytes),
                    "clientTime": now_iso,
                    "appVersion": "1.4.2",
                    "sha256": hashlib.sha256(self.db_bytes).hexdigest(),
                },
                f,
            )

        self.p = mock.patch.dict(
            os.environ,
            {"APEX_DATA_DIR": self.tmp.name, "APEX_AGENT_NAME": "gemini-4-neon"},
            clear=False,
        )
        self.p.start()
        self.addCleanup(self.p.stop)

    def test_create_template_and_chained_ops_validation(self):
        # Canonicalizes exercise name case-insensitively and accepts negative assisted weight
        res = apex_mcp.create_template(
            name="Upper Power",
            exercises=[
                {"name": "incline dumbbell bench press", "sets": 4, "reps": 8, "startWeightKg": 60.0},
                {"name": "assisted pull-up", "sets": 3, "reps": 10, "startWeightKg": -15.0, "restSeconds": 120},
            ],
            batch_id="batch_upper",
        )
        self.assertTrue(res["ok"], res)
        self.assertEqual(res["agentName"], "gemini-4-neon")
        wid = res["createdEntityId"]
        self.assertTrue(wid.startswith("workout_"))
        self.assertEqual(res["payload"]["exercises"][0]["name"], "Incline Dumbbell Bench Press")
        self.assertEqual(res["payload"]["exercises"][1]["name"], "Assisted Pull-Up")
        self.assertEqual(res["payload"]["exercises"][1]["startWeightKg"], -15.0)

        # Chained op referencing the not-yet-synced created template succeeds
        add_ex = apex_mcp.add_template_exercise(
            workout_id=wid,
            name="Lateral Raise",
            sets=3,
            reps=15,
            start_weight_kg=10.0,
            batch_id="batch_upper",
            agent_name="claude-opus",
        )
        self.assertTrue(add_ex["ok"], add_ex)
        self.assertEqual(add_ex["agentName"], "claude-opus")

        # Chained session referencing newly created template succeeds
        sess = apex_mcp.log_session(
            workout_id=wid,
            performed_at="2026-12-02T10:00:00Z",
            duration_ms=3200000,
            bodyweight_kg=75.2,
            sets=[
                {"exerciseName": "incline dumbbell bench press", "setNumber": 1, "reps": 8, "weightKg": 40.0, "isWarmup": True},
                {"exerciseName": "incline dumbbell bench press", "setNumber": 2, "reps": 8, "weightKg": 62.5, "isWarmup": False},
                {"exerciseName": "assisted pull-up", "setNumber": 1, "reps": 10, "weightKg": -12.5},
            ],
            notes=[{"exerciseName": "incline dumbbell bench press", "note": "Strong bar speed"}],
            batch_id="batch_upper",
        )
        self.assertTrue(sess["ok"], sess)
        self.assertEqual(sess["payload"]["sets"][0]["exerciseName"], "Incline Dumbbell Bench Press")
        self.assertTrue(sess["payload"]["sets"][0]["isWarmup"])
        self.assertEqual(sess["payload"]["sets"][2]["weightKg"], -12.5)

        # Pending ops list shows all 3 in FIFO order
        pending = apex_mcp.list_pending_ops(batch_id="batch_upper")
        self.assertTrue(pending["ok"])
        self.assertEqual(pending["count"], 3)
        self.assertEqual([o["type"] for o in pending["ops"]], ["create_template", "add_template_exercise", "log_session"])

    def test_validation_rejects_bad_inputs_and_warns_on_typos(self):
        # Negative bodyweight rejected
        bad_bw = apex_mcp.log_session(
            workout_id="w1",
            bodyweight_kg=-5.0,
            sets=[{"exerciseName": "Bench Press", "setNumber": 1, "reps": 5, "weightKg": 80.0}],
        )
        self.assertFalse(bad_bw["ok"])
        self.assertIn("bodyweightKg", bad_bw["error"])

        # Unix seconds instead of milliseconds rejected
        bad_ts = apex_mcp.log_session(
            workout_id="w1",
            performed_at=1700000000,
            sets=[{"exerciseName": "Bench Press", "setNumber": 1, "reps": 5, "weightKg": 80.0}],
        )
        self.assertFalse(bad_ts["ok"])
        self.assertIn("seconds", bad_ts["error"])

        # Zero overload increment rejected
        bad_inc = apex_mcp.create_template(
            name="Bad Inc",
            exercises=[{"name": "Bench Press", "sets": 3, "reps": 5, "startWeightKg": 60, "overloadIncrementKg": 0}],
        )
        self.assertFalse(bad_inc["ok"])
        self.assertIn("overloadIncrementKg", bad_inc["error"])

        # Out-of-range restSeconds rejected
        bad_rest = apex_mcp.create_template(
            name="Bad Rest",
            exercises=[{"name": "Bench Press", "sets": 3, "reps": 5, "startWeightKg": 60, "restSeconds": 5}],
        )
        self.assertFalse(bad_rest["ok"])
        self.assertIn("restSeconds", bad_rest["error"])

        # Non-existent workout rejected
        bad_wid = apex_mcp.archive_template("workout_does_not_exist")
        self.assertFalse(bad_wid["ok"])

        # Reserved workout_quick cannot be deleted or archived
        bad_quick = apex_mcp.delete_template("workout_quick")
        self.assertFalse(bad_quick["ok"])

        # Invalid setting key rejected
        bad_setting = apex_mcp.update_setting("server_sync_dirty", "0")
        self.assertFalse(bad_setting["ok"])

        # Typo fails under strict_exercise_match, and emits a warning by default
        typo_strict = apex_mcp.log_session(
            workout_id="w1",
            sets=[{"exerciseName": "Bench Pres", "setNumber": 1, "reps": 8, "weightKg": 60}],
            strict_exercise_match=True,
        )
        self.assertFalse(typo_strict["ok"])
        self.assertIn("Bench Press", typo_strict["error"])

        typo_warn = apex_mcp.log_session(
            workout_id="w1",
            sets=[{"exerciseName": "Bench Pres", "setNumber": 1, "reps": 8, "weightKg": 60}],
        )
        self.assertTrue(typo_warn["ok"])
        self.assertTrue(any("Bench Press" in w for w in typo_warn["warnings"]))

    def test_undo_and_cancel_tools(self):
        # Pending op: undo_change(op_id=...) cancels immediately
        op = apex_mcp.archive_template("w1", reason="temporary pause")
        self.assertTrue(op["ok"])
        op_id = op["opId"]

        st = apex_mcp.op_status(op_id)
        self.assertTrue(st["ok"])
        self.assertEqual(st["op"]["status"], "pending")

        undo_pending = apex_mcp.undo_change(op_id=op_id)
        self.assertTrue(undo_pending["ok"])
        self.assertEqual(undo_pending["action"], "cancelled_pending_op")
        self.assertEqual(apex_mcp.op_status(op_id)["op"]["status"], "cancelled")

        # Applied op: undo_change(change_id=...) enqueues an undo_change op for the phone
        undo_applied = apex_mcp.undo_change(change_id="chg_abc123", agent_name="claude")
        self.assertTrue(undo_applied["ok"])
        self.assertEqual(undo_applied["type"], "undo_change")
        self.assertEqual(undo_applied["payload"], {"changeId": "chg_abc123"})

    def test_mcp_server_registers_all_tools(self):
        try:
            import mcp  # noqa: F401
        except ImportError:
            self.skipTest("mcp package not installed in system python (runs via uv)")
        server = apex_mcp._build_mcp_server()
        names = set(server._tool_manager._tools.keys())
        for expected in (
            "apex_status",
            "apex_schema",
            "apex_query",
            "list_templates",
            "create_template",
            "archive_template",
            "log_session",
            "undo_change",
            "list_pending_ops",
            "cancel_pending_op",
            "op_status",
        ):
            self.assertIn(expected, names)


if __name__ == "__main__":
    unittest.main()
