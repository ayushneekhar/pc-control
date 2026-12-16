#!/usr/bin/env python3
"""Unit tests for enriched cat='chat' FCM payloads and size-cap safety."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SERVER_DIR))

import chat as chat_mod  # noqa: E402
import pcapi  # noqa: E402


class _CapturingPush:
    def __init__(self) -> None:
        self.tokens = {"tok-device-1": {"name": "Phone"}}
        self.enqueued: list[dict] = []

    def configured(self) -> bool:
        return True

    def status(self) -> dict:
        return {"configured": True, "devices": len(self.tokens)}

    def notify(self, nid, title, body, extra=None) -> None:
        self.enqueued.append({"kind": "notify", "id": nid, "title": title, "body": body, **(extra or {})})


class _RecordingNotify:
    def __init__(self) -> None:
        self.calls: list[tuple[str, str, str, dict]] = []

    def send_async(self, cat, title, body="", **kw) -> None:
        self.calls.append((cat, title, body, kw))


class _LegacyNotifyNoExtra:
    """Simulates a legacy/mock notify double that does not accept `extra`."""

    def __init__(self) -> None:
        self.calls: list[tuple[str, str, str, str | None]] = []

    def send_async(self, cat: str, title: str, body: str = "", link: str | None = None) -> None:
        self.calls.append((cat, title, body, link))


class _SimpleAdapter:
    def __init__(self, reply: str = "", error: str | None = None, midturn: list[str] | None = None) -> None:
        self.reply = reply
        self.error = error
        self.midturn = midturn or []

    def send(self, text: str, fresh: bool = False, on_assistant_message=None, **_kw) -> str:
        if on_assistant_message is not None:
            for chunk in self.midturn:
                on_assistant_message({"text": chunk, "push_fcm": True})
        if self.error:
            raise RuntimeError(self.error)
        return self.reply


class ChatPushPayloadTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _make_manager(self, adapter, notify):
        store = chat_mod.ChatHistoryStore(path=str(self.root / "chat-history.jsonl"))
        return chat_mod.ChatManager(
            store=store,
            engine_fn=lambda: "claude",
            claude_adapter=adapter,
            gemini_adapter=adapter,
            kiro_adapter=adapter,
            codex_adapter=adapter,
            uploads_dir=str(self.root / "uploads"),
            notify=notify,
            watch_t3_events=False,
        )

    def test_reply_push_includes_structured_metadata_and_markdown(self) -> None:
        notify = _RecordingNotify()
        reply_md = "## Done!\n\n- Built **instant hydration**\n- Zero delay on tap"
        mgr = self._make_manager(_SimpleAdapter(reply=reply_md), notify)
        try:
            code, res = mgr.handle_send({"text": "status?", "client_id": "c-1"})
            self.assertEqual(code, 202)
            self.assertTrue(mgr.wait_idle(timeout=5.0))
        finally:
            pass

        self.assertEqual(len(notify.calls), 1)
        cat, title, preview, kw = notify.calls[0]
        self.assertEqual(cat, "chat")
        self.assertEqual(title, "Claude")
        self.assertEqual(kw["link"], "pccontrol://chat")
        extra = kw["extra"]
        self.assertEqual(extra["chat_event"], "message")
        self.assertTrue(extra["chat_msg_id"])
        self.assertEqual(extra["chat_role"], "assistant")
        self.assertEqual(extra["chat_engine"], "claude")
        self.assertEqual(extra["chat_status"], "done")
        self.assertEqual(extra["chat_running"], "0")
        self.assertEqual(extra["chat_reply_to"], res["user_message"]["id"])
        self.assertEqual(extra["chat_text"], reply_md)
        self.assertNotIn("chat_text_truncated", extra)
        self.assertGreater(float(extra["chat_created_at"]), 0.0)

    def test_error_reply_push_includes_error_status_and_message(self) -> None:
        notify = _RecordingNotify()
        mgr = self._make_manager(_SimpleAdapter(error="backend timeout"), notify)
        try:
            code, _ = mgr.handle_send({"text": "hello", "client_id": "c-err"})
            self.assertEqual(code, 202)
            self.assertTrue(mgr.wait_idle(timeout=5.0))
        finally:
            pass

        self.assertEqual(len(notify.calls), 1)
        _, title, _, kw = notify.calls[0]
        self.assertIn("Error", title)
        extra = kw["extra"]
        self.assertEqual(extra["chat_event"], "message")
        self.assertEqual(extra["chat_status"], "error")
        self.assertEqual(extra["chat_error"], "backend timeout")
        self.assertEqual(extra["chat_running"], "0")

    def test_midturn_reply_marks_running_true_and_final_marks_false(self) -> None:
        notify = _RecordingNotify()
        mgr = self._make_manager(
            _SimpleAdapter(reply="Final summary", midturn=["Working on step 1..."]),
            notify,
        )
        try:
            code, _ = mgr.handle_send({"text": "run pipeline", "client_id": "c-mid"})
            self.assertEqual(code, 202)
            self.assertTrue(mgr.wait_idle(timeout=5.0))
        finally:
            pass

        self.assertEqual(len(notify.calls), 2)
        mid_extra = notify.calls[0][3]["extra"]
        final_extra = notify.calls[1][3]["extra"]
        self.assertEqual(mid_extra["chat_running"], "1")
        self.assertEqual(mid_extra["chat_text"], "Working on step 1...")
        self.assertEqual(final_extra["chat_running"], "0")
        self.assertEqual(final_extra["chat_text"], "Final summary")
        self.assertNotEqual(mid_extra["chat_msg_id"], final_extra["chat_msg_id"])

    def test_pending_input_push_marks_event_and_never_includes_secrets(self) -> None:
        notify = _RecordingNotify()
        mgr = self._make_manager(_SimpleAdapter(reply="ok"), notify)
        try:
            mgr._push_pending_input({
                "kind": "secret",
                "requestId": "req-42",
                "threadId": "thr-9",
                "label": "GitHub Token",
                "reason": "Needed to push changes",
                "secretValue": "ghp_SUPER_SECRET_NEVER_SEND",
            })
        finally:
            pass

        self.assertEqual(len(notify.calls), 1)
        cat, title, body, kw = notify.calls[0]
        self.assertEqual(cat, "chat")
        self.assertIn("GitHub Token", title)
        extra = kw["extra"]
        self.assertEqual(extra["chat_event"], "pending_input")
        self.assertEqual(extra["chat_pending_kind"], "secret")
        self.assertEqual(extra["chat_request_id"], "req-42")
        self.assertEqual(extra["chat_thread_id"], "thr-9")
        self.assertNotIn("chat_msg_id", extra)
        self.assertNotIn("ghp_SUPER_SECRET_NEVER_SEND", json.dumps(notify.calls[0]))

    def test_legacy_notify_without_extra_param_remains_compatible(self) -> None:
        notify = _LegacyNotifyNoExtra()
        mgr = self._make_manager(_SimpleAdapter(reply="compat ok"), notify)
        try:
            code, _ = mgr.handle_send({"text": "hi", "client_id": "c-compat"})
            self.assertEqual(code, 202)
            self.assertTrue(mgr.wait_idle(timeout=5.0))
        finally:
            pass

        self.assertEqual(len(notify.calls), 1)
        self.assertEqual(notify.calls[0][0], "chat")
        self.assertEqual(notify.calls[0][2], "compat ok")

    def test_pcapi_notify_send_caps_fcm_data_strictly_under_4kb_and_protects_reserved_keys(self) -> None:
        push = _CapturingPush()
        notify = pcapi.Notify(push, data_dir=str(self.root))
        huge_emoji_markdown = ("🚀 **Update** " + "é" * 20 + "\n") * 200  # > 6 KB UTF-8
        code, res = notify.send(
            "chat",
            "Claude",
            "Short preview",
            link="pccontrol://chat",
            extra={
                "kind": "EVIL_OVERRIDE",
                "cat": "EVIL_OVERRIDE",
                "id": "EVIL_OVERRIDE",
                "chat_event": "message",
                "chat_msg_id": "m-999",
                "chat_engine": "claude",
                "chat_status": "done",
                "chat_running": "0",
                "chat_text": huge_emoji_markdown,
            },
        )
        self.assertEqual(code, 200)
        self.assertEqual(res["app"], "queued")
        self.assertEqual(len(push.enqueued), 1)
        payload = push.enqueued[0]

        # Core keys cannot be overridden by extra
        self.assertEqual(payload["kind"], "notify")
        self.assertEqual(payload["cat"], "chat")
        self.assertNotEqual(payload["id"], "EVIL_OVERRIDE")
        self.assertEqual(payload["chat_msg_id"], "m-999")
        self.assertEqual(payload["chat_text_truncated"], "1")
        self.assertTrue(huge_emoji_markdown.startswith(payload["chat_text"]))
        self.assertGreater(len(payload["chat_text"]), 500)

        encoded_bytes = json.dumps({k: str(v) for k, v in payload.items()}, ensure_ascii=False).encode("utf-8")
        self.assertLessEqual(len(encoded_bytes), pcapi.FCM_DATA_MAX_BYTES)
        self.assertLess(len(encoded_bytes), 4096)


if __name__ == "__main__":
    unittest.main()
