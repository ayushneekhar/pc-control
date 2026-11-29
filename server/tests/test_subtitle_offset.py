import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import pcapi  # noqa: E402
import subtitle_offset  # noqa: E402


MOVIE_ID = "0123456789abcdef0123456789abcdef"
USER_ID = "9ea4a2cdbf034020a25e837e94e5cfd9"

SAMPLE_SRT = """\ufeff1
00:00:01,000 --> 00:00:03,500
Hello world!

2
00:00:10,200 --> 00:00:12,800
Second cue line 1
Second cue line 2
"""


class SubtitleOffsetPureTests(unittest.TestCase):
    def test_shift_srt_positive_and_negative_clamping(self):
        shifted_pos = subtitle_offset.shift_srt_content(SAMPLE_SRT, 1.2)
        self.assertIn("00:00:02,200 --> 00:00:04,700", shifted_pos)
        self.assertIn("00:00:11,400 --> 00:00:14,000", shifted_pos)
        self.assertIn("Second cue line 1\nSecond cue line 2", shifted_pos)

        # Negative shift of -2.0s clamps cue 1 start to 00:00:00,000 (end 00:00:01,500)
        shifted_neg = subtitle_offset.shift_srt_content(SAMPLE_SRT, -2.0)
        self.assertIn("1\n00:00:00,000 --> 00:00:01,500", shifted_neg)
        self.assertIn("2\n00:00:08,200 --> 00:00:10,800", shifted_neg)

        # Negative shift of -4.0s drops cue 1 completely and renumbers cue 2 -> 1
        shifted_drop = subtitle_offset.shift_srt_content(SAMPLE_SRT, -4.0)
        self.assertNotIn("Hello world!", shifted_drop)
        self.assertTrue(shifted_drop.startswith("1\n00:00:06,200 --> 00:00:08,800"))

    def test_path_helpers_and_safety_guard(self):
        p = subtitle_offset.build_offset_subtitle_path("/media/Movies/Dune.2024.mkv", "eng")
        self.assertEqual(p, "/media/Movies/Dune.2024.eng.offset.srt")
        self.assertTrue(subtitle_offset.is_offset_subtitle_path(p))
        self.assertFalse(subtitle_offset.is_offset_subtitle_path("/media/Movies/Dune.2024.eng.srt"))
        self.assertFalse(subtitle_offset.remove_offset_subtitle_file("/media/Movies/Dune.2024.eng.srt"))

    def test_merge_subtitle_tracks_prefers_authoritative_item_streams(self):
        stale_session = [
            {"index": 2, "displayTitle": "English Embedded", "isExternal": False},
        ]
        fresh_item = [
            {"index": 2, "displayTitle": "English Embedded", "isExternal": False},
            {"index": 3, "displayTitle": "English External SRT", "isExternal": True},
        ]
        merged = subtitle_offset.merge_subtitle_tracks(stale_session, fresh_item)
        self.assertEqual([t["index"] for t in merged], [2, 3])

        # Fallback to session snapshot when /Items tracks unavailable
        fallback = subtitle_offset.merge_subtitle_tracks(stale_session, [])
        self.assertEqual([t["index"] for t in fallback], [2])

    def test_store_persists_across_reloads(self):
        with tempfile.TemporaryDirectory() as tmp:
            s1 = subtitle_offset.SubtitleOffsetStore(tmp)
            s1.set(MOVIE_ID, {"offsetSeconds": 1.2, "shiftedPath": "/tmp/a.eng.offset.srt", "sourceIndex": 2})
            self.assertEqual(s1.get_offset(MOVIE_ID), 1.2)

            s2 = subtitle_offset.SubtitleOffsetStore(tmp)
            self.assertEqual(s2.get_offset(MOVIE_ID), 1.2)
            self.assertEqual(s2.get(MOVIE_ID)["sourceIndex"], 2)

            s2.delete(MOVIE_ID)
            self.assertEqual(s2.get_offset(MOVIE_ID), 0.0)


class FakeJellyfinOffsetServer:
    def __init__(self, media_dir):
        self.media_dir = media_dir
        self.sessions = []
        self.items = {}
        self.extracted_srts = {}  # (item_id, index) -> srt string
        self.requests = []
        self.on_refresh = None  # callable(item_id)
        self.on_remote_download = None  # callable(item_id, sub_id)
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def _send_json(self, code, payload):
                raw = json.dumps(payload).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self):
                parsed = urllib.parse.urlsplit(self.path)
                qs = urllib.parse.parse_qs(parsed.query)
                outer.requests.append({"method": "GET", "path": parsed.path, "query": qs})
                parts = parsed.path.strip("/").split("/")

                if parsed.path == "/Sessions":
                    return self._send_json(200, outer.sessions)
                if parsed.path == "/Users":
                    return self._send_json(200, [{"Id": USER_ID, "Name": "ayush"}])
                if len(parts) == 4 and parts[0] == "Users" and parts[2] == "Items":
                    it = outer.items.get(parts[3])
                    if not it:
                        return self._send_json(404, {"error": "not found"})
                    return self._send_json(200, it)
                if len(parts) == 7 and parts[0] == "Videos" and parts[3] == "Subtitles" and parts[6] == "Stream.srt":
                    srt = outer.extracted_srts.get((parts[1], int(parts[4])))
                    if srt is None:
                        return self._send_json(404, {"error": "not found"})
                    raw = srt.encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Length", str(len(raw)))
                    self.end_headers()
                    self.wfile.write(raw)
                    return
                return self._send_json(404, {"error": "not found"})

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(n) if n > 0 else b""
                body = json.loads(raw.decode("utf-8")) if raw else None
                parsed = urllib.parse.urlsplit(self.path)
                qs = urllib.parse.parse_qs(parsed.query)
                outer.requests.append({"method": "POST", "path": parsed.path, "query": qs, "body": body})
                parts = parsed.path.strip("/").split("/")

                if len(parts) == 3 and parts[0] == "Items" and parts[2] == "Refresh":
                    if outer.on_refresh:
                        outer.on_refresh(parts[1])
                    self.send_response(204)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                if len(parts) == 5 and parts[0] == "Items" and parts[2] == "RemoteSearch" and parts[3] == "Subtitles":
                    if outer.on_remote_download:
                        outer.on_remote_download(parts[1], urllib.parse.unquote(parts[4]))
                    self.send_response(204)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                if len(parts) >= 3 and parts[0] == "Sessions":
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


class SubtitleOffsetEndpointTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.media_dir = os.path.join(self.tmp.name, "media")
        self.data_dir = os.path.join(self.tmp.name, "data")
        os.makedirs(self.media_dir)
        os.makedirs(self.data_dir)
        self.key_file = os.path.join(self.tmp.name, ".jellyfin-key")
        with open(self.key_file, "w") as f:
            f.write("secret-jf-key\n")

        self.media_path = os.path.join(self.media_dir, "Dune.2024.1080p.WEB-DL-FLUX.mkv")
        with open(self.media_path, "wb") as f:
            f.write(b"fake-mkv")
        self.orig_srt_path = os.path.join(self.media_dir, "Dune.2024.1080p.WEB-DL-FLUX.eng.srt")
        with open(self.orig_srt_path, "w", encoding="utf-8") as f:
            f.write(SAMPLE_SRT)

        self.jf = FakeJellyfinOffsetServer(self.media_dir)
        self.addCleanup(self.jf.close)

        self.patches = [
            mock.patch.object(pcapi, "JELLYFIN_URL", self.jf.base_url),
            mock.patch.object(pcapi, "JELLYFIN_KEY_FILE", self.key_file),
            mock.patch.object(pcapi, "DATA_DIR", self.data_dir),
            mock.patch.object(pcapi, "SUBTITLE_OFFSETS", None),
            mock.patch.object(pcapi, "WATCH", None),
        ]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)

    def _seed_movie_with_external_and_embedded(self):
        base_streams = [
            {"Type": "Video", "Index": 0, "Codec": "hevc"},
            {"Type": "Audio", "Index": 1, "Codec": "eac3", "Language": "eng", "Channels": 6},
            {
                "Type": "Subtitle",
                "Index": 2,
                "Codec": "subrip",
                "Language": "eng",
                "DisplayTitle": "English - Embedded SRT",
                "IsExternal": False,
            },
            {
                "Type": "Subtitle",
                "Index": 3,
                "Codec": "subrip",
                "Language": "eng",
                "DisplayTitle": "English - External SRT",
                "IsExternal": True,
                "Path": self.orig_srt_path,
            },
            {
                "Type": "Subtitle",
                "Index": 4,
                "Codec": "pgssub",
                "Language": "eng",
                "DisplayTitle": "English - PGS",
                "IsExternal": False,
            },
        ]
        self.jf.items[MOVIE_ID] = {
            "Id": MOVIE_ID,
            "Type": "Movie",
            "Name": "Dune: Part Two",
            "Path": self.media_path,
            "MediaSources": [{"Id": MOVIE_ID, "Path": self.media_path, "MediaStreams": list(base_streams)}],
            "MediaStreams": list(base_streams),
        }
        self.jf.sessions = [
            {
                "Id": "sess-tv-1",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "UserId": USER_ID,
                "SupportsRemoteControl": True,
                "PlayState": {
                    "PositionTicks": 5_000_000_000,
                    "CanSeek": True,
                    "IsPaused": False,
                    "AudioStreamIndex": 1,
                    "SubtitleStreamIndex": 3,
                },
                "NowPlayingItem": {
                    "Id": MOVIE_ID,
                    "Name": "Dune: Part Two",
                    "Type": "Movie",
                    "Path": self.media_path,
                    "RunTimeTicks": 99_600_000_000,
                    # Intentionally stale session MediaStreams (never updated mid-playback)
                    "MediaStreams": list(base_streams),
                },
            }
        ]

        def _scan_offset_files(iid):
            it = self.jf.items[iid]
            streams = [
                s for s in it["MediaSources"][0]["MediaStreams"]
                if not subtitle_offset.is_offset_subtitle_path(s.get("Path"))
            ]
            next_idx = max((s["Index"] for s in streams), default=0) + 1
            for fname in sorted(os.listdir(self.media_dir)):
                fpath = os.path.join(self.media_dir, fname)
                if subtitle_offset.is_offset_subtitle_path(fpath) and os.path.isfile(fpath):
                    streams.append({
                        "Type": "Subtitle",
                        "Index": next_idx,
                        "Codec": "subrip",
                        "Language": "eng",
                        "DisplayTitle": "English - Offset SRT",
                        "IsExternal": True,
                        "Path": fpath,
                    })
                    next_idx += 1
            it["MediaSources"][0]["MediaStreams"] = streams
            it["MediaStreams"] = streams
            # Simulate Jellyfin webhook waking the waiter
            pcapi._watch_service().notify_item_updated(iid)

        self.jf.on_refresh = _scan_offset_files

    def test_external_offset_adjust_reapply_and_reset_cleanup(self):
        self._seed_movie_with_external_and_embedded()

        # 1. Apply +0.5 s offset on external SRT (index 3)
        code, body = pcapi.route_round4_post("/api/jellyfin/tv/subtitle-offset", {
            "itemId": MOVIE_ID,
            "subtitleStreamIndex": 3,
            "offsetSeconds": 0.5,
        })
        self.assertEqual(code, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["offsetSeconds"], 0.5)
        self.assertEqual(body["subtitleStreamIndex"], 5)

        offset_file = os.path.join(self.media_dir, "Dune.2024.1080p.WEB-DL-FLUX.eng.offset.srt")
        self.assertTrue(os.path.isfile(offset_file))
        with open(offset_file, "r", encoding="utf-8") as f:
            txt1 = f.read()
        self.assertIn("00:00:01,500 --> 00:00:04,000", txt1)

        # Original file must be completely untouched
        with open(self.orig_srt_path, "r", encoding="utf-8") as f:
            self.assertEqual(f.read(), SAMPLE_SRT)

        # TV must have been reloaded at current PositionTicks with subtitleStreamIndex=5
        play_reqs = [r for r in self.jf.requests if r["path"] == "/Sessions/sess-tv-1/Playing"]
        self.assertEqual(len(play_reqs), 1)
        self.assertEqual(play_reqs[-1]["query"]["subtitleStreamIndex"], ["5"])
        self.assertEqual(play_reqs[-1]["query"]["startPositionTicks"], ["5000000000"])

        # Session response exposes persisted offset AND merged offset subtitle track
        code_s, sess = pcapi.jellyfin_tv_session()
        self.assertEqual(code_s, 200)
        self.assertEqual(sess["subtitleOffsetSeconds"], 0.5)
        self.assertIn(5, [t["index"] for t in sess["subtitleTracks"]])

        # 2. Apply +1.2 s while currently selected on shifted stream (index 5) -> MUST shift from ORIGINAL, not double-shift!
        code2, body2 = pcapi.jellyfin_tv_subtitle_offset({
            "itemId": MOVIE_ID,
            "subtitleStreamIndex": 5,
            "offsetSeconds": 1.2,
        })
        self.assertEqual(code2, 200)
        self.assertEqual(body2["offsetSeconds"], 1.2)
        with open(offset_file, "r", encoding="utf-8") as f:
            txt2 = f.read()
        self.assertIn("00:00:02,200 --> 00:00:04,700", txt2)  # 1.0 + 1.2 = 2.2s (NOT 2.7s!)

        # 3. Reset (0.0 s) removes `.offset.srt`, restores original track (index 3), clears persisted offset
        code3, body3 = pcapi.jellyfin_tv_subtitle_offset({
            "itemId": MOVIE_ID,
            "subtitleStreamIndex": 5,
            "offsetSeconds": 0.0,
        })
        self.assertEqual(code3, 200)
        self.assertEqual(body3["offsetSeconds"], 0.0)
        self.assertEqual(body3["subtitleStreamIndex"], 3)
        self.assertFalse(os.path.exists(offset_file))
        self.assertTrue(os.path.isfile(self.orig_srt_path))

        code_s2, sess2 = pcapi.jellyfin_tv_session()
        self.assertEqual(code_s2, 200)
        self.assertEqual(sess2["subtitleOffsetSeconds"], 0.0)
        self.assertNotIn(5, [t["index"] for t in sess2["subtitleTracks"]])

    def test_embedded_subtitle_extraction_and_pgs_rejection(self):
        self._seed_movie_with_external_and_embedded()
        self.jf.extracted_srts[(MOVIE_ID, 2)] = SAMPLE_SRT

        # Embedded SRT (index 2) extracted via Jellyfin endpoint & shifted
        code, body = pcapi.jellyfin_tv_subtitle_offset({
            "itemId": MOVIE_ID,
            "subtitleStreamIndex": 2,
            "offsetSeconds": -0.5,
        })
        self.assertEqual(code, 200)
        self.assertEqual(body["offsetSeconds"], -0.5)
        offset_file = os.path.join(self.media_dir, "Dune.2024.1080p.WEB-DL-FLUX.eng.offset.srt")
        with open(offset_file, "r", encoding="utf-8") as f:
            self.assertIn("00:00:00,500 --> 00:00:03,000", f.read())

        # Image-based PGS subtitle (index 4) cleanly rejected with 422
        code_pgs, body_pgs = pcapi.jellyfin_tv_subtitle_offset({
            "itemId": MOVIE_ID,
            "subtitleStreamIndex": 4,
            "offsetSeconds": 0.5,
        })
        self.assertEqual(code_pgs, 422)
        self.assertIn("Image-based", body_pgs["error"])

    def test_download_subtitle_refreshes_waits_for_event_and_tv_session_merges_new_track(self):
        self._seed_movie_with_external_and_embedded()

        def _on_dl(iid, sub_id):
            # Simulate Jellyfin registering the new downloaded external SRT slightly asynchronously on refresh
            def _delayed_register():
                time.sleep(0.05)
                it = self.jf.items[iid]
                new_stream = {
                    "Type": "Subtitle",
                    "Index": 9,
                    "Codec": "subrip",
                    "Language": "eng",
                    "DisplayTitle": "English - Downloaded SDH",
                    "IsExternal": True,
                    "Path": os.path.join(self.media_dir, "Dune.2024.eng.sdh.srt"),
                }
                it["MediaSources"][0]["MediaStreams"].append(new_stream)
                it["MediaStreams"].append(new_stream)
                pcapi._handle_jellyfin_hook({"NotificationType": "ItemUpdated", "ItemId": iid})
            threading.Thread(target=_delayed_register, daemon=True).start()

        self.jf.on_remote_download = _on_dl
        self.jf.on_refresh = lambda iid: None  # delayed thread simulates async Jellyfin refresh completion

        code, res = pcapi.route_round4_post("/api/watch/subtitles/download", {
            "jellyfinItemId": MOVIE_ID,
            "subtitleId": "os-sub-999",
        })
        self.assertEqual(code, 200)
        self.assertEqual(res["addedTrackIndex"], 9)
        self.assertIn(9, [t["index"] for t in res["subtitleTracks"]])

        # TV session snapshot still has stale NowPlayingItem.MediaStreams (indices 2,3,4),
        # yet jellyfin_tv_session MUST include newly downloaded track 9 from /Items!
        code_s, sess = pcapi.jellyfin_tv_session()
        self.assertEqual(code_s, 200)
        self.assertIn(9, [t["index"] for t in sess["subtitleTracks"]])

        # Selecting track 9 on TV (absent from stale NowPlayingItem.MediaStreams) automatically reloads at current position
        code_cmd, res_cmd = pcapi.jellyfin_tv_command({
            "command": "SetSubtitleStreamIndex",
            "index": 9,
        })
        self.assertEqual(code_cmd, 200)
        self.assertTrue(res_cmd["reloaded"])
        play_reqs = [r for r in self.jf.requests if r["path"] == "/Sessions/sess-tv-1/Playing"]
        self.assertEqual(play_reqs[-1]["query"]["subtitleStreamIndex"], ["9"])


if __name__ == "__main__":
    unittest.main()
