#!/usr/bin/env python3
"""Unit tests for assistant reply local-media rewriting and SEND_FILE handling in server/chat.py."""

from __future__ import annotations

import importlib.util
import os
import re
import sys
import tempfile
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SERVER_DIR))

import chat as chat_mod  # noqa: E402

PNG_BYTES = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDRfake-png-payload"
PDF_BYTES = b"%PDF-1.7\n%fake-pdf-payload\n"


class _FakeNotify:
    def __init__(self) -> None:
        self.calls: list[tuple[str, str, str, str | None]] = []

    def send_async(self, channel: str, title: str, body: str, link: str | None = None) -> None:
        self.calls.append((channel, title, body, link))


class _ScriptedAdapter:
    def __init__(self, reply: str, deltas: list[str] | None = None) -> None:
        self.reply = reply
        self.deltas = deltas or []

    def send(self, text: str, fresh: bool = False, on_delta=None, **_kwargs) -> str:
        if on_delta is not None:
            for d in self.deltas:
                on_delta(d)
        return self.reply


class ChatAssistantMediaTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.history_file = str(self.root / "chat-history.jsonl")
        self.uploads_dir = str(self.root / "uploads")
        self.notify = _FakeNotify()

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _make_manager(self, adapter) -> chat_mod.ChatManager:
        store = chat_mod.ChatHistoryStore(path=self.history_file)
        return chat_mod.ChatManager(
            store=store,
            engine_fn=lambda: "gemini",
            claude_adapter=adapter,
            gemini_adapter=adapter,
            notify=self.notify,
            uploads_dir=self.uploads_dir,
            last_channel_file=str(self.root / "last-channel.json"),
            wake_pending_file=str(self.root / "wake-pending.jsonl"),
            clock=lambda: 1700000000.0,
        )

    def _run_reply(self, reply: str, *, deltas: list[str] | None = None, origin: str = "app") -> tuple[chat_mod.ChatManager, dict, list[tuple[str, dict]]]:
        adapter = _ScriptedAdapter(reply, deltas=deltas)
        mgr = self._make_manager(adapter)
        q = mgr.subscribe()
        try:
            code, _ = mgr.handle_send({"text": "go", "origin": origin})
            self.assertEqual(code, 202)
            self.assertTrue(mgr.wait_idle(timeout=3.0))
            events: list[tuple[str, dict]] = []
            while not q.empty():
                item = q.get_nowait()
                if item is not None:
                    events.append(item)
            _, payload = mgr.handle_get_messages({})
            asst = [m for m in payload["messages"] if m.get("role") == "assistant"][-1]
            return mgr, asst, events
        finally:
            mgr.unsubscribe(q)
            mgr.stop()

    def test_inline_markdown_image_and_same_send_file_deduped(self):
        img = self.root / "a14-boot.png"
        img.write_bytes(PNG_BYTES)
        reply = (
            "Booted!\n\n"
            f"![Android 14 (LineageOS 21) on Lava Z25]({img})\n\n"
            f"SEND_FILE: {img}"
        )

        mgr, asst, _ = self._run_reply(reply)
        self.assertNotIn("SEND_FILE:", asst["text"])
        self.assertNotIn(str(img), asst["text"])
        m = re.search(r"!\[Android 14 \(LineageOS 21\) on Lava Z25\]\((/pc/api/chat/file/([0-9a-f]{16}))\)", asst["text"])
        self.assertIsNotNone(m, f"Expected rewritten image URL in {asst['text']!r}")
        att_id = m.group(2)

        # Inline image must NOT be duplicated in attachments grid
        self.assertFalse(asst.get("attachments"))

        # Only ONE file should be written to uploads_dir
        uploaded_files = os.listdir(self.uploads_dir)
        self.assertEqual(len(uploaded_files), 1)
        self.assertTrue(uploaded_files[0].startswith(f"{att_id}_"))

        # File must be downloadable via handle_get_file with image/png
        served = mgr.handle_get_file(att_id)
        self.assertIsNotNone(served)
        data, mime, name = served
        self.assertEqual(data, PNG_BYTES)
        self.assertEqual(mime, "image/png")
        self.assertEqual(name, "a14-boot.png")

    def test_inline_file_uri_spaces_linked_image_and_extensionless_png(self):
        spaced_dir = self.root / "my shots"
        spaced_dir.mkdir()
        img_spaced = spaced_dir / "boot (1).png"
        img_spaced.write_bytes(PNG_BYTES)

        no_ext = self.root / "rawshot"
        no_ext.write_bytes(PNG_BYTES)

        reply = (
            f'![File URI](file://{img_spaced.as_posix().replace(" ", "%20")})\n'
            f'![Angle Spaces](<{img_spaced}> "Title")\n'
            f"[![Linked]({no_ext})](https://example.com/view)"
        )

        mgr, asst, _ = self._run_reply(reply)
        urls = re.findall(r"/pc/api/chat/file/([0-9a-f]{16})", asst["text"])
        self.assertEqual(len(urls), 3)
        # First two point to the exact same file -> deduplicated to same att_id!
        self.assertEqual(urls[0], urls[1])
        self.assertNotEqual(urls[0], urls[2])
        self.assertIn('"Title")', asst["text"])
        self.assertIn("](https://example.com/view)", asst["text"])
        self.assertEqual(len(os.listdir(self.uploads_dir)), 2)

        # Extensionless PNG gets sniffed as image/png
        served = mgr.handle_get_file(urls[2])
        self.assertIsNotNone(served)
        self.assertEqual(served[1], "image/png")
        self.assertTrue(served[2].endswith(".png"))

    def test_send_file_only_converts_to_attachment_and_strips_line(self):
        pdf = self.root / "report.pdf"
        pdf.write_bytes(PDF_BYTES)

        mgr, asst, _ = self._run_reply(f"Here is your report.\n\nSEND_FILE: {pdf}")
        self.assertEqual(asst["text"], "Here is your report.")
        self.assertNotIn("SEND_FILE:", asst["text"])
        atts = asst.get("attachments") or []
        self.assertEqual(len(atts), 1)
        self.assertEqual(atts[0]["name"], "report.pdf")
        self.assertEqual(atts[0]["kind"], "file")
        self.assertEqual(atts[0]["mime_type"], "application/pdf")
        self.assertEqual(atts[0]["url"], f"/pc/api/chat/file/{atts[0]['id']}")
        self.assertNotIn("path", atts[0])

        served = mgr.handle_get_file(atts[0]["id"])
        self.assertIsNotNone(served)
        self.assertEqual(served[0], PDF_BYTES)
        self.assertEqual(served[1], "application/pdf")

    def test_send_file_alone_without_caption_keeps_empty_text_and_notifies(self):
        img = self.root / "only.png"
        img.write_bytes(PNG_BYTES)

        _, asst, _ = self._run_reply(f"SEND_FILE: {img}")
        self.assertEqual(asst["text"], "")
        atts = asst.get("attachments") or []
        self.assertEqual(len(atts), 1)
        self.assertEqual(atts[0]["kind"], "image")
        self.assertTrue(self.notify.calls)
        self.assertEqual(self.notify.calls[-1][2], "[image]")

    def test_inline_image_plus_different_send_file_and_symlink_dedup(self):
        img = self.root / "boot.png"
        img.write_bytes(PNG_BYTES)
        sym = self.root / "boot-link.png"
        os.symlink(img, sym)
        pdf = self.root / "debug.pdf"
        pdf.write_bytes(PDF_BYTES)

        reply = (
            f"![Boot]({img})\n\n"
            f"SEND_FILE: {sym}\n"
            f"SEND_FILE: {pdf}\n"
            f"SEND_FILE: {pdf}"
        )
        _, asst, _ = self._run_reply(reply)
        self.assertNotIn("SEND_FILE:", asst["text"])
        self.assertRegex(asst["text"], r"^!\[Boot\]\(/pc/api/chat/file/[0-9a-f]{16}\)$")
        # Symlink to inline img is deduped; duplicate pdf SEND_FILE is deduped -> only pdf in attachments!
        atts = asst.get("attachments") or []
        self.assertEqual(len(atts), 1)
        self.assertEqual(atts[0]["name"], "debug.pdf")
        self.assertEqual(len(os.listdir(self.uploads_dir)), 2)

    def test_nonexistent_directory_empty_and_oversized_paths_handled_safely(self):
        missing = self.root / "does-not-exist.png"
        subdir = self.root / "adir"
        subdir.mkdir()
        empty = self.root / "empty.png"
        empty.write_bytes(b"")

        # Create a sparse file > MAX_ATTACHMENT_BYTES without consuming disk space
        oversized = self.root / "huge.bin"
        with open(oversized, "wb") as f:
            f.truncate(chat_mod.MAX_ATTACHMENT_BYTES + 1024)

        reply = (
            f"![Missing]({missing})\n"
            f"![Dir]({subdir})\n"
            f"![Empty]({empty})\n"
            f"![Huge]({oversized})\n"
            f"![RemoteFile](file://evil.example/etc/passwd)\n"
            f"![Web](https://cdn.example.com/pic.png)\n"
            f"![AlreadyServed](/pc/api/chat/file/0123456789abcdef)\n\n"
            f"SEND_FILE: {missing}\n"
            f"SEND_FILE: {subdir}\n"
            f"SEND_FILE: {empty}\n"
            f"SEND_FILE: {oversized}"
        )
        _, asst, _ = self._run_reply(reply)
        self.assertNotIn("SEND_FILE:", asst["text"])
        self.assertIn("![Web](https://cdn.example.com/pic.png)", asst["text"])
        self.assertIn("![AlreadyServed](/pc/api/chat/file/0123456789abcdef)", asst["text"])
        self.assertFalse(asst.get("attachments"))
        self.assertFalse(os.path.exists(self.uploads_dir) and os.listdir(self.uploads_dir))

    def test_fenced_code_blocks_and_inline_code_are_untouched(self):
        img = self.root / "example.png"
        img.write_bytes(PNG_BYTES)

        reply = (
            f"Inline example: `![alt]({img})` and `SEND_FILE: {img}`.\n\n"
            "```markdown\n"
            f"![Inside Fence]({img})\n"
            f"SEND_FILE: {img}\n"
            "```\n\n"
            "~~~\n"
            f"SEND_FILE: {img}\n"
            "~~~"
        )
        _, asst, _ = self._run_reply(reply)
        self.assertIn(f"`![alt]({img})`", asst["text"])
        self.assertIn(f"![Inside Fence]({img})", asst["text"])
        self.assertEqual(asst["text"].count(f"SEND_FILE: {img}"), 3)
        self.assertFalse(asst.get("attachments"))
        self.assertFalse(os.path.exists(self.uploads_dir) and os.listdir(self.uploads_dir))

    def test_streaming_deltas_hide_send_file_and_reuse_att_id(self):
        img = self.root / "stream.png"
        img.write_bytes(PNG_BYTES)

        d1 = f"Done!\n\n![Streamed]({img})"
        d2 = f"{d1}\n\nSEND_FILE: /partial"
        final = f"{d1}\n\nSEND_FILE: {img}"

        _, asst, events = self._run_reply(final, deltas=[d1, d2])
        delta_events = [p for ev, p in events if ev == "delta"]
        self.assertTrue(delta_events)
        for dp in delta_events:
            self.assertNotIn("SEND_FILE:", dp.get("text") or "")

        final_m = re.search(r"/pc/api/chat/file/([0-9a-f]{16})", asst["text"])
        self.assertIsNotNone(final_m)
        final_id = final_m.group(1)

        # Streamed delta already rewrote the image using the exact same att_id
        stream_ids = [
            m.group(1)
            for dp in delta_events
            for m in [re.search(r"/pc/api/chat/file/([0-9a-f]{16})", dp.get("text") or "")]
            if m is not None
        ]
        self.assertTrue(stream_ids)
        self.assertTrue(all(sid == final_id for sid in stream_ids))
        # File copied only once across streaming + finalization
        self.assertEqual(len(os.listdir(self.uploads_dir)), 1)

    def test_standalone_push_also_processes_media(self):
        img = self.root / "push.png"
        img.write_bytes(PNG_BYTES)
        pdf = self.root / "note.pdf"
        pdf.write_bytes(PDF_BYTES)

        mgr = self._make_manager(_ScriptedAdapter("ok"))
        try:
            code, res = mgr.handle_push(
                {
                    "text": f"Snapshot:\n![Snap]({img})\n\nSEND_FILE: {img}\nSEND_FILE: {pdf}",
                    "engine": "gemini",
                }
            )
            self.assertEqual(code, 200)
            msg = res["message"]
            self.assertNotIn("SEND_FILE:", msg["text"])
            self.assertRegex(msg["text"], r"!\[Snap\]\(/pc/api/chat/file/[0-9a-f]{16}\)")
            atts = msg.get("attachments") or []
            self.assertEqual(len(atts), 1)
            self.assertEqual(atts[0]["name"], "note.pdf")
        finally:
            mgr.stop()

    def test_tg_adapter_compatibility_with_chat_py_media_output(self):
        tg_path = Path.home() / "tools" / "gemini-agent" / "tg_adapter.py"
        if not tg_path.is_file():
            self.skipTest("tg_adapter.py not present")

        spec = importlib.util.spec_from_file_location("tg_adapter_compat", tg_path)
        self.assertIsNotNone(spec)
        tg_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(tg_mod)

        img = self.root / "boot.png"
        img.write_bytes(PNG_BYTES)
        pdf = self.root / "summary.pdf"
        pdf.write_bytes(PDF_BYTES)

        reply = (
            "**Booted Android 14!**\n\n"
            f"![Android 14]({img})\n\n"
            f"SEND_FILE: {img}\n"
            f"SEND_FILE: {pdf}"
        )
        mgr, asst, _ = self._run_reply(reply, origin="telegram")

        class _FakeTg:
            def __init__(self) -> None:
                self.texts: list[str] = []
                self.uploads: list[tuple[bytes, str, str]] = []

            def send_formatted(self, _chat_id, text):
                self.texts.append(text)

            def send_bytes(self, _chat_id, data, filename, mime_type=""):
                self.uploads.append((data, filename, mime_type))

            def send_file(self, _chat_id, fp):
                self.uploads.append((Path(fp).read_bytes(), Path(fp).name, ""))

        class _LocalApiBridge:
            def get_bytes(self, path: str, timeout: float = 60.0):
                m = re.fullmatch(r"/pc/api/chat/file/([0-9a-f]{16})", path)
                assert m is not None, f"unexpected path {path}"
                served = mgr.handle_get_file(m.group(1))
                assert served is not None
                data, mime, name = served
                return data, name, mime

        fake_tg = _FakeTg()
        adapter = tg_mod.TgAdapter(fake_tg, _LocalApiBridge(), ["855332008"])
        adapter.deliver_sse_event("message", {"message": asst, "running": False})

        # Telegram text has clean body, no raw Markdown image tag and no SEND_FILE
        self.assertEqual(fake_tg.texts, ["**Booted Android 14!**"])
        # Telegram received BOTH files (pdf from attachments + boot.png from inline chat file), zero duplicates
        self.assertEqual(len(fake_tg.uploads), 2)
        uploaded_by_name = {name: (data, mime) for data, name, mime in fake_tg.uploads}
        self.assertEqual(uploaded_by_name["boot.png"], (PNG_BYTES, "image/png"))
        self.assertEqual(uploaded_by_name["summary.pdf"], (PDF_BYTES, "application/pdf"))


if __name__ == "__main__":
    unittest.main()
