"""Tests for EchoBridge, PresenceEngine, SceneRunner, NOTIFY 'echo' channel, and pc-api HTTP routes."""

import datetime
import http.client
import json
import os
import stat
import sys
import tempfile
import threading
import unittest
from dataclasses import dataclass, field
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import echo_bridge
import pcapi
import presence
import scenes


IST = datetime.timezone(datetime.timedelta(hours=5, minutes=30))


@dataclass
class FakeAmazonDevice:
    serial_number: str
    account_name: str
    device_type: str = "A3S5BH2HU6VAYF"
    model: str = "Echo Dot"
    online: bool = True
    device_cluster_members: dict = field(default_factory=dict)


class FakeLoginManager:
    def __init__(self, login_data=None):
        self.login_data = login_data or {"site": "amazon.in", "cookies": {"ubid-acbin": "fake"}}
        self.stored_calls = 0
        self.interactive_calls = []

    async def login_mode_stored_data(self):
        self.stored_calls += 1
        return dict(self.login_data)

    async def login_mode_interactive(self, otp_code):
        self.interactive_calls.append(otp_code)
        return dict(self.login_data)


class FakeAmazonApi:
    def __init__(self, devices):
        self.devices = devices
        self.login = FakeLoginManager()
        self.spoken = []
        self.announced = []
        self.commands = []
        self.dnd_calls = []

    async def get_devices_data(self):
        return dict(self.devices)

    async def call_alexa_speak(self, device, text):
        self.spoken.append((device.serial_number, text))

    async def call_alexa_announcement(self, device, text, display_text=None):
        members = dict(getattr(device, "device_cluster_members", {}) or {})
        self.announced.append((device.serial_number, text, display_text, members))

    async def call_alexa_text_command(self, device, phrase):
        self.commands.append((device.serial_number, phrase))

    async def set_do_not_disturb(self, device, enable):
        self.dnd_calls.append((device.serial_number, bool(enable)))


def _make_configured_bridge(tmpdir, *, devices=None, pinned_serial="AYUSH-SERIAL-001", clock_dt=None, presence_state="home"):
    cfg_path = os.path.join(tmpdir, "echo-config.json")
    auth_path = os.path.join(tmpdir, "echo-auth.json")
    state_dir = os.path.join(tmpdir, "echo-state")

    if devices is None:
        devices = {
            "AYUSH-SERIAL-001": FakeAmazonDevice(
                serial_number="AYUSH-SERIAL-001",
                account_name="Ayush's Echo Dot",
                device_cluster_members={"AYUSH-SERIAL-001": "A3S5BH2HU6VAYF"},
            ),
            "SHIVAM-SERIAL-999": FakeAmazonDevice(
                serial_number="SHIVAM-SERIAL-999",
                account_name="Shivam's Echo Dot",
                device_cluster_members={"SHIVAM-SERIAL-999": "A3S5BH2HU6VAYF"},
            ),
        }

    fake_api = FakeAmazonApi(devices)
    with open(cfg_path, "w", encoding="utf-8") as f:
        json.dump({
            "pinned_serial": pinned_serial,
            "pinned_device_name": "Ayush's Echo Dot",
            "bedroom_light_name": "Ayush's Bedroom Light",
            "quiet_hours": {"enabled": True, "start": "23:30", "end": "08:00", "timezone": "Asia/Kolkata"},
            "presence_gating": True,
        }, f)
    with open(auth_path, "w", encoding="utf-8") as f:
        json.dump({
            "email": "ayush@example.com",
            "password": "redacted",
            "login_data": {"site": "amazon.in", "access_token": "tok"},
        }, f)

    state_holder = {"dt": clock_dt or datetime.datetime(2026, 12, 16, 14, 0, tzinfo=IST), "presence": presence_state}

    bridge = echo_bridge.EchoBridge(
        config_path=cfg_path,
        auth_path=auth_path,
        state_dir=state_dir,
        clock_fn=lambda: state_holder["dt"],
        presence_fn=lambda: state_holder["presence"],
        api_factory=lambda **kw: fake_api,
    )
    return bridge, fake_api, state_holder


class EchoBridgeTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.mkdtemp()

    def test_standby_mode_without_auth_file(self):
        bridge = echo_bridge.EchoBridge(
            config_path=os.path.join(self.tmpdir, "echo-config.json"),
            auth_path=os.path.join(self.tmpdir, "missing-auth.json"),
            state_dir=os.path.join(self.tmpdir, "state"),
        )
        self.addCleanup(bridge.stop)
        st = bridge.status()
        self.assertTrue(st["ok"])
        self.assertFalse(st["configured"])
        self.assertEqual(st["mode"], "standby")
        self.assertEqual(st["bedroom_light_name"], "Ayush's Bedroom Light")
        self.assertEqual(st["expected_ip"], "192.168.0.11")
        self.assertEqual(st["expected_mac"], "08:a6:bc:f4:68:d7")

        code, res = bridge.speak("Hello", force=True)
        self.assertEqual(code, 503)
        self.assertTrue(res["standby"])
        self.assertFalse(res["ok"])

        l_code, l_res = bridge.light_control("dim", brightness=10)
        self.assertEqual(l_code, 503)
        self.assertTrue(l_res["standby"])
        self.assertEqual(l_res["phrase"], "dim Ayush's Bedroom Light to 10 percent")

    def test_serial_isolation_refuses_unpinned_wrong_blocked_and_clusters(self):
        # 1. Unpinned serial refuses to send anything
        bridge_unpinned, api_unpinned, _ = _make_configured_bridge(self.tmpdir, pinned_serial="")
        self.addCleanup(bridge_unpinned.stop)
        code, res = bridge_unpinned.speak("Test", force=True)
        self.assertEqual(code, 503)
        self.assertFalse(res.get("pinned", True))
        self.assertEqual(api_unpinned.spoken, [])

        # 2. Wrong serial override (trying to target Shivam's Echo) is rejected with 403
        d2 = tempfile.mkdtemp(dir=self.tmpdir)
        bridge, fake_api, _ = _make_configured_bridge(d2, pinned_serial="AYUSH-SERIAL-001")
        self.addCleanup(bridge.stop)
        code, res = bridge.speak("Hey", force=True, serial="SHIVAM-SERIAL-999")
        self.assertEqual(code, 403)
        self.assertEqual(fake_api.spoken, [])

        # 3. Attempting to pin Shivam's Echo Dot by serial fails blocked-name isolation check
        d3 = tempfile.mkdtemp(dir=self.tmpdir)
        bridge_shivam, api_shivam, _ = _make_configured_bridge(d3, pinned_serial="SHIVAM-SERIAL-999")
        self.addCleanup(bridge_shivam.stop)
        code, res = bridge_shivam.announce("Wake up", force=True)
        self.assertEqual(code, 403)
        self.assertIn("blocked", res["error"].lower())
        self.assertEqual(api_shivam.announced, [])

        # 4. Multi-device cluster containing another serial is strictly rejected
        d4 = tempfile.mkdtemp(dir=self.tmpdir)
        cluster_devices = {
            "AYUSH-SERIAL-001": FakeAmazonDevice(
                serial_number="AYUSH-SERIAL-001",
                account_name="Ayush's Echo Dot",
                device_cluster_members={
                    "AYUSH-SERIAL-001": "A3S5BH2HU6VAYF",
                    "SHIVAM-SERIAL-999": "A3S5BH2HU6VAYF",
                },
            ),
        }
        bridge_cluster, api_cluster, _ = _make_configured_bridge(d4, devices=cluster_devices)
        self.addCleanup(bridge_cluster.stop)
        code, res = bridge_cluster.announce("Hello", force=True)
        self.assertEqual(code, 403)
        self.assertIn("cluster", res["error"].lower())
        self.assertEqual(api_cluster.announced, [])

        # 5. Valid pinned device succeeds and targets ONLY Ayush's Echo Dot
        code, res = bridge.announce("Dune is ready", display_text="Jellyfin", force=True)
        self.assertEqual(code, 200)
        self.assertTrue(res["delivered"])
        self.assertEqual(res["serial"], "AYUSH-SERIAL-001")
        self.assertEqual(len(fake_api.announced), 1)
        self.assertEqual(fake_api.announced[0][0], "AYUSH-SERIAL-001")
        self.assertEqual(list(fake_api.announced[0][3].keys()), ["AYUSH-SERIAL-001"])

    def test_quiet_hours_and_presence_gating(self):
        bridge, fake_api, holder = _make_configured_bridge(
            self.tmpdir,
            clock_dt=datetime.datetime(2026, 12, 16, 0, 15, tzinfo=IST),  # 00:15 IST (quiet!)
            presence_state="home",
        )
        self.addCleanup(bridge.stop)

        # Suppressed during quiet hours (23:30-08:00 IST)
        self.assertTrue(bridge.is_quiet_hours())
        code, res = bridge.speak("Late alert")
        self.assertEqual(code, 200)
        self.assertTrue(res["skipped"])
        self.assertEqual(res["reason"], "quiet_hours")
        self.assertEqual(fake_api.spoken, [])

        # Urgent/forced speech bypasses quiet hours
        code, res = bridge.speak("Urgent alert", urgent=True)
        self.assertEqual(code, 200)
        self.assertTrue(res["delivered"])
        self.assertEqual(len(fake_api.spoken), 1)

        # Daytime + away -> suppressed with reason="away"
        holder["dt"] = datetime.datetime(2026, 12, 16, 14, 0, tzinfo=IST)
        holder["presence"] = "away"
        self.assertFalse(bridge.is_quiet_hours())
        code, res = bridge.announce("Download done")
        self.assertEqual(code, 200)
        self.assertTrue(res["skipped"])
        self.assertEqual(res["reason"], "away")
        self.assertEqual(fake_api.announced, [])

        # Light control still works even when away or in quiet hours (silent Alexa command)
        code, res = bridge.light_control("off")
        self.assertEqual(code, 200)
        self.assertTrue(res["delivered"])
        self.assertEqual(fake_api.commands[-1], ("AYUSH-SERIAL-001", "turn off Ayush's Bedroom Light"))

        # Daytime + home -> delivered
        holder["presence"] = "home"
        code, res = bridge.announce("Download done")
        self.assertEqual(code, 200)
        self.assertTrue(res["delivered"])
        self.assertEqual(len(fake_api.announced), 1)

        # Manual sleep quiet override at 22:00 IST silences until next 08:00 IST
        holder["dt"] = datetime.datetime(2026, 12, 16, 22, 0, tzinfo=IST)
        self.assertFalse(bridge.is_quiet_hours())
        until_ts = bridge.set_quiet_until_next_end()
        until_dt = datetime.datetime.fromtimestamp(until_ts, tz=IST)
        self.assertEqual((until_dt.day, until_dt.hour, until_dt.minute), (17, 8, 0))
        self.assertTrue(bridge.is_quiet_hours())
        bridge.clear_quiet_override()
        self.assertFalse(bridge.is_quiet_hours())

    def test_config_persistence_permissions_and_totp(self):
        bridge, fake_api, _ = _make_configured_bridge(self.tmpdir)
        self.addCleanup(bridge.stop)
        code, res = bridge.save_config({
            "bedroom_light_name": "Main Ceiling Bulb",
            "quiet_hours": {"start": "23:00", "end": "07:30"},
        })
        self.assertEqual(code, 200)
        mode = stat.S_IMODE(os.stat(bridge.config_path).st_mode)
        self.assertEqual(mode, 0o600)

        code, l_res = bridge.light_control("daylight", brightness=100)
        self.assertEqual(code, 200)
        self.assertEqual(fake_api.commands[-1][1], "set Main Ceiling Bulb to 100 percent daylight")

        # RFC 6238 TOTP test vector ("12345678901234567890" base32 = GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ)
        otp = echo_bridge.generate_totp("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", for_time=59)
        self.assertEqual(otp, "287082")


class PresenceEngineTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.mkdtemp()
        self.cfg_path = os.path.join(self.tmpdir, "presence-config.json")

    def test_five_minute_away_hysteresis_prevents_doze_false_flips(self):
        now = {"t": 1000.0}
        away_events = []
        welcome_events = []
        eng = presence.PresenceEngine(
            config_path=self.cfg_path,
            now_fn=lambda: now["t"],
            on_away=away_events.append,
            on_welcome_home=welcome_events.append,
            sync_hooks=True,
        )

        # Starts unknown, never falsely away
        self.assertEqual(eng.state(), "unknown")

        # Seen at t=1000 -> home
        eng.observe(True, source="lan:icmp")
        self.assertEqual(eng.state(), "home")

        # Missed probes during Android Doze (< 300s) stay HOME in grace window
        for dt in (30.0, 120.0, 240.0, 299.0):
            now["t"] = 1000.0 + dt
            st = eng.observe(False, source="lan:none")
            self.assertEqual(st["state"], "home", f"flipped too early at +{dt}s")
            self.assertTrue(st["in_grace_window"])
            self.assertEqual(away_events, [])

        # Phone wakes briefly from Doze at +299.5s -> countdown completely resets!
        now["t"] = 1299.5
        st = eng.observe(True, source="lan:arp")
        self.assertEqual(st["state"], "home")
        self.assertFalse(st["in_grace_window"])

        # Now actually leave at 1300s: misses for 299s still home, at 300s confirmed away!
        now["t"] = 1598.0
        self.assertEqual(eng.observe(False)["state"], "home")
        self.assertEqual(away_events, [])

        now["t"] = 1600.0
        st = eng.observe(False)
        self.assertEqual(st["state"], "away")
        self.assertEqual(len(away_events), 1)
        self.assertEqual(away_events[0]["to"], "away")

        # Returning after 10 minutes (< 30 min welcome threshold) -> home, NO welcome hook
        now["t"] = 2200.0
        st = eng.observe(True, source="lan:icmp")
        self.assertEqual(st["state"], "home")
        self.assertEqual(welcome_events, [])

        # Leave again immediately via hint, return after 45 min -> fires welcome_home hook!
        now["t"] = 2300.0
        code, _ = eng.handle_hint({"state": "away", "source": "app", "immediate": True})
        self.assertEqual(code, 200)
        self.assertEqual(len(away_events), 2)

        now["t"] = 2300.0 + 2700.0  # 45 minutes later
        eng.observe(True, source="lan:icmp")
        self.assertEqual(eng.state(), "home")
        self.assertEqual(len(welcome_events), 1)
        self.assertGreaterEqual(welcome_events[0]["away_duration_sec"], 2700.0)

    def test_lan_arp_and_icmp_probing(self):
        with open(self.cfg_path, "w", encoding="utf-8") as f:
            json.dump({"phone_mac": "aa:bb:cc:dd:ee:ff", "away_hysteresis_sec": 300}, f)

        def fake_run(cmd, **kw):
            if cmd[:2] == ["ip", "neigh"]:
                return mock.Mock(
                    returncode=0,
                    stdout="192.168.0.14 dev eno1 lladdr aa:bb:cc:dd:ee:ff REACHABLE\n",
                )
            if cmd[0] == "ping":
                # Simulate phone blocking ICMP while responding to ARP
                return mock.Mock(returncode=1, stdout="")
            return mock.Mock(returncode=1, stdout="")

        eng = presence.PresenceEngine(config_path=self.cfg_path, run_fn=fake_run)
        st = eng.poll_once()
        self.assertEqual(st["state"], "home")
        self.assertEqual(st["last_probe"]["method"], "arp")
        self.assertEqual(st["last_probe"]["ip"], "192.168.0.14")


class FakeProjector:
    def __init__(self):
        self.actions = []

    def handle_power_action(self, body):
        self.actions.append(body)
        return 200, {"ok": True, "state": "on" if body.get("action") == "on" else "off", "ip": "192.168.0.22"}


class FakeProjectorRemote:
    def __init__(self):
        self.launched = []
        self.reconnected = 0

    def trigger_reconnect(self):
        self.reconnected += 1

    def handle_launch(self, body):
        self.launched.append(body)
        return 200, {"ok": True, "app": "com.neekhar.jellyfinprojectortv", "transport": "adb"}


class SceneRunnerTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.mkdtemp()
        self.projector = FakeProjector()
        self.remote = FakeProjectorRemote()
        self.alt_speed_calls = []
        self.syncplay_payload = {"groups": []}
        self.downloads_payload = {"downloads": [{"name": "Dune Part Two"}]}
        self.vitals_payload = {"temps": {"cpu": 56.2}, "mem": {"pct": 42.1}}

    def _make_runner(self, bridge):
        return scenes.SceneRunner(
            projector_fn=lambda: self.projector,
            projector_remote_fn=lambda: self.remote,
            set_alt_speed_fn=lambda en: (self.alt_speed_calls.append(en) or (200, {"ok": True, "alt_speed": en})),
            echo_fn=lambda: bridge,
            syncplay_groups_fn=lambda: (200, self.syncplay_payload),
            downloads_fn=lambda: self.downloads_payload,
            vitals_fn=lambda: self.vitals_payload,
            clock_fn=lambda: datetime.datetime(2026, 12, 16, 8, 15, tzinfo=IST),
        )

    def test_movie_night_ready_and_standby(self):
        bridge, fake_api, _ = _make_configured_bridge(self.tmpdir)
        self.addCleanup(bridge.stop)
        runner = self._make_runner(bridge)

        code, res = runner.run("movie-night")
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertFalse(res["partial"])
        self.assertEqual(self.projector.actions[-1], {"action": "on"})
        self.assertEqual(self.remote.reconnected, 1)
        self.assertEqual(self.remote.launched[-1], {"app": "jellyfin"})
        self.assertEqual(self.alt_speed_calls[-1], True)
        self.assertEqual(fake_api.commands[-1], ("AYUSH-SERIAL-001", "dim Ayush's Bedroom Light to 10 percent"))
        self.assertEqual(fake_api.spoken[-1], ("AYUSH-SERIAL-001", "Cinema mode ready."))

        # In standby mode (no echo-auth.json), movie-night STILL succeeds cleanly!
        standby_bridge = echo_bridge.EchoBridge(
            config_path=os.path.join(self.tmpdir, "missing-cfg.json"),
            auth_path=os.path.join(self.tmpdir, "missing-auth.json"),
        )
        self.addCleanup(standby_bridge.stop)
        runner_standby = self._make_runner(standby_bridge)
        code, res = runner_standby.run("movie-night")
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(res["steps"]["light"]["status"], "standby")
        self.assertEqual(res["steps"]["echo"]["status"], "standby")

    def test_watch_together_detects_amrita_syncplay_room(self):
        bridge, fake_api, _ = _make_configured_bridge(self.tmpdir)
        self.addCleanup(bridge.stop)
        runner = self._make_runner(bridge)

        # Case 1: Amrita's room is live
        self.syncplay_payload = {
            "groups": [{
                "groupId": "g1",
                "participants": ["Amrita"],
                "nowPlaying": {"title": "Severance"},
            }]
        }
        code, res = runner.run("watch-together")
        self.assertEqual(code, 200)
        self.assertTrue(res["syncplay"]["amrita_live"])
        self.assertIn("Amrita's SyncPlay room is live with Severance", fake_api.announced[-1][1])

        # Case 2: No SyncPlay room live
        self.syncplay_payload = {"groups": []}
        code, res = runner.run("watch-together")
        self.assertEqual(code, 200)
        self.assertFalse(res["syncplay"]["amrita_live"])
        self.assertIn("not live yet", fake_api.announced[-1][1])

    def test_sleep_focus_and_good_morning_scenes(self):
        bridge, fake_api, holder = _make_configured_bridge(
            self.tmpdir,
            clock_dt=datetime.datetime(2026, 12, 16, 22, 30, tzinfo=IST),
        )
        self.addCleanup(bridge.stop)
        runner = self._make_runner(bridge)

        # Sleep: sleeps projector, turns off light, UNCAPS qBittorrent (alt_speed=False), DND=True + quiet hours
        code, res = runner.run("sleep")
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(self.projector.actions[-1], {"action": "off"})
        self.assertEqual(self.alt_speed_calls[-1], False)
        self.assertEqual(fake_api.commands[-1], ("AYUSH-SERIAL-001", "turn off Ayush's Bedroom Light"))
        self.assertEqual(fake_api.dnd_calls[-1], ("AYUSH-SERIAL-001", True))
        self.assertTrue(bridge.is_quiet_hours())

        # Good Morning: disables quiet hours & DND, turns on light, speaks morning briefing
        holder["dt"] = datetime.datetime(2026, 12, 17, 8, 15, tzinfo=IST)
        code, res = runner.run("good-morning", {"weather": "24 degrees and sunny in Bengaluru"})
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertFalse(bridge.is_quiet_hours())
        self.assertEqual(fake_api.dnd_calls[-1], ("AYUSH-SERIAL-001", False))
        self.assertEqual(fake_api.commands[-1], ("AYUSH-SERIAL-001", "set Ayush's Bedroom Light to 80 percent"))
        self.assertIn("Good morning Ayush", res["briefing"])
        self.assertIn("24 degrees and sunny", res["briefing"])
        self.assertIn("Dune Part Two", res["briefing"])
        self.assertIn("56 degrees", res["briefing"])
        self.assertEqual(fake_api.spoken[-1][1], res["briefing"])

        # Focus: sleeps projector, sets daylight light, silences non-critical alerts
        code, res = runner.run("focus")
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(self.projector.actions[-1], {"action": "off"})
        self.assertEqual(fake_api.commands[-1], ("AYUSH-SERIAL-001", "set Ayush's Bedroom Light to 100 percent daylight"))
        # Non-urgent alert is now suppressed by focus mode
        s_code, s_res = bridge.speak("Non-urgent ping")
        self.assertEqual(s_code, 200)
        self.assertTrue(s_res["skipped"])
        self.assertEqual(s_res["reason"], "focus_silenced")

        # Unknown scene returns 404
        self.assertEqual(runner.run("nonexistent")[0], 404)


class FakePush:
    def __init__(self):
        self.sent = []
        self.root = []
        self.tokens = {"t1": {}}

    def configured(self):
        return True

    def status(self, token=None):
        return {"configured": True, "devices": 1}

    def notify(self, nid, title, body, extra=None):
        self.sent.append((nid, title, body, extra or {}))

    def on_root_event(self, t, r):
        self.root.append((t, r))


class NotifyEchoChannelTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.mkdtemp()
        self.push = FakePush()

    def test_echo_channel_defaults_off_persists_and_respects_gating(self):
        self.assertEqual(pcapi.CHANNELS, ("app", "echo"))

        # Unconfigured Echo -> master OFF and every category OFF
        unconf_bridge = echo_bridge.EchoBridge(
            config_path=os.path.join(self.tmpdir, "u-cfg.json"),
            auth_path=os.path.join(self.tmpdir, "u-auth.json"),
        )
        self.addCleanup(unconf_bridge.stop)
        n_unconf = pcapi.Notify(self.push, data_dir=os.path.join(self.tmpdir, "d0"), echo=unconf_bridge)
        st0 = n_unconf.settings()
        self.assertEqual(st0["masters"], {"app": True, "echo": False})
        self.assertTrue(all(not c["echo"] for c in st0["categories"]))
        self.assertEqual(n_unconf.test("echo")[0], 503)

        # Configured Echo -> categories STILL default OFF until explicitly enabled!
        d1 = tempfile.mkdtemp(dir=self.tmpdir)
        bridge, fake_api, holder = _make_configured_bridge(d1)
        self.addCleanup(bridge.stop)
        data_dir = os.path.join(self.tmpdir, "d1")
        n = pcapi.Notify(self.push, data_dir=data_dir, echo=bridge)
        st1 = n.settings()
        self.assertEqual(st1["masters"], {"app": True, "echo": True})
        self.assertTrue(all(not c["echo"] for c in st1["categories"]))

        code, res = n.send("available", "Ready to watch", "Dune Part Two")
        self.assertEqual(code, 200)
        self.assertEqual(res["echo"], "off")
        self.assertEqual(fake_api.announced, [])

        # Enable echo for 'available' and verify persistence + delivery
        code, _ = n.update({"categories": {"available": {"echo": True}}})
        self.assertEqual(code, 200)
        n_reloaded = pcapi.Notify(self.push, data_dir=data_dir, echo=bridge)
        self.assertEqual(n_reloaded.wants("available")["echo"], True)
        self.assertEqual(n_reloaded.wants("system")["echo"], False)

        # Daytime + home -> delivered
        code, res = n_reloaded.send("available", "Ready to watch", "Dune Part Two is ready")
        self.assertEqual(code, 200)
        self.assertEqual(res["echo"], "sent")
        self.assertEqual(len(fake_api.announced), 1)
        self.assertIn("Dune Part Two", fake_api.announced[-1][1])

        # Quiet hours -> skipped
        holder["dt"] = datetime.datetime(2026, 12, 16, 23, 45, tzinfo=IST)
        code, res = n_reloaded.send("available", "Ready to watch", "Late movie")
        self.assertEqual(code, 200)
        self.assertEqual(res["echo"], "skipped:quiet_hours")
        self.assertEqual(len(fake_api.announced), 1)

        # Away -> skipped
        holder["dt"] = datetime.datetime(2026, 12, 16, 15, 0, tzinfo=IST)
        holder["presence"] = "away"
        code, res = n_reloaded.send("available", "Ready to watch", "Away movie")
        self.assertEqual(code, 200)
        self.assertEqual(res["echo"], "skipped:away")
        self.assertEqual(len(fake_api.announced), 1)

        # Echo test endpoint works (forced)
        t_code, t_res = n_reloaded.test("echo")
        self.assertEqual(t_code, 200)
        self.assertTrue(t_res["delivered"])


class HttpRoutesTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmpdir = tempfile.mkdtemp()
        cls.orig_local_token = pcapi.LOCAL_TOKEN_FILE
        cls.orig_api_token = pcapi.API_TOKEN_FILE
        cls.orig_echo = pcapi.ECHO
        cls.orig_presence = pcapi.PRESENCE
        cls.orig_scenes = pcapi.SCENES
        cls.orig_notify = pcapi.NOTIFY
        cls.orig_push = pcapi.PUSH

        pcapi.LOCAL_TOKEN_FILE = os.path.join(cls.tmpdir, "local-token")
        pcapi.API_TOKEN_FILE = os.path.join(cls.tmpdir, "api-token")
        with open(pcapi.API_TOKEN_FILE, "w", encoding="utf-8") as f:
            f.write("test-api-token-1234567890\n")

        cls.local_tok = pcapi.local_token()
        cls.api_tok = "test-api-token-1234567890"

        cls.pres = presence.PresenceEngine(
            config_path=os.path.join(cls.tmpdir, "presence.json"),
            sync_hooks=True,
        )
        cls.bridge, cls.fake_api, cls.holder = _make_configured_bridge(cls.tmpdir)
        cls.bridge.set_presence_fn(cls.pres.state)

        cls.proj = FakeProjector()
        cls.remote = FakeProjectorRemote()
        cls.alt_speeds = []
        cls.runner = scenes.SceneRunner(
            projector_fn=lambda: cls.proj,
            projector_remote_fn=lambda: cls.remote,
            set_alt_speed_fn=lambda en: (cls.alt_speeds.append(en) or (200, {"ok": True, "alt_speed": en})),
            echo_fn=lambda: cls.bridge,
            syncplay_groups_fn=lambda: (200, {"groups": []}),
            downloads_fn=lambda: {"downloads": []},
            vitals_fn=lambda: {"temps": {"cpu": 52}, "mem": {"pct": 38}},
        )
        pcapi.PRESENCE = cls.pres
        pcapi.ECHO = cls.bridge
        pcapi.SCENES = cls.runner
        pcapi.PUSH = FakePush()
        pcapi.NOTIFY = pcapi.Notify(pcapi.PUSH, data_dir=os.path.join(cls.tmpdir, "notify"), echo=cls.bridge)

        cls.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        cls.port = cls.srv.server_address[1]
        cls.thread = threading.Thread(target=cls.srv.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown()
        cls.srv.server_close()
        cls.bridge.stop()
        pcapi.LOCAL_TOKEN_FILE = cls.orig_local_token
        pcapi.API_TOKEN_FILE = cls.orig_api_token
        pcapi.ECHO = cls.orig_echo
        pcapi.PRESENCE = cls.orig_presence
        pcapi.SCENES = cls.orig_scenes
        pcapi.NOTIFY = cls.orig_notify
        pcapi.PUSH = cls.orig_push

    def _req(self, method, path, body=None, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        hdrs = dict(headers or {})
        raw = b""
        if body is not None:
            raw = json.dumps(body).encode("utf-8")
            hdrs["Content-Type"] = "application/json"
            hdrs["Content-Length"] = str(len(raw))
        conn.request(method, path, body=raw if body is not None else None, headers=hdrs)
        resp = conn.getresponse()
        data = json.loads(resp.read().decode("utf-8") or "{}")
        conn.close()
        return resp.status, data

    def test_auth_and_endpoints(self):
        # Unauthenticated rejected
        self.assertEqual(self._req("GET", "/pc/api/echo/status")[0], 403)
        self.assertEqual(self._req("POST", "/pc/api/scenes/movie-night", {})[0], 403)

        local_h = {"X-PC-Local-Token": self.local_tok}
        api_h = {"Authorization": f"Bearer {self.api_tok}"}

        # GET /pc/api/echo/status with api-token
        code, st = self._req("GET", "/pc/api/echo/status", headers=api_h)
        self.assertEqual(code, 200)
        self.assertEqual(st["mode"], "ready")
        self.assertEqual(st["pinned_serial"], "AYUSH-SERIAL-001")

        # POST /pc/api/scenes/movie-night with X-PC-Local-Token (empty body like Matterbridge)
        code, res = self._req("POST", "/pc/api/scenes/movie-night", headers=local_h)
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(res["scene"], "movie-night")
        self.assertEqual(self.alt_speeds[-1], True)

        # POST /pc/api/presence/hint drives Echo presence gating
        code, res = self._req("POST", "/pc/api/presence/hint", {"state": "away", "immediate": True}, headers=api_h)
        self.assertEqual(code, 200)
        self.assertEqual(res["presence"]["state"], "away")

        code, res = self._req("POST", "/pc/api/echo/speak", {"text": "Should skip while away"}, headers=api_h)
        self.assertEqual(code, 200)
        self.assertTrue(res["skipped"])
        self.assertEqual(res["reason"], "away")

        # Mark home and speak succeeds
        self._req("POST", "/pc/api/presence/hint", {"state": "home"}, headers=api_h)
        code, res = self._req("POST", "/pc/api/echo/speak", {"text": "Welcome back"}, headers=api_h)
        self.assertEqual(code, 200)
        self.assertTrue(res["delivered"])

        # Wrong serial via HTTP rejected with 403
        code, _ = self._req(
            "POST",
            "/pc/api/echo/announce",
            {"text": "Nope", "serial": "SHIVAM-SERIAL-999", "force": True},
            headers=api_h,
        )
        self.assertEqual(code, 403)

        # Echo DND endpoint
        code, res = self._req("POST", "/pc/api/echo/dnd", {"enabled": True}, headers=local_h)
        self.assertEqual(code, 200)
        self.assertTrue(res["dnd"])
        self._req("POST", "/pc/api/echo/dnd", {"enabled": False}, headers=local_h)

        # Echo command endpoint
        code, res = self._req("POST", "/pc/api/echo/command", {"phrase": "set volume to 3"}, headers=api_h)
        self.assertEqual(code, 200)
        self.assertTrue(res["delivered"])

        # GET /pc/api/scenes and GET /pc/api/presence
        self.assertEqual(self._req("GET", "/pc/api/scenes", headers=api_h)[0], 200)
        code, p = self._req("GET", "/pc/api/presence", headers=api_h)
        self.assertEqual(code, 200)
        self.assertEqual(p["state"], "home")


if __name__ == "__main__":
    unittest.main()
