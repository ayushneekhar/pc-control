"""Unit and HTTP API tests for the persistent Agentic Scheduler."""

from __future__ import annotations

import datetime
import json
import os
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import pcapi  # noqa: E402
import scheduler as sched_mod  # noqa: E402

IST = sched_mod.IST


class _FakeClock:
    def __init__(self, start: datetime.datetime):
        self._now = start

    def __call__(self) -> datetime.datetime:
        return self._now

    def set(self, dt: datetime.datetime) -> None:
        self._now = dt

    def advance(self, **kwargs) -> None:
        self._now = self._now + datetime.timedelta(**kwargs)


class SchedulerCoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.state_file = os.path.join(self.tmp.name, "schedules.json")
        self.wakes: list[dict] = []

    def _wake(self, payload: dict):
        self.wakes.append(payload)
        return 202, {"ok": True}

    def test_once_fires_and_auto_deletes(self):
        clock = _FakeClock(datetime.datetime(2026, 12, 15, 10, 0, 0, tzinfo=IST))
        s = sched_mod.AgentScheduler(state_file=self.state_file, wake_fn=self._wake, clock=clock)

        created = s.create_schedule(
            {
                "label": "one-shot-check",
                "prompt": "Check deployment status",
                "kind": "once",
                "run_at": "2026-12-15T10:05:00+05:30",
            }
        )
        self.assertTrue(created["auto_delete"])
        self.assertEqual(created["next_run_at"], "2026-12-15T10:05:00+05:30")
        self.assertIsNone(created["last_run_at"])

        # Not due yet
        self.assertEqual(s.run_pending(), 0)
        self.assertEqual(len(self.wakes), 0)

        # Advance to exact fire time
        clock.set(datetime.datetime(2026, 12, 15, 10, 5, 0, tzinfo=IST))
        self.assertEqual(s.run_pending(), 1)
        self.assertEqual(len(self.wakes), 1)
        self.assertEqual(self.wakes[0]["label"], "one-shot-check")
        self.assertEqual(self.wakes[0]["note"], "Check deployment status")
        self.assertEqual(self.wakes[0]["schedule_id"], created["id"])

        # Auto-deleted after firing
        self.assertEqual(s.list_schedules(), [])
        with open(self.state_file, encoding="utf-8") as fh:
            persisted = json.load(fh)
        self.assertEqual(persisted["schedules"], [])

    def test_once_without_auto_delete_persists_completed(self):
        clock = _FakeClock(datetime.datetime(2026, 12, 15, 10, 0, 0, tzinfo=IST))
        s = sched_mod.AgentScheduler(state_file=self.state_file, wake_fn=self._wake, clock=clock)
        created = s.create_schedule(
            {
                "label": "keep-after-run",
                "prompt": "Ping once",
                "kind": "once",
                "run_at": "2026-12-15T10:01:00+05:30",
                "auto_delete": False,
            }
        )
        clock.set(datetime.datetime(2026, 12, 15, 10, 2, 0, tzinfo=IST))
        self.assertEqual(s.run_pending(), 1)
        self.assertEqual(s.run_pending(), 0)  # never double-fires

        stored = s.get_schedule(created["id"])
        self.assertIsNone(stored["next_run_at"])
        self.assertEqual(stored["last_run_at"], "2026-12-15T10:02:00+05:30")

    def test_daily_with_start_date_end_date_and_auto_delete_expiration(self):
        clock = _FakeClock(datetime.datetime(2026, 12, 15, 20, 0, 0, tzinfo=IST))
        s = sched_mod.AgentScheduler(state_file=self.state_file, wake_fn=self._wake, clock=clock)

        created = s.create_schedule(
            {
                "label": "epic-free-games",
                "prompt": "Claim today's Epic mystery game",
                "kind": "daily",
                "time_of_day": "21:30",
                "start_date": "2026-12-18",
                "end_date": "2026-12-19",
            }
        )
        self.assertTrue(created["auto_delete"])
        self.assertEqual(created["next_run_at"], "2026-12-18T21:30:00+05:30")

        # Day before start_date: does not fire
        clock.set(datetime.datetime(2026, 12, 17, 21, 35, 0, tzinfo=IST))
        self.assertEqual(s.run_pending(), 0)

        # First day (2026-12-18): fires and advances to 2026-12-19
        clock.set(datetime.datetime(2026, 12, 18, 21, 30, 1, tzinfo=IST))
        self.assertEqual(s.run_pending(), 1)
        after_first = s.get_schedule(created["id"])
        self.assertEqual(after_first["next_run_at"], "2026-12-19T21:30:00+05:30")
        self.assertEqual(after_first["last_run_at"], "2026-12-18T21:30:01+05:30")

        # Final day (2026-12-19): fires and auto-deletes because 2026-12-20 > end_date
        clock.set(datetime.datetime(2026, 12, 19, 21, 30, 0, tzinfo=IST))
        self.assertEqual(s.run_pending(), 1)
        self.assertEqual(len(self.wakes), 2)
        self.assertEqual(s.list_schedules(), [])

    def test_weekly_and_interval_scheduling(self):
        # 2026-12-15 is a Tuesday (weekday=1)
        clock = _FakeClock(datetime.datetime(2026, 12, 15, 10, 0, 0, tzinfo=IST))
        s = sched_mod.AgentScheduler(state_file=self.state_file, wake_fn=self._wake, clock=clock)

        weekly = s.create_schedule(
            {
                "label": "thu-sun-sync",
                "prompt": "Weekly sync",
                "kind": "weekly",
                "time_of_day": "09:00",
                "weekdays": [3, 6],  # Thu, Sun
            }
        )
        self.assertFalse(weekly["auto_delete"])
        self.assertEqual(weekly["next_run_at"], "2026-12-17T09:00:00+05:30")

        interval = s.create_schedule(
            {
                "label": "heartbeat",
                "prompt": "Check status",
                "kind": "interval",
                "every_minutes": 30,
                "end_date": "2026-12-15",
            }
        )
        self.assertTrue(interval["auto_delete"])
        self.assertEqual(interval["next_run_at"], "2026-12-15T10:30:00+05:30")

        # Advance to 23:45 on end_date -> next run would be next day -> auto-deleted
        clock.set(datetime.datetime(2026, 12, 15, 23, 45, 0, tzinfo=IST))
        self.assertEqual(s.run_pending(), 1)
        ids = [x["id"] for x in s.list_schedules()]
        self.assertNotIn(interval["id"], ids)
        self.assertIn(weekly["id"], ids)

    def test_persistence_across_reload_and_file_permissions(self):
        clock = _FakeClock(datetime.datetime(2026, 12, 15, 8, 0, 0, tzinfo=IST))
        s1 = sched_mod.AgentScheduler(state_file=self.state_file, wake_fn=self._wake, clock=clock)
        c1 = s1.create_schedule(
            {
                "label": "morning-brief",
                "prompt": "Give morning brief",
                "kind": "daily",
                "time_of_day": "08:30",
            }
        )
        c2 = s1.create_schedule(
            {
                "label": "paused-job",
                "prompt": "Do not run",
                "kind": "interval",
                "every_minutes": 15,
                "enabled": False,
            }
        )

        mode = stat.S_IMODE(os.stat(self.state_file).st_mode)
        self.assertEqual(mode, 0o600)

        # Reload into a brand-new scheduler instance
        s2 = sched_mod.AgentScheduler(state_file=self.state_file, wake_fn=self._wake, clock=clock)
        items = {x["id"]: x for x in s2.list_schedules()}
        self.assertEqual(set(items.keys()), {c1["id"], c2["id"]})
        self.assertEqual(items[c1["id"]]["next_run_at"], "2026-12-15T08:30:00+05:30")
        self.assertFalse(items[c2["id"]]["enabled"])
        self.assertIsNone(items[c2["id"]]["next_run_at"])

    def test_daemon_thread_wakes_immediately_on_create_and_fires(self):
        fired_ev = threading.Event()
        received: list[dict] = []

        def on_wake(payload: dict):
            received.append(payload)
            fired_ev.set()

        s = sched_mod.AgentScheduler(state_file=self.state_file, wake_fn=on_wake)
        s.start()
        self.addCleanup(s.stop)

        soon = datetime.datetime.now(IST) + datetime.timedelta(milliseconds=120)
        s.create_schedule(
            {
                "label": "daemon-once",
                "prompt": "Wake from daemon thread",
                "kind": "once",
                "run_at": soon.isoformat(),
            }
        )
        self.assertTrue(fired_ev.wait(timeout=3.0), "scheduler daemon thread did not fire in time")
        self.assertEqual(len(received), 1)
        self.assertEqual(received[0]["label"], "daemon-once")
        self.assertEqual(received[0]["note"], "Wake from daemon thread")
        self.assertEqual(s.list_schedules(), [])

    def test_validation_errors(self):
        s = sched_mod.AgentScheduler(state_file=self.state_file, wake_fn=self._wake)
        bad_payloads = [
            {"prompt": "no label", "kind": "daily", "time_of_day": "09:00"},
            {"label": "x", "kind": "daily", "time_of_day": "09:00"},
            {"label": "x", "prompt": "y", "kind": "cron"},
            {"label": "x", "prompt": "y", "kind": "daily", "time_of_day": "25:00"},
            {"label": "x", "prompt": "y", "kind": "weekly", "time_of_day": "09:00", "weekdays": []},
            {"label": "x", "prompt": "y", "kind": "weekly", "time_of_day": "09:00", "weekdays": [True]},
            {"label": "x", "prompt": "y", "kind": "interval", "every_minutes": 0},
            {
                "label": "x",
                "prompt": "y",
                "kind": "daily",
                "time_of_day": "09:00",
                "start_date": "2026-12-20",
                "end_date": "2026-12-18",
            },
            {"label": "x", "prompt": "y", "kind": "daily", "time_of_day": "09:00", "unknown_key": 1},
        ]
        for payload in bad_payloads:
            with self.assertRaises(sched_mod.ScheduleError) as cm:
                s.create_schedule(payload)
            self.assertEqual(cm.exception.status, 400)


class SchedulerApiTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

        self.local_tok_file = os.path.join(self.tmp.name, "local-token")
        self.api_tok_file = os.path.join(self.tmp.name, "api-token")
        self.state_file = os.path.join(self.tmp.name, "schedules.json")
        self.api_token = "api-secret-" + "s" * 24
        with open(self.api_tok_file, "w", encoding="utf-8") as fh:
            fh.write(self.api_token + "\n")

        self.wakes: list[dict] = []
        self.scheduler = sched_mod.AgentScheduler(
            state_file=self.state_file,
            clock=_FakeClock(datetime.datetime(2026, 12, 16, 7, 0, tzinfo=IST)),
            wake_fn=lambda payload: self.wakes.append(payload),
        )
        self.addCleanup(self.scheduler.stop)

        patches = [
            mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", self.local_tok_file),
            mock.patch.object(pcapi, "API_TOKEN_FILE", self.api_tok_file),
            mock.patch.object(pcapi, "SCHEDULER", self.scheduler),
            mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayush@example.com"}),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)

        self.local_token = pcapi.local_token()
        self.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        self.port = self.srv.server_address[1]
        self.base = f"http://127.0.0.1:{self.port}"
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)

    def _req(self, method: str, path: str, body: dict | None = None, headers: dict | None = None):
        hdrs = dict(headers or {})
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            hdrs["Content-Type"] = "application/json"
        req = urllib.request.Request(self.base + path, data=data, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            try:
                return exc.code, json.loads(exc.read().decode("utf-8"))
            finally:
                exc.close()

    def test_auth_required_and_accepts_local_and_bearer_tokens(self):
        # Unauthenticated -> 403
        code, _ = self._req("GET", "/pc/api/schedules")
        self.assertEqual(code, 403)

        # Local token -> 200
        code, data = self._req(
            "GET", "/pc/api/schedules", headers={"X-PC-Local-Token": self.local_token}
        )
        self.assertEqual(code, 200)
        self.assertEqual(data["schedules"], [])

        # Bearer API token -> 200
        code, data = self._req(
            "GET",
            "/pc/api/schedules",
            headers={"Authorization": f"Bearer {self.api_token}"},
        )
        self.assertEqual(code, 200)
        self.assertEqual(data["schedules"], [])

    def test_crud_endpoints_over_http(self):
        local_hdr = {"X-PC-Local-Token": self.local_token}
        bearer_hdr = {"Authorization": f"Bearer {self.api_token}"}

        # POST create via local token
        code, created = self._req(
            "POST",
            "/pc/api/schedules",
            body={
                "label": "daily-digest",
                "prompt": "Summarize overnight logs",
                "kind": "daily",
                "time_of_day": "08:00",
                "start_date": "2026-12-16",
                "end_date": "2026-12-31",
            },
            headers=local_hdr,
        )
        self.assertEqual(code, 201)
        self.assertTrue(created["ok"])
        sid = created["schedule"]["id"]

        # GET list via Bearer token
        code, listed = self._req("GET", "/pc/api/schedules", headers=bearer_hdr)
        self.assertEqual(code, 200)
        self.assertEqual(len(listed["schedules"]), 1)
        self.assertEqual(listed["schedules"][0]["id"], sid)

        # PATCH disable via Bearer token
        code, patched = self._req(
            "PATCH",
            f"/pc/api/schedules/{sid}",
            body={"enabled": False, "prompt": "Updated prompt"},
            headers=bearer_hdr,
        )
        self.assertEqual(code, 200)
        self.assertFalse(patched["schedule"]["enabled"])
        self.assertIsNone(patched["schedule"]["next_run_at"])
        self.assertEqual(patched["schedule"]["prompt"], "Updated prompt")

        # PATCH re-enable via local token
        code, patched2 = self._req(
            "PATCH",
            f"/pc/api/schedules/{sid}",
            body={"enabled": True},
            headers=local_hdr,
        )
        self.assertEqual(code, 200)
        self.assertTrue(patched2["schedule"]["enabled"])
        self.assertIsNotNone(patched2["schedule"]["next_run_at"])

        # DELETE via local token
        code, deleted = self._req("DELETE", f"/pc/api/schedules/{sid}", headers=local_hdr)
        self.assertEqual(code, 200)
        self.assertTrue(deleted["deleted"])

        # Second DELETE -> 404
        code, _ = self._req("DELETE", f"/pc/api/schedules/{sid}", headers=local_hdr)
        self.assertEqual(code, 404)

    def test_cli_helper_roundtrip(self):
        cli = "/home/ayushlive/remote-pc/bin/agent-schedule"
        if not os.path.exists(cli):
            self.skipTest("agent-schedule CLI not installed")
        env = dict(os.environ)
        env["PCAPI_URL"] = self.base
        env["PCAPI_LOCAL_TOKEN_FILE"] = self.local_tok_file

        def run_cli(*args: str):
            return subprocess.run(
                [cli, *args], env=env, capture_output=True, text=True, check=True
            )

        res_add = run_cli(
            "add",
            "--label",
            "cli-daily",
            "--prompt",
            "Check Epic Games",
            "--daily",
            "21:30",
            "--start",
            "2026-12-18",
            "--end",
            "2026-12-31",
            "--json",
        )
        added = json.loads(res_add.stdout)["schedule"]
        sid = added["id"]
        self.assertEqual(added["kind"], "daily")
        self.assertEqual(added["time_of_day"], "21:30")

        res_list = run_cli("list", "--json")
        self.assertEqual(len(json.loads(res_list.stdout)["schedules"]), 1)

        res_off = run_cli("toggle", sid, "--disable", "--json")
        self.assertFalse(json.loads(res_off.stdout)["schedule"]["enabled"])

        res_on = run_cli("toggle", sid, "--enable", "--json")
        self.assertTrue(json.loads(res_on.stdout)["schedule"]["enabled"])

        run_cli("delete", sid)
        res_empty = run_cli("list", "--json")
        self.assertEqual(json.loads(res_empty.stdout)["schedules"], [])

    def test_default_scheduler_wires_into_chat_manager_handle_wake(self):
        fake_chat = mock.MagicMock()
        fake_chat.handle_wake.return_value = (202, {"ok": True})
        with mock.patch.object(pcapi, "SCHEDULER", None), \
             mock.patch.object(pcapi, "_chat_manager", return_value=fake_chat), \
             mock.patch.dict(os.environ, {"PCAPI_SCHEDULES_FILE": os.path.join(self.tmp.name, "wired.json")}):
            sched = pcapi._scheduler()
            past = (datetime.datetime.now(IST) - datetime.timedelta(seconds=1)).isoformat()
            sched.create_schedule(
                {
                    "label": "wired-wake",
                    "prompt": "Run scheduled check",
                    "kind": "once",
                    "run_at": past,
                }
            )
            self.assertEqual(sched.run_pending(), 1)
            fake_chat.handle_wake.assert_called_once()
            payload = fake_chat.handle_wake.call_args[0][0]
            self.assertEqual(payload["label"], "wired-wake")
            self.assertEqual(payload["note"], "Run scheduled check")


if __name__ == "__main__":
    unittest.main()
