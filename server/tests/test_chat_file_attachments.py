#!/usr/bin/env python3
"""Non-image `SEND_FILE:` attachments: metadata in history + authenticated download endpoint."""

from __future__ import annotations

import http.server
import os
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest import mock

SERVER_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SERVER_DIR))

import chat as chat_mod  # noqa: E402
import pcapi  # noqa: E402

PDF_BYTES = b"%PDF-1.7\n%fake-pdf-payload\n" + b"x" * 4096
TEX_BYTES = b"\\documentclass{article}\n\\begin{document}Hi\\end{document}\n"
ZIP_BYTES = b"PK\x03\x04" + b"\x00" * 64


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


class ChatFileAttachmentTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.pdf = self.root / "Quarterly report.pdf"
        self.pdf.write_bytes(PDF_BYTES)
        self.tex = self.root / "paper.tex"
        self.tex.write_bytes(TEX_BYTES)
        self.zip = self.root / "bundle.zip"
        self.zip.write_bytes(ZIP_BYTES)
        reply = (
            "Files attached.\n\n"
            f"SEND_FILE: {self.pdf}\n"
            f"SEND_FILE: {self.tex}\n"
            f"SEND_FILE: {self.zip}"
        )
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
        code, _ = self.mgr.handle_send({"text": "send files", "origin": "app"})
        self.assertEqual(code, 202)
        self.assertTrue(self.mgr.wait_idle(timeout=3.0))
        _, payload = self.mgr.handle_get_messages({})
        self.asst = [m for m in payload["messages"] if m.get("role") == "assistant"][-1]

    def tearDown(self) -> None:
        self.mgr.stop()
        self.tmp.cleanup()

    def test_send_file_non_image_metadata(self):
        self.assertEqual(self.asst["text"], "Files attached.")
        atts = self.asst.get("attachments") or []
        self.assertEqual([a["name"] for a in atts], ["Quarterly_report.pdf", "paper.tex", "bundle.zip"])
        expect = {
            "Quarterly_report.pdf": ("application/pdf", len(PDF_BYTES)),
            "paper.tex": (None, len(TEX_BYTES)),
            "bundle.zip": ("application/zip", len(ZIP_BYTES)),
        }
        for a in atts:
            mime, size = expect[a["name"]]
            self.assertEqual(a["kind"], "file")
            self.assertEqual(a["size_bytes"], size)
            self.assertRegex(a["id"], r"^[0-9a-f]{16}$")
            self.assertEqual(a["url"], f"/pc/api/chat/file/{a['id']}")
            self.assertTrue(a["mime_type"])
            if mime:
                self.assertEqual(a["mime_type"], mime)
            self.assertNotIn("path", a)

    def _serve(self):
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _QuietHandler)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        return srv

    def test_download_endpoint_headers_and_auth(self):
        pdf_att = self.asst["attachments"][0]
        token = "test-api-token-123"
        with mock.patch.object(pcapi, "_chat_manager", return_value=self.mgr), mock.patch.object(
            pcapi, "get_allowed_logins", return_value={"test@local"}
        ), mock.patch.object(pcapi, "load_api_token", return_value=token):
            srv = self._serve()
            base = f"http://127.0.0.1:{srv.server_address[1]}{pdf_att['url']}"
            try:
                # Tailscale identity, inline by default.
                req = urllib.request.Request(base, headers={"Tailscale-User-Login": "test@local"})
                with urllib.request.urlopen(req, timeout=5) as resp:
                    self.assertEqual(resp.status, 200)
                    body = resp.read()
                    self.assertEqual(body, PDF_BYTES)
                    self.assertEqual(resp.headers.get("Content-Type"), "application/pdf")
                    self.assertEqual(resp.headers.get("Content-Length"), str(len(PDF_BYTES)))
                    self.assertEqual(
                        resp.headers.get("Content-Disposition"), 'inline; filename="Quarterly_report.pdf"'
                    )
                    self.assertEqual(resp.headers.get("X-Content-Type-Options"), "nosniff")

                # Public API bearer token (api.neekhar.dev path), forced download.
                req2 = urllib.request.Request(base + "?download=1", headers={"Authorization": f"Bearer {token}"})
                with urllib.request.urlopen(req2, timeout=5) as resp2:
                    self.assertEqual(resp2.read(), PDF_BYTES)
                    self.assertEqual(
                        resp2.headers.get("Content-Disposition"), 'attachment; filename="Quarterly_report.pdf"'
                    )
                    self.assertEqual(resp2.headers.get("Content-Length"), str(len(PDF_BYTES)))

                # No auth is rejected.
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(urllib.request.Request(base), timeout=5)
                self.assertIn(ctx.exception.code, (401, 403))

                # Unknown id is 404.
                missing = f"http://127.0.0.1:{srv.server_address[1]}/pc/api/chat/file/ffffffffffffffff"
                with self.assertRaises(urllib.error.HTTPError) as ctx404:
                    urllib.request.urlopen(
                        urllib.request.Request(missing, headers={"Tailscale-User-Login": "test@local"}), timeout=5
                    )
                self.assertEqual(ctx404.exception.code, 404)

                # zip served with its real type.
                zip_att = self.asst["attachments"][2]
                zurl = f"http://127.0.0.1:{srv.server_address[1]}{zip_att['url']}"
                with urllib.request.urlopen(
                    urllib.request.Request(zurl, headers={"Tailscale-User-Login": "test@local"}), timeout=5
                ) as zr:
                    self.assertEqual(zr.read(), ZIP_BYTES)
                    self.assertEqual(zr.headers.get("Content-Type"), "application/zip")
            finally:
                srv.shutdown()
                srv.server_close()


if __name__ == "__main__":
    unittest.main()
