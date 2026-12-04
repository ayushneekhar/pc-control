import os
import socket
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

SERVER_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if SERVER_DIR not in sys.path:
    sys.path.insert(0, SERVER_DIR)

import pcapi
import projector


class FakeSocket:
    def __init__(self, family, typ):
        self.family = family
        self.typ = typ
        self.opts = []
        self.sent = []
        self.closed = False

    def setsockopt(self, level, optname, value):
        self.opts.append((level, optname, value))

    def sendto(self, data, addr):
        self.sent.append((data, addr))
        return len(data)

    def close(self):
        self.closed = True


class FakeConn:
    def __init__(self):
        self.closed = False

    def close(self):
        self.closed = True


class FakeClock:
    def __init__(self, start=100.0):
        self.now = start
        self.epoch = 1700000000.0

    def monotonic(self):
        return self.now

    def time(self):
        return self.epoch + self.now

    def sleep(self, secs):
        self.now += secs


def _cp(stdout="", stderr="", returncode=0):
    return subprocess.CompletedProcess(args=[], returncode=returncode, stdout=stdout, stderr=stderr)


class ProjectorUnitTests(unittest.TestCase):
    def test_mac_and_wol_packet(self):
        self.assertEqual(projector.normalize_mac("42-26-1C-59-68-4C"), "42:26:1c:59:68:4c")
        self.assertIsNone(projector.normalize_mac("not-a-mac"))
        pkt = projector.build_wol_packet("42:26:1c:59:68:4c")
        self.assertEqual(len(pkt), 102)
        self.assertEqual(pkt[:6], b"\xff" * 6)
        self.assertEqual(pkt[6:], bytes.fromhex("42261c59684c") * 16)
        with self.assertRaises(ValueError):
            projector.build_wol_packet("zz:zz:zz:zz:zz:zz")

    def test_parse_ip_neigh_prefers_reachable_over_stale(self):
        out = "\n".join([
            "192.168.0.19 dev wlo1 lladdr 42:26:1c:59:68:4c STALE",
            "192.168.0.55 dev wlo1 lladdr 42:26:1c:59:68:4c FAILED",
            "192.168.0.2 dev wlo1 lladdr 42:26:1c:59:68:4c REACHABLE",
        ])
        self.assertEqual(projector.parse_ip_neigh_for_mac(out, "42:26:1c:59:68:4c"), "192.168.0.2")

    def test_parse_proc_arp(self):
        arp = (
            "IP address       HW type     Flags       HW address            Mask     Device\n"
            "192.168.0.19     0x1         0x0         42:26:1c:59:68:4c     *        wlo1\n"
            "192.168.0.2      0x1         0x2         42:26:1c:59:68:4c     *        wlo1\n"
        )
        self.assertEqual(projector.parse_proc_arp_for_mac(arp, "42:26:1c:59:68:4c"), "192.168.0.2")

    def test_parse_wakefulness(self):
        self.assertEqual(projector.parse_wakefulness("  mWakefulness=Awake\n"), "on")
        self.assertEqual(projector.parse_wakefulness("  mWakefulness=Asleep\n"), "asleep")
        self.assertEqual(projector.parse_wakefulness("  mWakefulness=Dozing\n"), "asleep")
        self.assertEqual(projector.parse_wakefulness("  mScreenState=ON\n"), "on")
        self.assertEqual(projector.parse_wakefulness("  mScreenState=OFF\n"), "asleep")
        self.assertIsNone(projector.parse_wakefulness("nothing here"))

    def test_resolve_ip_discovers_and_persists_dhcp_change(self):
        cfg = {"projector_ip": "192.168.0.19"}
        saved = []

        def fake_run(cmd, **kwargs):
            if cmd[:3] == ["ip", "-4", "neigh"]:
                return _cp("192.168.0.2 dev wlo1 lladdr 42:26:1c:59:68:4c REACHABLE\n")
            return _cp("", returncode=1)

        ctrl = projector.ProjectorController(
            config_fn=lambda: cfg,
            save_config_fn=lambda updates: (cfg.update(updates), saved.append(updates)),
            subprocess_run=fake_run,
        )
        ip = ctrl.resolve_ip()
        self.assertEqual(ip, "192.168.0.2")
        self.assertEqual(cfg["projector_ip"], "192.168.0.2")
        self.assertEqual(len(saved), 1)

    def test_resolve_ip_falls_back_to_proc_arp_then_config(self):
        cfg = {"projector_ip": "192.168.0.44"}
        with tempfile.NamedTemporaryFile("w", delete=False) as tf:
            tf.write(
                "IP address HW type Flags HW address Mask Device\n"
                "192.168.0.77 0x1 0x2 42:26:1c:59:68:4c * wlo1\n"
            )
            arp_path = tf.name
        try:
            ctrl = projector.ProjectorController(
                config_fn=lambda: cfg,
                arp_path=arp_path,
                subprocess_run=lambda cmd, **kw: _cp("", returncode=1),
            )
            self.assertEqual(ctrl.resolve_ip(persist=False), "192.168.0.77")
        finally:
            os.unlink(arp_path)

        ctrl2 = projector.ProjectorController(
            config_fn=lambda: cfg,
            arp_path="/nonexistent/arp",
            subprocess_run=lambda cmd, **kw: _cp("", returncode=1),
        )
        self.assertEqual(ctrl2.resolve_ip(persist=False), "192.168.0.44")

    def test_get_status_caches_and_sets_adb_env(self):
        clock = FakeClock()
        adb_calls = []

        def fake_run(cmd, **kwargs):
            if cmd[:3] == ["ip", "-4", "neigh"]:
                return _cp("192.168.0.2 dev wlo1 lladdr 42:26:1c:59:68:4c REACHABLE\n")
            adb_calls.append((cmd, kwargs.get("env", {})))
            if "connect" in cmd:
                return _cp("connected to 192.168.0.2:5555\n")
            if "dumpsys power | grep -m1 mWakefulness" in " ".join(cmd):
                return _cp("  mWakefulness=Awake\n")
            return _cp("")

        ctrl = projector.ProjectorController(
            config_fn=lambda: {"projector_ip": "192.168.0.2"},
            subprocess_run=fake_run,
            tcp_connect_fn=lambda addr, timeout=0.8: FakeConn(),
            monotonic_fn=clock.monotonic,
            time_fn=clock.time,
            sleep_fn=clock.sleep,
            cache_ttl=5.0,
        )

        code, res1 = ctrl.get_status()
        self.assertEqual(code, 200)
        self.assertEqual(res1["state"], "on")
        self.assertFalse(res1["cached"])
        self.assertTrue(res1["adbReachable"])
        self.assertGreaterEqual(len(adb_calls), 2)
        for _cmd, env in adb_calls:
            self.assertEqual(env.get("ADB_MDNS_OPENSCREEN"), "0")

        # Within 5s TTL -> cached, no new ADB calls
        call_count = len(adb_calls)
        clock.sleep(2.0)
        code, res2 = ctrl.get_status()
        self.assertEqual(code, 200)
        self.assertTrue(res2["cached"])
        self.assertEqual(len(adb_calls), call_count)

        # Force refresh bypasses cache
        code, res3 = ctrl.get_status(force_refresh=True)
        self.assertEqual(code, 200)
        self.assertFalse(res3["cached"])
        self.assertGreater(len(adb_calls), call_count)

    def test_power_on_from_deep_standby_sends_wol_and_wakes(self):
        clock = FakeClock()
        sockets = []
        adb_cmds = []
        tcp_attempts = {"n": 0}

        def make_socket(family, typ):
            s = FakeSocket(family, typ)
            sockets.append(s)
            return s

        def fake_tcp(addr, timeout=0.8):
            tcp_attempts["n"] += 1
            if tcp_attempts["n"] < 4:
                raise OSError("timed out")
            return FakeConn()

        def fake_run(cmd, **kwargs):
            if cmd[:3] == ["ip", "-4", "neigh"]:
                return _cp("192.168.0.2 dev wlo1 lladdr 42:26:1c:59:68:4c REACHABLE\n")
            adb_cmds.append(cmd)
            self.assertEqual(kwargs.get("env", {}).get("ADB_MDNS_OPENSCREEN"), "0")
            if "connect" in cmd:
                return _cp("connected to 192.168.0.2:5555\n")
            if "network_wow" in cmd and "get" in cmd:
                return _cp("0\n")
            return _cp("")

        ctrl = projector.ProjectorController(
            config_fn=lambda: {"projector_ip": "192.168.0.2"},
            subprocess_run=fake_run,
            socket_factory=make_socket,
            tcp_connect_fn=fake_tcp,
            monotonic_fn=clock.monotonic,
            time_fn=clock.time,
            sleep_fn=clock.sleep,
            wake_timeout=10.0,
            poll_interval=0.5,
        )

        code, res = ctrl.power_on()
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(res["state"], "on")
        self.assertTrue(res["wolSent"])
        self.assertEqual(res["ip"], "192.168.0.2")

        # Verify WoL magic packet destinations
        self.assertGreaterEqual(len(sockets), 1)
        sent_addrs = [addr for _pkt, addr in sockets[0].sent]
        self.assertIn(("192.168.0.255", 9), sent_addrs)
        self.assertIn(("255.255.255.255", 9), sent_addrs)
        self.assertIn(("192.168.0.2", 9), sent_addrs)
        for pkt, _addr in sockets[0].sent:
            self.assertEqual(len(pkt), 102)

        # Verify KEYCODE_WAKEUP and network_wow put=1 were called
        joined = [" ".join(c) for c in adb_cmds]
        self.assertTrue(any("KEYCODE_WAKEUP" in c for c in joined))
        self.assertTrue(any("settings put global network_wow 1" in c for c in joined))

    def test_power_on_timeout_returns_504(self):
        clock = FakeClock()

        def fake_tcp(addr, timeout=0.8):
            raise OSError("timed out")

        ctrl = projector.ProjectorController(
            config_fn=lambda: {"projector_ip": "192.168.0.2"},
            subprocess_run=lambda cmd, **kw: _cp("", returncode=1),
            socket_factory=lambda f, t: FakeSocket(f, t),
            tcp_connect_fn=fake_tcp,
            monotonic_fn=clock.monotonic,
            time_fn=clock.time,
            sleep_fn=clock.sleep,
            wake_timeout=2.0,
            poll_interval=0.5,
            arp_path="/nonexistent/arp",
        )
        code, res = ctrl.power_on()
        self.assertEqual(code, 504)
        self.assertFalse(res["ok"])
        self.assertEqual(res["state"], "off")
        self.assertIn("did not wake", res["error"])

    def test_power_off_sends_sleep_and_ensures_wow(self):
        clock = FakeClock()
        adb_cmds = []

        def fake_run(cmd, **kwargs):
            if cmd[:3] == ["ip", "-4", "neigh"]:
                return _cp("192.168.0.2 dev wlo1 lladdr 42:26:1c:59:68:4c REACHABLE\n")
            adb_cmds.append(cmd)
            if "connect" in cmd:
                return _cp("already connected to 192.168.0.2:5555\n")
            if "network_wow" in cmd and "get" in cmd:
                return _cp("1\n")
            return _cp("")

        ctrl = projector.ProjectorController(
            config_fn=lambda: {"projector_ip": "192.168.0.2"},
            subprocess_run=fake_run,
            tcp_connect_fn=lambda addr, timeout=0.8: FakeConn(),
            monotonic_fn=clock.monotonic,
            time_fn=clock.time,
            sleep_fn=clock.sleep,
        )

        code, res = ctrl.power_off()
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(res["state"], "asleep")
        joined = [" ".join(c) for c in adb_cmds]
        self.assertTrue(any("KEYCODE_SLEEP" in c for c in joined))
        # network_wow was already 1, so no unnecessary put
        self.assertFalse(any("settings put global network_wow 1" in c for c in joined))

    def test_power_off_when_already_off(self):
        clock = FakeClock()
        ctrl = projector.ProjectorController(
            config_fn=lambda: {"projector_ip": "192.168.0.2"},
            subprocess_run=lambda cmd, **kw: _cp("", returncode=1),
            tcp_connect_fn=lambda addr, timeout=0.8: (_ for _ in ()).throw(OSError("refused")),
            monotonic_fn=clock.monotonic,
            time_fn=clock.time,
            sleep_fn=clock.sleep,
            arp_path="/nonexistent/arp",
        )
        code, res = ctrl.power_off()
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(res["state"], "off")
        self.assertTrue(res["alreadyOff"])

    def test_toggle_and_validation(self):
        ctrl = projector.ProjectorController()
        code, res = ctrl.handle_power_action({"action": "reboot"})
        self.assertEqual(code, 400)
        self.assertFalse(res["ok"])

        with mock.patch.object(ctrl, "get_status", return_value=(200, {"state": "on"})), \
             mock.patch.object(ctrl, "power_off", return_value=(200, {"ok": True, "state": "asleep"})) as m_off:
            code, res = ctrl.handle_power_action({"action": "toggle"})
            self.assertEqual(code, 200)
            m_off.assert_called_once()

        with mock.patch.object(ctrl, "get_status", return_value=(200, {"state": "off"})), \
             mock.patch.object(ctrl, "power_on", return_value=(200, {"ok": True, "state": "on"})) as m_on:
            code, res = ctrl.handle_power_action({"action": "toggle"})
            self.assertEqual(code, 200)
            m_on.assert_called_once()

    def test_pcapi_route_dispatch(self):
        fake_ctrl = mock.MagicMock()
        fake_ctrl.get_status.return_value = (200, {"ok": True, "state": "off"})
        fake_ctrl.handle_power_action.return_value = (200, {"ok": True, "state": "on"})
        with mock.patch.object(pcapi, "_projector_controller", return_value=fake_ctrl):
            code, payload = pcapi.route_round4_get("/api/tv/projector/power", {"refresh": ["1"]})
            self.assertEqual(code, 200)
            self.assertEqual(payload["state"], "off")
            fake_ctrl.get_status.assert_called_once_with(force_refresh=True)

            code, payload = pcapi.route_round4_post("/api/tv/projector/power", {"action": "on"})
            self.assertEqual(code, 200)
            self.assertEqual(payload["state"], "on")
            fake_ctrl.handle_power_action.assert_called_once_with({"action": "on"})

    def test_wake_and_launch_jellyfin_runs_monkey_with_openscreen_disabled(self):
        clock = FakeClock()
        adb_cmds = []

        def fake_run(cmd, **kwargs):
            if cmd[:3] == ["ip", "-4", "neigh"]:
                return _cp("192.168.0.2 dev wlo1 lladdr 42:26:1c:59:68:4c REACHABLE\n")
            adb_cmds.append(cmd)
            self.assertEqual(kwargs.get("env", {}).get("ADB_MDNS_OPENSCREEN"), "0")
            if "connect" in cmd:
                return _cp("connected to 192.168.0.2:5555\n")
            if "network_wow" in cmd and "get" in cmd:
                return _cp("1\n")
            return _cp("Events injected: 1\n")

        ctrl = projector.ProjectorController(
            config_fn=lambda: {"projector_ip": "192.168.0.2"},
            subprocess_run=fake_run,
            tcp_connect_fn=lambda addr, timeout=0.8: FakeConn(),
            monotonic_fn=clock.monotonic,
            time_fn=clock.time,
            sleep_fn=clock.sleep,
        )

        code, res = ctrl.wake_and_launch_jellyfin()
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertTrue(res["jellyfinLaunched"])
        self.assertEqual(res["jellyfinPackage"], "com.neekhar.jellyfinprojectortv")
        joined = [" ".join(c) for c in adb_cmds]
        self.assertTrue(any("KEYCODE_WAKEUP" in c for c in joined))
        self.assertTrue(
            any("monkey -p com.neekhar.jellyfinprojectortv -c android.intent.category.LAUNCHER 1" in c for c in joined)
        )

    def test_launch_jellyfin_falls_back_to_stock_androidtv_leanback(self):
        adb_cmds = []

        def fake_subproc(cmd, capture_output=True, text=True, timeout=None, env=None):
            adb_cmds.append(list(cmd))
            joined = " ".join(cmd)
            if "connect" in cmd:
                return mock.Mock(returncode=0, stdout="connected to 192.168.0.2:5555", stderr="")
            if "com.neekhar.jellyfinprojectortv" in joined:
                return mock.Mock(returncode=252, stdout="** No activities found to run, monkey aborted.", stderr="")
            if "org.jellyfin.androidtv" in joined and "LEANBACK_LAUNCHER" in joined:
                return mock.Mock(returncode=0, stdout="Events injected: 1", stderr="")
            if "org.jellyfin.androidtv" in joined:
                return mock.Mock(returncode=252, stdout="** No activities found to run, monkey aborted.", stderr="")
            return mock.Mock(returncode=0, stdout="", stderr="")

        ctrl = projector.ProjectorController(
            config_fn=lambda: {},
            subprocess_run=fake_subproc,
            tcp_connect_fn=lambda addr, timeout=0.8: mock.MagicMock(),
            sleep_fn=lambda _: None,
        )
        ok, pkg = ctrl.launch_jellyfin(ip="192.168.0.2")
        self.assertTrue(ok)
        self.assertEqual(pkg, "org.jellyfin.androidtv")
        joined = [" ".join(c) for c in adb_cmds]
        self.assertTrue(any("com.neekhar.jellyfinprojectortv" in c for c in joined))
        self.assertTrue(
            any("monkey -p org.jellyfin.androidtv -c android.intent.category.LEANBACK_LAUNCHER 1" in c for c in joined)
        )

    def test_play_on_tv_auto_wake_launches_and_waits_for_session(self):
        movie_id = "0123456789abcdef0123456789abcdef"
        poll_count = {"n": 0}
        dispatched = []

        def fake_get_sessions(key, timeout=10):
            poll_count["n"] += 1
            # 1st call (initial check) + 2nd call (poll 1): no session yet
            if poll_count["n"] < 3:
                return []
            return [{
                "Id": "sess-lumio-new",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": True,
            }]

        def fake_send_cmd(key, sid, item_id, media_type, title="", start_position_ticks=None):
            dispatched.append((sid, item_id, media_type, start_position_ticks))
            return "play"

        fake_ctrl = mock.MagicMock()
        fake_ctrl.projector_name.return_value = "Lumio Arc 7"
        fake_ctrl.wake_and_launch_jellyfin.return_value = (200, {"ok": True, "state": "on", "jellyfinLaunched": True})

        with mock.patch.object(pcapi, "_jellyfin_api_key", return_value="k"), \
             mock.patch.object(pcapi, "_jellyfin_get_sessions", side_effect=fake_get_sessions), \
             mock.patch.object(pcapi, "_jellyfin_send_remote_command", side_effect=fake_send_cmd), \
             mock.patch.object(pcapi, "_projector_controller", return_value=fake_ctrl), \
             mock.patch.object(pcapi, "_PROJECTOR_SESSION_POLL_INTERVAL", 0.01), \
             mock.patch.object(pcapi, "_PROJECTOR_SESSION_WAIT_TIMEOUT", 1.0):
            code, body = pcapi.jellyfin_play_on_tv({
                "jellyfinItemId": movie_id,
                "mediaType": "movie",
                "startPositionTicks": 123450000,
                "sessionId": "projector:wake",
                "deviceName": "Lumio Arc 7",
            })

        self.assertEqual(code, 200)
        self.assertTrue(body["ok"])
        self.assertTrue(body["wokeProjector"])
        self.assertEqual(body["sessionId"], "sess-lumio-new")
        self.assertEqual(body["device"], "Lumio Arc 7")
        fake_ctrl.wake_and_launch_jellyfin.assert_called_once()
        self.assertEqual(dispatched, [("sess-lumio-new", movie_id, "movie", 123450000)])

    def test_play_on_tv_auto_wake_session_timeout_returns_504(self):
        movie_id = "0123456789abcdef0123456789abcdef"
        fake_ctrl = mock.MagicMock()
        fake_ctrl.projector_name.return_value = "Lumio Arc 7"
        fake_ctrl.wake_and_launch_jellyfin.return_value = (200, {"ok": True, "state": "on", "jellyfinLaunched": True})

        with mock.patch.object(pcapi, "_jellyfin_api_key", return_value="k"), \
             mock.patch.object(pcapi, "_jellyfin_get_sessions", return_value=[]), \
             mock.patch.object(pcapi, "_projector_controller", return_value=fake_ctrl), \
             mock.patch.object(pcapi, "_PROJECTOR_SESSION_POLL_INTERVAL", 0.01), \
             mock.patch.object(pcapi, "_PROJECTOR_SESSION_WAIT_TIMEOUT", 0.05):
            code, body = pcapi.jellyfin_play_on_tv({
                "jellyfinItemId": movie_id,
                "mediaType": "movie",
                "autoWake": True,
            })

        self.assertEqual(code, 504)
        self.assertFalse(body["ok"])
        self.assertEqual(body["code"], "tv_session_timeout")

    def test_play_on_tv_auto_wake_failure_returns_projector_error(self):
        movie_id = "0123456789abcdef0123456789abcdef"
        fake_ctrl = mock.MagicMock()
        fake_ctrl.projector_name.return_value = "Lumio Arc 7"
        fake_ctrl.wake_and_launch_jellyfin.return_value = (504, {"ok": False, "error": "Projector did not wake up within 10s"})

        with mock.patch.object(pcapi, "_jellyfin_api_key", return_value="k"), \
             mock.patch.object(pcapi, "_jellyfin_get_sessions", return_value=[]), \
             mock.patch.object(pcapi, "_projector_controller", return_value=fake_ctrl):
            code, body = pcapi.jellyfin_play_on_tv({
                "jellyfinItemId": movie_id,
                "mediaType": "movie",
                "autoWake": True,
            })

        self.assertEqual(code, 504)
        self.assertFalse(body["ok"])
        self.assertEqual(body["code"], "projector_wake_failed")
        self.assertIn("did not wake", body["error"])


if __name__ == "__main__":
    unittest.main()
