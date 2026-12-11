import http.server
import json
import os
import tempfile
import threading
import unittest
import urllib.parse

import sys

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..")))
import pcapi
import watch as watch_mod


class _FakeJellyfinHandler(http.server.BaseHTTPRequestHandler):
    state = {}

    def log_message(self, fmt, *args):
        pass

    def _send_json(self, code, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n > 0 else b""
        return json.loads(raw) if raw.strip() else {}

    def do_GET(self):
        st = self.__class__.state
        u = urllib.parse.urlsplit(self.path)
        auth = self.headers.get("Authorization", "")
        st["calls"].append(("GET", u.path, auth))

        if u.path == "/Users":
            return self._send_json(200, [
                {"Id": "uid-amrita", "Name": "amrita"},
                {"Id": "uid-ayush", "Name": "ayush"},
            ])
        if u.path == "/Users/Me":
            if st.get("valid_token") and f'Token="{st["valid_token"]}"' in auth:
                return self._send_json(200, {"Id": "uid-ayush", "Name": "ayush"})
            return self._send_json(401, {"error": "unauthorized"})
        if u.path == "/SyncPlay/List":
            if st.get("fail_list_once"):
                st["fail_list_once"] = False
                return self._send_json(401, {"error": "expired"})
            return self._send_json(200, st.get("groups", []))
        if u.path == "/Sessions":
            return self._send_json(200, st.get("sessions", []))
        return self._send_json(404, {"error": "not found"})

    def do_POST(self):
        st = self.__class__.state
        u = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(u.query)
        auth = self.headers.get("Authorization", "")
        body = self._read_json()
        st["calls"].append(("POST", u.path, auth))

        if u.path == "/QuickConnect/Initiate":
            st["qc_count"] = st.get("qc_count", 0) + 1
            return self._send_json(200, {"Code": "123456", "Secret": f"sec-{st['qc_count']}"})
        if u.path == "/QuickConnect/Authorize":
            if qs.get("code") == ["123456"] and qs.get("userId") == ["uid-ayush"]:
                return self._send_json(200, True)
            return self._send_json(400, {"error": "bad code"})
        if u.path == "/Users/AuthenticateWithQuickConnect":
            sec = body.get("Secret")
            tok = f"tok-{sec}"
            st["valid_token"] = tok
            return self._send_json(200, {
                "AccessToken": tok,
                "User": {"Id": "uid-ayush", "Name": "ayush"},
            })
        return self._send_json(404, {"error": "not found"})


class _FakeVoiceHandler(http.server.BaseHTTPRequestHandler):
    state = {}

    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        st = self.__class__.state
        if self.path == "/api/voice/rooms":
            code = st.get("status", 200)
            raw_body = st.get("raw_body")
            if raw_body is not None:
                body = raw_body.encode("utf-8")
            else:
                body = json.dumps(st.get("payload", {"rooms": {}})).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(404)
        self.end_headers()


class WatchSyncPlayServerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store_path = os.path.join(self.tmp.name, "syncplay-sessions.json")
        _FakeJellyfinHandler.state = {"calls": [], "qc_count": 0, "groups": [], "sessions": []}
        _FakeVoiceHandler.state = {"status": 200, "payload": {"rooms": {}}}
        self.srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _FakeJellyfinHandler)
        self.port = self.srv.server_address[1]
        self.thr = threading.Thread(target=self.srv.serve_forever, daemon=True)
        self.thr.start()

        self.voice_srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _FakeVoiceHandler)
        self.voice_port = self.voice_srv.server_address[1]
        self.voice_thr = threading.Thread(target=self.voice_srv.serve_forever, daemon=True)
        self.voice_thr.start()

        self.svc = watch_mod.WatchService(
            seerr_client_fn=lambda: None,
            jellyfin_url_fn=lambda: f"http://127.0.0.1:{self.port}",
            jellyfin_key_fn=lambda: "admin-key",
            arr_config_fn=lambda: {},
            preferred_user_fn=lambda: "ayush",
            jellyfin_public_url_fn=lambda: "https://laptop.tail.ts.net:8920",
            syncplay_store_path=self.store_path,
            transcoder_url_fn=lambda: f"http://127.0.0.1:{self.voice_port}",
        )

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        self.voice_srv.shutdown()
        self.voice_srv.server_close()
        self.tmp.cleanup()

    def test_syncplay_session_mints_and_reuses_cached_token(self):
        code, res = self.svc.syncplay_session({"deviceId": "pcc-s23u", "deviceName": "S23 Ultra"})
        self.assertEqual(code, 200)
        self.assertEqual(res["jellyfinUrl"], "https://laptop.tail.ts.net:8920")
        self.assertEqual(res["voiceSignalingUrl"], "wss://laptop.tail.ts.net:8925/api/voice/ws")
        self.assertEqual(res["accessToken"], "tok-sec-1")
        self.assertEqual(res["userId"], "uid-ayush")
        self.assertEqual(res["userName"], "ayush")
        self.assertEqual(res["deviceId"], "pcc-s23u")
        self.assertEqual(_FakeJellyfinHandler.state["qc_count"], 1)

        # Second call reuses cached valid token without re-running QuickConnect
        code2, res2 = self.svc.syncplay_session({"deviceId": "pcc-s23u", "deviceName": "S23 Ultra"})
        self.assertEqual(code2, 200)
        self.assertEqual(res2["accessToken"], "tok-sec-1")
        self.assertEqual(_FakeJellyfinHandler.state["qc_count"], 1)

        # forceRefresh mints a new token
        code3, res3 = self.svc.syncplay_session({"deviceId": "pcc-s23u", "forceRefresh": True})
        self.assertEqual(code3, 200)
        self.assertEqual(res3["accessToken"], "tok-sec-2")
        self.assertEqual(_FakeJellyfinHandler.state["qc_count"], 2)

    def test_syncplay_session_voice_signaling_url_env_override_and_ws_fallback(self):
        old_env = os.environ.get("WATCH_TOGETHER_VOICE_URL")
        try:
            os.environ["WATCH_TOGETHER_VOICE_URL"] = "wss://custom.tail.ts.net:9999/voice"
            code, res = self.svc.syncplay_session({"deviceId": "pcc-s23u", "deviceName": "S23 Ultra"})
            self.assertEqual(code, 200)
            self.assertEqual(res["voiceSignalingUrl"], "wss://custom.tail.ts.net:9999/voice")
        finally:
            if old_env is None:
                os.environ.pop("WATCH_TOGETHER_VOICE_URL", None)
            else:
                os.environ["WATCH_TOGETHER_VOICE_URL"] = old_env

        # Fallback to ws:// when jellyfinUrl is http://
        self.assertEqual(
            watch_mod.WatchService._derive_voice_signaling_url("http://127.0.0.1:8096"),
            "ws://127.0.0.1:8925/api/voice/ws",
        )

    def test_syncplay_session_rejects_invalid_device_id(self):
        code, res = self.svc.syncplay_session({"deviceId": "bad id / ../foo"})
        self.assertEqual(code, 400)
        self.assertIn("error", res)

    def test_syncplay_groups_enriches_from_sessions_and_retries_on_401(self):
        movie_id = "a" * 32
        ep_id = "b" * 32
        series_id = "c" * 32
        _FakeJellyfinHandler.state["fail_list_once"] = True
        _FakeJellyfinHandler.state["groups"] = [
            {
                "GroupId": "grp-1",
                "GroupName": "Amrita's group",
                "State": "Playing",
                "Participants": ["amrita"],
                "LastUpdatedAt": "2026-12-01T15:00:00Z",
            },
            {
                "GroupId": "grp-2",
                "GroupName": "Movie Night",
                "State": "Paused",
                "Participants": ["Ayush", "amrita"],
                "LastUpdatedAt": "2026-12-01T15:01:00Z",
            },
        ]
        _FakeJellyfinHandler.state["sessions"] = [
            {
                "Id": "sess-observer",
                "UserName": "ayush",
                "DeviceId": watch_mod.SYNCPLAY_OBSERVER_DEVICE_ID,
                "DeviceName": "PC Control Observer",
                "Client": "PC Control",
            },
            {
                "Id": "sess-amrita-wt",
                "UserName": "amrita",
                "DeviceId": "wt-mac",
                "DeviceName": "Amrita MacBook",
                "Client": "Watch Together",
                "NowPlayingItem": {
                    "Id": ep_id,
                    "Type": "Episode",
                    "Name": "Pilot",
                    "SeriesName": "Severance",
                    "SeriesId": series_id,
                    "ParentIndexNumber": 1,
                    "IndexNumber": 1,
                },
                "PlayState": {"PositionTicks": 120_000_000},
            },
            {
                "Id": "sess-ayush-proj",
                "UserName": "ayush",
                "DeviceId": "lumio-1",
                "DeviceName": "Lumio Arc 7",
                "Client": "Projector TV",
                "NowPlayingItem": {
                    "Id": movie_id,
                    "Type": "Movie",
                    "Name": "Coco",
                },
                "PlayState": {"PositionTicks": 500_000_000},
            },
        ]
        _FakeVoiceHandler.state["payload"] = {
            "rooms": {
                "grp-2": [
                    {
                        "peerId": "peer-amrita-1",
                        "userId": "uid-amrita",
                        "userName": "amrita",
                        "deviceName": "Watch Together",
                        "muted": False,
                        "speaking": True,
                        "joinedAt": 1733900000000,
                    },
                ],
            },
        }

        code, res = self.svc.syncplay_groups()
        self.assertEqual(code, 200)
        groups = res["groups"]
        self.assertEqual(len(groups), 2)

        g1 = groups[0]
        self.assertEqual(g1["groupId"], "grp-1")
        self.assertEqual(g1["participants"], ["amrita"])
        self.assertFalse(g1["includesCurrentUser"])
        self.assertEqual(g1["nowPlayingItemId"], ep_id)
        self.assertEqual(g1["nowPlayingSeriesId"], series_id)
        self.assertEqual(g1["nowPlayingTitle"], "Severance")
        self.assertEqual(g1["nowPlayingEpisodeLabel"], "S1 · E1 · Pilot")
        self.assertEqual(g1["nowPlayingMediaType"], "episode")
        self.assertEqual(g1["nowPlayingPositionTicks"], 120_000_000)
        self.assertEqual(len(g1["participantDevices"]), 1)
        self.assertEqual(g1["participantDevices"][0]["deviceName"], "Amrita MacBook")
        self.assertEqual(g1["participantDevices"][0]["client"], "Watch Together")
        self.assertEqual(g1["participantDevices"][0]["sessionId"], "sess-amrita-wt")
        self.assertFalse(g1["participantDevices"][0]["isProjector"])
        self.assertEqual(g1["voicePeers"], [])

        g2 = groups[1]
        self.assertTrue(g2["includesCurrentUser"])
        self.assertEqual(g2["nowPlayingItemId"], movie_id)
        self.assertIsNone(g2["nowPlayingSeriesId"])
        self.assertEqual(g2["nowPlayingTitle"], "Coco")
        self.assertEqual(g2["nowPlayingMediaType"], "movie")
        # Observer session must not be included in participantDevices
        dev_by_user = {d["userName"].lower(): d for d in g2["participantDevices"]}
        self.assertIn("ayush", dev_by_user)
        self.assertEqual(dev_by_user["ayush"]["deviceName"], "Lumio Arc 7")
        self.assertEqual(dev_by_user["ayush"]["sessionId"], "sess-ayush-proj")
        self.assertTrue(dev_by_user["ayush"]["isProjector"])
        self.assertNotIn("sess-observer", [d["sessionId"] for d in g2["participantDevices"]])
        # Voice peers populated for grp-2
        self.assertEqual(len(g2["voicePeers"]), 1)
        vp = g2["voicePeers"][0]
        self.assertEqual(vp["peerId"], "peer-amrita-1")
        self.assertEqual(vp["userName"], "amrita")
        self.assertEqual(vp["deviceName"], "Watch Together")
        self.assertFalse(vp["muted"])
        self.assertTrue(vp["speaking"])
        self.assertEqual(vp["joinedAt"], 1733900000000)

    def test_syncplay_groups_voice_presence_fails_open(self):
        _FakeJellyfinHandler.state["groups"] = [
            {
                "GroupId": "grp-open",
                "GroupName": "Room",
                "State": "Playing",
                "Participants": ["ayush"],
                "LastUpdatedAt": "2026-12-01T15:00:00Z",
            },
        ]
        # Case 1: voice service returns HTTP 500
        _FakeVoiceHandler.state = {"status": 500, "raw_body": "internal error"}
        code, res = self.svc.syncplay_groups()
        self.assertEqual(code, 200)
        self.assertEqual(res["groups"][0]["voicePeers"], [])
        self.assertTrue(res["groups"][0]["includesCurrentUser"])

        # Case 2: voice service unreachable (closed port)
        unreachable_svc = watch_mod.WatchService(
            seerr_client_fn=lambda: None,
            jellyfin_url_fn=lambda: f"http://127.0.0.1:{self.port}",
            jellyfin_key_fn=lambda: "admin-key",
            arr_config_fn=lambda: {},
            preferred_user_fn=lambda: "ayush",
            jellyfin_public_url_fn=lambda: "https://laptop.tail.ts.net:8920",
            syncplay_store_path=self.store_path,
            transcoder_url_fn=lambda: "http://127.0.0.1:1",
        )
        code2, res2 = unreachable_svc.syncplay_groups()
        self.assertEqual(code2, 200)
        self.assertEqual(res2["groups"][0]["voicePeers"], [])

    def test_syncplay_session_path_is_tailscale_only(self):
        self.assertTrue(pcapi._is_watch_tailscale_only_path("/pc/api/watch/syncplay/session"))
        self.assertFalse(pcapi._is_watch_tailscale_only_path("/pc/api/watch/syncplay/groups"))


if __name__ == "__main__":
    unittest.main()
