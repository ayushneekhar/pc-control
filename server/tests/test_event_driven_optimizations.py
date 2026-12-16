"""Comprehensive tests for the Polling -> Event-Driven Architecture Optimization.

Covers:
- TopicEventBus (pub/sub, aliases, ref-counted on_first/on_last hooks, initial snapshots)
- InotifyWatcher & exact-deadline watchers (T3OAuthExpiryWatcher)
- SystemdDbusWatcher path decoding & ServiceWatcher D-Bus crash debounce
- DownloadsEventPublisher (on-demand sync/maindata?rid= delta merge, idle zero-work, screen-off FCM milestones)
- TvSessionHub wakeable pipe, wait_for_session, broadcast_projector_remote, discrete FCM transitions
- ProjectorRemoteController live callback fanout & McpServers on_change callback
- rootd exact-deadline housekeeping wait calculation
- chat.py SEP-3415 main-thread needs_input watcher, activity-resetting reply timeout, and filtering
  internal wake/watch/T3-system prompts from user-facing queued messages
- media_lifecycle.py 100% logic parity tests for retired timers:
  WebhookAutoSubsync, SeedingLifecycleManager, ArrStalledCleaner
- HTTP SSE integration test for GET /pc/api/stream?topics=...
"""

from __future__ import annotations

import http.client
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

SERVER_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
if SERVER_DIR not in sys.path:
    sys.path.insert(0, SERVER_DIR)

import chat  # noqa: E402
import event_bus  # noqa: E402
import media_lifecycle  # noqa: E402
import mcp_servers  # noqa: E402
import pcapi  # noqa: E402
import projector_remote  # noqa: E402
import rootd  # noqa: E402


# ---------------------------------------------------------------- TopicEventBus tests


class TopicEventBusTests(unittest.TestCase):
    def test_aliases_refcount_hooks_and_publish(self):
        bus = event_bus.TopicEventBus()
        hooks_log: list[str] = []

        bus.register_topic_hooks(
            "services",
            on_first=lambda: hooks_log.append("first"),
            on_last=lambda: hooks_log.append("last"),
            snapshot_fn=lambda _qs: ("health", {"ok": True}),
        )

        # Subscribe using alias "health" -> canonical "services"
        sub1_id, q1, topics1 = bus.subscribe(["health", "unknown_topic"])
        self.assertEqual(topics1, ["services"])
        self.assertEqual(hooks_log, ["first"])
        self.assertEqual(bus.subscriber_count("services"), 1)

        # Initial snapshots returned by collect_initial_snapshots()
        snaps = bus.collect_initial_snapshots(topics1)
        self.assertEqual(snaps, [("health", {"ok": True})])

        # Second subscriber should NOT fire on_first again
        sub2_id, q2, _ = bus.subscribe(["services"])
        self.assertEqual(hooks_log, ["first"])
        self.assertEqual(bus.subscriber_count("services"), 2)

        # Publish fans out to both subscribers
        n = bus.publish("health", "services", {"services": [{"unit": "pc-api.service"}]})
        self.assertEqual(n, 2)
        ev1, p1 = q1.get(timeout=1.0)
        ev2, p2 = q2.get(timeout=1.0)
        self.assertEqual(ev1, "services")
        self.assertEqual(ev2, "services")
        self.assertEqual(p1, p2)

        # Unsubscribe first -> on_last NOT yet fired
        bus.unsubscribe(sub1_id)
        self.assertEqual(hooks_log, ["first"])
        self.assertEqual(bus.subscriber_count("services"), 1)

        # Unsubscribe last -> on_last fires once
        bus.unsubscribe(sub2_id)
        self.assertEqual(hooks_log, ["first", "last"])
        self.assertEqual(bus.subscriber_count("services"), 0)

    def test_queue_overflow_drops_oldest_and_keeps_latest(self):
        # TopicEventBus enforces minimum queue size 16; push 25 items and verify newest 16 remain
        bus = event_bus.TopicEventBus(max_queue_size=16)
        sub_id, q, _ = bus.subscribe(["downloads"])
        try:
            for i in range(25):
                bus.publish("downloads", "downloads", {"seq": i})
            items = []
            while not q.empty():
                items.append(q.get_nowait()[1]["seq"])
            self.assertEqual(items, list(range(9, 25)))
        finally:
            bus.unsubscribe(sub_id)


# ---------------------------------------------------------------- Inotify & Watchers tests


class InotifyAndWatcherTests(unittest.TestCase):
    def test_inotify_detects_file_write_and_wake_pipe_interrupts(self):
        with tempfile.TemporaryDirectory() as tmp:
            watcher = event_bus.InotifyWatcher()
            try:
                self.assertTrue(watcher.available)
                self.assertTrue(watcher.add_watch(tmp))

                # 1. File create/write wakes inotify immediately
                def _writer():
                    time.sleep(0.05)
                    Path(tmp, "activity.jsonl").write_text('{"ok":true}\n', encoding="utf-8")

                t = threading.Thread(target=_writer, daemon=True)
                t.start()
                t0 = time.monotonic()
                fs_ev, paths, timed_out = watcher.wait(timeout=2.0)
                elapsed = time.monotonic() - t0
                t.join(timeout=1.0)

                self.assertTrue(fs_ev)
                self.assertFalse(timed_out)
                self.assertLess(elapsed, 1.0)
                self.assertTrue(any("activity.jsonl" in p for p in paths))

                # Drain any trailing IN_MODIFY / IN_CLOSE_WRITE events from write_text before testing wake()
                time.sleep(0.05)
                watcher.wait(timeout=0.01)

                # 2. Explicit wake() interrupts wait immediately
                def _waker():
                    time.sleep(0.05)
                    watcher.wake()

                t2 = threading.Thread(target=_waker, daemon=True)
                t2.start()
                t0 = time.monotonic()
                fs_ev2, _, timed_out2 = watcher.wait(timeout=2.0)
                elapsed2 = time.monotonic() - t0
                t2.join(timeout=1.0)
                self.assertFalse(fs_ev2)
                self.assertFalse(timed_out2)
                self.assertLess(elapsed2, 0.8)
            finally:
                watcher.close()

    def test_t3_oauth_expiry_next_alert_delay_exact_deadlines(self):
        with tempfile.TemporaryDirectory() as tmp:
            creds_file = Path(tmp, "creds.json")
            now_s = 1_700_000_000.0
            exp_ms = int((now_s + 4 * 86400) * 1000)  # 96h from now
            creds_file.write_text(
                json.dumps({"mcpOAuth": {"t3|test": {"expiresAt": exp_ms}}}),
                encoding="utf-8",
            )
            watcher = pcapi.T3OAuthExpiryWatcher(
                notify=None,
                credentials_file=str(creds_file),
                state_file=str(Path(tmp, "state.json")),
                clock=lambda: now_s,
            )
            delay_s = watcher.next_alert_delay_seconds()
            self.assertIsNotNone(delay_s)
            # Earliest alert tier is max(T3_OAUTH_ALERT_TIERS_HOURS), e.g. 48h -> 96h - 48h = 48h
            max_tier_h = max(pcapi.T3_OAUTH_ALERT_TIERS_HOURS)
            self.assertAlmostEqual(delay_s, (96.0 - max_tier_h) * 3600.0, delta=60.0)

            # Empty creds -> None (sleeps indefinitely until inotify file change!)
            creds_file.write_text("{}", encoding="utf-8")
            self.assertIsNone(watcher.next_alert_delay_seconds())


# ---------------------------------------------------------------- Systemd D-Bus & ServiceWatcher tests


class SystemdDbusAndServiceWatcherTests(unittest.TestCase):
    def test_decode_systemd_unit_path(self):
        self.assertEqual(
            event_bus.decode_systemd_unit_path("/org/freedesktop/systemd1/unit/pc_2dapi_2eservice"),
            "pc-api.service",
        )
        self.assertEqual(
            event_bus.decode_systemd_unit_path("/org/freedesktop/systemd1/unit/rclone_2dgdrive_2eservice"),
            "rclone-gdrive.service",
        )
        self.assertIsNone(event_bus.decode_systemd_unit_path("/org/freedesktop/systemd1"))
        self.assertIsNone(event_bus.decode_systemd_unit_path(""))

    def test_service_watcher_dbus_debounce_ignores_quick_restart_and_alerts_real_crash(self):
        alerts: list[tuple[str, str, str]] = []
        changes: list[str] = []

        class _FakeNotify:
            def send(self, cat, title, body, **_kw):
                alerts.append((cat, title, body))
                return 200, {"ok": True}

        unit_states = {"jellyfin.service": ("active", "running")}

        def _fake_list():
            a, s = unit_states["jellyfin.service"]
            return [{"unit": "jellyfin.service", "label": "Jellyfin", "active": a, "sub": s, "enabled": "enabled"}]

        watcher = pcapi.ServiceWatcher(
            _FakeNotify(),
            list_fn=_fake_list,
            crash_debounce_s=0.12,
            on_change=lambda: changes.append("changed"),
        )
        watcher.check()  # seed initial "active" state
        self.assertEqual(alerts, [])

        # 1. Quick restart: inactive -> active before debounce expires -> NO crash alert!
        unit_states["jellyfin.service"] = ("inactive", "dead")
        watcher.on_dbus_unit_event("jellyfin.service", "inactive", "dead")
        time.sleep(0.03)
        unit_states["jellyfin.service"] = ("active", "running")
        watcher.on_dbus_unit_event("jellyfin.service", "active", "running")
        time.sleep(0.20)
        self.assertEqual(alerts, [])

        # 2. Real crash: stays failed past debounce -> alerts once!
        unit_states["jellyfin.service"] = ("failed", "failed")
        watcher.on_dbus_unit_event("jellyfin.service", "failed", "failed")
        time.sleep(0.24)
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0][0], "service_down")
        self.assertIn("failed", alerts[0][1].lower())

        # 3. Recovery -> alerts "recovered" once!
        unit_states["jellyfin.service"] = ("active", "running")
        watcher.on_dbus_unit_event("jellyfin.service", "active", "running")
        time.sleep(0.05)
        self.assertEqual(len(alerts), 2)
        self.assertIn("recovered", alerts[1][1].lower())
        self.assertTrue(len(changes) >= 1)


# ---------------------------------------------------------------- DownloadsEventPublisher tests


class DownloadsEventPublisherTests(unittest.TestCase):
    def test_idle_zero_work_delta_merge_and_screen_off_milestones(self):
        bus = event_bus.TopicEventBus()
        qbt_calls: list[str] = []
        milestones: list[dict] = []
        deltas_seen: list[dict] = []

        responses = [
            # Step 1: full update with 1 active downloading torrent at 30%
            {
                "rid": 1,
                "full_update": True,
                "torrents": {
                    "abc123": {
                        "name": "Dune.2024",
                        "state": "downloading",
                        "progress": 0.30,
                        "dlspeed": 5_000_000,
                    }
                },
            },
            # Step 2: delta update -> 60% (50% milestone!)
            {
                "rid": 2,
                "torrents": {
                    "abc123": {
                        "progress": 0.60,
                    }
                },
            },
            # Step 3: delta update -> completed (uploading) -> triggers completion push!
            {
                "rid": 3,
                "torrents": {
                    "abc123": {
                        "state": "uploading",
                        "progress": 1.0,
                    }
                },
            },
        ]

        class _FakeDownloadsClient:
            def qbt(self, path, get=True, timeout=6):
                qbt_calls.append(path)
                if responses:
                    return responses.pop(0)
                return {"rid": 3}

        dl_client = _FakeDownloadsClient()

        def _build_all():
            with pub._lock:
                items = []
                for h, t in pub._torrents.items():
                    st = "downloading" if t.get("state") == "downloading" else "seeding"
                    items.append({
                        "id": h,
                        "hash": h,
                        "name": t.get("name", ""),
                        "state": st,
                        "progress": float(t.get("progress", 0.0)),
                        "speed": float(t.get("dlspeed", 0.0)),
                    })
            active = [x for x in items if x["state"] == "downloading"]
            avg = (sum(x["progress"] for x in active) / len(active)) if active else None
            return {
                "qbt": "ok",
                "alt_speed": False,
                "torrents": items,
                "total": {"count": len(items), "active": len(active), "progress": avg},
                "ts": int(time.time()),
            }

        pub = event_bus.DownloadsEventPublisher(
            bus,
            get_downloads_client=lambda: dl_client,
            build_all_payload=_build_all,
            is_live_enabled=lambda: True,
            on_torrents_delta=lambda snap: deltas_seen.append(dict(snap)),
            on_background_milestone=lambda info: milestones.append(dict(info)),
            active_interval_s=0.25,
            bg_interval_s=0.5,
        )

        # Completely idle (0 subscribers, not armed, no active torrents) -> 0 qBittorrent calls!
        had_work, active_cnt = pub.step_once()
        self.assertFalse(had_work)
        self.assertEqual(active_cnt, 0)
        self.assertEqual(qbt_calls, [])

        # Arm via webhook activity (screen off: 0 SSE subscribers)
        pub._armed_until = time.monotonic() + 30.0
        # Step 1: 30% -> 25% milestone
        had_work, active_cnt = pub.step_once()
        self.assertTrue(had_work)
        self.assertEqual(active_cnt, 1)
        self.assertEqual(qbt_calls[-1], "sync/maindata?rid=0")
        self.assertEqual(len(milestones), 1)
        self.assertEqual(milestones[0]["event"], "milestone")
        self.assertEqual(milestones[0]["pct"], 25)

        # Step 2: 60% -> 50% milestone, rid incremented to 1
        pub.step_once()
        self.assertEqual(qbt_calls[-1], "sync/maindata?rid=1")
        self.assertEqual(len(milestones), 2)
        self.assertEqual(milestones[1]["pct"], 50)

        # Step 3: 100% uploading -> completion push with name
        with pub._lock:
            pub._seen_active["abc123"]["progress"] = 0.92
        pub.step_once()
        self.assertEqual(qbt_calls[-1], "sync/maindata?rid=2")
        self.assertEqual(len(milestones), 3)
        self.assertEqual(milestones[2]["event"], "complete")
        self.assertEqual(milestones[2]["done_names"], ["Dune.2024"])
        self.assertEqual(len(deltas_seen), 3)


# ---------------------------------------------------------------- TvSessionHub, Projector, MCP tests


class TvHubProjectorAndMcpTests(unittest.TestCase):
    def test_tv_session_hub_wait_for_session_projector_remote_and_fcm_transitions(self):
        transitions: list[dict] = []
        hub = pcapi.TvSessionHub(on_tv_transition=lambda info: transitions.append(dict(info)))
        # Keep unit test isolated from any live local Jellyfin server WS
        hub._ensure_worker_locked = lambda: None

        # 1. broadcast_projector_remote delivers to connected subscribers
        q = hub.subscribe()
        try:
            hub.broadcast_projector_remote({"ok": True, "connected": True, "isOn": True, "volume": 10})
            ev_name, payload = q.get(timeout=1.0)
            self.assertEqual(ev_name, "projector_remote")
            self.assertEqual(payload["volume"], 10)
        finally:
            hub.unsubscribe(q)

        # 2. wait_for_session wakes immediately when matching device arrives
        result_box: list[dict | None] = []

        def _waiter():
            matched = hub.wait_for_session(
                lambda sessions: next(
                    (s for s in sessions if s.get("DeviceName") == "Lumio Arc 7"), None
                ),
                timeout_sec=2.0,
            )
            result_box.append(matched)

        wt = threading.Thread(target=_waiter, daemon=True)
        wt.start()
        time.sleep(0.05)
        t0 = time.monotonic()
        hub.broadcast_sessions([
            {
                "Id": "sid-tv-1",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": True,
                "NowPlayingItem": {
                    "Id": "item-1",
                    "Name": "Arrival",
                    "Type": "Movie",
                    "RunTimeTicks": 60_000_000_000,
                },
                "PlayState": {
                    "IsPaused": False,
                    "PositionTicks": 10_000_000_000,
                    "CanSeek": True,
                },
            }
        ])
        wt.join(timeout=1.0)
        self.assertLess(time.monotonic() - t0, 0.8)
        self.assertIsNotNone(result_box[0])
        self.assertEqual(result_box[0]["Id"], "sid-tv-1")

        # 3. Screen-off (0 subscribers) FCM transitions fire on playing -> paused -> stopped
        self.assertEqual(len(transitions), 1)
        self.assertEqual(transitions[0]["state"], "playing")
        self.assertEqual(transitions[0]["title"], "Arrival")

        hub.broadcast_sessions([
            {
                "Id": "sid-tv-1",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": True,
                "NowPlayingItem": {
                    "Id": "item-1",
                    "Name": "Arrival",
                    "Type": "Movie",
                    "RunTimeTicks": 60_000_000_000,
                },
                "PlayState": {
                    "IsPaused": True,
                    "PositionTicks": 12_000_000_000,
                    "CanSeek": True,
                },
            }
        ])
        self.assertEqual(len(transitions), 2)
        self.assertEqual(transitions[1]["state"], "paused")

        hub.broadcast_sessions([])
        self.assertEqual(len(transitions), 3)
        self.assertEqual(transitions[2]["state"], "stopped")

    def test_projector_remote_listener_dedupes_identical_status(self):
        with tempfile.TemporaryDirectory() as tmp:
            ctrl = projector_remote.ProjectorRemoteController(
                cert_dir=tmp,
                auto_start=False,
            )
            received: list[dict] = []
            ctrl.add_status_listener(lambda st: received.append(dict(st)))
            ctrl._notify_status_change()
            ctrl._notify_status_change()  # duplicate -> deduped
            self.assertEqual(len(received), 1)
            ctrl._pairing_active = True
            ctrl._notify_status_change()
            self.assertEqual(len(received), 2)
            self.assertTrue(received[-1]["pairingActive"])

    def test_mcp_servers_fires_on_change_callback(self):
        with tempfile.TemporaryDirectory() as tmp:
            settings = Path(tmp, "settings.json")
            settings.write_text(json.dumps({"mcpServers": {}}), encoding="utf-8")
            changes: list[dict] = []
            mgr = mcp_servers.McpServers(
                settings_path=str(settings),
                cache_path=str(Path(tmp, "cache.json")),
                t3call=lambda *_a, **_kw: {},
                prober=lambda *_a, **_kw: [],
                on_change=lambda snap: changes.append(dict(snap)),
            )
            mgr.refresh()
            self.assertGreaterEqual(len(changes), 1)


# ---------------------------------------------------------------- rootd exact-deadline housekeeping tests


class RootdExactDeadlineTests(unittest.TestCase):
    def test_next_housekeeping_wait_returns_none_when_idle_and_exact_deadlines_when_active(self):
        with rootd.lock:
            saved_reqs = dict(rootd.requests)
            saved_watchers = set(rootd.watchers)
            saved_history = list(rootd.history)
            saved_enroll = dict(rootd.enroll_pending)
            try:
                rootd.requests.clear()
                rootd.watchers.clear()
                rootd.history.clear()
                rootd.enroll_pending.clear()

                # 1. Completely idle -> None (sleeps indefinitely, 0 wakeups/day!)
                self.assertIsNone(rootd._next_housekeeping_wait_locked(1000.0, 1000.0))

                # 2. Pending request expiring in 12.5s -> wait ~12.5s
                rootd.requests["r1"] = {"id": "r1", "status": "pending", "expires": 1012.5}
                w = rootd._next_housekeeping_wait_locked(1000.0, 1000.0)
                self.assertIsNotNone(w)
                self.assertAlmostEqual(w, 12.5, delta=0.1)

                # 3. Terminal request 600s eviction expiring earlier (5s) -> wait ~5.0s
                rootd.requests["r2"] = {
                    "id": "r2",
                    "status": "done",
                    "finished": 1000.0 - 595.0,
                }
                w2 = rootd._next_housekeeping_wait_locked(1000.0, 1000.0)
                self.assertIsNotNone(w2)
                self.assertAlmostEqual(w2, 5.0, delta=0.1)

                # 4. History output retention (OUTPUT_TTL) expiring even earlier (3s) -> wait ~3.0s
                rootd.history.append({
                    "id": "h1",
                    "status": "done",
                    "finished": 1000.0 - rootd.OUTPUT_TTL + 3.0,
                    "stdout": "hello",
                    "stderr": "",
                })
                w_hist = rootd._next_housekeeping_wait_locked(1000.0, 1000.0)
                self.assertIsNotNone(w_hist)
                self.assertAlmostEqual(w_hist, 3.0, delta=0.1)

                # 5. Connected watcher caps wait at 20s ping interval
                rootd.requests.clear()
                rootd.history.clear()
                dummy_watcher = object()
                rootd.watchers.add(dummy_watcher)
                w3 = rootd._next_housekeeping_wait_locked(1000.0, 1000.0)
                self.assertIsNotNone(w3)
                self.assertAlmostEqual(w3, 20.0, delta=0.1)
            finally:
                rootd.requests.clear()
                rootd.requests.update(saved_reqs)
                rootd.watchers.clear()
                rootd.watchers.update(saved_watchers)
                rootd.history.clear()
                rootd.history.extend(saved_history)
                rootd.enroll_pending.clear()
                rootd.enroll_pending.update(saved_enroll)


# ---------------------------------------------------------------- chat.py timeout + queue filter + SEP-3415 tests


class _FakeActivityTimeoutT3Client:
    """Fake T3 client that stays in_progress for several wait cycles while optionally advancing activity."""

    def __init__(self, *, advance_activity: bool = True, settle_after_waits: int = 5):
        self.advance_activity = advance_activity
        self.settle_after_waits = settle_after_waits
        self.waits = 0
        self.pos = 1

    def call_tool(self, name, args):
        if name == "t3_thread_read":
            view = args.get("view")
            if view == "activity":
                if self.advance_activity:
                    self.pos += 1
                    return {
                        "thread": {"threadId": "t-1", "activeRunId": "r-1"},
                        "items": [
                            {
                                "id": f"step-{self.pos}",
                                "itemId": f"step-{self.pos}",
                                "runId": "r-1",
                                "type": "tool_call",
                                "toolName": "Bash",
                                "status": "completed",
                                "position": self.pos,
                            }
                        ],
                    }
                return {"thread": {"threadId": "t-1", "activeRunId": "r-1"}, "items": []}
            return {
                "thread": {"threadId": "t-1", "latestRunId": "r-1"},
                "recentRuns": [{"runId": "r-1", "status": "completed"}],
                "items": [
                    {
                        "id": "m-1",
                        "messageId": "m-1",
                        "type": "assistant_message",
                        "runId": "r-1",
                        "text": "Finished multi-step turn!",
                        "position": self.pos + 1,
                    }
                ],
            }
        if name == "t3_thread_send":
            return {"threadId": "t-1", "runId": "r-1", "status": "running"}
        if name == "t3_thread_wait":
            self.waits += 1
            time.sleep(0.08)
            if self.waits >= self.settle_after_waits:
                return {
                    "thread": {"threadId": "t-1", "latestRunId": "r-1"},
                    "run": {"runId": "r-1", "status": "completed"},
                    "status": "completed",
                    "timedOut": False,
                }
            return {
                "thread": {"threadId": "t-1", "activeRunId": "r-1"},
                "run": {"runId": "r-1", "status": "running"},
                "status": "running",
                "timedOut": True,
            }
        return {}


class ChatTimeoutAndQueueFilterTests(unittest.TestCase):
    def _make_adapter(self, client, *, timeout=0.25, max_timeout=5.0):
        tmp = tempfile.mkdtemp()
        tf = os.path.join(tmp, "thread.json")
        Path(tf).write_text(json.dumps({"thread_id": "t-1"}), encoding="utf-8")
        return chat.T3ClaudeAdapter(
            client=client,
            thread_file=tf,
            timeout=timeout,
            max_timeout=max_timeout,
            poll_wait_ms=100,
            activity_poll_interval_s=0.05,
            retry_delay=0.0,
            continuation_grace_s=0.0,
        )

    def test_activity_progress_resets_reply_timeout(self):
        # Turn runs ~0.48s (6 waits x 80ms) > timeout=0.25s, but activity_pos advances on every poll -> succeeds!
        client = _FakeActivityTimeoutT3Client(advance_activity=True, settle_after_waits=6)
        adapter = self._make_adapter(client, timeout=0.25, max_timeout=5.0)
        steps: list[str] = []
        reply = adapter.send("Do long refactor", on_step=lambda s: steps.append(str(s)))
        self.assertEqual(reply, "Finished multi-step turn!")
        self.assertGreaterEqual(client.waits, 6)

    def test_in_progress_streaming_activity_resets_reply_timeout_via_bg_poller(self):
        # An in_progress thinking/text item whose position stays constant (so _poll_activity holds
        # after_pos steady) still extends deadline via bg poller when streaming content grows!
        class _StreamingInProgressClient(_FakeActivityTimeoutT3Client):
            def __init__(self):
                super().__init__(advance_activity=False, settle_after_waits=5)
                self.thinking_chunks = 0

            def call_tool(self, name, args):
                if name == "t3_thread_read" and args.get("view") == "activity":
                    self.thinking_chunks += 1
                    return {
                        "thread": {"threadId": "t-1", "activeRunId": "r-1"},
                        "items": [
                            {
                                "id": "msg-streaming",
                                "itemId": "msg-streaming",
                                "runId": "r-1",
                                "type": "assistant_message",
                                "status": "in_progress",
                                "text": "Streaming chunk " * self.thinking_chunks,
                                "position": 2,
                            }
                        ],
                    }
                return super().call_tool(name, args)

        client = _StreamingInProgressClient()
        tmp = tempfile.mkdtemp()
        tf = os.path.join(tmp, "thread.json")
        Path(tf).write_text(json.dumps({"thread_id": "t-1"}), encoding="utf-8")
        # poll_wait_ms=500 triggers use_bg_poller=True
        adapter = chat.T3ClaudeAdapter(
            client=client,
            thread_file=tf,
            timeout=0.25,
            max_timeout=5.0,
            poll_wait_ms=500,
            activity_poll_interval_s=0.05,
            retry_delay=0.0,
            continuation_grace_s=0.0,
        )
        deltas: list[str] = []
        reply = adapter.send(
            "Stream a long reply",
            on_step=lambda _s: None,
            on_delta=lambda d: deltas.append(d),
        )
        self.assertEqual(reply, "Finished multi-step turn!")
        self.assertTrue(len(deltas) >= 1)

    def test_pending_user_input_pauses_reply_timeout(self):
        # No activity advances, but has_pending_input() is True while waiting on user -> does NOT time out!
        client = _FakeActivityTimeoutT3Client(advance_activity=False, settle_after_waits=6)
        adapter = self._make_adapter(client, timeout=0.22, max_timeout=5.0)
        reply = adapter.send(
            "Ask me a question",
            on_step=lambda _s: None,
            has_pending_input=lambda: True,
        )
        self.assertEqual(reply, "Finished multi-step turn!")

    def test_truly_stalled_turn_still_times_out(self):
        # No activity and no pending input -> raises RuntimeError after timeout
        client = _FakeActivityTimeoutT3Client(advance_activity=False, settle_after_waits=20)
        adapter = self._make_adapter(client, timeout=0.22, max_timeout=5.0)
        with self.assertRaises(RuntimeError) as ctx:
            adapter.send("Stalled turn", on_step=lambda _s: None, has_pending_input=lambda: False)
        self.assertIn("Timed out waiting", str(ctx.exception))

    def test_outer_max_timeout_safety_cap_enforced(self):
        # Even with continuous activity, max_timeout safety cap triggers cleanly
        client = _FakeActivityTimeoutT3Client(advance_activity=True, settle_after_waits=50)
        adapter = self._make_adapter(client, timeout=0.25, max_timeout=0.35)
        with self.assertRaises(RuntimeError) as ctx:
            adapter.send("Infinite active loop", on_step=lambda _s: None)
        self.assertIn("Timed out waiting", str(ctx.exception))

    def test_filters_internal_wake_and_system_prompts_from_queue_sse_and_snapshot(self):
        raw_queue = [
            {"queuedRunId": "q-wake", "text": '<wake label="t3-watch-abc" channel="app">done</wake>\nSummarize.'},
            {"queuedRunId": "q-watch", "message": "t3-watch: background thread settled"},
            {"queuedRunId": "q-t3sys", "prompt": '[T3 Code: the agent in T3 thread "mcp:123" sent this message, not the user.]'},
            {"queuedRunId": "q-sysctx", "text": "[System context: You are Ayush's PC Agent]"},
            {"queuedRunId": "q-meta-wake", "text": "Plain text", "origin": "wake"},
            {"queuedRunId": "q-meta-int", "text": "Plain text 2", "internal": True},
            {"queuedRunId": "q-user-1", "text": "Hey, also check the unit tests"},
            {"queuedRunId": "q-user-2", "message": "And push to main when green"},
        ]

        filtered = chat._filter_user_queued_items(raw_queue)
        self.assertEqual([x["queuedRunId"] for x in filtered], ["q-user-1", "q-user-2"])

        class _FakeQueueClient:
            def call_tool(self, name, args):
                if name == "t3_queue" and args.get("action") == "list":
                    return {"items": list(raw_queue)}
                return {}

        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "thread.json")
            Path(tf).write_text(json.dumps({"thread_id": "t-main"}), encoding="utf-8")
            adp = chat.T3ClaudeAdapter(client=_FakeQueueClient(), thread_file=tf, retry_delay=0.0)
            mgr = chat.ChatManager(
                store=chat.ChatHistoryStore(os.path.join(tmp, "history.jsonl")),
                claude_adapter=adp,
                gemini_adapter=adp,
                watch_t3_events=False,
            )
            try:
                # 1. GET /pc/api/chat/queue filters internal items
                code, qres = mgr.handle_get_queue({})
                self.assertEqual(code, 200)
                self.assertEqual([x["queuedRunId"] for x in qres["items"]], ["q-user-1", "q-user-2"])

                # 2. Initial state snapshot_state() has only user-facing queuedRuns
                snap = mgr.snapshot_state()
                self.assertEqual([x["queuedRunId"] for x in snap["queuedRuns"]], ["q-user-1", "q-user-2"])

                # 3. SSE queue event emits only user-facing items
                sub = mgr.subscribe()
                try:
                    mgr._emit_queue_snapshot(force=True)
                    ev_name, payload = sub.get(timeout=1.0)
                    self.assertEqual(ev_name, "queue")
                    self.assertEqual([x["queuedRunId"] for x in payload["items"]], ["q-user-1", "q-user-2"])
                finally:
                    mgr.unsubscribe(sub)

                # 4. _queued_message_ids_locked excludes wake/internal jobs
                with mgr._lock:
                    mgr._queue.append({"user_id": "u-wake", "origin": "wake", "text": "<wake>x</wake>"})
                    mgr._queue.append({"user_id": "u-sys", "origin": "app", "text": "[T3 Code: child done]"})
                    mgr._queue.append({"user_id": "u-real", "origin": "app", "text": "Real user follow-up"})
                    self.assertEqual(mgr._queued_message_ids_locked(), ["u-real"])
                    mgr._queue.clear()
            finally:
                mgr.stop()

    def test_sep3415_watcher_subscribes_main_thread_to_needs_input(self):
        received_needs_input: list[tuple[str, str]] = []
        stream_calls: list[tuple[str, list[str]]] = []
        ev_done = threading.Event()

        class _MultiStreamClient:
            supports_multi_event_streams = True

            def stream_events(self, event_name, params=None, *, stop_event=None, **_kw):
                tids = list((params or {}).get("threadIds") or [])
                stream_calls.append((event_name, tids))
                yield ("notifications/events/active", {})
                if event_name == "thread.needs_input" and "t-main" in tids:
                    yield (
                        "notifications/events/event",
                        {"data": {"threadId": "t-main", "requestId": "req-1"}},
                    )
                while stop_event is not None and not stop_event.is_set():
                    stop_event.wait(0.05)

        def _on_needs_input(tid, ev_name, data):
            received_needs_input.append((tid, ev_name))
            if tid == "t-main" and ev_name == "thread.needs_input":
                ev_done.set()

        with tempfile.TemporaryDirectory() as tmp:
            client = _MultiStreamClient()
            adp = chat.T3ClaudeAdapter(client=client, thread_file=os.path.join(tmp, "t.json"), retry_delay=0.0)
            dstore = chat.T3DeliveryStateStore(os.path.join(tmp, "deliv.json"))
            coord = chat.T3RunCoordinator(dstore)
            watcher = chat.T3RunEventWatcher(
                get_watched_threads=lambda: {"t-main": ("claude", adp)},
                coordinator=coord,
                delivery_store=dstore,
                on_unsolicited_run=lambda *_a: None,
                on_thread_settled=lambda *_a: None,
                on_needs_input=_on_needs_input,
            )
            watcher.start()
            try:
                self.assertTrue(ev_done.wait(timeout=2.0))
                self.assertTrue(any(ev == "thread.needs_input" and "t-main" in tids for ev, tids in stream_calls))
                self.assertIn(("t-main", "thread.needs_input"), received_needs_input)
            finally:
                watcher.stop()


# ---------------------------------------------------------------- media_lifecycle.py parity tests (3 retired timers)


class MediaLifecycleParityTests(unittest.TestCase):
    def test_webhook_auto_subsync_syncs_affected_folder_and_skips_readonly_gdrive(self):
        synced_paths: list[str] = []
        refreshed: list[bool] = []

        with tempfile.TemporaryDirectory() as tmp:
            movies = Path(tmp, "Movies", "Arrival (2016)")
            movies.mkdir(parents=True)
            vid = movies / "Arrival.2016.mkv"
            srt = movies / "Arrival.2016.en.srt"
            vid.write_bytes(b"video-data")
            srt.write_text("1\n00:00:01,000 --> 00:00:03,000\nHello\n", encoding="utf-8")

            gdrive_dir = Path(tmp, "gdrive-media", "Movies", "Offloaded")
            gdrive_dir.mkdir(parents=True)
            (gdrive_dir / "Offloaded.mkv").write_bytes(b"ro")
            (gdrive_dir / "Offloaded.en.srt").write_text("1\n00:00:01,000 --> 00:00:02,000\nHi\n", encoding="utf-8")

            state_file = Path(tmp, "auto-subsync-state.json")

            def _fake_sync(v, s):
                synced_paths.append(s)
                return {"ok": True, "shifted": True, "offset_seconds": 0.4}

            mgr = media_lifecycle.WebhookAutoSubsync(
                media_dir=tmp,
                state_file=str(state_file),
                min_age_seconds=0.0,
                readonly_roots=[str(Path(tmp, "gdrive-media"))],
                sync_fn=_fake_sync,
                resolve_item_path_fn=lambda item_id: str(vid) if item_id == "jf-1" else None,
                refresh_fn=lambda: refreshed.append(True),
            )
            mgr.start()
            try:
                # 1. Read-only gdrive-media path is rejected immediately
                self.assertFalse(mgr.enqueue(path=str(gdrive_dir), delay_seconds=0.02))
                # 2. Jellyfin subtitledownload webhook enqueues only affected folder
                self.assertTrue(mgr.enqueue(item_id="jf-1", delay_seconds=0.03))
                deadline = time.monotonic() + 2.0
                while not synced_paths and time.monotonic() < deadline:
                    time.sleep(0.02)
                self.assertEqual(synced_paths, [str(srt)])
                self.assertTrue(len(refreshed) >= 1)

                # 3. Second trigger on unchanged srt is deduped via state file
                synced_paths.clear()
                res2 = mgr.sync_target_now(path=str(movies))
                self.assertEqual(res2["synced"], 0)
                self.assertEqual(synced_paths, [])
            finally:
                mgr.stop()

    def test_seeding_lifecycle_manager_parity_qwen_hardlink_and_arr_history(self):
        deleted_calls: list[tuple[str, str]] = []
        released_qwen_paths: list[str] = []

        with tempfile.TemporaryDirectory() as tmp:
            # Hardlinked radarr file (st_nlink == 2) -> must delete with deleteFiles="true"
            hl_src = Path(tmp, "Movie.Hardlinked.mkv")
            hl_src.write_bytes(b"movie")
            hl_link = Path(tmp, "Movie.Library.mkv")
            os.link(hl_src, hl_link)

            # Non-hardlinked sonarr file (st_nlink == 1) -> must check Arr history and deleteFiles="false"
            solo = Path(tmp, "Show.Copied.mkv")
            solo.write_bytes(b"show")

            arr_cfg = Path(tmp, "arr-config.xml")
            arr_cfg.write_text("<Config><ApiKey>test-key-123</ApiKey></Config>", encoding="utf-8")

            torrents = [
                # 1. qwen torrent stopped complete -> deleteFiles="false" + release_qwen_path_fn
                {
                    "hash": "h_qwen",
                    "name": "Qwen.Movie",
                    "category": "qwen",
                    "state": "stoppedUP",
                    "progress": 1.0,
                    "ratio": 1.05,
                    "seeding_time": 3600,
                    "content_path": str(solo),
                },
                # 2. radarr hardlinked torrent met 24h limit (stoppedUP) -> deleteFiles="true"
                {
                    "hash": "h_radarr_hl",
                    "name": "Radarr.HL",
                    "category": "radarr",
                    "state": "stoppedUP",
                    "progress": 1.0,
                    "ratio": 0.2,
                    "seeding_time": 90_000,
                    "content_path": str(hl_src),
                },
                # 3. tv-sonarr non-hardlinked torrent met ratio 1.0 (stoppedUP) & Arr imported -> deleteFiles="false"
                {
                    "hash": "h_sonarr_imp",
                    "name": "Sonarr.Imported",
                    "category": "tv-sonarr",
                    "state": "stoppedUP",
                    "progress": 1.0,
                    "ratio": 1.1,
                    "seeding_time": 1000,
                    "content_path": str(solo),
                },
                # 4. Active seeding torrent not yet at limit (20h seeded, 4h left) -> stays, schedules exact wakeup
                {
                    "hash": "h_still_seeding",
                    "name": "Still.Seeding",
                    "category": "radarr",
                    "state": "uploading",
                    "progress": 1.0,
                    "ratio": 0.1,
                    "seeding_time": 72_000,  # 20h -> 4h (14400s) left
                    "upspeed": 0,
                    "size": 10_000_000_000,
                    "content_path": str(hl_src),
                },
            ]

            def _fake_qbt(endpoint, **params):
                if endpoint == "torrents/info":
                    return list(torrents)
                if endpoint == "torrents/delete":
                    deleted_calls.append((str(params["hashes"]), str(params["deleteFiles"])))
                    return {}
                return []

            def _fake_arr_req(method, url, key):
                self.assertEqual(key, "test-key-123")
                if "downloadId=H_SONARR_IMP" in url:
                    return {"records": [{"eventType": "downloadFolderImported", "downloadId": "H_SONARR_IMP"}]}
                return {"records": []}

            mgr = media_lifecycle.SeedingLifecycleManager(
                qbt_fn=_fake_qbt,
                is_hdd_mounted_fn=lambda: True,
                arr_apps=[("radarr", 7878, arr_cfg), ("sonarr", 8989, arr_cfg)],
                arr_req_fn=_fake_arr_req,
                release_qwen_path_fn=lambda cp: released_qwen_paths.append(cp) or True,
            )
            res = mgr.check_once()
            self.assertEqual(res["qwen"], ["Qwen.Movie"])
            self.assertEqual(res["arr"], ["Radarr.HL", "Sonarr.Imported"])
            self.assertEqual(
                deleted_calls,
                [
                    ("h_qwen", "false"),
                    ("h_radarr_hl", "true"),
                    ("h_sonarr_imp", "false"),
                ],
            )
            self.assertEqual(released_qwen_paths, [str(solo)])
            self.assertIsNotNone(res["next_wait_s"])
            self.assertAlmostEqual(res["next_wait_s"], 14_400.0, delta=60.0)

            # With 0 seeding torrents -> next_wait_s is None (sleeps indefinitely!)
            mgr_idle = media_lifecycle.SeedingLifecycleManager(
                qbt_fn=lambda endpoint, **_kw: [] if endpoint == "torrents/info" else {},
                is_hdd_mounted_fn=lambda: True,
            )
            res_idle = mgr_idle.check_once()
            self.assertEqual(res_idle["qwen"], [])
            self.assertEqual(res_idle["arr"], [])
            self.assertIsNone(res_idle["next_wait_s"])

    def test_arr_stalled_cleaner_parity_grace_progress_reset_and_disarm(self):
        deleted_urls: list[str] = []
        now_box = [1000.0]

        with tempfile.TemporaryDirectory() as tmp:
            state_path = Path(tmp, "stalled-state.json")
            arr_cfg = Path(tmp, "radarr.xml")
            queue_records = [
                {
                    "id": 101,
                    "movieId": 55,
                    "title": "Stalled Movie",
                    "downloadId": "HASH1",
                    "trackedDownloadStatus": "warning",
                    "statusMessages": [{"messages": ["The download is stalled with no connections"]}],
                    "sizeleft": 1_000_000,
                }
            ]

            def _fake_api(method, url, key):
                self.assertEqual(key, "arr-key")
                if method == "GET" and "/api/v3/queue" in url:
                    return {"records": list(queue_records)}
                if method == "DELETE":
                    deleted_urls.append(url)
                    return {}
                return {}

            cleaner = media_lifecycle.ArrStalledCleaner(
                apps=[("radarr", 7878, arr_cfg)],
                state_file=state_path,
                grace_seconds=1800,
                active_check_s=300.0,
                api_req_fn=_fake_api,
                key_loader_fn=lambda _p: "arr-key",
                clock_fn=lambda: now_box[0],
            )

            # T=1000: First seen stalled -> tracked, NOT deleted yet; armed
            r1 = cleaner.check_once()
            self.assertEqual(r1["removed"], [])
            self.assertEqual(r1["stalled_count"], 1)
            self.assertEqual(r1["next_wait_s"], 300.0)
            self.assertEqual(deleted_urls, [])

            # T=2000: sizeleft decreased -> progress resets grace timer! Not deleted.
            now_box[0] = 2000.0
            queue_records[0]["sizeleft"] = 800_000
            r2 = cleaner.check_once()
            self.assertEqual(r2["removed"], [])
            self.assertEqual(deleted_urls, [])

            # T=3805: 1805s elapsed with no progress -> deleted with removeFromClient=true&blocklist=true&skipRedownload=false!
            now_box[0] = 3805.0
            r3 = cleaner.check_once()
            self.assertEqual(r3["removed"], ["radarr:Stalled Movie"])
            self.assertEqual(len(deleted_urls), 1)
            self.assertIn("/api/v3/queue/101?removeFromClient=true&blocklist=true&skipRedownload=false", deleted_urls[0])

            # Empty queue -> next_wait_s is None (disarmed, sleeps indefinitely!)
            queue_records.clear()
            now_box[0] = 3900.0
            r4 = cleaner.check_once()
            self.assertEqual(r4["removed"], [])
            self.assertIsNone(r4["next_wait_s"])


# ---------------------------------------------------------------- Unified SSE HTTP endpoint integration test


class UnifiedSseHttpIntegrationTests(unittest.TestCase):
    def test_unified_stream_endpoint_sends_connected_initial_snapshot_and_live_event(self):
        bus = event_bus.TopicEventBus()
        bus.register_topic_hooks(
            "space_jobs",
            snapshot_fn=lambda _qs: ("space_jobs", {"jobs": [{"id": "j1", "status": "copying"}], "ts": 1}),
        )

        srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        port = srv.server_address[1]
        t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.1}, daemon=True)
        t.start()
        try:
            with mock.patch.object(pcapi, "EVENT_BUS", bus), \
                 mock.patch.object(pcapi, "_ensure_event_bus_wired", lambda: None), \
                 mock.patch.object(pcapi, "SSE_KEEPALIVE_SEC", 0.5), \
                 mock.patch.object(pcapi, "local_token_authorized", return_value=True):
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                conn.request("GET", "/pc/api/stream?topics=space_jobs")
                resp = conn.getresponse()
                self.assertEqual(resp.status, 200)
                self.assertIn("text/event-stream", resp.getheader("Content-Type", ""))

                def _read_event():
                    ev_name = None
                    data = None
                    while True:
                        raw = resp.fp.readline()
                        if not raw:
                            break
                        line = raw.decode("utf-8").rstrip("\r\n")
                        if not line:
                            if ev_name is not None:
                                return ev_name, json.loads(data or "{}")
                            continue
                        if line.startswith("event:"):
                            ev_name = line[6:].strip()
                        elif line.startswith("data:"):
                            data = line[5:].strip()
                    return None, None

                e1, d1 = _read_event()
                self.assertEqual(e1, "connected")
                self.assertEqual(d1["topics"], ["space_jobs"])

                e2, d2 = _read_event()
                self.assertEqual(e2, "space_jobs")
                self.assertEqual(d2["jobs"][0]["id"], "j1")

                # Live pushed event arrives immediately
                bus.publish("space_jobs", "space_jobs", {"jobs": [{"id": "j1", "status": "done"}], "ts": 2})
                e3, d3 = _read_event()
                self.assertEqual(e3, "space_jobs")
                self.assertEqual(d3["jobs"][0]["status"], "done")
                conn.close()
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
