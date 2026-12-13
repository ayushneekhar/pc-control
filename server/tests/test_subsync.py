import json
import os
import stat
import sys
import tempfile
import threading
import time
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import auto_subsync  # noqa: E402
import pcapi  # noqa: E402
import subsync  # noqa: E402


MOVIE_ID = "abcdef0123456789abcdef0123456789"
USER_ID = "11223344556677889900aabbccddeeff"

SAMPLE_SRT = """\ufeff1
00:00:01,500 --> 00:00:04,000
<i>Hello</i> there!

2
00:00:10,000 --> 00:00:13,250
General Kenobi.
You are a bold one.

3
00:00:25,000 --> 00:00:28,000
Line at twenty-five seconds.

4
00:01:05,000 --> 00:01:08,000
Far later dialogue line.
"""

SAMPLE_VTT = """WEBVTT
Kind: captions

NOTE Keep this note block

cue-a
00:01.500 --> 00:04.000 align:start position:10%
First <b>WebVTT</b> cue

00:00:15.250 --> 00:00:18.750
Second WebVTT cue
"""


class SubsyncPureUnitTests(unittest.TestCase):
    def test_shift_srt_exact_ms_and_negative_clamping(self):
        shifted, count = subsync.shift_srt_text_ms(SAMPLE_SRT, 1250)
        self.assertEqual(count, 4)
        self.assertIn("00:00:02,750 --> 00:00:05,250", shifted)
        self.assertIn("00:00:11,250 --> 00:00:14,500", shifted)
        self.assertIn("General Kenobi.\nYou are a bold one.", shifted)

        # Shift -2000ms: cue 1 starts at -500ms -> clamped to 00:00:00,000, ends at 00:00:02,000
        shifted_neg, count_neg = subsync.shift_srt_text_ms(SAMPLE_SRT, -2000)
        self.assertEqual(count_neg, 4)
        self.assertIn("1\n00:00:00,000 --> 00:00:02,000", shifted_neg)
        self.assertIn("2\n00:00:08,000 --> 00:00:11,250", shifted_neg)

        # Shift -5000ms: cue 1 ends <= 0 -> dropped, cue 2 renumbered to 1
        shifted_drop, count_drop = subsync.shift_srt_text_ms(SAMPLE_SRT, -5000)
        self.assertEqual(count_drop, 3)
        self.assertNotIn("Hello", shifted_drop)
        self.assertTrue(shifted_drop.startswith("1\n00:00:05,000 --> 00:00:08,250"))

    def test_shift_vtt_preserves_header_settings_and_clamps_negative(self):
        shifted, count = subsync.shift_vtt_text_ms(SAMPLE_VTT, -2000)
        self.assertEqual(count, 2)
        self.assertTrue(shifted.startswith("WEBVTT"))
        self.assertIn("NOTE Keep this note block", shifted)
        self.assertIn("cue-a\n00:00:00.000 --> 00:00:02.000 align:start position:10%", shifted)
        self.assertIn("00:00:13.250 --> 00:00:16.750", shifted)

    def test_parse_and_list_cues_window_and_tag_stripping(self):
        cues = subsync.list_subtitle_cues(
            sub_path=None,
            position_ms=12_000,
            window_ms=15_000,
            raw_text=SAMPLE_SRT,
            fmt="srt",
        )
        # Window [0, 27000] includes cues 1 (1500..4000), 2 (10000..13250), 3 (25000..28000), excludes cue 4 (65000)
        self.assertEqual([c["index"] for c in cues], [1, 2, 3])
        self.assertEqual(cues[0]["text"], "Hello there!")
        self.assertEqual(cues[1]["startMs"], 10_000)
        self.assertEqual(cues[1]["text"], "General Kenobi. You are a bold one.")

        # Tight window around 12_000 +/- 3_000 -> only cue 2
        tight = subsync.list_subtitle_cues(
            sub_path=None,
            position_ms=12_000,
            window_ms=3_000,
            raw_text=SAMPLE_SRT,
            fmt="srt",
        )
        self.assertEqual([c["index"] for c in tight], [2])

        # VTT cue extraction strips HTML tags cleanly
        vtt_cues = subsync.list_subtitle_cues(
            sub_path=None,
            position_ms=10_000,
            window_ms=20_000,
            raw_text=SAMPLE_VTT,
            fmt="vtt",
        )
        self.assertEqual(len(vtt_cues), 2)
        self.assertEqual(vtt_cues[0]["text"], "First WebVTT cue")

    def test_parse_ffsubsync_output(self):
        sample_log = """
        INFO:ffsubsync.ffsubsync:extracting speech segments from reference...
        INFO:ffsubsync.ffsubsync:score: 214.523
        INFO:ffsubsync.ffsubsync:offset seconds: -1.425
        INFO:ffsubsync.ffsubsync:framerate scale factor: 1.001
        """
        parsed = subsync.parse_ffsubsync_output(sample_log)
        self.assertEqual(parsed["offsetSeconds"], -1.425)
        self.assertEqual(parsed["offsetMs"], -1425)
        self.assertEqual(parsed["framerateScale"], 1.001)
        self.assertEqual(parsed["score"], 214.523)

    def test_path_validation_media_roots_and_gdrive_rejection(self):
        with tempfile.TemporaryDirectory() as tmp:
            media_root = os.path.join(tmp, "hdd", "Media")
            gdrive_root = os.path.join(tmp, "mounts", "gdrive-media")
            outside_dir = os.path.join(tmp, "etc")
            os.makedirs(os.path.join(media_root, "Movies"), exist_ok=True)
            os.makedirs(os.path.join(gdrive_root, "Movies"), exist_ok=True)
            os.makedirs(outside_dir, exist_ok=True)

            good_srt = os.path.join(media_root, "Movies", "Film.en.srt")
            gd_srt = os.path.join(gdrive_root, "Movies", "Cloud.en.srt")
            bad_srt = os.path.join(outside_dir, "secret.srt")
            for p in (good_srt, gd_srt, bad_srt):
                with open(p, "w", encoding="utf-8") as f:
                    f.write(SAMPLE_SRT)

            # Symlink inside media_root pointing into gdrive_root must be rejected for writes!
            sym_gd = os.path.join(media_root, "Movies", "link.srt")
            os.symlink(gd_srt, sym_gd)

            # Valid writable path passes
            self.assertEqual(
                subsync.validate_media_path(good_srt, media_roots=[media_root], readonly_roots=[gdrive_root]),
                os.path.realpath(good_srt),
            )

            # Outside media root rejected (read or write)
            with self.assertRaises(subsync.SubsyncError) as ctx:
                subsync.validate_media_path(bad_srt, media_roots=[media_root], readonly_roots=[gdrive_root])
            self.assertEqual(ctx.exception.status, 403)

            # gdrive-media rejected for writes (direct and symlink)
            for target in (gd_srt, sym_gd):
                with self.assertRaises(subsync.SubsyncError) as ctx:
                    subsync.validate_media_path(
                        target,
                        media_roots=[media_root],
                        readonly_roots=[gdrive_root],
                        require_writable=True,
                    )
                self.assertEqual(ctx.exception.status, 403)
                self.assertIn("Google Drive", ctx.exception.message)

            # gdrive-media allowed for read-only cue listing
            self.assertEqual(
                subsync.validate_media_path(
                    gd_srt,
                    media_roots=[media_root],
                    readonly_roots=[gdrive_root],
                    require_writable=False,
                    allow_readonly_read=True,
                ),
                os.path.realpath(gd_srt),
            )

    def test_shift_backup_once_and_restore_orig(self):
        with tempfile.TemporaryDirectory() as tmp:
            media_root = os.path.join(tmp, "Media")
            os.makedirs(media_root)
            srt_path = os.path.join(media_root, "Movie.en.srt")
            with open(srt_path, "w", encoding="utf-8") as f:
                f.write(SAMPLE_SRT)

            refreshed = []
            res1 = subsync.shift_subtitle(
                srt_path,
                1000,
                trigger_refresh=lambda: refreshed.append("shift1"),
                media_roots=[media_root],
                readonly_roots=[],
            )
            self.assertTrue(res1["ok"])
            self.assertTrue(res1["hasBackup"])
            self.assertEqual(res1["offsetMs"], 1000)
            self.assertEqual(refreshed, ["shift1"])

            orig_path = subsync.backup_path_for(srt_path)
            self.assertTrue(os.path.isfile(orig_path))
            with open(orig_path, "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), SAMPLE_SRT)
            with open(srt_path, "r", encoding="utf-8") as f:
                self.assertIn("00:00:02,500 --> 00:00:05,000", f.read())

            # Second shift must NOT overwrite `.orig`
            subsync.shift_subtitle(srt_path, 500, media_roots=[media_root], readonly_roots=[])
            with open(orig_path, "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), SAMPLE_SRT)
            with open(srt_path, "r", encoding="utf-8") as f:
                self.assertIn("00:00:03,000 --> 00:00:05,500", f.read())

            # Restore brings back original bytes and removes `.orig`
            res_restore = subsync.restore_subtitle(
                srt_path,
                trigger_refresh=lambda: refreshed.append("restore"),
                media_roots=[media_root],
                readonly_roots=[],
            )
            self.assertTrue(res_restore["restored"])
            self.assertFalse(res_restore["hasBackup"])
            self.assertFalse(os.path.exists(orig_path))
            with open(srt_path, "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), SAMPLE_SRT)
            self.assertEqual(refreshed, ["shift1", "restore"])

            # Restoring again with no backup raises 404
            with self.assertRaises(subsync.SubsyncError) as ctx:
                subsync.restore_subtitle(srt_path, media_roots=[media_root], readonly_roots=[])
            self.assertEqual(ctx.exception.status, 404)

    def test_auto_sync_subtitle_runs_fake_ffsubsync_and_replaces_atomically(self):
        with tempfile.TemporaryDirectory() as tmp:
            media_root = os.path.join(tmp, "Media")
            os.makedirs(media_root)
            vid_path = os.path.join(media_root, "Movie.mkv")
            srt_path = os.path.join(media_root, "Movie.en.srt")
            with open(vid_path, "wb") as f:
                f.write(b"fake-video")
            with open(srt_path, "w", encoding="utf-8") as f:
                f.write(SAMPLE_SRT)

            # Create a lightweight executable fake ffsubsync script
            fake_bin = os.path.join(tmp, "fake-ffsubsync")
            with open(fake_bin, "w", encoding="utf-8") as f:
                f.write(
                    "#!/usr/bin/env python3\n"
                    "import sys\n"
                    "args = sys.argv[1:]\n"
                    "out_idx = args.index('-o') + 1\n"
                    "out_path = args[out_idx]\n"
                    "with open(out_path, 'w', encoding='utf-8') as out:\n"
                    "    out.write('1\\n00:00:03,000 --> 00:00:05,500\\nSynced line\\n')\n"
                    "sys.stderr.write('INFO: score: 99.500\\nINFO: offset seconds: 1.500\\nINFO: framerate scale factor: 1.000\\n')\n"
                )
            os.chmod(fake_bin, os.stat(fake_bin).st_mode | stat.S_IEXEC)

            refreshed = []
            res = subsync.auto_sync_subtitle(
                video_path=vid_path,
                sub_path=srt_path,
                trigger_refresh=lambda: refreshed.append(True),
                ffsubsync_bin=fake_bin,
                media_roots=[media_root],
                readonly_roots=[],
            )
            self.assertTrue(res["ok"])
            self.assertEqual(res["offsetMs"], 1500)
            self.assertEqual(res["offsetSeconds"], 1.5)
            self.assertEqual(res["framerateScale"], 1.0)
            self.assertEqual(res["score"], 99.5)
            self.assertTrue(res["hasBackup"])
            self.assertEqual(refreshed, [True])

            with open(srt_path, "r", encoding="utf-8") as f:
                self.assertIn("Synced line", f.read())
            with open(subsync.backup_path_for(srt_path), "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), SAMPLE_SRT)

    def test_decode_utf16_and_whitespace_blocks_and_vtt_note_handling(self):
        # PC-S6: UTF-16LE and UTF-16BE BOM detection
        for enc in ("utf-16-le", "utf-16-be"):
            bom = b"\xff\xfe" if enc == "utf-16-le" else b"\xfe\xff"
            raw = bom + SAMPLE_SRT.lstrip("\ufeff").encode(enc)
            decoded = subsync.decode_subtitle_bytes(raw)
            self.assertIn("General Kenobi.", decoded)

        # PC-S6: Whitespace-only blank lines between cues & lone CR
        ws_srt = "1\r00:00:01,000 --> 00:00:03,000\rFirst\r   \t  \r2\r00:00:05,000 --> 00:00:07,000\rSecond\r"
        cues = subsync.parse_subtitle_cues(ws_srt, fmt="srt")
        self.assertEqual(len(cues), 2)
        self.assertEqual([c["text"] for c in cues], ["First", "Second"])

        # PC-S6: Cue ID starting with "Note" is NOT dropped; mid-file NOTE stays in place (not hoisted)
        vtt_note = (
            "WEBVTT\n\n"
            "Note1\n"
            "00:00:01.000 --> 00:00:03.000\n"
            "Cue with Note1 ID\n\n"
            "NOTE mid-file comment\n\n"
            "00:00:05.000 --> 00:00:07.000\n"
            "Second cue\n"
        )
        vtt_cues = subsync.parse_subtitle_cues(vtt_note, fmt="vtt")
        self.assertEqual([c["text"] for c in vtt_cues], ["Cue with Note1 ID", "Second cue"])

        shifted_vtt, count = subsync.shift_vtt_text_ms(vtt_note, 1000)
        self.assertEqual(count, 2)
        self.assertIn("Note1\n00:00:02.000 --> 00:00:04.000\nCue with Note1 ID", shifted_vtt)
        # Mid-file NOTE must appear AFTER Note1 cue and BEFORE Second cue (never hoisted)
        self.assertLess(shifted_vtt.index("Cue with Note1 ID"), shifted_vtt.index("NOTE mid-file comment"))
        self.assertLess(shifted_vtt.index("NOTE mid-file comment"), shifted_vtt.index("Second cue"))

    def test_failed_autosync_or_empty_shift_does_not_create_orig_backup(self):
        # PC-S4: ensure_backup must only happen AFTER validation succeeds
        with tempfile.TemporaryDirectory() as tmp:
            media_root = os.path.join(tmp, "Media")
            os.makedirs(media_root)
            vid_path = os.path.join(media_root, "Movie.mkv")
            srt_path = os.path.join(media_root, "Movie.en.srt")
            with open(vid_path, "wb") as f:
                f.write(b"mkv")
            with open(srt_path, "w", encoding="utf-8") as f:
                f.write("1\n00:00:01,000 --> 00:00:02,000\nOnly early cue\n")

            # Failing shift (-10s drops all cues -> 422) must NOT leave `.orig` behind
            with self.assertRaises(subsync.SubsyncError) as ctx:
                subsync.shift_subtitle(srt_path, -10_000, media_roots=[media_root], readonly_roots=[])
            self.assertEqual(ctx.exception.status, 422)
            self.assertFalse(os.path.exists(subsync.backup_path_for(srt_path)))

            # Failing ffsubsync (non-zero exit) must NOT leave `.orig` behind
            fail_bin = os.path.join(tmp, "fail-ffsubsync")
            with open(fail_bin, "w", encoding="utf-8") as f:
                f.write("#!/usr/bin/env python3\nimport sys\nsys.exit(1)\n")
            os.chmod(fail_bin, os.stat(fail_bin).st_mode | stat.S_IEXEC)

            with self.assertRaises(subsync.SubsyncError) as ctx2:
                subsync.auto_sync_subtitle(
                    video_path=vid_path,
                    sub_path=srt_path,
                    ffsubsync_bin=fail_bin,
                    media_roots=[media_root],
                    readonly_roots=[],
                )
            self.assertEqual(ctx2.exception.status, 502)
            self.assertFalse(os.path.exists(subsync.backup_path_for(srt_path)))


class FakeJellyfinSubsyncServer:
    def __init__(self):
        self.items = {}
        self.sessions = []
        self.extracted_srts = {}
        self.refresh_calls = []
        self.session_post_calls = []
        self.on_refresh = None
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
                parts = parsed.path.strip("/").split("/")
                if len(parts) == 3 and parts[0] == "Items" and parts[2] == "Refresh":
                    outer.refresh_calls.append(parts[1])
                    if callable(outer.on_refresh):
                        outer.on_refresh(parts[1])
                    pcapi._watch_service().notify_item_updated(parts[1])
                    self.send_response(204)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                if len(parts) >= 3 and parts[0] == "Sessions":
                    outer.session_post_calls.append({"path": parsed.path, "query": qs, "body": body})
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


class SubsyncApiEndpointTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.media_root = os.path.join(self.tmp.name, "Media")
        self.gdrive_root = os.path.join(self.tmp.name, "gdrive-media")
        self.data_dir = os.path.join(self.tmp.name, "data")
        os.makedirs(os.path.join(self.media_root, "Movies"))
        os.makedirs(os.path.join(self.gdrive_root, "Movies"))
        os.makedirs(self.data_dir)

        self.key_file = os.path.join(self.tmp.name, ".jellyfin-key")
        with open(self.key_file, "w", encoding="utf-8") as f:
            f.write("test-jf-key\n")

        self.video_path = os.path.join(self.media_root, "Movies", "Arrival.2016.mkv")
        self.srt_path = os.path.join(self.media_root, "Movies", "Arrival.2016.en.srt")
        self.gd_srt_path = os.path.join(self.gdrive_root, "Movies", "Arrival.2016.en.srt")
        with open(self.video_path, "wb") as f:
            f.write(b"fake-mkv")
        with open(self.srt_path, "w", encoding="utf-8") as f:
            f.write(SAMPLE_SRT)
        with open(self.gd_srt_path, "w", encoding="utf-8") as f:
            f.write(SAMPLE_SRT)

        self.fake_ffsubsync = os.path.join(self.tmp.name, "fake-ffsubsync")
        with open(self.fake_ffsubsync, "w", encoding="utf-8") as f:
            f.write(
                "#!/usr/bin/env python3\n"
                "import sys\n"
                "args = sys.argv[1:]\n"
                "out_path = args[args.index('-o') + 1]\n"
                "with open(out_path, 'w', encoding='utf-8') as out:\n"
                "    out.write('1\\n00:00:02,000 --> 00:00:04,500\\nAuto-synced line\\n')\n"
                "sys.stderr.write('INFO: offset seconds: 0.500\\nINFO: framerate scale factor: 1.000\\n')\n"
            )
        os.chmod(self.fake_ffsubsync, os.stat(self.fake_ffsubsync).st_mode | stat.S_IEXEC)

        self.jf = FakeJellyfinSubsyncServer()
        self.addCleanup(self.jf.close)

        streams = [
            {"Type": "Video", "Index": 0, "Codec": "hevc"},
            {"Type": "Audio", "Index": 1, "Codec": "eac3", "Language": "eng"},
            {
                "Type": "Subtitle",
                "Index": 2,
                "Codec": "subrip",
                "Language": "eng",
                "DisplayTitle": "English Embedded",
                "IsExternal": False,
            },
            {
                "Type": "Subtitle",
                "Index": 3,
                "Codec": "subrip",
                "Language": "eng",
                "DisplayTitle": "English External SRT",
                "IsExternal": True,
                "Path": self.srt_path,
            },
            {
                "Type": "Subtitle",
                "Index": 4,
                "Codec": "subrip",
                "Language": "eng",
                "DisplayTitle": "English Cloud SRT",
                "IsExternal": True,
                "Path": self.gd_srt_path,
            },
        ]
        self.jf.items[MOVIE_ID] = {
            "Id": MOVIE_ID,
            "Type": "Movie",
            "Name": "Arrival",
            "Path": self.video_path,
            "MediaSources": [{"Id": MOVIE_ID, "Path": self.video_path, "MediaStreams": list(streams)}],
            "MediaStreams": list(streams),
        }
        self.jf.extracted_srts[(MOVIE_ID, 2)] = SAMPLE_SRT

        self.state_file = os.path.join(self.tmp.name, "auto-subsync-state.json")
        self.patches = [
            mock.patch.object(pcapi, "JELLYFIN_URL", self.jf.base_url),
            mock.patch.object(pcapi, "JELLYFIN_KEY_FILE", self.key_file),
            mock.patch.object(pcapi, "DATA_DIR", self.data_dir),
            mock.patch.object(pcapi, "SUBTITLE_OFFSETS", None),
            mock.patch.object(pcapi, "WATCH", None),
            mock.patch.dict(os.environ, {
                "PCAPI_SUBSYNC_MEDIA_ROOTS": self.media_root,
                "PCAPI_GDRIVE_MOUNT": self.gdrive_root,
                "PCAPI_FFSUBSYNC_BIN": self.fake_ffsubsync,
                "PCAPI_AUTO_SUBSYNC_STATE_FILE": self.state_file,
            }),
        ]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)

    def test_tailscale_path_exemptions(self):
        for p in (
            "/pc/api/watch/subtitles/cues",
            "/pc/api/watch/subtitles/auto-sync",
            "/pc/api/watch/subtitles/shift",
            "/pc/api/watch/subtitles/restore",
        ):
            self.assertFalse(pcapi._is_watch_tailscale_only_path(p), f"{p} should be allowed over public API")

    def test_cues_shift_autosync_and_restore_endpoints(self):
        # 1. GET cues on external SRT
        code, cues_body = pcapi.route_round4_get("/api/watch/subtitles/cues", {
            "itemId": [MOVIE_ID],
            "subtitleIndex": ["3"],
            "positionMs": ["10000"],
        })
        self.assertEqual(code, 200)
        self.assertTrue(cues_body["ok"])
        self.assertTrue(cues_body["isExternal"])
        self.assertTrue(cues_body["canWrite"])
        self.assertFalse(cues_body["hasBackup"])
        self.assertEqual(len(cues_body["cues"]), 3)

        # 2. GET cues on embedded subtitle falls back to Jellyfin stream extraction
        code_emb, cues_emb = pcapi.route_round4_get("/api/watch/subtitles/cues", {
            "itemId": [MOVIE_ID],
            "subtitleIndex": ["2"],
            "positionMs": ["10000"],
        })
        self.assertEqual(code_emb, 200)
        self.assertFalse(cues_emb["isExternal"])
        self.assertFalse(cues_emb["canWrite"])
        self.assertEqual(len(cues_emb["cues"]), 3)

        # 3. POST shift on external SRT
        code_sh, sh_body = pcapi.route_round4_post("/api/watch/subtitles/shift", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 3,
            "offsetMs": 750,
        })
        self.assertEqual(code_sh, 200)
        self.assertTrue(sh_body["ok"])
        self.assertEqual(sh_body["offsetMs"], 750)
        self.assertTrue(sh_body["hasBackup"])
        self.assertIn(MOVIE_ID, self.jf.refresh_calls)
        with open(self.srt_path, "r", encoding="utf-8") as f:
            self.assertIn("00:00:02,250 --> 00:00:04,750", f.read())

        # 4. POST auto-sync on external SRT
        code_as, as_body = pcapi.route_round4_post("/api/watch/subtitles/auto-sync", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 3,
        })
        self.assertEqual(code_as, 200)
        self.assertTrue(as_body["ok"])
        self.assertEqual(as_body["offsetMs"], 500)
        self.assertTrue(as_body["hasBackup"])
        with open(self.srt_path, "r", encoding="utf-8") as f:
            self.assertIn("Auto-synced line", f.read())

        # 5. Embedded track rejected on auto-sync (422) and read-only gdrive rejected (403)
        code_emb_as, _ = pcapi.route_round4_post("/api/watch/subtitles/auto-sync", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 2,
        })
        self.assertEqual(code_emb_as, 422)

        code_gd_sh, gd_body = pcapi.route_round4_post("/api/watch/subtitles/shift", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 4,
            "offsetMs": 500,
        })
        self.assertEqual(code_gd_sh, 403)
        self.assertIn("Google Drive", gd_body["error"])

        # 6. POST restore brings back pristine original SRT
        code_res, res_body = pcapi.route_round4_post("/api/watch/subtitles/restore", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 3,
        })
        self.assertEqual(code_res, 200)
        self.assertTrue(res_body["restored"])
        self.assertFalse(res_body["hasBackup"])
        with open(self.srt_path, "r", encoding="utf-8") as f:
            self.assertEqual(f.read(), SAMPLE_SRT)

    def test_in_memory_vtt_shift_query_helper(self):
        shifted, count = subsync.shift_subtitle_text(SAMPLE_VTT, 1500, fmt="vtt")
        self.assertEqual(count, 2)
        self.assertIn("00:00:03.000 --> 00:00:05.500", shifted)
        self.assertIn("00:00:16.750 --> 00:00:20.250", shifted)

    def test_tv_projector_reload_and_offset_sidecar_unwrapping(self):
        # Simulate an active `.offset.srt` sidecar (stream index 5) on the projector
        offset_path = os.path.join(self.media_root, "Movies", "Arrival.2016.eng.offset.srt")
        with open(offset_path, "w", encoding="utf-8") as f:
            f.write(SAMPLE_SRT)

        offset_stream = {
            "Type": "Subtitle",
            "Index": 5,
            "Codec": "subrip",
            "Language": "eng",
            "DisplayTitle": "English Offset",
            "IsExternal": True,
            "Path": offset_path,
        }
        self.jf.items[MOVIE_ID]["MediaSources"][0]["MediaStreams"].append(offset_stream)
        self.jf.items[MOVIE_ID]["MediaStreams"].append(offset_stream)
        pcapi._subtitle_offset_store().set(MOVIE_ID, {
            "offsetSeconds": 1.2,
            "language": "eng",
            "sourceIndex": 3,
            "sourcePath": self.srt_path,
            "sourceIsExternal": True,
            "shiftedPath": offset_path,
            "shiftedIndex": 5,
        })

        # Seed active Lumio Arc 7 projector session playing Arrival at 42.5s
        self.jf.sessions = [
            {
                "Id": "sess-lumio-1",
                "DeviceName": "Lumio Arc 7",
                "Client": "Jellyfin Projector TV",
                "UserId": USER_ID,
                "SupportsRemoteControl": True,
                "NowPlayingItem": {
                    "Id": MOVIE_ID,
                    "Type": "Movie",
                    "Name": "Arrival",
                    "MediaStreams": list(self.jf.items[MOVIE_ID]["MediaStreams"]),
                },
                "PlayState": {
                    "PositionTicks": 425_000_000,
                    "AudioStreamIndex": 1,
                    "SubtitleStreamIndex": 5,
                    "IsPaused": False,
                },
            }
        ]

        # Simulate Jellyfin removing the deleted `.offset.srt` stream upon refresh
        def _on_refresh(iid):
            if iid == MOVIE_ID and not os.path.exists(offset_path):
                for key_name in ("MediaStreams",):
                    self.jf.items[MOVIE_ID][key_name] = [
                        st for st in self.jf.items[MOVIE_ID][key_name]
                        if st.get("Path") != offset_path
                    ]
                self.jf.items[MOVIE_ID]["MediaSources"][0]["MediaStreams"] = list(
                    self.jf.items[MOVIE_ID]["MediaStreams"]
                )

        self.jf.on_refresh = _on_refresh

        # 1. Cues requested using `.offset.srt` index 5 transparently unwrap to real external index 3
        code_c, cues_body = pcapi.route_round4_get("/api/watch/subtitles/cues", {
            "itemId": [MOVIE_ID],
            "subtitleIndex": ["5"],
            "positionMs": ["10000"],
        })
        self.assertEqual(code_c, 200)
        self.assertEqual(cues_body["subtitleIndex"], 3)
        self.assertTrue(cues_body["canWrite"])
        self.assertFalse(cues_body["hasBackup"])

        # 2. Save to .srt (shift) using `.offset.srt` index 5 with reloadTv=True:
        #    bakes into real srt_path, removes `.offset.srt`, reloads projector at exact position with index 3
        code_s, sh_body = pcapi.route_round4_post("/api/watch/subtitles/shift", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 5,
            "offsetMs": 1200,
            "reloadTv": True,
            "sessionId": "sess-lumio-1",
        })
        self.assertEqual(code_s, 200)
        self.assertTrue(sh_body["ok"])
        self.assertTrue(sh_body["tvReloaded"])
        self.assertEqual(sh_body["subtitleIndex"], 3)
        self.assertTrue(sh_body["hasBackup"])
        self.assertFalse(os.path.exists(offset_path))
        self.assertIsNone(pcapi._subtitle_offset_store().get(MOVIE_ID))
        self.assertTrue(any(t["index"] == 3 for t in sh_body["tvSubtitleTracks"]))
        self.assertFalse(any(t["index"] == 5 for t in sh_body["tvSubtitleTracks"]))
        with open(self.srt_path, "r", encoding="utf-8") as f:
            self.assertIn("00:00:02,700 --> 00:00:05,200", f.read())

        self.assertEqual(len(self.jf.session_post_calls), 1)
        call = self.jf.session_post_calls[0]
        self.assertEqual(call["path"], "/Sessions/sess-lumio-1/Command")
        self.assertEqual(call["body"]["Name"], "SetSubtitleStreamIndex")
        self.assertEqual(call["body"]["Arguments"]["Index"], "3")
        self.assertEqual(call["body"]["Arguments"]["Reload"], "true")
        self.assertTrue(bool(call["body"]["Arguments"].get("Version")))

        # 3. Auto-sync with reloadTv=True sends SetSubtitleStreamIndex(Reload=true, Version=...) (never PlayNow)
        self.jf.session_post_calls.clear()
        code_a, as_body = pcapi.route_round4_post("/api/watch/subtitles/auto-sync", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 3,
            "reloadTv": True,
            "sessionId": "sess-lumio-1",
        })
        self.assertEqual(code_a, 200)
        self.assertTrue(as_body["tvReloaded"])
        self.assertEqual(as_body["subtitleIndex"], 3)
        self.assertEqual(len(self.jf.session_post_calls), 1)
        self.assertEqual(self.jf.session_post_calls[0]["path"], "/Sessions/sess-lumio-1/Command")
        self.assertEqual(self.jf.session_post_calls[0]["body"]["Name"], "SetSubtitleStreamIndex")
        self.assertEqual(self.jf.session_post_calls[0]["body"]["Arguments"]["Reload"], "true")

        # 4. Restore (.orig) with reloadTv=True reloads projector via SetSubtitleStreamIndex and removes backup
        self.jf.session_post_calls.clear()
        code_r, r_body = pcapi.route_round4_post("/api/watch/subtitles/restore", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 3,
            "reloadTv": True,
            "sessionId": "sess-lumio-1",
        })
        self.assertEqual(code_r, 200)
        self.assertTrue(r_body["restored"])
        self.assertTrue(r_body["tvReloaded"])
        self.assertFalse(r_body["hasBackup"])
        self.assertEqual(len(self.jf.session_post_calls), 1)
        self.assertEqual(self.jf.session_post_calls[0]["path"], "/Sessions/sess-lumio-1/Command")
        self.assertEqual(self.jf.session_post_calls[0]["body"]["Arguments"]["Reload"], "true")
        with open(self.srt_path, "r", encoding="utf-8") as f:
            self.assertEqual(f.read(), SAMPLE_SRT)

        # 5. If TV session is playing a DIFFERENT item, reloadTv does NOT hijack playback
        self.jf.session_post_calls.clear()
        self.jf.sessions[0]["NowPlayingItem"]["Id"] = "99999999999999999999999999999999"
        code_other, other_body = pcapi.route_round4_post("/api/watch/subtitles/shift", {
            "itemId": MOVIE_ID,
            "subtitleIndex": 3,
            "offsetMs": 500,
            "reloadTv": True,
            "sessionId": "sess-lumio-1",
        })
        self.assertEqual(code_other, 200)
        self.assertFalse(other_body["tvReloaded"])
        self.assertEqual(self.jf.session_post_calls, [])

    def test_ass_subtitle_reports_can_auto_sync_true_and_can_shift_file_false(self):
        # PC-S4: .ass supports ffsubsync auto-sync but not direct .srt/.vtt shift
        ass_path = os.path.join(self.media_root, "Movies", "Arrival.2016.en.ass")
        with open(ass_path, "w", encoding="utf-8") as f:
            f.write("[Script Info]\nTitle: Test\n")
        ass_stream = {
            "Type": "Subtitle",
            "Index": 6,
            "Codec": "ass",
            "Language": "eng",
            "DisplayTitle": "English External ASS",
            "IsExternal": True,
            "Path": ass_path,
        }
        self.jf.items[MOVIE_ID]["MediaSources"][0]["MediaStreams"].append(ass_stream)
        self.jf.items[MOVIE_ID]["MediaStreams"].append(ass_stream)
        self.jf.extracted_srts[(MOVIE_ID, 6)] = SAMPLE_SRT

        code, cues_body = pcapi.route_round4_get("/api/watch/subtitles/cues", {
            "itemId": [MOVIE_ID],
            "subtitleIndex": ["6"],
            "positionMs": ["10000"],
        })
        self.assertEqual(code, 200)
        self.assertTrue(cues_body["canAutoSync"])
        self.assertFalse(cues_body["canShiftFile"])
        self.assertFalse(cues_body["canWrite"])


class AutoSubsyncScannerTests(unittest.TestCase):
    def test_bootstrap_and_incremental_sync_only_new_srts(self):
        with tempfile.TemporaryDirectory() as tmp:
            media_dir = os.path.join(tmp, "Media")
            movie_dir = os.path.join(media_dir, "Movies", "Heat (1995)")
            os.makedirs(movie_dir)
            state_file = os.path.join(tmp, "state", "state.json")

            vid = os.path.join(movie_dir, "Heat.1995.mkv")
            old_srt = os.path.join(movie_dir, "Heat.1995.en.srt")
            offset_srt = os.path.join(movie_dir, "Heat.1995.eng.offset.srt")
            with open(vid, "wb") as f:
                f.write(b"mkv")
            with open(old_srt, "w", encoding="utf-8") as f:
                f.write(SAMPLE_SRT)
            with open(offset_srt, "w", encoding="utf-8") as f:
                f.write(SAMPLE_SRT)

            # 1. Bootstrap seeds existing `.srt` (ignoring `.offset.srt`) without syncing
            synced_calls = []
            boot = auto_subsync.run_sync(
                media_dir=media_dir,
                state_file=state_file,
                bootstrap=True,
                sync_fn=lambda v, s: synced_calls.append((v, s)),
                readonly_roots=[],
            )
            self.assertEqual(boot["scanned"], 1)
            self.assertEqual(boot["bootstrapped"], 1)
            self.assertEqual(synced_calls, [])

            # 2. Normal run right after bootstrap does nothing
            run1 = auto_subsync.run_sync(
                media_dir=media_dir,
                state_file=state_file,
                min_age_seconds=0,
                sync_fn=lambda v, s: synced_calls.append((v, s)),
                refresh_fn=lambda: True,
                readonly_roots=[],
            )
            self.assertEqual(run1["synced"], 0)
            self.assertEqual(run1["skipped"], 1)
            self.assertEqual(synced_calls, [])

            # 3. Drop a brand new OpenSubtitles `.srt` -> synced once!
            new_srt = os.path.join(movie_dir, "Heat.1995.en.sdh.srt")
            with open(new_srt, "w", encoding="utf-8") as f:
                f.write(SAMPLE_SRT)

            refreshed = []

            def _fake_sync(v, s):
                synced_calls.append((v, s))
                with open(s, "w", encoding="utf-8") as out:
                    out.write(SAMPLE_SRT + "\n")
                return {"offsetMs": 320, "framerateScale": 1.0}

            run2 = auto_subsync.run_sync(
                media_dir=media_dir,
                state_file=state_file,
                min_age_seconds=0,
                sync_fn=_fake_sync,
                refresh_fn=lambda: refreshed.append(True),
                readonly_roots=[],
            )
            self.assertEqual(run2["synced"], 1)
            self.assertEqual(run2["skipped"], 1)
            self.assertEqual(len(synced_calls), 1)
            self.assertEqual(synced_calls[0], (os.path.realpath(vid), os.path.realpath(new_srt)))
            self.assertEqual(refreshed, [True])

            # 4. Next run skips both old and newly synced `.srt`!
            run3 = auto_subsync.run_sync(
                media_dir=media_dir,
                state_file=state_file,
                min_age_seconds=0,
                sync_fn=_fake_sync,
                refresh_fn=lambda: refreshed.append(True),
                readonly_roots=[],
            )
            self.assertEqual(run3["synced"], 0)
            self.assertEqual(run3["skipped"], 2)
            self.assertEqual(len(synced_calls), 1)

    def test_unmounted_media_dir_returns_cleanly(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = os.path.join(tmp, "does-not-exist")
            state_file = os.path.join(tmp, "state.json")
            res = auto_subsync.run_sync(media_dir=missing, state_file=state_file, readonly_roots=[])
            self.assertTrue(res["unmounted"])
            self.assertEqual(res["synced"], 0)

    def test_manual_shift_and_restore_update_state_so_timer_does_not_clobber(self):
        # PC-S1: manual shift and restore must record (mtime, size) in state.json so auto_subsync skips them
        with tempfile.TemporaryDirectory() as tmp:
            media_dir = os.path.join(tmp, "Media")
            movie_dir = os.path.join(media_dir, "Movies", "Interstellar (2014)")
            os.makedirs(movie_dir)
            state_file = os.path.join(tmp, "state", "state.json")

            vid = os.path.join(movie_dir, "Interstellar.2014.mkv")
            srt = os.path.join(movie_dir, "Interstellar.2014.en.srt")
            with open(vid, "wb") as f:
                f.write(b"mkv")
            with open(srt, "w", encoding="utf-8") as f:
                f.write(SAMPLE_SRT)

            # Manual Save to .srt updates state.json
            subsync.shift_subtitle(
                srt,
                800,
                media_roots=[media_dir],
                readonly_roots=[],
                state_file=state_file,
            )
            synced_calls = []
            run_after_shift = auto_subsync.run_sync(
                media_dir=media_dir,
                state_file=state_file,
                min_age_seconds=0,
                sync_fn=lambda v, s: synced_calls.append((v, s)),
                readonly_roots=[],
            )
            self.assertEqual(run_after_shift["synced"], 0)
            self.assertEqual(run_after_shift["skipped"], 1)
            self.assertEqual(synced_calls, [])

            # Manual Undo (.orig restore) also updates state.json so timer does not re-run ffsubsync
            subsync.restore_subtitle(
                srt,
                media_roots=[media_dir],
                readonly_roots=[],
                state_file=state_file,
            )
            run_after_restore = auto_subsync.run_sync(
                media_dir=media_dir,
                state_file=state_file,
                min_age_seconds=0,
                sync_fn=lambda v, s: synced_calls.append((v, s)),
                readonly_roots=[],
            )
            self.assertEqual(run_after_restore["synced"], 0)
            self.assertEqual(run_after_restore["skipped"], 1)
            self.assertEqual(synced_calls, [])


if __name__ == "__main__":
    unittest.main()
