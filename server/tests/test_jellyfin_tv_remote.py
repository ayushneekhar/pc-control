import json
import os
import queue
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import pcapi  # noqa: E402


MOVIE_ID = "0123456789abcdef0123456789abcdef"
EPISODE_ID = "11112222333344445555666677778888"
SERIES_ID = "fedcba9876543210fedcba9876543210"
FAKE_JPEG = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xd9"
FAKE_PNG = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"


class FakeJellyfinTvServer:
    def __init__(self):
        self.sessions = []
        self.images = {}  # (item_id, image_type) -> (bytes, content_type)
        self.segments = {}  # item_id -> list of segment dicts
        self.items = {}  # item_id -> item metadata dict
        self.requests = []
        self.missing_sessions = set()
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def _record(self, method, body_bytes=b""):
                parsed = urllib.parse.urlsplit(self.path)
                qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
                body_json = None
                if body_bytes:
                    try:
                        body_json = json.loads(body_bytes.decode("utf-8"))
                    except Exception:
                        body_json = None
                outer.requests.append({
                    "method": method,
                    "path": parsed.path,
                    "query": qs,
                    "raw_query": parsed.query,
                    "auth": self.headers.get("Authorization"),
                    "body": body_json,
                })
                return parsed, qs

            def _send_json(self, code, payload):
                body = json.dumps(payload).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                parsed, _ = self._record("GET")
                if parsed.path == "/Sessions":
                    return self._send_json(200, outer.sessions)
                parts = parsed.path.strip("/").split("/")
                if len(parts) == 2 and parts[0] == "MediaSegments":
                    segs = outer.segments.get(parts[1])
                    if segs is None:
                        return self._send_json(404, {"error": "not found"})
                    return self._send_json(200, {"Items": segs})
                if len(parts) == 4 and parts[0] == "Users" and parts[2] == "Items":
                    it = outer.items.get(parts[3])
                    if it is None:
                        return self._send_json(404, {"error": "not found"})
                    return self._send_json(200, it)
                if len(parts) == 1 and parts[0] == "Items":
                    ids = (urllib.parse.parse_qs(parsed.query).get("Ids") or [""])[0].split(",")
                    found = [outer.items[i] for i in ids if i in outer.items]
                    return self._send_json(200, {"Items": found})
                if len(parts) == 4 and parts[0] == "Items" and parts[2] == "Images":
                    item_id, img_type = parts[1], parts[3]
                    img = outer.images.get((item_id, img_type))
                    if img is None:
                        return self._send_json(404, {"error": "not found"})
                    raw, ctype = img
                    self.send_response(200)
                    self.send_header("Content-Type", ctype)
                    self.send_header("Content-Length", str(len(raw)))
                    self.end_headers()
                    self.wfile.write(raw)
                    return
                return self._send_json(404, {"error": "not found"})

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(n) if n > 0 else b""
                parsed, _ = self._record("POST", raw)
                parts = parsed.path.strip("/").split("/")
                if len(parts) >= 3 and parts[0] == "Sessions":
                    sid = urllib.parse.unquote(parts[1])
                    if sid in outer.missing_sessions:
                        return self._send_json(404, {"error": "session gone"})
                    if (len(parts) == 4 and parts[2] == "Playing") or (
                        len(parts) == 3 and parts[2] == "Command"
                    ):
                        self.send_response(204)
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                return self._send_json(404, {"error": "not found"})

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.base_url = f"http://127.0.0.1:{self.httpd.server_port}"
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class JellyfinTvRemoteTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.key_file = os.path.join(self.tmp.name, ".jellyfin-key")
        with open(self.key_file, "w") as f:
            f.write("secret-jf-api-key\n")
        self.jf = FakeJellyfinTvServer()
        self.addCleanup(self.jf.close)

        self.p_url = mock.patch.object(pcapi, "JELLYFIN_URL", self.jf.base_url)
        self.p_key = mock.patch.object(pcapi, "JELLYFIN_KEY_FILE", self.key_file)
        self.p_url.start()
        self.p_key.start()
        self.addCleanup(self.p_url.stop)
        self.addCleanup(self.p_key.stop)

        self.prev_tv_device = pcapi.CONFIG.pop("jellyfin_tv_device", None)
        if self.prev_tv_device is not None:
            self.addCleanup(pcapi.CONFIG.__setitem__, "jellyfin_tv_device", self.prev_tv_device)

    # --- GET /api/jellyfin/tv/session ---

    def test_session_offline(self):
        self.jf.sessions = [
            {
                "Id": "sess-web",
                "DeviceName": "Chrome",
                "Client": "Jellyfin Web",
                "SupportsRemoteControl": True,
            },
            {
                "Id": "sess-tv-uncontrollable",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": False,
            },
        ]
        code, body = pcapi.route_round4_get("/api/jellyfin/tv/session", {})
        self.assertEqual(code, 200)
        self.assertEqual(body["connected"], False)
        self.assertIsNone(body["sessionId"])
        self.assertEqual(body["deviceName"], "Lumio Arc 7")
        self.assertEqual(body["isPlaying"], False)
        self.assertIsNone(body["nowPlaying"])
        self.assertEqual(body["audioTracks"], [])
        self.assertEqual(body["subtitleTracks"], [])

    def test_session_idle_connected(self):
        self.jf.sessions = [
            {
                "Id": "sess-tv-idle",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "ApplicationVersion": "0.19.10",
                "SupportsRemoteControl": True,
                "PlayState": {"IsPaused": False, "IsMuted": True, "VolumeLevel": 40},
                "SupportedCommands": ["VolumeUp", "VolumeDown", "ToggleMute", "SetAudioStreamIndex"],
            }
        ]
        code, body = pcapi.jellyfin_tv_session()
        self.assertEqual(code, 200)
        self.assertEqual(body["connected"], True)
        self.assertEqual(body["sessionId"], "sess-tv-idle")
        self.assertEqual(body["deviceName"], "Lumio Arc 7")
        self.assertEqual(body["client"], "Android TV")
        self.assertEqual(body["appVersion"], "0.19.10")
        self.assertEqual(body["isPlaying"], False)
        self.assertEqual(body["isPaused"], False)
        self.assertEqual(body["isMuted"], True)
        self.assertEqual(body["volumeLevel"], 40)
        self.assertEqual(body["canSeek"], False)
        self.assertIsNone(body["nowPlaying"])
        self.assertEqual(body["supportedCommands"], ["VolumeUp", "VolumeDown", "ToggleMute", "SetAudioStreamIndex"])

    def test_session_active_movie_with_tracks(self):
        self.jf.sessions = [
            {
                "Id": "sess-stale-idle",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": True,
            },
            {
                "Id": "sess-movie",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "ApplicationVersion": "0.19.10",
                "SupportsRemoteControl": True,
                "PlayState": {
                    "PositionTicks": 12_345_000_000,  # 1234.5s
                    "CanSeek": True,
                    "IsPaused": True,
                    "IsMuted": False,
                    "VolumeLevel": 75,
                    "AudioStreamIndex": 1,
                    "SubtitleStreamIndex": 3,
                },
                "NowPlayingItem": {
                    "Id": MOVIE_ID,
                    "Name": "Dune: Part Two",
                    "Type": "Movie",
                    "ProductionYear": 2024,
                    "RunTimeTicks": 99_600_000_000,  # 9960s
                    "BackdropImageTags": ["abc123"],
                    "MediaStreams": [
                        {"Type": "Video", "Index": 0, "Codec": "hevc"},
                        {
                            "Type": "Audio",
                            "Index": 1,
                            "DisplayTitle": "English - EAC3 5.1",
                            "Language": "eng",
                            "Codec": "eac3",
                            "Channels": 6,
                            "IsDefault": True,
                        },
                        {
                            "Type": "Audio",
                            "Index": 2,
                            "DisplayTitle": "Hindi - AAC Stereo",
                            "Language": "hin",
                            "Codec": "aac",
                            "Channels": 2,
                            "IsDefault": False,
                        },
                        {
                            "Type": "Subtitle",
                            "Index": 3,
                            "DisplayTitle": "English - SRT",
                            "Language": "eng",
                            "Codec": "subrip",
                            "IsExternal": True,
                            "IsDefault": False,
                        },
                    ],
                },
                "SupportedCommands": ["VolumeUp", "VolumeDown", "ToggleMute", "SetAudioStreamIndex", "SetSubtitleStreamIndex"],
            },
        ]

        code, body = pcapi.jellyfin_tv_session()
        self.assertEqual(code, 200)
        self.assertEqual(body["connected"], True)
        self.assertEqual(body["sessionId"], "sess-movie")
        self.assertEqual(body["isPlaying"], True)
        self.assertEqual(body["isPaused"], True)
        self.assertEqual(body["isMuted"], False)
        self.assertEqual(body["volumeLevel"], 75)
        self.assertEqual(body["positionTicks"], 12_345_000_000)
        self.assertEqual(body["runTimeTicks"], 99_600_000_000)
        self.assertEqual(body["positionSeconds"], 1234.5)
        self.assertEqual(body["durationSeconds"], 9960.0)
        self.assertEqual(body["canSeek"], True)
        self.assertEqual(body["audioStreamIndex"], 1)
        self.assertEqual(body["subtitleStreamIndex"], 3)

        np = body["nowPlaying"]
        self.assertEqual(np["itemId"], MOVIE_ID)
        self.assertEqual(np["name"], "Dune: Part Two")
        self.assertEqual(np["type"], "Movie")
        self.assertEqual(np["year"], 2024)
        self.assertIsNone(np["seriesName"])
        self.assertEqual(np["posterUrl"], f"/pc/api/jellyfin/image/{MOVIE_ID}?type=Primary")
        self.assertEqual(np["backdropUrl"], f"/pc/api/jellyfin/image/{MOVIE_ID}?type=Backdrop")

        self.assertEqual(len(body["audioTracks"]), 2)
        self.assertEqual(body["audioTracks"][0], {
            "index": 1,
            "displayTitle": "English - EAC3 5.1",
            "language": "eng",
            "codec": "eac3",
            "channels": 6,
            "isDefault": True,
        })
        self.assertEqual(len(body["subtitleTracks"]), 1)
        self.assertEqual(body["subtitleTracks"][0], {
            "index": 3,
            "displayTitle": "English - SRT",
            "language": "eng",
            "codec": "subrip",
            "isExternal": True,
            "isDefault": False,
        })

    def test_session_active_episode_includes_series_fallback_urls(self):
        self.jf.sessions = [
            {
                "Id": "sess-ep",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": True,
                "PlayState": {
                    "PositionTicks": 600_000_000,
                    "CanSeek": True,
                    "IsPaused": False,
                    "IsMuted": False,
                    "AudioStreamIndex": 1,
                    "SubtitleStreamIndex": -1,
                },
                "NowPlayingItem": {
                    "Id": EPISODE_ID,
                    "Name": "Ozymandias",
                    "Type": "Episode",
                    "SeriesId": SERIES_ID,
                    "SeriesName": "Breaking Bad",
                    "SeasonName": "Season 5",
                    "ParentIndexNumber": 5,
                    "IndexNumber": 14,
                    "ProductionYear": 2013,
                    "ParentBackdropItemId": SERIES_ID,
                    "RunTimeTicks": 28_800_000_000,
                    "MediaStreams": [
                        {"Type": "Audio", "Index": 1, "DisplayTitle": "English", "Language": "eng"},
                        {"Type": "Subtitle", "Index": 2, "DisplayTitle": "English SDH", "Language": "eng"},
                    ],
                },
            }
        ]
        code, body = pcapi.jellyfin_tv_session()
        self.assertEqual(code, 200)
        np = body["nowPlaying"]
        self.assertEqual(np["seriesName"], "Breaking Bad")
        self.assertEqual(np["seasonName"], "Season 5")
        self.assertEqual(np["seasonNumber"], 5)
        self.assertEqual(np["episodeNumber"], 14)
        self.assertEqual(body["subtitleStreamIndex"], -1)
        self.assertEqual(
            np["posterUrl"],
            f"/pc/api/jellyfin/image/{EPISODE_ID}?type=Primary&seriesId={SERIES_ID}",
        )
        self.assertEqual(
            np["backdropUrl"],
            f"/pc/api/jellyfin/image/{SERIES_ID}?type=Backdrop",
        )

    # --- POST /api/jellyfin/tv/command ---

    def _seed_active_session(self, pos_ticks=1_000_000_000, runtime_ticks=3_000_000_000):
        self.jf.sessions = [
            {
                "Id": "sess-tv-1",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": True,
                "PlayState": {
                    "PositionTicks": pos_ticks,
                    "CanSeek": True,
                    "IsPaused": False,
                },
                "NowPlayingItem": {
                    "Id": MOVIE_ID,
                    "Name": "Arrival",
                    "Type": "Movie",
                    "RunTimeTicks": runtime_ticks,
                },
            }
        ]

    def test_playstate_commands(self):
        self._seed_active_session()
        for cmd in ("PlayPause", "Pause", "Unpause", "Stop", "NextTrack", "PreviousTrack", "Rewind", "FastForward"):
            code, body = pcapi.route_round4_post("/api/jellyfin/tv/command", {"command": cmd})
            self.assertEqual(code, 200)
            self.assertEqual(body, {"ok": True, "command": cmd, "sessionId": "sess-tv-1"})
            req = self.jf.requests[-1]
            self.assertEqual(req["method"], "POST")
            self.assertEqual(req["path"], f"/Sessions/sess-tv-1/Playing/{cmd}")
            self.assertEqual(req["auth"], 'MediaBrowser Token="secret-jf-api-key"')

    def test_seek_by_ticks_and_seconds(self):
        self._seed_active_session()
        code, body = pcapi.jellyfin_tv_command({
            "sessionId": "sess-tv-1",
            "command": "Seek",
            "seekPositionTicks": 5_000_000_000,
        })
        self.assertEqual(code, 200)
        self.assertEqual(body["positionTicks"], 5_000_000_000)
        self.assertEqual(body["positionSeconds"], 500.0)
        self.assertEqual(self.jf.requests[-1]["path"], "/Sessions/sess-tv-1/Playing/Seek")
        self.assertEqual(self.jf.requests[-1]["query"]["SeekPositionTicks"], ["5000000000"])

        code2, body2 = pcapi.jellyfin_tv_command({
            "command": "Seek",
            "positionSeconds": 90.5,
        })
        self.assertEqual(code2, 200)
        self.assertEqual(body2["positionTicks"], 905_000_000)
        self.assertEqual(self.jf.requests[-1]["query"]["SeekPositionTicks"], ["905000000"])

    def test_seek_relative_clamping(self):
        # Current: 100s (1_000_000_000 ticks), Duration: 300s (3_000_000_000 ticks)
        self._seed_active_session(pos_ticks=1_000_000_000, runtime_ticks=3_000_000_000)

        # +30s -> 130s
        code, body = pcapi.jellyfin_tv_command({"command": "SeekRelative", "deltaSeconds": 30})
        self.assertEqual(code, 200)
        self.assertEqual(body["command"], "SeekRelative")
        self.assertEqual(body["positionTicks"], 1_300_000_000)
        self.assertEqual(self.jf.requests[-1]["query"]["SeekPositionTicks"], ["1300000000"])

        # -250s -> clamped to 0
        code, body = pcapi.jellyfin_tv_command({"command": "SeekRelative", "deltaSeconds": -250})
        self.assertEqual(code, 200)
        self.assertEqual(body["positionTicks"], 0)
        self.assertEqual(self.jf.requests[-1]["query"]["SeekPositionTicks"], ["0"])

        # +999s -> clamped to RunTimeTicks (3_000_000_000)
        code, body = pcapi.jellyfin_tv_command({"command": "SeekRelative", "deltaSeconds": 999})
        self.assertEqual(code, 200)
        self.assertEqual(body["positionTicks"], 3_000_000_000)
        self.assertEqual(self.jf.requests[-1]["query"]["SeekPositionTicks"], ["3000000000"])

    def test_track_switching_commands(self):
        self._seed_active_session()

        code, body = pcapi.jellyfin_tv_command({
            "sessionId": "sess-tv-1",
            "command": "SetAudioStreamIndex",
            "index": 2,
        })
        self.assertEqual(code, 200)
        self.assertEqual(body, {"ok": True, "command": "SetAudioStreamIndex", "sessionId": "sess-tv-1"})
        req = self.jf.requests[-1]
        self.assertEqual(req["path"], "/Sessions/sess-tv-1/Command")
        self.assertEqual(req["body"], {"Name": "SetAudioStreamIndex", "Arguments": {"Index": "2"}})

        # Subtitles on (index 4)
        code, body = pcapi.jellyfin_tv_command({
            "command": "SetSubtitleStreamIndex",
            "index": 4,
        })
        self.assertEqual(code, 200)
        self.assertEqual(self.jf.requests[-1]["body"], {"Name": "SetSubtitleStreamIndex", "Arguments": {"Index": "4"}})

        # Subtitles off (index -1)
        code, body = pcapi.jellyfin_tv_command({
            "command": "SetSubtitleStreamIndex",
            "index": -1,
        })
        self.assertEqual(code, 200)
        self.assertEqual(self.jf.requests[-1]["body"], {"Name": "SetSubtitleStreamIndex", "Arguments": {"Index": "-1"}})

    def test_volume_commands(self):
        self._seed_active_session()
        for cmd in ("VolumeUp", "VolumeDown", "ToggleMute"):
            code, body = pcapi.jellyfin_tv_command({"command": cmd})
            self.assertEqual(code, 200)
            self.assertEqual(body["command"], cmd)
            self.assertEqual(self.jf.requests[-1]["path"], "/Sessions/sess-tv-1/Command")
            self.assertEqual(self.jf.requests[-1]["body"], {"Name": cmd, "Arguments": {}})

        code, body = pcapi.jellyfin_tv_command({"command": "SetVolume", "volume": 120})
        self.assertEqual(code, 200)
        self.assertEqual(self.jf.requests[-1]["body"], {"Name": "SetVolume", "Arguments": {"Volume": "100"}})

    def test_command_409_tv_offline(self):
        self.jf.sessions = []
        code, body = pcapi.jellyfin_tv_command({"command": "PlayPause"})
        self.assertEqual(code, 409)
        self.assertEqual(body["ok"], False)
        self.assertEqual(body["code"], "tv_offline")

        # Explicit sessionId gone (404 from Jellyfin) -> 409 tv_offline
        self.jf.missing_sessions.add("sess-expired")
        code2, body2 = pcapi.jellyfin_tv_command({"sessionId": "sess-expired", "command": "Pause"})
        self.assertEqual(code2, 409)
        self.assertEqual(body2["code"], "tv_offline")

    def test_command_validation_errors(self):
        self._seed_active_session()
        self.assertEqual(pcapi.jellyfin_tv_command({})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "SelfDestruct"})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "Seek"})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "Seek", "positionSeconds": -5})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "SeekRelative"})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "SetAudioStreamIndex", "index": -1})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "SetSubtitleStreamIndex", "index": -2})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "SetVolume"})[0], 400)

    # --- GET /api/jellyfin/image/<itemId> ---

    def test_image_proxy_primary_and_series_fallback(self):
        self.jf.images[(MOVIE_ID, "Primary")] = (FAKE_JPEG, "image/jpeg")
        self.jf.images[(SERIES_ID, "Primary")] = (FAKE_PNG, "image/png")

        code, data, ctype = pcapi.jellyfin_proxy_image(MOVIE_ID, "Primary")
        self.assertEqual(code, 200)
        self.assertEqual(data, FAKE_JPEG)
        self.assertEqual(ctype, "image/jpeg")
        req = self.jf.requests[-1]
        self.assertEqual(req["path"], f"/Items/{MOVIE_ID}/Images/Primary")
        self.assertEqual(req["query"]["maxWidth"], ["600"])
        self.assertEqual(req["query"]["quality"], ["85"])
        self.assertEqual(req["auth"], 'MediaBrowser Token="secret-jf-api-key"')

        # Episode has no Primary image -> falls back to seriesId
        code2, data2, ctype2 = pcapi.jellyfin_proxy_image(EPISODE_ID, "Primary", series_id=SERIES_ID)
        self.assertEqual(code2, 200)
        self.assertEqual(data2, FAKE_PNG)
        self.assertEqual(ctype2, "image/png")
        self.assertEqual(self.jf.requests[-2]["path"], f"/Items/{EPISODE_ID}/Images/Primary")
        self.assertEqual(self.jf.requests[-1]["path"], f"/Items/{SERIES_ID}/Images/Primary")

        # Missing image with no fallback -> 404
        code3, err3, ctype3 = pcapi.jellyfin_proxy_image(EPISODE_ID, "Backdrop")
        self.assertEqual(code3, 404)
        self.assertIsNone(ctype3)

        # Validation
        self.assertEqual(pcapi.jellyfin_proxy_image("not-a-hex-id", "Primary")[0], 400)
        self.assertEqual(pcapi.jellyfin_proxy_image(MOVIE_ID, "WeirdType")[0], 400)

    def test_image_proxy_http_route_requires_auth_and_sets_headers(self):
        self.jf.images[(MOVIE_ID, "Primary")] = (FAKE_JPEG, "image/jpeg")
        srv = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        base = f"http://127.0.0.1:{srv.server_port}"

        # Unauthenticated request rejected with 403
        with mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayush@example.com"}), \
                mock.patch.object(pcapi, "ALLOW_UNAUTH_LOCAL", False):
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(f"{base}/pc/api/jellyfin/image/{MOVIE_ID}?type=Primary", timeout=5)
            self.assertEqual(ctx.exception.code, 403)
            ctx.exception.close()

            # Authenticated Tailscale request succeeds with proper Content-Type & Cache-Control
            req = urllib.request.Request(
                f"{base}/pc/api/jellyfin/image/{MOVIE_ID}?type=Primary",
                headers={"Tailscale-User-Login": "ayush@example.com"},
            )
            with urllib.request.urlopen(req, timeout=5) as r:
                self.assertEqual(r.status, 200)
                self.assertEqual(r.headers.get("Content-Type"), "image/jpeg")
                self.assertIn("max-age=", r.headers.get("Cache-Control") or "")
                self.assertEqual(r.read(), FAKE_JPEG)

    def test_tv_devices_lists_filters_and_sorts_sessions(self):
        self.jf.sessions = [
            {
                "Id": "sess-uncontrollable",
                "DeviceName": "Ghost TV",
                "Client": "Android TV",
                "SupportsRemoteControl": False,
            },
            {
                "Id": "sess-web",
                "DeviceName": "Chrome Desktop",
                "Client": "Jellyfin Web",
                "UserName": "ayush",
                "SupportsRemoteControl": True,
            },
            {
                "Id": "sess-appletv",
                "DeviceName": "Living Room Apple TV",
                "Client": "Infuse Apple TV",
                "UserName": "ayush",
                "SupportsRemoteControl": True,
                "NowPlayingItem": {"Name": "The Matrix", "Type": "Movie"},
            },
            {
                "Id": "sess-lumio",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "UserName": "ayush",
                "SupportsRemoteControl": True,
            },
            {
                "Id": "sess-alpha-tv",
                "DeviceName": "Alpha Shield",
                "Client": "Android TV",
                "UserName": "ayush",
                "SupportsRemoteControl": True,
            },
        ]

        code, body = pcapi.route_round4_get("/api/jellyfin/tv/devices", {})
        self.assertEqual(code, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["defaultDevice"], "Lumio Arc 7")
        devices = body["devices"]
        # Uncontrollable session must be excluded
        self.assertEqual([d["sessionId"] for d in devices], [
            "sess-appletv",   # TV + playing
            "sess-lumio",     # TV + default device
            "sess-alpha-tv",  # TV + alphabetical
            "sess-web",       # non-TV last
        ])
        self.assertTrue(devices[0]["isTv"])
        self.assertTrue(devices[0]["isPlaying"])
        self.assertEqual(devices[0]["nowPlayingTitle"], "The Matrix")
        self.assertFalse(devices[3]["isTv"])

    def test_tv_devices_and_auto_target_exclude_other_users_sessions(self):
        prev_user = pcapi.CONFIG.pop("jellyfin_user", None)
        if prev_user is not None:
            self.addCleanup(pcapi.CONFIG.__setitem__, "jellyfin_user", prev_user)

        self.jf.sessions = [
            {
                "Id": "sess-amrita-laptop",
                "DeviceName": "LAPTOP-P61UAVRE",
                "Client": "Watch Together",
                "UserName": "amrita",
                "SupportsRemoteControl": True,
                "NowPlayingItem": {"Id": MOVIE_ID, "Name": "Severance", "Type": "Episode"},
            },
            {
                "Id": "sess-amrita-tv",
                "DeviceName": "Amrita Fire TV",
                "Client": "Android TV",
                "UserName": "Amrita",
                "SupportsRemoteControl": True,
                "NowPlayingItem": {"Id": MOVIE_ID, "Name": "Severance", "Type": "Episode"},
            },
            {
                "Id": "sess-ayush-projector",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "UserName": "Ayush",
                "SupportsRemoteControl": True,
            },
            {
                "Id": "sess-ayush-web",
                "DeviceName": "Chrome Desktop",
                "Client": "Jellyfin Web",
                "UserName": "ayush",
                "SupportsRemoteControl": True,
            },
        ]

        code, body = pcapi.route_round4_get("/api/jellyfin/tv/devices", {})
        self.assertEqual(code, 200)
        self.assertEqual(
            [d["sessionId"] for d in body["devices"]],
            ["sess-ayush-projector", "sess-ayush-web"],
        )

        # Auto-target selection ignores other users' TV sessions when ayush's TV is offline
        self.jf.sessions = [
            {
                "Id": "sess-amrita-laptop",
                "DeviceName": "LAPTOP-P61UAVRE",
                "Client": "Watch Together",
                "UserName": "amrita",
                "SupportsRemoteControl": True,
                "NowPlayingItem": {"Id": MOVIE_ID, "Name": "Severance", "Type": "Episode"},
            },
            {
                "Id": "sess-amrita-tv",
                "DeviceName": "Amrita Fire TV",
                "Client": "Android TV",
                "UserName": "amrita",
                "SupportsRemoteControl": True,
            },
        ]
        code_sess, sess_body = pcapi.route_round4_get("/api/jellyfin/tv/session", {})
        self.assertEqual(code_sess, 200)
        self.assertFalse(sess_body["connected"])
        self.assertIsNone(sess_body["sessionId"])

        # Explicit sessionId for another user is also excluded from remote control
        code_explicit, explicit_body = pcapi.route_round4_get(
            "/api/jellyfin/tv/session",
            {"sessionId": ["sess-amrita-laptop"]},
        )
        self.assertEqual(code_explicit, 200)
        self.assertFalse(explicit_body["connected"])

    def test_tv_session_targets_explicit_session_id(self):
        self.jf.sessions = [
            {
                "Id": "sess-lumio",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": True,
            },
            {
                "Id": "sess-bedroom",
                "DeviceName": "Bedroom Fire TV",
                "Client": "Jellyfin Fire TV",
                "SupportsRemoteControl": True,
                "NowPlayingItem": {"Id": MOVIE_ID, "Name": "Arrival", "Type": "Movie"},
                "PlayState": {"IsPaused": False, "PositionTicks": 100_000_000},
            },
        ]

        code, body = pcapi.route_round4_get("/api/jellyfin/tv/session", {"sessionId": ["sess-bedroom"]})
        self.assertEqual(code, 200)
        self.assertTrue(body["connected"])
        self.assertEqual(body["sessionId"], "sess-bedroom")
        self.assertEqual(body["deviceName"], "Bedroom Fire TV")
        self.assertTrue(body["isPlaying"])
        self.assertEqual(body["nowPlaying"]["name"], "Arrival")

    def test_tv_session_includes_cached_media_segments(self):
        self.jf.segments[EPISODE_ID] = [
            {"Type": "Intro", "StartTicks": 5_000_000_000, "EndTicks": 5_600_000_000},
            {"Type": "Outro", "StartTicks": 30_000_000_000, "EndTicks": 31_000_000_000},
        ]
        self.jf.sessions = [
            {
                "Id": "sess-tv-segs",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "UserId": "9ea4a2cdbf034020a25e837e94e5cfd9",
                "SupportsRemoteControl": True,
                "PlayState": {"IsPaused": False, "CanSeek": True, "PositionTicks": 5_200_000_000},
                "NowPlayingItem": {
                    "Id": EPISODE_ID,
                    "Name": "Failure's Contagious",
                    "Type": "Episode",
                    "SeriesName": "Slow Horses",
                    "RunTimeTicks": 32_000_000_000,
                },
            }
        ]

        code, body = pcapi.jellyfin_tv_session()
        self.assertEqual(code, 200)
        self.assertEqual(body["segments"], [
            {"type": "Intro", "startTicks": 5_000_000_000, "endTicks": 5_600_000_000},
            {"type": "Outro", "startTicks": 30_000_000_000, "endTicks": 31_000_000_000},
        ])

        # Second poll must hit the in-memory segments cache and NOT call /MediaSegments again
        code2, body2 = pcapi.jellyfin_tv_session()
        self.assertEqual(code2, 200)
        self.assertEqual(len(body2["segments"]), 2)
        seg_reqs = [r for r in self.jf.requests if r["path"] == f"/MediaSegments/{EPISODE_ID}"]
        self.assertEqual(len(seg_reqs), 1)

    def test_tv_session_includes_chapters_trickplay_tmdb_and_playback_rate(self):
        self.jf.items[MOVIE_ID] = {
            "Id": MOVIE_ID,
            "Type": "Movie",
            "ProviderIds": {"Tmdb": "693134"},
            "MediaSources": [{"Id": MOVIE_ID}],
            "Chapters": [
                {"Name": "Prologue", "StartPositionTicks": 0},
                {"Name": "Arrakis", "StartPositionTicks": 6_000_000_000},
            ],
            "Trickplay": {
                MOVIE_ID: {
                    "320": {
                        "Width": 320,
                        "Height": 180,
                        "TileWidth": 10,
                        "TileHeight": 10,
                        "ThumbnailCount": 240,
                        "Interval": 10000,
                    }
                }
            },
        }
        self.jf.sessions = [
            {
                "Id": "sess-tv-rich",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "UserId": "9ea4a2cdbf034020a25e837e94e5cfd9",
                "SupportsRemoteControl": True,
                "PlayState": {
                    "IsPaused": False,
                    "CanSeek": True,
                    "PositionTicks": 1_000_000_000,
                    "PlaybackRate": 1.25,
                },
                "NowPlayingItem": {
                    "Id": MOVIE_ID,
                    "Name": "Dune: Part Two",
                    "Type": "Movie",
                    "ProductionYear": 2024,
                    "RunTimeTicks": 99_600_000_000,
                },
                "SupportedCommands": ["SetPlaybackRate", "VolumeUp"],
            }
        ]

        code, body = pcapi.jellyfin_tv_session()
        self.assertEqual(code, 200)
        self.assertEqual(body["playbackRate"], 1.25)
        self.assertEqual(body["nowPlaying"]["tmdbId"], 693134)
        self.assertEqual(len(body["chapters"]), 2)
        self.assertEqual(body["chapters"][0]["name"], "Prologue")
        self.assertEqual(body["chapters"][1]["startPositionTicks"], 6_000_000_000)
        self.assertIsNotNone(body["trickplay"])
        self.assertEqual(body["trickplay"]["width"], 320)
        self.assertEqual(body["trickplay"]["thumbnailCount"], 240)

    def test_set_playback_rate_command_validation_and_dispatch(self):
        self._seed_active_session()
        code, body = pcapi.jellyfin_tv_command({"command": "SetPlaybackRate", "playbackRate": 1.5})
        self.assertEqual(code, 200)
        self.assertEqual(body["command"], "SetPlaybackRate")
        self.assertEqual(self.jf.requests[-1]["path"], "/Sessions/sess-tv-1/Command")
        self.assertEqual(
            self.jf.requests[-1]["body"],
            {"Name": "SetPlaybackRate", "Arguments": {"PlaybackRate": "1.5"}},
        )
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "SetPlaybackRate"})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "SetPlaybackRate", "playbackRate": 5.0})[0], 400)
        self.assertEqual(pcapi.jellyfin_tv_command({"command": "SetPlaybackRate", "playbackRate": 0.1})[0], 400)

    def test_tv_session_hub_broadcasts_and_deduplicates(self):
        hub = pcapi.TvSessionHub(ws_factory=lambda *_: None, idle_disconnect_sec=0.1, auto_start=False)
        q = hub.subscribe(device_name="Lumio Arc 7")
        try:
            sessions = [
                {
                    "Id": "sess-hub-1",
                    "DeviceName": "Lumio Arc 7",
                    "Client": "Android TV",
                    "SupportsRemoteControl": True,
                    "PlayState": {"IsPaused": False, "PositionTicks": 100_000_000},
                    "NowPlayingItem": {"Id": MOVIE_ID, "Name": "Arrival", "Type": "Movie", "RunTimeTicks": 3_000_000_000},
                }
            ]
            hub.broadcast_sessions(sessions, force=False)
            ev, data = q.get(timeout=2)
            self.assertEqual(ev, "session")
            self.assertEqual(data["session"]["sessionId"], "sess-hub-1")
            self.assertEqual(len(data["devices"]), 1)

            # Identical state immediately after -> deduplicated
            hub.broadcast_sessions(sessions, force=False)
            self.assertTrue(q.empty())

            # Pause state change -> published immediately
            sessions[0]["PlayState"]["IsPaused"] = True
            hub.broadcast_sessions(sessions, force=False)
            ev2, data2 = q.get(timeout=2)
            self.assertEqual(ev2, "session")
            self.assertTrue(data2["session"]["isPaused"])
        finally:
            hub.unsubscribe(q)

    def test_tv_session_hub_force_keepalive_and_periodic_keepalive(self):
        sent = []
        closed = threading.Event()
        stop_sentinel = object()
        incoming = queue.Queue()
        incoming.put(json.dumps({"MessageType": "ForceKeepAlive", "Data": 2}))

        class FakeWs:
            def __init__(self, base_url, api_key):
                self.base_url = base_url
                self.api_key = api_key

            def connect(self):
                pass

            def send_json(self, obj):
                sent.append((time.monotonic(), obj))

            def recv_text(self, timeout=1.0):
                try:
                    item = incoming.get(timeout=timeout)
                    return None if item is stop_sentinel else item
                except queue.Empty:
                    return None

            def close(self):
                closed.set()
                incoming.put(stop_sentinel)

        hub = pcapi.TvSessionHub(ws_factory=FakeWs, idle_disconnect_sec=0.5, auto_start=True)
        q = hub.subscribe(device_name="Lumio Arc 7")
        try:
            # Wait for initial ForceKeepAlive reply + at least one periodic KeepAlive (~1.0s interval)
            deadline = time.monotonic() + 3.0
            while time.monotonic() < deadline:
                ka = [t for t, m in sent if m.get("MessageType") == "KeepAlive"]
                if len(ka) >= 2:
                    break
                time.sleep(0.05)

            ka_times = [t for t, m in sent if m.get("MessageType") == "KeepAlive"]
            self.assertGreaterEqual(len(ka_times), 2, f"expected >=2 KeepAlive messages, got {sent}")
            # Interval between ForceKeepAlive reply and periodic KeepAlive should be ~1.0s (Data=2 -> 2/2=1.0)
            self.assertGreaterEqual(ka_times[1] - ka_times[0], 0.8)

            # Server-sent KeepAlive is only an acknowledgement and must NOT trigger an immediate reply
            before = len([m for _, m in sent if m.get("MessageType") == "KeepAlive"])
            for _ in range(5):
                incoming.put(json.dumps({"MessageType": "KeepAlive"}))
            time.sleep(0.3)
            after = len([m for _, m in sent if m.get("MessageType") == "KeepAlive"])
            self.assertEqual(after, before)
        finally:
            hub.unsubscribe(q)
            hub.stop(timeout=2.0)
        self.assertTrue(closed.is_set())

    def test_tv_session_hub_no_keepalive_pingpong(self):
        """A server that echoes every client KeepAlive with KeepAlive must not cause a ping-pong loop."""
        sent = []
        echoed = []
        stop_sentinel = object()
        incoming = queue.Queue()
        incoming.put(json.dumps({"MessageType": "ForceKeepAlive", "Data": 2}))

        class EchoKeepAliveWs:
            def __init__(self, base_url, api_key):
                pass

            def connect(self):
                pass

            def send_json(self, obj):
                sent.append((time.monotonic(), obj))
                if obj.get("MessageType") == "KeepAlive":
                    echoed.append(time.monotonic())
                    incoming.put(json.dumps({"MessageType": "KeepAlive"}))

            def recv_text(self, timeout=1.0):
                try:
                    item = incoming.get(timeout=timeout)
                    return None if item is stop_sentinel else item
                except queue.Empty:
                    return None

            def close(self):
                incoming.put(stop_sentinel)

        hub = pcapi.TvSessionHub(ws_factory=EchoKeepAliveWs, idle_disconnect_sec=0.5, auto_start=True)
        q = hub.subscribe(device_name="Lumio Arc 7")
        try:
            # Wait for ForceKeepAlive reply + 1 timer-driven KeepAlive (~1.0s interval), then a bit more
            deadline = time.monotonic() + 3.0
            while time.monotonic() < deadline:
                ka = [t for t, m in sent if m.get("MessageType") == "KeepAlive"]
                if len(ka) >= 2:
                    break
                time.sleep(0.05)
            time.sleep(0.35)

            ka_times = [t for t, m in sent if m.get("MessageType") == "KeepAlive"]
            self.assertGreaterEqual(len(ka_times), 2, f"expected >=2 KeepAlive messages, got {sent}")
            self.assertLessEqual(len(ka_times), 3, f"KeepAlive ping-pong detected: sent {len(ka_times)} in ~1.4s")
            self.assertEqual(len(echoed), len(ka_times))
            # At most one client KeepAlive per ForceKeepAlive-derived interval (~1.0s)
            for t1, t2 in zip(ka_times, ka_times[1:]):
                self.assertGreaterEqual(t2 - t1, 0.8, f"KeepAlive sent too fast: {t2 - t1:.3f}s")
        finally:
            hub.unsubscribe(q)
            hub.stop(timeout=2.0)

    def test_tv_session_hub_reuses_ws_across_idle_grace_then_cleanly_disconnects(self):
        connects = []
        sent = []
        closes = []

        class FakeWs:
            def __init__(self, base_url, api_key):
                self.connected = False

            def connect(self):
                self.connected = True
                connects.append(time.monotonic())

            def send_json(self, obj):
                sent.append(obj)

            def recv_text(self, timeout=1.0):
                time.sleep(min(timeout, 0.05))
                return None

            def close(self):
                closes.append(time.monotonic())

        hub = pcapi.TvSessionHub(ws_factory=FakeWs, idle_disconnect_sec=0.4, auto_start=True)
        q1 = hub.subscribe(device_name="Lumio Arc 7")
        try:
            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline and not connects:
                time.sleep(0.02)
            self.assertEqual(len(connects), 1)
            self.assertEqual(len(closes), 0)

            # Subscriber disconnects briefly -> SessionsStop sent, WS stays open during grace period
            hub.unsubscribe(q1)
            time.sleep(0.15)
            self.assertEqual(len(closes), 0)
            self.assertIn({"MessageType": "SessionsStop"}, sent)

            # New subscriber arrives before idle_disconnect_sec -> reuses the same WS!
            q2 = hub.subscribe(device_name="Lumio Arc 7")
            try:
                time.sleep(0.15)
                self.assertEqual(len(connects), 1)
                self.assertEqual(len(closes), 0)
                starts = [m for m in sent if m.get("MessageType") == "SessionsStart"]
                self.assertGreaterEqual(len(starts), 2)
            finally:
                hub.unsubscribe(q2)

            # After grace period expires with 0 subscribers -> WS closes cleanly and worker exits
            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline and not closes:
                time.sleep(0.02)
            self.assertEqual(len(closes), 1)
            self.assertEqual(len(connects), 1)
        finally:
            hub.stop(timeout=2.0)

    def test_tv_session_hub_reconnect_exponential_backoff(self):
        attempts = []
        connected_event = threading.Event()

        class FlakyWs:
            def __init__(self, base_url, api_key):
                pass

            def connect(self):
                attempts.append(time.monotonic())
                if len(attempts) <= 2:
                    raise OSError("connection refused")
                connected_event.set()

            def send_json(self, obj):
                pass

            def recv_text(self, timeout=1.0):
                time.sleep(min(timeout, 0.05))
                return None

            def close(self):
                pass

        hub = pcapi.TvSessionHub(
            ws_factory=FlakyWs,
            idle_disconnect_sec=0.5,
            auto_start=True,
            initial_backoff_sec=0.12,
            max_backoff_sec=0.6,
        )
        q = hub.subscribe(device_name="Lumio Arc 7")
        try:
            # Poke notify_activity during backoff; should NOT bypass exponential backoff
            time.sleep(0.03)
            hub.notify_activity()
            self.assertTrue(connected_event.wait(timeout=3.0), f"expected reconnect, attempts={attempts}")
            self.assertEqual(len(attempts), 3)
            gap1 = attempts[1] - attempts[0]
            gap2 = attempts[2] - attempts[1]
            self.assertGreaterEqual(gap1, 0.09)
            self.assertGreaterEqual(gap2, 0.20)
            self.assertGreater(gap2, gap1 * 1.4)
        finally:
            hub.unsubscribe(q)
            hub.stop(timeout=2.0)

    def test_ws_client_clean_close_handshake(self):
        import socket as _socket
        import struct as _struct

        s_client, s_server = _socket.socketpair()
        try:
            ws = pcapi._JellyfinWebSocketClient("http://127.0.0.1:8096", "secret-key")
            ws._sock = s_client

            received = {}

            def _peer():
                s_server.settimeout(2.0)
                hdr = s_server.recv(2)
                b1, b2 = hdr[0], hdr[1]
                length = b2 & 0x7F
                masked = (b2 & 0x80) != 0
                mask = s_server.recv(4) if masked else None
                payload = s_server.recv(length) if length else b""
                if mask:
                    payload = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
                received["opcode"] = b1 & 0x0F
                received["masked"] = masked
                received["code"] = _struct.unpack("!H", payload[:2])[0] if len(payload) >= 2 else None
                # Reply with unmasked server Close frame (opcode 0x8, status 1000)
                s_server.sendall(bytes([0x88, 2]) + _struct.pack("!H", 1000))

            t = threading.Thread(target=_peer, daemon=True)
            t.start()
            ws.close(wait_handshake=1.0)
            t.join(timeout=2.0)

            self.assertEqual(received.get("opcode"), 0x8)
            self.assertTrue(received.get("masked"))
            self.assertEqual(received.get("code"), 1000)
        finally:
            try:
                s_server.close()
            except OSError:
                pass
            try:
                s_client.close()
            except OSError:
                pass

    def test_ws_client_echoes_close_on_server_close_frame(self):
        import socket as _socket
        import struct as _struct

        s_client, s_server = _socket.socketpair()
        try:
            ws = pcapi._JellyfinWebSocketClient("http://127.0.0.1:8096", "secret-key")
            ws._sock = s_client
            # Server sends unmasked Close frame (opcode 0x8, status 1000)
            s_server.sendall(bytes([0x88, 2]) + _struct.pack("!H", 1000))
            with self.assertRaises(EOFError):
                ws.recv_text(timeout=1.0)
            # Client should have echoed a masked Close frame back
            s_server.settimeout(1.0)
            reply = s_server.recv(64)
            self.assertGreaterEqual(len(reply), 6)
            self.assertEqual(reply[0] & 0x0F, 0x8)
            self.assertTrue((reply[1] & 0x80) != 0)
        finally:
            ws.close(wait_handshake=0.0)
            try:
                s_server.close()
            except OSError:
                pass


if __name__ == "__main__":
    unittest.main()
