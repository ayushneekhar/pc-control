#!/usr/bin/env python3
"""Video `SEND_FILE:` attachments: ffprobe metadata, poster thumbnails, and `206` Range streaming."""

from __future__ import annotations

import http.client
import http.server
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

SERVER_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SERVER_DIR))

import chat as chat_mod  # noqa: E402
import chat_video  # noqa: E402
import pcapi  # noqa: E402

HAS_FFMPEG = bool(shutil.which("ffmpeg") and shutil.which("ffprobe"))
AUTH = {"Tailscale-User-Login": "test@local"}


class _FakeNotify:
    def send_async(self, *_a, **_k) -> None:
        pass


class _ScriptedAdapter:
    def __init__(self, reply: str) -> None:
        self.reply = reply

    def send(self, text: str, fresh: bool = False, on_delta=None, **_kwargs) -> str:
        return self.reply


class _QuietHandler(pcapi.H):
    def log_message(self, *args):
        pass


def _make_video(dest: Path, *, w: int, h: int, seconds: float) -> None:
    subprocess.run(
        [
            "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
            "-f", "lavfi", "-i", f"testsrc=size={w}x{h}:rate=24:duration={seconds}",
            "-f", "lavfi", "-i", f"sine=frequency=440:duration={seconds}",
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-shortest", "-movflags", "+faststart",
            str(dest),
        ],
        check=True,
        capture_output=True,
        timeout=60,
    )


class ByteRangeParsingTests(unittest.TestCase):
    def test_ranges(self):
        p = chat_video.parse_byte_range
        self.assertIsNone(p(None, 100))
        self.assertIsNone(p("items=0-1", 100))
        self.assertIsNone(p("bytes=0-1,5-6", 100))  # multi-range -> full body
        self.assertEqual(p("bytes=0-0", 100), (0, 0))
        self.assertEqual(p("bytes=10-", 100), (10, 99))
        self.assertEqual(p("bytes=90-500", 100), (90, 99))
        self.assertEqual(p("bytes=-10", 100), (90, 99))
        self.assertEqual(p("bytes=-500", 100), (0, 99))
        self.assertEqual(p("bytes=100-", 100), "unsatisfiable")
        self.assertEqual(p("bytes=-0", 100), "unsatisfiable")
        self.assertIsNone(p("bytes=9-3", 100))
        self.assertIsNone(p("bytes=a-b", 100))

    def test_copy_file_capped(self):
        with tempfile.TemporaryDirectory() as d:
            src = Path(d) / "src.bin"
            src.write_bytes(b"x" * 5000)
            self.assertEqual(chat_video.copy_file_capped(str(src), str(Path(d) / "ok.bin"), 5000), 5000)
            with self.assertRaises(ValueError):
                chat_video.copy_file_capped(str(src), str(Path(d) / "big.bin"), 4999)
            self.assertFalse((Path(d) / "big.bin").exists())

    def test_kind_and_mime(self):
        self.assertEqual(chat_mod._attachment_kind("video/mp4", "a.mp4"), "video")
        self.assertEqual(chat_mod._attachment_kind("application/octet-stream", "a.mkv"), "video")
        self.assertEqual(chat_mod._sanitize_mime(None, "clip.webm"), "video/webm")
        self.assertEqual(chat_mod._sanitize_mime(None, "clip.mov"), "video/quicktime")
        self.assertEqual(chat_mod._sanitize_mime(None, "clip.m4v"), "video/mp4")
        self.assertTrue(chat_mod._sanitize_mime(None, "clip.mkv").startswith("video/"))


@unittest.skipUnless(HAS_FFMPEG, "ffmpeg/ffprobe not installed")
class ChatVideoAttachmentTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.media_tmp = tempfile.TemporaryDirectory()
        media = Path(cls.media_tmp.name)
        cls.landscape = media / "demo clip.mp4"
        cls.portrait = media / "reel.mp4"
        _make_video(cls.landscape, w=320, h=180, seconds=2.0)
        _make_video(cls.portrait, w=180, h=320, seconds=1.5)

    @classmethod
    def tearDownClass(cls) -> None:
        cls.media_tmp.cleanup()

    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        reply = f"Here you go.\n\nSEND_FILE: {self.landscape}\nSEND_FILE: {self.portrait}"
        adapter = _ScriptedAdapter(reply)
        self.mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(path=str(self.root / "hist.jsonl")),
            engine_fn=lambda: "gemini",
            claude_adapter=adapter,
            gemini_adapter=adapter,
            notify=_FakeNotify(),
            uploads_dir=str(self.root / "uploads"),
            last_channel_file=str(self.root / "last-channel.json"),
            wake_pending_file=str(self.root / "wake-pending.jsonl"),
            clock=lambda: 1700000000.0,
        )
        code, _ = self.mgr.handle_send({"text": "send video", "origin": "app"})
        self.assertEqual(code, 202)
        self.assertTrue(self.mgr.wait_idle(timeout=30.0))
        _, payload = self.mgr.handle_get_messages({})
        self.asst = [m for m in payload["messages"] if m.get("role") == "assistant"][-1]

    def tearDown(self) -> None:
        self.mgr.stop()
        self.tmp.cleanup()

    def test_send_file_video_metadata_and_poster(self):
        self.assertEqual(self.asst["text"], "Here you go.")
        atts = self.asst.get("attachments") or []
        self.assertEqual([a["name"] for a in atts], ["demo_clip.mp4", "reel.mp4"])
        land, port = atts
        for a in atts:
            self.assertEqual(a["kind"], "video")
            self.assertEqual(a["mime_type"], "video/mp4")
            self.assertEqual(a["url"], f"/pc/api/chat/file/{a['id']}")
            self.assertEqual(a["poster_url"], f"/pc/api/chat/file/{a['id']}/poster")
            self.assertNotIn("path", a)
            poster = self.mgr.video_poster_path(a["id"])
            self.assertIsNotNone(poster)
            self.assertTrue(Path(poster).read_bytes().startswith(b"\xff\xd8\xff"))
        self.assertEqual((land["width"], land["height"]), (320, 180))
        self.assertEqual((port["width"], port["height"]), (180, 320))
        self.assertTrue(1800 <= land["duration_ms"] <= 2300, land["duration_ms"])
        self.assertTrue(1300 <= port["duration_ms"] <= 1800, port["duration_ms"])
        self.assertEqual(land["size_bytes"], self.landscape.stat().st_size)

        # Metadata is cached on disk; a second lookup doesn't re-run ffprobe.
        meta_file = Path(self.root / "uploads" / ".video-meta" / f"{land['id']}.json")
        self.assertTrue(json.loads(meta_file.read_text())["poster"])
        with mock.patch.object(chat_video, "probe_video", side_effect=AssertionError("re-probed")):
            again = self.mgr._ensure_video_meta(land["id"], "/nonexistent")
        self.assertEqual(again["duration_ms"], land["duration_ms"])

    def test_oversized_video_is_skipped(self):
        with mock.patch.object(chat_video, "MAX_VIDEO_ATTACHMENT_BYTES", 1024):
            info = self.mgr._register_local_file(str(self.landscape))
        self.assertIsNone(info)

    def test_poster_fallback_to_first_frame(self):
        out = self.root / "p.jpg"
        calls = []
        real_run = subprocess.run

        def fake_run(cmd, *a, **k):
            calls.append(cmd[cmd.index("-ss") + 1])
            if cmd[cmd.index("-ss") + 1] == "0.5":
                return subprocess.CompletedProcess(cmd, 1, b"", b"seek past end")
            return real_run(cmd, *a, **k)

        with mock.patch.object(chat_video.subprocess, "run", side_effect=fake_run):
            self.assertTrue(chat_video.make_poster(str(self.landscape), str(out), duration_ms=2000))
        self.assertEqual(calls, ["0.5", "0"])
        self.assertTrue(out.read_bytes().startswith(b"\xff\xd8\xff"))

    def _serve(self):
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _QuietHandler)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        return srv

    def _req(self, port: int, method: str, url: str, headers: dict[str, str]):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        conn.request(method, url, headers=headers)
        resp = conn.getresponse()
        body = resp.read()
        conn.close()
        return resp, body

    def test_range_streaming_endpoint(self):
        att = self.asst["attachments"][0]
        full = self.landscape.read_bytes()
        size = len(full)
        token = "test-api-token-123"
        with mock.patch.object(pcapi, "_chat_manager", return_value=self.mgr), mock.patch.object(
            pcapi, "get_allowed_logins", return_value={"test@local"}
        ), mock.patch.object(pcapi, "load_api_token", return_value=token):
            srv = self._serve()
            port = srv.server_address[1]
            try:
                url = att["url"]
                r, body = self._req(port, "GET", url, AUTH)
                self.assertEqual(r.status, 200)
                self.assertEqual(body, full)
                self.assertEqual(r.getheader("Content-Type"), "video/mp4")
                self.assertEqual(r.getheader("Accept-Ranges"), "bytes")
                self.assertEqual(r.getheader("Content-Length"), str(size))

                # Bearer token (ExoPlayer OkHttp data source path) + open-ended range.
                r, body = self._req(port, "GET", url, {"Authorization": f"Bearer {token}", "Range": "bytes=100-"})
                self.assertEqual(r.status, 206)
                self.assertEqual(body, full[100:])
                self.assertEqual(r.getheader("Content-Range"), f"bytes 100-{size - 1}/{size}")
                self.assertEqual(r.getheader("Content-Length"), str(size - 100))

                r, body = self._req(port, "GET", url, {**AUTH, "Range": "bytes=0-1023"})
                self.assertEqual(r.status, 206)
                self.assertEqual(body, full[:1024])
                self.assertEqual(r.getheader("Content-Range"), f"bytes 0-1023/{size}")

                r, body = self._req(port, "GET", url, {**AUTH, "Range": "bytes=-16"})
                self.assertEqual(r.status, 206)
                self.assertEqual(body, full[-16:])

                r, body = self._req(port, "GET", url, {**AUTH, "Range": f"bytes={size}-"})
                self.assertEqual(r.status, 416)
                self.assertEqual(r.getheader("Content-Range"), f"bytes */{size}")

                # Stale If-Range validator falls back to the full body.
                r, body = self._req(port, "GET", url, {**AUTH, "Range": "bytes=0-9", "If-Range": '"other"'})
                self.assertEqual(r.status, 200)
                self.assertEqual(len(body), size)

                # Cloudflare-weakened ETag in If-Range still serves 206 Partial Content.
                r, body = self._req(port, "GET", url, {**AUTH, "Range": "bytes=0-9", "If-Range": f'W/"{att["id"]}"'})
                self.assertEqual(r.status, 206)
                self.assertEqual(body, full[:10])
                self.assertIn("no-transform", r.getheader("Cache-Control") or "")

                # HEAD without Range and with Range (plus Cloudflare Access + Bearer headers).
                cf_headers = {
                    "Authorization": f"Bearer {token}",
                    "CF-Access-Client-Id": "test-cf-id",
                    "CF-Access-Client-Secret": "test-cf-secret",
                }
                r, body = self._req(port, "HEAD", url, cf_headers)
                self.assertEqual(r.status, 200)
                self.assertEqual(r.getheader("Content-Type"), "video/mp4")
                self.assertEqual(r.getheader("Accept-Ranges"), "bytes")
                self.assertEqual(r.getheader("Content-Length"), str(size))
                self.assertEqual(body, b"")

                r, body = self._req(port, "HEAD", url, {**cf_headers, "Range": "bytes=0-9"})
                self.assertEqual(r.status, 206)
                self.assertEqual(r.getheader("Content-Range"), f"bytes 0-9/{size}")
                self.assertEqual(r.getheader("Content-Length"), "10")
                self.assertEqual(body, b"")

                r, _ = self._req(port, "GET", url, {**AUTH, "If-None-Match": f'"{att["id"]}"'})
                self.assertEqual(r.status, 304)

                r, body = self._req(port, "GET", att["poster_url"], AUTH)
                self.assertEqual(r.status, 200)
                self.assertEqual(r.getheader("Content-Type"), "image/jpeg")
                self.assertTrue(body.startswith(b"\xff\xd8\xff"))

                r, _ = self._req(port, "GET", url, {"Range": "bytes=0-9"})
                self.assertIn(r.status, (401, 403))
                r, _ = self._req(port, "GET", att["poster_url"], {})
                self.assertIn(r.status, (401, 403))
                r, _ = self._req(port, "GET", "/pc/api/chat/file/ffffffffffffffff/poster", AUTH)
                self.assertEqual(r.status, 404)
            finally:
                srv.shutdown()
                srv.server_close()


if __name__ == "__main__":
    unittest.main()
