"""Unit and HTTP tests for server/chat.py and /pc/api/chat/* scope isolation."""

import base64
import contextlib
import io
import json
import os
import queue
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import chat as chat_mod  # noqa: E402
import pcapi  # noqa: E402


class FakeNotify:
    def __init__(self):
        self.calls = []
        self.event = threading.Event()

    def send_async(self, cat, title, body="", **kw):
        self.calls.append((cat, title, body, kw))
        self.event.set()


class FakeAdapter:
    def __init__(self, reply="Hello from agent", delay=0.0, error=None):
        self.reply = reply
        self.delay = delay
        self.error = error
        self.calls = []
        self.started = threading.Event()
        self.release = threading.Event()
        if delay == 0.0:
            self.release.set()

    def send(self, text, *, fresh=False, attachments=None):
        if attachments is not None:
            self.calls.append((text, fresh, attachments))
        else:
            self.calls.append((text, fresh))
        self.started.set()
        if self.delay > 0:
            self.release.wait(timeout=self.delay)
        if self.error:
            raise RuntimeError(self.error)
        return self.reply


class ChatHistoryStoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = os.path.join(self.tmp.name, "chat-history.jsonl")

    def tearDown(self):
        self.tmp.cleanup()

    def test_append_update_persist_and_corrupt_line_recovery(self):
        store = chat_mod.ChatHistoryStore(self.path)
        u = store.append(
            {
                "id": "u1",
                "role": "user",
                "engine": "gemini",
                "text": "hi",
                "created_at": 100.0,
                "status": "done",
                "client_id": "cid-1",
            }
        )
        a = store.append(
            {
                "id": "a1",
                "role": "assistant",
                "engine": "gemini",
                "text": "",
                "created_at": 100.1,
                "status": "pending",
                "reply_to": "u1",
            }
        )
        self.assertEqual(u["id"], "u1")
        self.assertEqual(a["status"], "pending")
        store.update("a1", text="hello!", status="done", error=None)

        # Append a pending message and a corrupt trailing line to simulate a crash.
        store.append(
            {
                "id": "a2",
                "role": "assistant",
                "engine": "gemini",
                "text": "",
                "created_at": 101.0,
                "status": "pending",
                "reply_to": "u1",
            }
        )
        with open(self.path, "a", encoding="utf-8") as f:
            f.write("{corrupt partial json\n")

        reloaded = chat_mod.ChatHistoryStore(self.path)
        msgs, has_more = reloaded.get_messages(limit=50)
        self.assertFalse(has_more)
        self.assertEqual([m["id"] for m in msgs], ["u1", "a1", "a2"])
        self.assertEqual(msgs[1]["text"], "hello!")
        self.assertEqual(msgs[1]["status"], "done")
        # Leftover pending message recovered as error on restart.
        self.assertEqual(msgs[2]["status"], "error")
        self.assertIn("restart", msgs[2]["error"].lower())
        # Client id lookup survived reload.
        found = reloaded.find_by_client_id("cid-1")
        self.assertIsNotNone(found)
        self.assertEqual(found[0]["id"], "u1")

    def test_atomic_delete_failure_preserves_disk_memory_and_uploads(self):
        store = chat_mod.ChatHistoryStore(self.path)
        msg = store.append({"id": "u", "role": "user", "attachments": [{"id": "0123456789abcdef"}]})
        store.append({"id": "a", "role": "assistant", "reply_to": "u"})
        remove = mock.Mock()
        with mock.patch("os.replace", side_effect=OSError("disk full")), self.assertRaises(OSError):
            store.delete_message("u", remove_uploads=remove)
        remove.assert_not_called()
        self.assertEqual(store.get_by_id("u"), msg)
        self.assertEqual(store.get_by_id("a")["reply_to"], "u")
        self.assertEqual(chat_mod.ChatHistoryStore(self.path).get_by_id("u"), msg)
        self.assertEqual(store.deletion_sync()["deleted_ids"], [])

    def test_deletions_survive_compaction_and_late_reply(self):
        store = chat_mod.ChatHistoryStore(self.path, max_lines=12, keep_messages=10)
        store.append_memory({"id": "u", "role": "user"})
        store.delete_message("u")
        for i in range(20):
            store.append({"id": str(i), "role": "assistant", "reply_to": "u"})
        reloaded = chat_mod.ChatHistoryStore(self.path)
        self.assertEqual(reloaded.deletion_sync()["deleted_ids"], ["u"])
        self.assertNotIn("reply_to", reloaded.get_by_id("19"))

    def test_reactions_add_toggle_multiple_and_persist(self):
        store = chat_mod.ChatHistoryStore(self.path)
        store.append({"id": "u", "role": "user", "text": "hi"})
        store.append({"id": "a", "role": "assistant", "text": "hello"})
        self.assertEqual(store.set_reaction("u", "\u2764\ufe0f"), (["\u2764\ufe0f"], True))
        self.assertEqual(store.set_reaction("u", "\U0001f525"), (["\u2764\ufe0f", "\U0001f525"], True))
        self.assertEqual(store.set_reaction("u", "\U0001f525", True), (["\u2764\ufe0f", "\U0001f525"], False))
        self.assertEqual(store.set_reaction("u", "\u2764\ufe0f"), (["\U0001f525"], True))
        self.assertEqual(store.set_reaction("a", "\U0001f44d", False), ([], False))
        self.assertIsNone(store.set_reaction("missing", "\U0001f44d"))
        self.assertEqual(store.set_reaction("a", "\U0001f44d", True), (["\U0001f44d"], True))
        self.assertEqual(store.set_reaction("a", "\U0001f44d"), ([], True))
        reloaded = chat_mod.ChatHistoryStore(self.path)
        self.assertEqual(reloaded.get_by_id("u")["reactions"], ["\U0001f525"])
        self.assertEqual(reloaded.get_by_id("u")["text"], "hi")
        self.assertEqual(reloaded.get_by_id("a")["reactions"], [])
        self.assertEqual(
            reloaded.reaction_sync(), {"message_reactions": {"u": ["\U0001f525"], "a": []}},
        )

    def test_reactions_survive_compaction_cap_and_deletion(self):
        store = chat_mod.ChatHistoryStore(self.path, max_lines=12, keep_messages=10)
        store.append({"id": "keep", "role": "user"})
        for i in range(chat_mod.MAX_REACTIONS_PER_MSG + 1):
            store.set_reaction("keep", chr(0x1F600 + i))
        reactions = store.get_by_id("keep")["reactions"]
        self.assertEqual(len(reactions), chat_mod.MAX_REACTIONS_PER_MSG)
        self.assertEqual(reactions[-1], chr(0x1F600 + chat_mod.MAX_REACTIONS_PER_MSG))
        for i in range(5):
            store.append({"id": str(i), "role": "assistant"})
        self.assertEqual(chat_mod.ChatHistoryStore(self.path).get_by_id("keep")["reactions"], reactions)
        store.set_reaction("3", "\U0001f64f")
        store.delete_message("3")
        self.assertEqual(list(store.reaction_sync()["message_reactions"]), ["keep"])

    def test_reaction_write_failure_leaves_message_unchanged(self):
        store = chat_mod.ChatHistoryStore(self.path)
        store.append({"id": "u", "role": "user"})
        with mock.patch("os.write", side_effect=OSError("disk full")), self.assertRaises(OSError):
            store.set_reaction("u", "\U0001f602")
        self.assertNotIn("reactions", store.get_by_id("u"))
        self.assertEqual(store.reaction_sync(), {"message_reactions": {}})

    def test_pagination_and_compaction(self):
        store = chat_mod.ChatHistoryStore(self.path, max_lines=20, keep_messages=12)
        for i in range(25):
            store.append(
                {
                    "id": f"m{i}",
                    "role": "user",
                    "engine": "claude",
                    "text": f"msg {i}",
                    "created_at": float(i),
                    "status": "done",
                }
            )
        # Compaction ran, keeping recent messages bounded.
        msgs, has_more = store.get_messages(limit=5)
        self.assertTrue(has_more)
        self.assertEqual([m["id"] for m in msgs], ["m20", "m21", "m22", "m23", "m24"])

        older, has_more2 = store.get_messages(before="m20", limit=5)
        self.assertEqual([m["id"] for m in older], ["m15", "m16", "m17", "m18", "m19"])
        self.assertTrue(has_more2 or len(older) == 5)

        with open(self.path, encoding="utf-8") as f:
            lines = [ln for ln in f if ln.strip()]
        self.assertLessEqual(len(lines), 20)


class ChatManagerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = os.path.join(self.tmp.name, "chat-history.jsonl")
        self.last_channel_path = os.path.join(self.tmp.name, "state", "last-channel.json")
        self.store = chat_mod.ChatHistoryStore(self.path)
        self.notify = FakeNotify()

    def tearDown(self):
        self.tmp.cleanup()

    def test_async_send_dedup_notify_and_new_session(self):
        gem = FakeAdapter(reply="Gemini reply text", delay=2.0)
        cla = FakeAdapter(reply="Claude reply text")
        eng = ["gemini"]
        mgr = chat_mod.ChatManager(
            store=self.store,
            engine_fn=lambda: eng[0],
            gemini_adapter=gem,
            claude_adapter=cla,
            notify=self.notify,
            last_channel_file=self.last_channel_path,
        )

        # Send returns 202 immediately without blocking on adapter.
        t0 = time.monotonic()
        code, res = mgr.handle_send({"text": "Check status", "client_id": "c-100"})
        elapsed = time.monotonic() - t0
        self.assertEqual(code, 202)
        self.assertLess(elapsed, 0.5)
        self.assertFalse(res["deduped"])
        self.assertTrue(res["running"])
        self.assertEqual(res["engine"], "gemini")
        self.assertIsNone(res["assistant_message"])

        # While in flight, no placeholder pending assistant bubble is stored
        _, mid_list = mgr.handle_get_messages({})
        self.assertTrue(mid_list["running"])
        self.assertEqual(len(mid_list["messages"]), 1)
        self.assertEqual(mid_list["messages"][0]["role"], "user")

        # Duplicate client_id returns 200 without re-dispatching.
        code2, res2 = mgr.handle_send({"text": "Check status", "client_id": "c-100"})
        self.assertEqual(code2, 200)
        self.assertTrue(res2["deduped"])
        self.assertEqual(res2["user_message"]["id"], res["user_message"]["id"])

        # Release adapter and wait for completion.
        self.assertTrue(gem.started.wait(timeout=2.0))
        gem.release.set()
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        self.assertEqual(len(gem.calls), 1)
        self.assertEqual(gem.calls[0], ("Check status", False))

        # Check messages state and FCM push notification.
        code3, listed = mgr.handle_get_messages({})
        self.assertEqual(code3, 200)
        self.assertFalse(listed["running"])
        self.assertEqual(len(listed["messages"]), 2)
        self.assertEqual(listed["messages"][1]["status"], "done")
        self.assertEqual(listed["messages"][1]["text"], "Gemini reply text")

        self.assertTrue(self.notify.event.wait(timeout=2.0))
        cat, title, body, kw = self.notify.calls[-1]
        self.assertEqual(cat, "chat")
        self.assertEqual(title, "Gemini")
        self.assertIn("Gemini reply text", body)
        self.assertEqual(kw.get("link"), "pccontrol://chat")

        # POST /pc/api/chat/new sets boundary and fresh=True on next turn only.
        code4, new_res = mgr.handle_new({})
        self.assertEqual(code4, 200)
        self.assertEqual(new_res["boundary_message"]["role"], "system")

        gem.delay = 0.0
        gem.release.set()
        mgr.handle_send({"text": "Fresh prompt"})
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        self.assertEqual(gem.calls[-1], ("Fresh prompt", True))

        mgr.handle_send({"text": "Follow-up"})
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        self.assertEqual(gem.calls[-1], ("Follow-up", False))

    def test_adapter_error_marks_message_error(self):
        cla = FakeAdapter(error="boom failure")
        mgr = chat_mod.ChatManager(
            store=self.store,
            engine_fn=lambda: "claude",
            claude_adapter=cla,
            notify=self.notify,
            last_channel_file=self.last_channel_path,
        )
        code, _ = mgr.handle_send({"text": "do thing"})
        self.assertEqual(code, 202)
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        _, listed = mgr.handle_get_messages({})
        asst = listed["messages"][-1]
        self.assertEqual(asst["status"], "error")
        self.assertIn("boom failure", asst["error"])

    def test_back_to_back_sends_append_replies_chronologically_at_end(self):
        replies = ["First reply", "Second reply"]
        calls_started = []
        release_first = threading.Event()

        class SequentialAdapter:
            def send(self, text, *, fresh=False, attachments=None):
                idx = len(calls_started)
                calls_started.append(text)
                if idx == 0:
                    release_first.wait(timeout=2.0)
                return replies[idx]

        mgr = chat_mod.ChatManager(
            store=self.store,
            engine_fn=lambda: "gemini",
            gemini_adapter=SequentialAdapter(),
            notify=self.notify,
            last_channel_file=self.last_channel_path,
        )

        code1, _ = mgr.handle_send({"text": "msg 1", "client_id": "seq-1"})
        code2, _ = mgr.handle_send({"text": "msg 2", "client_id": "seq-2"})
        self.assertEqual((code1, code2), (202, 202))

        # Both user messages stored, zero pending assistant placeholders
        _, during = mgr.handle_get_messages({})
        self.assertTrue(during["running"])
        self.assertEqual([(m["role"], m["text"]) for m in during["messages"]], [("user", "msg 1"), ("user", "msg 2")])

        release_first.set()
        self.assertTrue(mgr.wait_idle(timeout=3.0))

        _, after = mgr.handle_get_messages({})
        self.assertFalse(after["running"])
        self.assertEqual(
            [(m["role"], m["text"], m["status"]) for m in after["messages"]],
            [
                ("user", "msg 1", "done"),
                ("assistant", "First reply", "done"),
                ("user", "msg 2", "done"),
                ("assistant", "Second reply", "done"),
            ],
        )

    def test_handle_push_stores_completed_message_and_triggers_notify(self):
        mgr = chat_mod.ChatManager(
            store=self.store,
            engine_fn=lambda: "gemini",
            notify=self.notify,
            last_channel_file=self.last_channel_path,
        )

        # Validation errors
        self.assertEqual(mgr.handle_push({})[0], 400)
        self.assertEqual(mgr.handle_push({"text": "   "})[0], 400)
        self.assertEqual(mgr.handle_push({"text": "hi", "engine": "unknown"})[0], 400)

        # Default engine (gemini)
        code, res = mgr.handle_push({"text": "Proactive wake update"})
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertTrue(res["pushed"])
        self.assertEqual(res["message"]["role"], "assistant")
        self.assertEqual(res["message"]["status"], "done")
        self.assertEqual(res["message"]["engine"], "gemini")
        self.assertEqual(res["message"]["text"], "Proactive wake update")

        self.assertEqual(len(self.notify.calls), 1)
        cat, title, body, kw = self.notify.calls[-1]
        self.assertEqual((cat, title), ("chat", "Gemini"))
        self.assertIn("Proactive wake update", body)
        self.assertEqual(kw.get("link"), "pccontrol://chat")

        # Explicit engine (claude)
        code2, res2 = mgr.handle_push({"text": "Claude proactive", "engine": "claude"})
        self.assertEqual(code2, 200)
        self.assertTrue(res2["pushed"])
        self.assertEqual(res2["message"]["engine"], "claude")
        self.assertEqual(self.notify.calls[-1][1], "Claude")

    def test_last_channel_written_atomically_and_best_effort(self):
        now = [1700000123.5]
        gem = FakeAdapter(reply="ok")
        target_file = os.path.join(self.tmp.name, "nested", "dir", "last-channel.json")
        with mock.patch.dict(os.environ, {"PCAPI_LAST_CHANNEL_FILE": target_file}):
            mgr = chat_mod.ChatManager(
                store=self.store,
                engine_fn=lambda: "gemini",
                gemini_adapter=gem,
                notify=self.notify,
                clock=lambda: now[0],
            )
            code, _ = mgr.handle_send({"text": "hello app"})
            self.assertEqual(code, 202)
            self.assertTrue(mgr.wait_idle(timeout=3.0))

        self.assertTrue(os.path.isfile(target_file))
        self.assertEqual(stat.S_IMODE(os.stat(target_file).st_mode), 0o600)
        with open(target_file, encoding="utf-8") as f:
            data = json.load(f)
        self.assertEqual(data["channel"], "app")
        self.assertAlmostEqual(data["ts"], 1700000123.5)

        # Best-effort: failure writing last-channel file never breaks chat send
        bad_dir = os.path.join(self.tmp.name, "is-a-file")
        with open(bad_dir, "w", encoding="utf-8") as f:
            f.write("block")
        bad_target = os.path.join(bad_dir, "last-channel.json")
        mgr_bad = chat_mod.ChatManager(
            store=self.store,
            engine_fn=lambda: "gemini",
            gemini_adapter=gem,
            notify=self.notify,
            last_channel_file=bad_target,
        )
        code_ok, res_ok = mgr_bad.handle_send({"text": "still succeeds"})
        self.assertEqual(code_ok, 202)
        self.assertTrue(res_ok["ok"])
        self.assertTrue(mgr_bad.wait_idle(timeout=3.0))

    def test_reply_to_id_persists_snippet_and_prepends_prompt_tag(self):
        gem = FakeAdapter(reply="Ack reply")
        mgr = chat_mod.ChatManager(
            store=self.store,
            engine_fn=lambda: "gemini",
            gemini_adapter=gem,
            notify=self.notify,
            last_channel_file=self.last_channel_path,
        )

        # Seed a long assistant message (>240 chars, <1200 chars) and an image-only user message.
        long_text = "A" * 320
        target_asst = self.store.append(
            {
                "id": "asst-long-1",
                "role": "assistant",
                "engine": "gemini",
                "text": long_text,
                "created_at": 100.0,
                "status": "done",
                "error": None,
            }
        )
        img_user = self.store.append(
            {
                "id": "user-img-1",
                "role": "user",
                "engine": "gemini",
                "text": "",
                "created_at": 101.0,
                "status": "done",
                "error": None,
                "attachments": [
                    {
                        "id": "0123456789abcdef",
                        "name": "photo.png",
                        "mime_type": "image/png",
                        "size_bytes": 42,
                        "kind": "image",
                        "url": "/pc/api/chat/file/0123456789abcdef",
                    }
                ],
            }
        )

        # 1. Reply to the long assistant message.
        code, res = mgr.handle_send({"text": "Can you expand on that?", "reply_to_id": target_asst["id"]})
        self.assertEqual(code, 202)
        self.assertTrue(mgr.wait_idle(timeout=3.0))

        u_msg = res["user_message"]
        self.assertEqual(u_msg["text"], "Can you expand on that?")
        self.assertIsInstance(u_msg.get("reply_to"), dict)
        self.assertEqual(u_msg["reply_to"]["id"], "asst-long-1")
        self.assertEqual(u_msg["reply_to"]["role"], "assistant")
        self.assertEqual(u_msg["reply_to"]["engine"], "gemini")
        self.assertEqual(len(u_msg["reply_to"]["text"]), 240)
        self.assertTrue(u_msg["reply_to"]["text"].endswith("…"))

        # Dispatched prompt includes full target text (up to 1200 chars) in <reply_to ...> tag.
        dispatched_text, _ = gem.calls[-1]
        self.assertEqual(
            dispatched_text,
            f'<reply_to role="assistant" id="asst-long-1">{long_text}</reply_to>\nCan you expand on that?',
        )

        # Reloading JSONL store preserves reply_to object.
        reloaded = chat_mod.ChatHistoryStore(self.path)
        persisted = reloaded.get_by_id(u_msg["id"])
        self.assertIsNotNone(persisted)
        self.assertEqual(persisted["reply_to"], u_msg["reply_to"])

        # 2. Reply to an image-only message falls back to [image].
        code2, res2 = mgr.handle_send({"text": "What is in this?", "reply_to_id": img_user["id"]})
        self.assertEqual(code2, 202)
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        self.assertEqual(res2["user_message"]["reply_to"]["text"], "[image]")
        self.assertEqual(
            gem.calls[-1][0],
            '<reply_to role="user" id="user-img-1">[image]</reply_to>\nWhat is in this?',
        )

        # 3. Unknown reply_to_id is gracefully ignored.
        code3, res3 = mgr.handle_send({"text": "No quote", "reply_to_id": "does-not-exist"})
        self.assertEqual(code3, 202)
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        self.assertNotIn("reply_to", res3["user_message"])
        self.assertEqual(gem.calls[-1][0], "No quote")

        # 4. Non-string reply_to_id returns 400.
        code4, _ = mgr.handle_send({"text": "Bad", "reply_to_id": 12345})
        self.assertEqual(code4, 400)


class AdapterTests(unittest.TestCase):
    def test_t3_gemini_adapter_reuses_thread_and_reads_reply(self):
        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "t3-thread.json")
            with open(tf, "w", encoding="utf-8") as f:
                json.dump({"thread_id": "thr-123", "project_id": "proj-1"}, f)

            calls = []

            class FakeT3:
                def call_tool(self, name, args=None):
                    calls.append((name, args or {}))
                    if name == "t3_thread_read" and (args or {}).get("limit") == 1:
                        return {"items": [{"position": 10}]}
                    if name == "t3_thread_send":
                        return {"runId": "run-9"}
                    if name == "t3_thread_wait":
                        return {"status": "completed"}
                    if name == "t3_thread_read" and (args or {}).get("itemId"):
                        return {
                            "items": [
                                {
                                    "itemId": "it-1",
                                    "type": "assistant_message",
                                    "text": " world",
                                    "textTruncated": False,
                                }
                            ]
                        }
                    if name == "t3_thread_read":
                        return {
                            "items": [
                                {
                                    "itemId": "it-1",
                                    "type": "assistant_message",
                                    "runId": "run-9",
                                    "text": "Hello",
                                    "textTruncated": True,
                                    "nextTextOffset": 5,
                                }
                            ]
                        }
                    return {}

            adapter = chat_mod.T3GeminiAdapter(client=FakeT3(), thread_file=tf, retry_delay=0.0)
            reply = adapter.send("ping", fresh=True)
            self.assertEqual(reply, "Hello world")
            send_call = next(a for n, a in calls if n == "t3_thread_send")
            self.assertEqual(send_call["threadId"], "thr-123")
            self.assertTrue(send_call.get("freshContext"))

    def test_t3_gemini_adapter_ignores_stale_prev_run_and_early_idle(self):
        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "t3-thread.json")
            with open(tf, "w", encoding="utf-8") as f:
                json.dump({"thread_id": "thr-123", "project_id": "proj-1"}, f)

            wait_calls = []
            wait_responses = [
                # Stale previous run reported as completed right after send
                {"status": "completed", "runId": "run-11"},
                # Early idle before the queued run starts
                {"status": "idle"},
                # New run starts
                {"status": "running", "run": {"runId": "run-12", "status": "running"}},
                # New run finishes
                {"status": "completed", "run": {"runId": "run-12", "status": "completed"}},
            ]
            read_after_count = 0

            class FakeT3Race:
                def call_tool(self, name, args=None):
                    nonlocal read_after_count
                    args = args or {}
                    if name == "t3_thread_read" and args.get("limit") == 1:
                        return {
                            "thread": {"latestRunId": "run-11", "itemCount": 12},
                            "items": [{"position": 11}],
                        }
                    if name == "t3_thread_send":
                        # Returns no runId yet (queued)
                        return {"ok": True}
                    if name == "t3_thread_wait":
                        wait_calls.append(dict(args))
                        return wait_responses.pop(0)
                    if name == "t3_thread_read":
                        read_after_count += 1
                        # Simulate assistant_message still flushing on first 2 reads
                        if read_after_count < 3:
                            return {"items": [{"type": "user_message", "text": "are you continuing?"}]}
                        return {
                            "items": [
                                {
                                    "itemId": "it-12",
                                    "type": "assistant_message",
                                    "runId": "run-12",
                                    "text": "Yes, continuing the PC Agent thread!",
                                    "textTruncated": False,
                                }
                            ]
                        }
                    return {}

            adapter = chat_mod.T3GeminiAdapter(client=FakeT3Race(), thread_file=tf, retry_delay=0.0)
            reply = adapter.send("are you continuing?")
            self.assertEqual(reply, "Yes, continuing the PC Agent thread!")
            self.assertEqual(len(wait_calls), 4)
            # First three waits have no runId yet; fourth passes resolved run-12.
            self.assertNotIn("runId", wait_calls[0])
            self.assertNotIn("runId", wait_calls[1])
            self.assertNotIn("runId", wait_calls[2])
            self.assertEqual(wait_calls[3].get("runId"), "run-12")
            self.assertEqual(read_after_count, 3)

    def test_t3_gemini_adapter_queued_run_id_and_paginated_reply(self):
        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "t3-thread.json")
            with open(tf, "w", encoding="utf-8") as f:
                json.dump({"thread_id": "thr-456", "project_id": "proj-1"}, f)

            wait_calls = []
            read_after_positions = []

            class FakeT3Paginated:
                def call_tool(self, name, args=None):
                    args = args or {}
                    if name == "t3_thread_read" and args.get("limit") == 1:
                        return {
                            "thread": {"latestRunId": "run-5"},
                            "items": [{"position": 10}],
                        }
                    if name == "t3_thread_send":
                        return {"queuedRunId": "run-6"}
                    if name == "t3_thread_wait":
                        wait_calls.append(dict(args))
                        return {"status": "completed", "runId": "run-6"}
                    if name == "t3_thread_read":
                        pos = args.get("afterPosition")
                        read_after_positions.append(pos)
                        if pos == 10:
                            return {
                                "items": [{"type": "user_message", "runId": "run-6", "text": "go"}],
                                "hasMore": True,
                                "nextPosition": 14,
                            }
                        return {
                            "items": [
                                {
                                    "itemId": "it-6",
                                    "type": "assistant_message",
                                    "runId": "run-6",
                                    "text": "Paginated final reply",
                                    "textTruncated": False,
                                }
                            ],
                            "hasMore": False,
                        }
                    return {}

            adapter = chat_mod.T3GeminiAdapter(client=FakeT3Paginated(), thread_file=tf, retry_delay=0.0)
            reply = adapter.send("go")
            self.assertEqual(reply, "Paginated final reply")
            self.assertEqual(wait_calls[0].get("runId"), "run-6")
            self.assertEqual(read_after_positions, [10, 14])

    def test_t3_gemini_adapter_uploads_and_sends_attachments_and_falls_back(self):
        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "t3-thread.json")
            with open(tf, "w", encoding="utf-8") as f:
                json.dump({"thread_id": "thr-att", "project_id": "proj-1"}, f)

            img_path = os.path.join(tmp, "pic.png")
            with open(img_path, "wb") as f:
                f.write(b"\x89PNG\r\n\x1a\nfake")

            calls = []
            uploaded_paths = []

            class FakeT3Att:
                def upload_attachment(self, file_path, **kw):
                    uploaded_paths.append((str(file_path), kw))
                    return {
                        "type": "image",
                        "id": "att-t3-1",
                        "name": "pic.png",
                        "mimeType": "image/png",
                        "sizeBytes": 12,
                    }

                def call_tool(self, name, args=None):
                    args = args or {}
                    calls.append((name, args))
                    if name == "t3_thread_read" and args.get("limit") == 1:
                        return {"thread": {"latestRunId": "run-old"}, "items": [{"position": 5}]}
                    if name == "t3_thread_send_attachments":
                        return {"runId": "run-new"}
                    if name == "t3_thread_wait":
                        return {"status": "completed", "runId": "run-new"}
                    if name == "t3_thread_read":
                        return {
                            "items": [
                                {
                                    "itemId": "it-att",
                                    "type": "assistant_message",
                                    "runId": "run-new",
                                    "text": "Nice picture!",
                                    "textTruncated": False,
                                }
                            ]
                        }
                    return {}

            adapter = chat_mod.T3GeminiAdapter(client=FakeT3Att(), thread_file=tf, retry_delay=0.0)
            reply = adapter.send(
                "What is this?",
                attachments=[{"path": img_path, "name": "pic.png", "mime_type": "image/png", "kind": "image"}],
            )
            self.assertEqual(reply, "Nice picture!")
            self.assertEqual(len(uploaded_paths), 1)
            send_att_call = next(a for n, a in calls if n == "t3_thread_send_attachments")
            self.assertEqual(send_att_call["threadId"], "thr-att")
            self.assertEqual(send_att_call["message"], "What is this?")
            self.assertEqual(send_att_call["attachments"][0]["id"], "att-t3-1")

            # Fallback when upload_attachment fails: appends [attachment: /abs/path] to t3_thread_send
            calls.clear()

            class FakeT3FailUpload(FakeT3Att):
                def upload_attachment(self, file_path, **kw):
                    raise RuntimeError("upload endpoint unavailable")

                def call_tool(self, name, args=None):
                    args = args or {}
                    calls.append((name, args))
                    if name == "t3_thread_read" and args.get("limit") == 1:
                        return {"thread": {"latestRunId": "run-new"}, "items": [{"position": 6}]}
                    if name == "t3_thread_send":
                        return {"runId": "run-fb"}
                    if name == "t3_thread_wait":
                        return {"status": "completed", "runId": "run-fb"}
                    if name == "t3_thread_read":
                        return {
                            "items": [
                                {
                                    "itemId": "it-fb",
                                    "type": "assistant_message",
                                    "runId": "run-fb",
                                    "text": "Read via fallback path",
                                    "textTruncated": False,
                                }
                            ]
                        }
                    return {}

            fb_adapter = chat_mod.T3GeminiAdapter(client=FakeT3FailUpload(), thread_file=tf, retry_delay=0.0)
            reply2 = fb_adapter.send(
                "",
                attachments=[{"path": img_path, "name": "pic.png", "mime_type": "image/png", "kind": "image"}],
            )
            self.assertEqual(reply2, "Read via fallback path")
            send_call = next(a for n, a in calls if n == "t3_thread_send")
            self.assertEqual(send_call["message"], f"[attachment: {img_path}]")


class ChatHttpAndScopeIsolationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.tok_file = os.path.join(self.tmp.name, "chat-token")
        self.local_tok_file = os.path.join(self.tmp.name, "local-token")
        self.hist_file = os.path.join(self.tmp.name, "chat-history.jsonl")
        self.uploads_dir = os.path.join(self.tmp.name, "chat-uploads")
        self.last_channel_file = os.path.join(self.tmp.name, "last-channel.json")
        self.secret = "super-secret-chat-only-token-12345"
        with open(self.tok_file, "w", encoding="utf-8") as f:
            f.write(self.secret + "\n")

        self.notify = FakeNotify()
        self.adapter = FakeAdapter(reply="ok-from-http")
        self.chat_mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_file),
            engine_fn=lambda: "gemini",
            gemini_adapter=self.adapter,
            claude_adapter=self.adapter,
            notify=self.notify,
            uploads_dir=self.uploads_dir,
            last_channel_file=self.last_channel_file,
        )

        self.orig_chat_tok = chat_mod.CHAT_TOKEN_FILE
        self.orig_local_tok = pcapi.LOCAL_TOKEN_FILE
        self.orig_allowed = pcapi.ALLOWED_LOGINS
        self.orig_chat = pcapi.CHAT
        self.orig_notify = pcapi.NOTIFY
        self.orig_push = pcapi.PUSH

        chat_mod.CHAT_TOKEN_FILE = self.tok_file
        pcapi.LOCAL_TOKEN_FILE = self.local_tok_file
        pcapi.ALLOWED_LOGINS = {"ayush@example.com"}
        pcapi.CHAT = self.chat_mgr
        pcapi.PUSH = pcapi.Push(data_dir=self.tmp.name, sa_path=os.path.join(self.tmp.name, "no-sa.json"))
        pcapi.NOTIFY = pcapi.Notify(pcapi.PUSH, data_dir=self.tmp.name)

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
        self.port = self.srv.server_address[1]
        self.thread = threading.Thread(target=self.srv.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        chat_mod.CHAT_TOKEN_FILE = self.orig_chat_tok
        pcapi.LOCAL_TOKEN_FILE = self.orig_local_tok
        pcapi.ALLOWED_LOGINS = self.orig_allowed
        pcapi.CHAT = self.orig_chat
        pcapi.NOTIFY = self.orig_notify
        pcapi.PUSH = self.orig_push
        self.tmp.cleanup()

    def _req(self, method, path, body=None, headers=None):
        url = f"http://127.0.0.1:{self.port}{path}"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        h = dict(headers or {})
        if data is not None:
            h["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=h, method=method)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", errors="replace")
            e.close()
            try:
                return e.code, json.loads(raw)
            except ValueError:
                return e.code, {"raw": raw}

    def test_delete_message_auth_roles_replies_indexes_reload_and_delta(self):
        store = self.chat_mgr.store
        store.append({"id": "u", "role": "user", "client_id": "c", "text": "original secret"})
        store.update("u", text="edited secret")
        store.append({"id": "a", "role": "assistant", "reply_to": "u", "text": "answer"})
        store.append({"id": "later", "role": "user", "reply_to": {"id": "u", "text": "edited secret"}})
        self.assertEqual(store.search("secret")[1], 1)
        headers = {"X-Forwarded-For": "203.0.113.10"}
        base = "/pc/api/chat/messages"
        self.assertEqual(self._req("DELETE", base + "/u", headers=headers)[0], 403)
        self.assertIsNotNone(store.get_by_id("u"))
        headers["Authorization"] = f"Bearer {self.secret}"
        self.assertEqual(self._req("DELETE", base + "/unknown", headers=headers)[0], 404)
        self.chat_mgr._emit("message", {"message": store.get_by_id("u")})
        events = self.chat_mgr.subscribe()
        code, payload = self._req("DELETE", base + "/u", headers=headers)
        self.assertEqual(code, 200)
        self.assertTrue(payload["deleted"])
        event, data = events.get(timeout=1)
        self.assertEqual((event, data["id"]), ("message_deleted", "u"))
        self.assertEqual(self.chat_mgr.snapshot_state()["deleted_ids"], ["u"])
        replay_queue, replay, gap, _ = self.chat_mgr.subscribe_with_replay(0)
        self.chat_mgr.unsubscribe(replay_queue)
        self.assertTrue(gap)
        self.assertEqual(replay, [])
        self.assertIsNone(store.find_by_client_id("c"))
        self.assertEqual(store.search("secret")[1], 0)
        self.assertNotIn("secret", Path(self.hist_file).read_text())
        for mid in ("later", "a"):
            self.assertNotIn("reply_to", store.get_by_id(mid))
        code, delta = self._req("GET", base + "?after=later", headers=headers)
        self.assertEqual((code, delta["messages"], delta["deleted_ids"]), (200, [], ["u"]))
        self.assertEqual(self._req("DELETE", base + "/a", headers=headers)[0], 200)
        self.assertEqual(self._req("DELETE", base + "/a", headers=headers)[0], 404)
        self.chat_mgr.store = chat_mod.ChatHistoryStore(self.hist_file)
        code, page = self._req("GET", base + "?after=a", headers=headers)
        self.assertEqual([m["id"] for m in page["messages"]], ["later"])
        self.assertFalse(page["after_found"])
        self.assertCountEqual(page["deleted_ids"], ["u", "a"])

    def test_reaction_endpoint_auth_validation_sse_history_and_agent_notice(self):
        mgr = self.chat_mgr
        wakes = queue.Queue()
        wake = mock.patch.object(mgr, "handle_wake", side_effect=lambda body: wakes.put(body) or (202, {}))
        wake.start()
        self.addCleanup(wake.stop)
        store = mgr.store
        store.append({"id": "u", "role": "user", "text": "hi", "created_at": 1})
        store.append({"id": "a", "role": "assistant", "reply_to": "u", "text": "yo", "created_at": 2})
        store.append({"id": "p", "role": "assistant", "status": "pending", "created_at": 3})
        base = "/pc/api/chat/messages"
        heart, fire = "\u2764\ufe0f", "\U0001f525"
        headers = {"X-Forwarded-For": "203.0.113.10"}
        self.assertEqual(self._req("POST", base + "/u/reaction", {"emoji": heart}, headers=headers)[0], 403)
        headers["Authorization"] = f"Bearer {self.secret}"
        for bad in ({}, {"emoji": "x"}, {"emoji": " "}, {"emoji": heart * 9}, {"emoji": heart, "active": "yes"}):
            self.assertEqual(self._req("POST", base + "/u/reaction", bad, headers=headers)[0], 400, bad)
        self.assertEqual(self._req("POST", base + "/nope/reaction", {"emoji": heart}, headers=headers)[0], 404)
        self.assertEqual(self._req("POST", base + "/p/reaction", {"emoji": heart}, headers=headers)[0], 409)

        events = mgr.subscribe()
        code, out = self._req("POST", base + "/u/reaction", {"emoji": heart}, headers=headers)
        self.assertEqual(out["reactions"], [heart])
        self.assertEqual(events.get(timeout=1)[1]["id"], "u")
        code, out = self._req("POST", base + "/a/reaction", {"emoji": heart}, headers=headers)
        self.assertEqual((code, out["reactions"], out["changed"]), (200, [heart], True))
        self.assertEqual(events.get(timeout=1), ("message_reaction", {"id": "a", "reactions": [heart], "ts": mock.ANY}))
        code, out = self._req("POST", base + "/a/reaction", {"emoji": fire, "active": True}, headers=headers)
        self.assertEqual(out["reactions"], [heart, fire])
        self.assertEqual(events.get(timeout=1)[1]["reactions"], [heart, fire])
        # Re-sending a desired state is idempotent and stays silent.
        code, out = self._req("POST", base + "/a/reaction", {"emoji": fire, "active": True}, headers=headers)
        self.assertEqual((code, out["changed"]), (200, False))
        self.assertTrue(events.empty())
        code, out = self._req("POST", base + "/a/reaction", {"emoji": heart}, headers=headers)
        self.assertEqual(out["reactions"], [fire])
        self.assertEqual(events.get(timeout=1)[1]["reactions"], [fire])
        mgr.unsubscribe(events)

        # Replaying from an older cursor delivers the event to clients that reconnect.
        replay_queue, replay, gap, _ = mgr.subscribe_with_replay(0)
        mgr.unsubscribe(replay_queue)
        self.assertFalse(gap)
        self.assertEqual(
            [p["reactions"] for _, e, p in replay if e == "message_reaction"], [[heart], [heart], [heart, fire], [fire]],
        )

        # Only additions on assistant replies reach the agent: not removals, repeats or own messages.
        notices = [wakes.get(timeout=2), wakes.get(timeout=2)]
        self.assertEqual([n["wake_id"] for n in notices], [f"reaction:a:{heart}", f"reaction:a:{fire}"])
        self.assertTrue(notices[0]["text"].startswith(f'[Reaction] User reacted {heart} to your message: "yo"'))
        time.sleep(0.2)
        self.assertTrue(wakes.empty())
        self.assertEqual(self.adapter.calls, [])

        code, page = self._req("GET", base, headers=headers)
        by_id = {m["id"]: m for m in page["messages"]}
        self.assertEqual((by_id["a"]["reactions"], by_id["u"]["reactions"]), ([fire], [heart]))
        code, delta = self._req("GET", base + "?after=p", headers=headers)
        self.assertEqual((delta["messages"], delta["message_reactions"]), ([], {"u": [heart], "a": [fire]}))
        self.assertEqual(mgr.snapshot_state()["message_reactions"], {"u": [heart], "a": [fire]})
        mgr.store = chat_mod.ChatHistoryStore(self.hist_file)
        self.assertEqual(self._req("GET", base, headers=headers)[1]["message_reactions"], {"u": [heart], "a": [fire]})

    def test_reaction_notice_reaches_agent_without_a_user_bubble_and_returns_first(self):
        mgr = self.chat_mgr
        mgr.store.append({"id": "a", "role": "assistant", "text": "Disk is " + "very " * 60 + "full", "created_at": 1})
        self.adapter.delay = 5.0
        self.adapter.release.clear()
        headers = {"Authorization": f"Bearer {self.secret}"}
        started = time.monotonic()
        code, out = self._req("POST", "/pc/api/chat/messages/a/reaction", {"emoji": "\U0001f525"}, headers=headers)
        self.assertEqual((code, out["reactions"]), (200, ["\U0001f525"]))
        self.assertLess(time.monotonic() - started, 2.0)
        self.assertTrue(self.adapter.started.wait(timeout=3))
        self.adapter.release.set()
        self.assertTrue(mgr.wait_idle(5.0))
        sent = self.adapter.calls[0][0]
        self.assertTrue(sent.startswith('[Reaction] User reacted \U0001f525 to your message: "Disk is very'))
        self.assertLess(len(sent.splitlines()[0]), 200)
        messages, _ = mgr.store.get_messages(limit=50)
        self.assertEqual([m["role"] for m in messages if m["role"] == "user"], [])

    def test_delete_removes_only_exclusive_uploads_and_video_sidecars(self):
        mgr = self.chat_mgr
        headers = {"Tailscale-User-Login": "ayush@example.com"}
        base = "/pc/api/chat/messages"
        def upload(name):
            return mgr.handle_upload_binary(b"contents", name=name, mime_type="text/plain")[1]
        shared, private = upload("shared.txt"), upload("private.txt")
        outside = Path(self.tmp.name, "keep.txt")
        outside.write_text("keep")
        private["path"] = str(outside)
        sidecars = [Path(path) for path in mgr._video_meta_paths(private["id"])]
        sidecars[0].parent.mkdir()
        for path in sidecars:
            path.write_text("data")
        mgr.store.append({"id": "u", "role": "user", "attachments": [shared, private]})
        mgr.store.append({"id": "a", "role": "assistant", "attachments": [shared]})
        code, data = self._req("DELETE", base + "/u", headers=headers)
        self.assertEqual((code, data["deleted_attachment_ids"]), (200, [private["id"]]))
        self.assertIsNone(mgr.resolve_file_for_serving(private["id"]))
        self.assertTrue(outside.exists())
        self.assertFalse(any(path.exists() for path in sidecars))
        self.assertIsNotNone(mgr.resolve_file_for_serving(shared["id"]))
        self.assertEqual(self._req("DELETE", base + "/a", headers=headers)[0], 200)
        self.assertIsNone(mgr.resolve_file_for_serving(shared["id"]))
        mgr.store = chat_mod.ChatHistoryStore(self.hist_file)
        _, page = self._req("GET", base, headers=headers)
        self.assertEqual(page["messages"], [])
        self.assertCountEqual(page["deleted_attachment_ids"], [private["id"], shared["id"]])

    def test_chat_token_allows_only_chat_endpoints(self):
        # Simulate Cloudflare Tunnel traffic: X-Forwarded-For present, NO Tailscale-User-Login.
        cf_headers = {
            "X-Forwarded-For": "203.0.113.10",
            "Authorization": f"Bearer {self.secret}",
        }

        # Allowed: /pc/api/chat/*
        code, data = self._req("GET", "/pc/api/chat/messages", headers=cf_headers)
        self.assertEqual(code, 200)
        self.assertEqual(data["engine"], "gemini")

        code, data = self._req("POST", "/pc/api/chat/send", {"text": "hello via cf", "client_id": "cf1"}, headers=cf_headers)
        self.assertEqual(code, 202)
        self.assertTrue(self.chat_mgr.wait_idle(timeout=3.0))

        code, data = self._req("POST", "/pc/api/chat/new", {}, headers=cf_headers)
        self.assertEqual(code, 200)

        # STRICT SCOPE ISOLATION: chat-token MUST NOT access any non-chat endpoint!
        forbidden_endpoints = [
            ("GET", "/pc/api/root/pending"),
            ("GET", "/pc/api/root/history"),
            ("GET", "/pc/api/info"),
            ("GET", "/pc/api/agent"),
            ("GET", "/pc/api/agent/settings"),
            ("GET", "/pc/api/agent/usage"),
            ("GET", "/pc/api/services"),
            ("GET", "/pc/api/notify/settings"),
            ("GET", "/pc/api/chat-other"),
            ("GET", "/pc/api/chat/../info"),
            ("GET", "/pc/api/chat/../agent/settings"),
            ("POST", "/pc/api/agent"),
            ("POST", "/pc/api/agent/settings"),
            ("POST", "/pc/api/agent/reset"),
            ("POST", "/pc/api/root/approve"),
        ]
        for method, ep in forbidden_endpoints:
            code, _ = self._req(method, ep, {} if method == "POST" else None, headers=cf_headers)
            self.assertEqual(code, 403, f"chat-token must be rejected on {method} {ep}")

    def test_chat_agent_endpoints_accept_chat_token_and_tailnet(self):
        cf_headers = {
            "X-Forwarded-For": "203.0.113.10",
            "Authorization": f"Bearer {self.secret}",
        }
        ts_headers = {"Tailscale-User-Login": "ayush@example.com"}

        class FakeAgentSettings:
            def __init__(self):
                self.updated = []
                self.state = {
                    "claude": {"model": "claude-opus-4-7", "effort": "high", "models": [], "efforts": []},
                    "gemini": {"instance_id": "antigravity", "model": "gemini-4-neon", "thought_level": "medium", "models": [], "thought_levels": []},
                }

            def get(self):
                return self.state

            def update(self, body):
                self.updated.append(body)
                if isinstance(body.get("claude"), dict):
                    self.state["claude"].update(body["claude"])
                return 200, self.state

        class FakeAgent:
            def __init__(self):
                self.switched = []

            def switch(self, engine):
                self.switched.append(engine)
                if engine not in ("claude", "gemini"):
                    return 400, {"error": "invalid engine"}
                return 202, {"engine": engine, "switching": True}

        fake_settings = FakeAgentSettings()
        fake_agent = FakeAgent()
        orig_settings = pcapi.AGENT_SETTINGS
        orig_agent = pcapi.AGENT
        pcapi.AGENT_SETTINGS = fake_settings
        pcapi.AGENT = fake_agent
        try:
            # GET /pc/api/chat/agent with chat bearer token
            code, data = self._req("GET", "/pc/api/chat/agent", headers=cf_headers)
            self.assertEqual(code, 200)
            self.assertEqual(data["claude"]["model"], "claude-opus-4-7")

            # POST /pc/api/chat/agent with chat bearer token
            code, data = self._req(
                "POST",
                "/pc/api/chat/agent",
                {"claude": {"effort": "medium"}},
                headers=cf_headers,
            )
            self.assertEqual(code, 200)
            self.assertEqual(data["claude"]["effort"], "medium")
            self.assertEqual(fake_settings.updated, [{"claude": {"effort": "medium"}}])

            # POST /pc/api/chat/agent/switch with chat bearer token
            code, data = self._req(
                "POST",
                "/pc/api/chat/agent/switch",
                {"engine": "gemini"},
                headers=cf_headers,
            )
            self.assertEqual(code, 202)
            self.assertEqual(data["engine"], "gemini")
            self.assertEqual(fake_agent.switched, ["gemini"])

            # Tailnet auth also works on /pc/api/chat/agent*
            code, data = self._req("GET", "/pc/api/chat/agent", headers=ts_headers)
            self.assertEqual(code, 200)
            self.assertEqual(data["gemini"]["model"], "gemini-4-neon")

            # Wrong bearer token rejected on chat agent endpoints
            bad_headers = {"X-Forwarded-For": "203.0.113.10", "Authorization": "Bearer wrong"}
            for method, ep in (
                ("GET", "/pc/api/chat/agent"),
                ("POST", "/pc/api/chat/agent"),
                ("POST", "/pc/api/chat/agent/switch"),
            ):
                code, _ = self._req(method, ep, {} if method == "POST" else None, headers=bad_headers)
                self.assertEqual(code, 403)

            # Non-chat /pc/api/agent* endpoints still reject chat bearer token
            for method, ep in (
                ("GET", "/pc/api/agent"),
                ("GET", "/pc/api/agent/settings"),
                ("POST", "/pc/api/agent"),
                ("POST", "/pc/api/agent/settings"),
            ):
                code, _ = self._req(method, ep, {} if method == "POST" else None, headers=cf_headers)
                self.assertEqual(code, 403, f"chat-token must be rejected on {method} {ep}")
        finally:
            pcapi.AGENT_SETTINGS = orig_settings
            pcapi.AGENT = orig_agent

    def test_wrong_or_missing_chat_token_rejected_and_tailnet_still_works(self):
        # Wrong bearer token via CF -> 403
        code, _ = self._req(
            "GET",
            "/pc/api/chat/messages",
            headers={"X-Forwarded-For": "203.0.113.10", "Authorization": "Bearer wrong-token"},
        )
        self.assertEqual(code, 403)

        # Missing token file -> 403
        os.remove(self.tok_file)
        code, _ = self._req(
            "GET",
            "/pc/api/chat/messages",
            headers={"X-Forwarded-For": "203.0.113.10", "Authorization": f"Bearer {self.secret}"},
        )
        self.assertEqual(code, 403)

        # Tailnet auth still works without chat-token
        code, data = self._req(
            "GET",
            "/pc/api/chat/messages",
            headers={"Tailscale-User-Login": "ayush@example.com"},
        )
        self.assertEqual(code, 200)
        self.assertIn("messages", data)

    def test_chat_notification_category_defaults_and_pccontrol_link(self):
        s = pcapi.NOTIFY.settings()
        row = next(c for c in s["categories"] if c["id"] == "chat")
        self.assertTrue(row["app"])
        self.assertNotIn("telegram", row)
        # Verify pccontrol://chat link is accepted by Notify.send
        code, res = pcapi.NOTIFY.send("chat", "Gemini", "Reply preview", link="pccontrol://chat")
        self.assertEqual(code, 200)
        self.assertNotIn("telegram", res)

    def test_chat_upload_download_size_limit_and_send_with_attachments(self):
        cf_headers = {
            "X-Forwarded-For": "203.0.113.10",
            "Authorization": f"Bearer {self.secret}",
        }
        ts_headers = {"Tailscale-User-Login": "ayush@example.com"}

        # Upload a PNG image via chat bearer token
        png_bytes = b"\x89PNG\r\n\x1a\nhello-image"
        code, up = self._req(
            "POST",
            "/pc/api/chat/upload",
            {
                "name": "../../weird name!.png",
                "mime_type": "image/png",
                "data_base64": base64.b64encode(png_bytes).decode("ascii"),
            },
            headers=cf_headers,
        )
        self.assertEqual(code, 200)
        self.assertEqual(up["kind"], "image")
        self.assertEqual(up["mime_type"], "image/png")
        self.assertEqual(up["size_bytes"], len(png_bytes))
        self.assertTrue(up["url"].startswith("/pc/api/chat/file/"))
        self.assertNotIn("/", up["name"])
        self.assertNotIn("..", up["name"])

        # Verify file mode 0600 on disk
        saved = os.path.join(self.uploads_dir, f"{up['id']}_{up['name']}")
        self.assertTrue(os.path.isfile(saved))
        self.assertEqual(stat.S_IMODE(os.stat(saved).st_mode), 0o600)

        # Download via GET /pc/api/chat/file/<id> with chat bearer token
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}{up['url']}", headers=cf_headers)
        with urllib.request.urlopen(req, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.read(), png_bytes)
            self.assertEqual(resp.headers.get("Content-Type"), "image/png")
            self.assertEqual(resp.headers.get("X-Content-Type-Options"), "nosniff")

        # Download via Tailscale auth also works
        req2 = urllib.request.Request(f"http://127.0.0.1:{self.port}{up['url']}", headers=ts_headers)
        with urllib.request.urlopen(req2, timeout=5) as resp2:
            self.assertEqual(resp2.status, 200)
            self.assertEqual(resp2.read(), png_bytes)

        # HTML upload is served with safe Content-Type (application/octet-stream) + nosniff
        code_html, up_html = self._req(
            "POST",
            "/pc/api/chat/upload",
            {
                "name": "evil.html",
                "mime_type": "text/html",
                "data_base64": base64.b64encode(b"<script>alert(1)</script>").decode("ascii"),
            },
            headers=ts_headers,
        )
        self.assertEqual(code_html, 200)
        self.assertEqual(up_html["kind"], "file")
        req_html = urllib.request.Request(f"http://127.0.0.1:{self.port}{up_html['url']}", headers=ts_headers)
        with urllib.request.urlopen(req_html, timeout=5) as resp_html:
            self.assertEqual(resp_html.headers.get("Content-Type"), "application/octet-stream")
            self.assertEqual(resp_html.headers.get("X-Content-Type-Options"), "nosniff")

        # Oversized upload (> 15 MB) is rejected
        over_b64 = base64.b64encode(b"a" * (chat_mod.MAX_ATTACHMENT_BYTES + 1)).decode("ascii")
        code_big, _ = self.chat_mgr.handle_upload({"name": "big.bin", "data_base64": over_b64})
        self.assertEqual(code_big, 413)

        # Send message with attachment and empty text
        code_send, sent = self._req(
            "POST",
            "/pc/api/chat/send",
            {"text": "", "client_id": "att-cid-1", "attachments": [up]},
            headers=cf_headers,
        )
        self.assertEqual(code_send, 202)
        self.assertTrue(self.chat_mgr.wait_idle(timeout=3.0))
        # Public API response omits internal filesystem path
        self.assertEqual(len(sent["user_message"]["attachments"]), 1)
        self.assertNotIn("path", sent["user_message"]["attachments"][0])
        self.assertEqual(sent["user_message"]["attachments"][0]["id"], up["id"])

        # Adapter received the resolved attachment with internal path
        self.assertEqual(len(self.adapter.calls), 1)
        call_text, call_fresh, call_atts = self.adapter.calls[0]
        self.assertEqual(call_text, "")
        self.assertFalse(call_fresh)
        self.assertEqual(call_atts[0]["path"], saved)

        # GET /pc/api/chat/messages also omits internal path
        code_list, listed = self._req("GET", "/pc/api/chat/messages", headers=cf_headers)
        self.assertEqual(code_list, 200)
        u_msg = next(m for m in listed["messages"] if m["id"] == sent["user_message"]["id"])
        self.assertEqual(len(u_msg["attachments"]), 1)
        self.assertNotIn("path", u_msg["attachments"][0])

        # Unknown attachment id rejected
        code_bad, _ = self._req(
            "POST",
            "/pc/api/chat/send",
            {"text": "", "attachments": [{"id": "0123456789abcdef"}]},
            headers=cf_headers,
        )
        self.assertEqual(code_bad, 400)

    def test_chat_push_requires_local_token_only(self):
        local_tok = pcapi.local_token()
        cf_headers = {
            "X-Forwarded-For": "203.0.113.10",
            "Authorization": f"Bearer {self.secret}",
        }
        ts_headers = {"Tailscale-User-Login": "ayush@example.com"}

        # Rejected without headers, with chat bearer token, with Tailscale login only, or proxied with local token
        for hdrs in (
            {},
            cf_headers,
            ts_headers,
            {"X-PC-Local-Token": "wrong-token"},
            {"X-Forwarded-For": "203.0.113.10", "X-PC-Local-Token": local_tok},
        ):
            code, _ = self._req("POST", "/pc/api/chat/push", {"text": "blocked"}, headers=hdrs)
            self.assertEqual(code, 403, f"expected 403 for headers={hdrs}")

        # Allowed with valid X-PC-Local-Token from localhost
        code, res = self._req(
            "POST",
            "/pc/api/chat/push",
            {"text": "Background wake message", "engine": "gemini"},
            headers={"X-PC-Local-Token": local_tok},
        )
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertTrue(res["pushed"])
        self.assertEqual(res["message"]["role"], "assistant")
        self.assertEqual(res["message"]["status"], "done")
        self.assertEqual(res["message"]["text"], "Background wake message")
        self.assertEqual(len(self.notify.calls), 1)

        # Stored in chat history
        code_list, listed = self._req("GET", "/pc/api/chat/messages", headers=ts_headers)
        self.assertEqual(code_list, 200)
        self.assertTrue(any(m["id"] == res["message"]["id"] for m in listed["messages"]))


class ClaudeStreamProgressTests(unittest.TestCase):
    def test_describe_claude_tool_matches_claude_progress_hook(self):
        cases = [
            ("Bash", {"command": "git status"}),
            ("Bash", {"command": "journalctl " + ("x" * 100)}),
            ("Bash", {}),
            ("Read", {"file_path": "/home/u/agent/NOTES.md"}),
            ("Edit", {"file_path": "/home/u/app/ChatScreen.tsx", "new_string": "SECRET"}),
            ("Write", {"file_path": "/tmp/out.txt", "content": "SECRET"}),
            ("Glob", {"pattern": "**/*.ts"}),
            ("Grep", {"pattern": "shouldShowEngineTag"}),
            ("WebSearch", {"query": "anything"}),
            ("WebFetch", {"url": "https://example.com"}),
            ("Agent", {"prompt": "check"}),
            ("TodoWrite", {"todos": []}),
            ("mcp__playwright__browser_snapshot", {}),
            ("CustomTool", {}),
        ]
        self.assertEqual(chat_mod.describe_claude_tool("Bash", {"command": "git status"}), "running `git status`")
        self.assertEqual(chat_mod.describe_claude_tool("Read", {"file_path": "/home/u/NOTES.md"}), "reading NOTES.md")
        self.assertNotIn("SECRET", chat_mod.describe_claude_tool("Edit", {"file_path": "/a/b.py", "new_string": "SECRET"}))

        hook_path = Path.home() / "tools" / "gemini-agent" / "claude-progress-hook"
        if hook_path.exists():
            import importlib.machinery
            import importlib.util

            loader = importlib.machinery.SourceFileLoader("claude_progress_hook_sync_check", str(hook_path))
            spec = importlib.util.spec_from_loader("claude_progress_hook_sync_check", loader)
            assert spec is not None and spec.loader is not None
            hook_mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(hook_mod)
            for name, inp in cases:
                self.assertEqual(
                    chat_mod.describe_claude_tool(name, inp),
                    hook_mod.describe_claude_tool(name, inp),
                    f"Mismatch for {name}({inp})",
                )

    def test_chat_manager_live_progress_throttling_and_final_summary(self):
        started_ev = threading.Event()
        release_mid = threading.Event()
        release_end = threading.Event()
        now_box = [1000.0]

        class StreamingFakeAdapter:
            def send(self, text, *, fresh=False, attachments=None, on_step=None):
                started_ev.set()
                if on_step:
                    # Step 1 publishes immediately
                    on_step("running `git status`", "tool")
                    # Steps 2 & 3 arrive immediately inside throttle window -> coalesced via trailing flush
                    on_step("Checking notes", "text")
                    on_step("reading NOTES.md", "tool")
                release_mid.wait(timeout=3.0)
                if on_step:
                    # Trailing final reply text -> stripped from persisted final summary
                    on_step("All done!", "text")
                now_box[0] = 1042.0
                release_end.wait(timeout=3.0)
                return "All done!"

        with tempfile.TemporaryDirectory() as tmp:
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "claude",
                claude_adapter=StreamingFakeAdapter(),
                clock=lambda: now_box[0],
                last_channel_file=os.path.join(tmp, "last-channel.json"),
                progress_min_interval=0.06,
            )

            code, _ = mgr.handle_send({"text": "check repo", "client_id": "prog-1"})
            self.assertEqual(code, 202)
            self.assertTrue(started_ev.wait(timeout=2.0))

            # Wait past throttle flush interval so steps 1..3 are visible live
            time.sleep(0.12)
            _, mid = mgr.handle_get_messages({})
            self.assertTrue(mid["running"])
            self.assertIsNotNone(mid["progress"])
            self.assertEqual(mid["progress"]["engine"], "claude")
            self.assertEqual(mid["progress"]["started"], 1000.0)
            self.assertEqual(
                [s["text"] for s in mid["progress"]["steps"]],
                ["running `git status`", "Checking notes", "reading NOTES.md"],
            )

            release_mid.set()
            release_end.set()
            self.assertTrue(mgr.wait_idle(timeout=3.0))

            _, done = mgr.handle_get_messages({})
            self.assertFalse(done["running"])
            self.assertIsNone(done["progress"])
            asst = done["messages"][-1]
            self.assertEqual(asst["role"], "assistant")
            self.assertEqual(asst["text"], "All done!")
            self.assertEqual(asst["progress"]["duration_s"], 42)
            self.assertEqual(asst["progress"]["step_count"], 3)
            self.assertEqual(
                [s["text"] for s in asst["progress"]["steps"]],
                ["running `git status`", "Checking notes", "reading NOTES.md"],
            )


class T3ClaudeAndActivityProgressTests(unittest.TestCase):
    def test_build_claude_model_selection_defaults_and_options(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = os.path.join(tmp, "missing.json")
            self.assertEqual(
                chat_mod.build_claude_model_selection(missing),
                {"instanceId": "claudeAgent", "model": "claude-opus-5-5"},
            )

            cfg = os.path.join(tmp, "settings.json")
            with open(cfg, "w", encoding="utf-8") as f:
                json.dump({"model": "claude-sonnet-5-5", "effort": "ultrathink"}, f)
            self.assertEqual(
                chat_mod.build_claude_model_selection(cfg),
                {
                    "instanceId": "claudeAgent",
                    "model": "claude-sonnet-5-5",
                    "options": {"effort": "ultrathink"},
                },
            )

            with open(cfg, "w", encoding="utf-8") as f:
                json.dump({"model": "claude-haiku-5-5", "effort": "bogus"}, f)
            self.assertEqual(
                chat_mod.build_claude_model_selection(cfg),
                {"instanceId": "claudeAgent", "model": "claude-haiku-5-5"},
            )

    def test_t3_claude_adapter_creates_reuses_recovers_on_404_and_sends_attachments(self):
        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "claude-t3-thread.json")
            cfg = os.path.join(tmp, "claude-settings.json")
            with open(cfg, "w", encoding="utf-8") as f:
                json.dump({"model": "claude-sonnet-5-5", "effort": "xhigh"}, f)
            img = os.path.join(tmp, "screen.png")
            with open(img, "wb") as f:
                f.write(b"\x89PNG\r\n\x1a\nfake")

            calls = []
            launch_count = 0
            fail_next_read = [False]

            class FakeT3Claude:
                def upload_attachment(self, file_path, **kw):
                    return {
                        "type": "image",
                        "id": "att-c-1",
                        "name": "screen.png",
                        "mimeType": "image/png",
                        "sizeBytes": 12,
                    }

                def call_tool(self, name, args=None):
                    nonlocal launch_count
                    args = args or {}
                    calls.append((name, args))
                    if name == "t3_project_list":
                        return {"projects": [{"id": "proj-agent", "workspaceRoot": tmp}]}
                    if name == "t3_thread_launch":
                        launch_count += 1
                        return {
                            "threadId": f"thr-claude-{launch_count}",
                            "runId": f"run-launch-{launch_count}",
                        }
                    if name == "t3_thread_read" and args.get("limit") == 1:
                        if fail_next_read[0]:
                            fail_next_read[0] = False
                            raise RuntimeError("T3 HTTP 404 on t3_thread_read: thread not found")
                        return {"thread": {"latestRunId": "run-prev"}, "items": [{"position": 4}]}
                    if name == "t3_thread_send":
                        return {"runId": "run-send"}
                    if name == "t3_thread_send_attachments":
                        return {"runId": "run-att"}
                    if name == "t3_thread_wait":
                        return {"status": "completed", "runId": args.get("runId")}
                    if name == "t3_thread_read" and args.get("view") == "messages":
                        return {
                            "items": [
                                {
                                    "itemId": "it-c",
                                    "type": "assistant_message",
                                    "runId": "run-att" if any(n == "t3_thread_send_attachments" for n, _ in calls[-4:]) else None,
                                    "text": f"reply #{launch_count}",
                                    "textTruncated": False,
                                }
                            ]
                        }
                    return {}

            adapter = chat_mod.T3ClaudeAdapter(
                client=FakeT3Claude(),
                thread_file=tf,
                settings_file=cfg,
                workdir=tmp,
                poll_wait_ms=50,
                retry_delay=0.0,
            )

            # 1. Fresh launch creates thread with claudeAgent modelSelection + bootstrap + state file.
            r1 = adapter.send("hello claude")
            self.assertEqual(r1, "reply #1")
            launch_call = next(a for n, a in calls if n == "t3_thread_launch")
            self.assertEqual(launch_call["title"], "PC Agent (Claude Chat)")
            self.assertEqual(
                launch_call["modelSelection"],
                {
                    "instanceId": "claudeAgent",
                    "model": "claude-sonnet-5-5",
                    "options": {"effort": "xhigh"},
                },
            )
            self.assertIn("PC Control Chat", launch_call["message"])
            self.assertIn("hello claude", launch_call["message"])
            saved = json.loads(Path(tf).read_text(encoding="utf-8"))
            self.assertEqual(saved["thread_id"], "thr-claude-1")
            self.assertEqual(saved["instance_id"], "claudeAgent")

            # 2. Follow-up reuses saved thread without bootstrap.
            calls.clear()
            r2 = adapter.send("follow up")
            self.assertEqual(r2, "reply #1")
            send_call = next(a for n, a in calls if n == "t3_thread_send")
            self.assertEqual(send_call["threadId"], "thr-claude-1")
            self.assertEqual(send_call["message"], "follow up")
            self.assertNotIn("freshContext", send_call)

            # 3. Attachment upload dispatches via t3_thread_send_attachments.
            calls.clear()
            r3 = adapter.send(
                "describe this",
                attachments=[{"path": img, "name": "screen.png", "mime_type": "image/png", "kind": "image"}],
            )
            self.assertEqual(r3, "reply #1")
            att_call = next(a for n, a in calls if n == "t3_thread_send_attachments")
            self.assertEqual(att_call["threadId"], "thr-claude-1")
            self.assertEqual(att_call["attachments"][0]["id"], "att-c-1")

            # 4. 404 on existing thread auto-recreates thread and updates state file.
            calls.clear()
            fail_next_read[0] = True
            r4 = adapter.send("after 404")
            self.assertEqual(r4, "reply #2")
            saved2 = json.loads(Path(tf).read_text(encoding="utf-8"))
            self.assertEqual(saved2["thread_id"], "thr-claude-2")

            # 5. fresh=True passes freshContext=True and includes bootstrap again.
            calls.clear()
            adapter.send("new topic", fresh=True)
            fresh_call = next(a for n, a in calls if n == "t3_thread_send")
            self.assertTrue(fresh_call.get("freshContext"))
            self.assertIn("PC Control Chat", fresh_call["message"])
            self.assertIn("new topic", fresh_call["message"])

    def test_send_syncs_changed_model_selection_and_retries_after_busy_refusal(self):
        with tempfile.TemporaryDirectory() as tmp:
            threads = os.path.join(tmp, "chat-threads.json")
            cfg = os.path.join(tmp, "gemini.json")

            def write_cfg(instance):
                with open(cfg, "w", encoding="utf-8") as f:
                    json.dump({"instance_id": instance, "model": "gemini-4-neon", "thought_level": "high"}, f)

            with open(threads, "w", encoding="utf-8") as f:
                json.dump({"gemini": {"thread_id": "thr-g", "instance_id": "antigravity"}, "kiro": {"thread_id": "k"}}, f)
            write_cfg("antigravity")
            calls = []
            busy = [False]

            class FakeT3:
                def call_tool(self, name, args=None):
                    args = args or {}
                    calls.append((name, args))
                    if name == "t3_thread_configure" and busy[0]:
                        raise RuntimeError("Thread thr-g has an active turn.")
                    if name == "t3_thread_send":
                        return {"runId": "run-1"}
                    if name == "t3_thread_wait":
                        return {"status": "completed", "runId": args.get("runId")}
                    if name == "t3_thread_read" and args.get("view") == "messages":
                        return {"items": [{"itemId": "i", "type": "assistant_message", "runId": "run-1", "text": "ok"}]}
                    return {}

            adapter = chat_mod.T3GeminiAdapter(
                client=FakeT3(), threads_file=threads, settings_file=cfg, workdir=tmp, poll_wait_ms=50, retry_delay=0.0
            )

            def send():
                calls.clear()
                self.assertEqual(adapter.send("hi"), "ok")
                names = [n for n, _ in calls]
                self.assertIn("t3_thread_send", names)
                if "t3_thread_configure" not in names:
                    return None
                self.assertLess(names.index("t3_thread_configure"), names.index("t3_thread_send"))
                return next(a for n, a in calls if n == "t3_thread_configure")

            def saved():
                return json.loads(Path(threads).read_text(encoding="utf-8"))

            # Unknown prior selection: configured once, then skipped while unchanged.
            self.assertEqual(send()["modelSelection"]["options"], {"thought_level": "high"})
            self.assertIsNone(send())

            # Account switch refused by a busy thread: logged, message still sent, state untouched.
            write_cfg("antigravity-7")
            busy[0] = True
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                self.assertIsNotNone(send())
            self.assertIn("active turn", err.getvalue())
            self.assertEqual(saved()["gemini"]["instance_id"], "antigravity")

            # Next send retries, succeeds, and records it without disturbing other engines.
            busy[0] = False
            self.assertEqual(send()["modelSelection"]["instanceId"], "antigravity-7")
            self.assertEqual(saved()["gemini"]["instance_id"], "antigravity-7")
            self.assertEqual(saved()["kiro"], {"thread_id": "k"})
            self.assertIsNone(send())

            # A thread rotated meanwhile must not inherit the old thread's selection.
            chat_mod.record_configured_selection("gemini", "thr-old", {"instanceId": "x"}, threads_file=threads)
            self.assertEqual(saved()["gemini"]["instance_id"], "antigravity-7")

    def test_format_t3_activity_item_all_types(self):
        # Ignored types
        self.assertIsNone(chat_mod.format_t3_activity_item({"type": "user_message", "text": "hi"}))
        self.assertIsNone(chat_mod.format_t3_activity_item({"type": "checkpoint", "text": "[{\"path\":\"a\"}]"}))
        self.assertIsNone(chat_mod.format_t3_activity_item({"type": "assistant_message", "text": "final"}))

        # Reasoning: strips markdown, takes first sentence, single line
        self.assertEqual(
            chat_mod.format_t3_activity_item(
                {
                    "type": "reasoning",
                    "text": "## **Checking** `server/chat.py` for adapter logic. Then we will write tests.\nMore lines.",
                }
            ),
            ("reasoning", "Checking server/chat.py for adapter logic."),
        )

        # Command execution: extracts $ cmd and skips workspace boilerplate
        self.assertIsNone(
            chat_mod.format_t3_activity_item(
                {
                    "type": "command_execution",
                    "title": "Workspace ready",
                    "text": "$ Preparing workspace\nWorkspace preparation completed.",
                }
            )
        )
        self.assertEqual(
            chat_mod.format_t3_activity_item(
                {
                    "type": "command_execution",
                    "title": "Ran command",
                    "text": "$ git status -sb\n## main",
                }
            ),
            ("tool", "running `git status -sb`"),
        )

        # File change: basename + count, never diffs
        self.assertEqual(
            chat_mod.format_t3_activity_item(
                {
                    "type": "file_change",
                    "title": "Changed files",
                    "text": "/home/ayushlive/code/pc-control/server/chat.py\n/home/ayushlive/code/pc-control/server/pcapi.py",
                }
            ),
            ("tool", "editing chat.py (+1)"),
        )

        # Dynamic tool: JSON toolName + input
        self.assertEqual(
            chat_mod.format_t3_activity_item(
                {
                    "type": "dynamic_tool",
                    "title": "Read /home/ayushlive/agent/NOTES.md",
                    "text": json.dumps({"toolName": "Read", "input": {"Path": "/home/ayushlive/agent/NOTES.md"}}),
                }
            ),
            ("tool", "reading NOTES.md"),
        )

        # Dynamic tool with truncated JSON falls back cleanly to title (never raw JSON)
        self.assertEqual(
            chat_mod.format_t3_activity_item(
                {
                    "type": "dynamic_tool",
                    "title": "Read /home/ayushlive/agent/CLAUDE.md",
                    "text": '{"toolName": "Read", "input": {"Path": "/home/ayushlive/agent/CLAUDE.md"...',
                }
            ),
            ("tool", "reading CLAUDE.md"),
        )

    def test_t3_activity_progress_live_and_persisted_for_gemini_and_claude(self):
        for engine, adapter_cls in (("gemini", chat_mod.T3GeminiAdapter), ("claude", chat_mod.T3ClaudeAdapter)):
            with self.subTest(engine=engine), tempfile.TemporaryDirectory() as tmp:
                tf = os.path.join(tmp, f"{engine}-thread.json")
                with open(tf, "w", encoding="utf-8") as f:
                    json.dump({"thread_id": f"thr-{engine}", "project_id": "proj-1"}, f)

                wait_step = [0]
                gate = threading.Event()
                mid_seen = threading.Event()
                now_box = [2000.0]
                activity_after_positions = []

                class FakeStreamingT3:
                    def call_tool(self, name, args=None):
                        args = args or {}
                        if name == "t3_thread_read" and args.get("limit") == 1:
                            return {"thread": {"latestRunId": "run-old"}, "items": [{"position": 10}]}
                        if name == "t3_thread_send":
                            return {"runId": "run-cur"}
                        if name == "t3_thread_wait":
                            wait_step[0] += 1
                            if wait_step[0] == 1:
                                return {"timedOut": True, "runId": "run-cur"}
                            mid_seen.set()
                            gate.wait(timeout=3.0)
                            now_box[0] = 2018.0
                            return {"status": "completed", "runId": "run-cur"}
                        if name == "t3_thread_read" and args.get("view") == "activity":
                            activity_after_positions.append(args.get("afterPosition"))
                            if wait_step[0] == 1:
                                return {
                                    "items": [
                                        # Stale run item must be filtered out
                                        {
                                            "position": 10,
                                            "itemId": "old-1",
                                            "runId": "run-old",
                                            "type": "reasoning",
                                            "status": "completed",
                                            "text": "Old run thought",
                                        },
                                        {
                                            "position": 11,
                                            "itemId": "u-1",
                                            "runId": "run-cur",
                                            "type": "user_message",
                                            "status": "completed",
                                            "text": "check status",
                                        },
                                        {
                                            "position": 12,
                                            "itemId": "r-1",
                                            "runId": "run-cur",
                                            "type": "reasoning",
                                            "status": "in_progress",
                                            "text": "Checking service",
                                        },
                                    ],
                                    "hasMore": False,
                                    "nextPosition": 12,
                                }
                            # Second poll: r-1 completed with updated text + command_execution + tool + assistant + checkpoint
                            return {
                                "items": [
                                    {
                                        "position": 12,
                                        "itemId": "r-1",
                                        "runId": "run-cur",
                                        "type": "reasoning",
                                        "status": "completed",
                                        "text": "Checking service status and recent logs.",
                                    },
                                    {
                                        "position": 13,
                                        "itemId": "c-1",
                                        "runId": "run-cur",
                                        "type": "command_execution",
                                        "status": "completed",
                                        "title": "Ran command",
                                        "text": "$ systemctl --user is-active pc-api.service\nactive",
                                    },
                                    {
                                        "position": 14,
                                        "itemId": "t-1",
                                        "runId": "run-cur",
                                        "type": "dynamic_tool",
                                        "status": "completed",
                                        "title": "Read /home/ayushlive/agent/NOTES.md",
                                        "text": json.dumps(
                                            {"toolName": "Read", "input": {"Path": "/home/ayushlive/agent/NOTES.md"}}
                                        ),
                                    },
                                    {
                                        "position": 15,
                                        "itemId": "a-1",
                                        "runId": "run-cur",
                                        "type": "assistant_message",
                                        "status": "completed",
                                        "text": f"{engine} all good!",
                                    },
                                    {
                                        "position": 16,
                                        "itemId": "cp-1",
                                        "runId": "run-cur",
                                        "type": "checkpoint",
                                        "status": "completed",
                                        "text": "[]",
                                    },
                                ],
                                "hasMore": False,
                                "nextPosition": 16,
                            }
                        if name == "t3_thread_read" and args.get("view") == "messages":
                            return {
                                "items": [
                                    {
                                        "itemId": "a-1",
                                        "type": "assistant_message",
                                        "runId": "run-cur",
                                        "text": f"{engine} all good!",
                                        "textTruncated": False,
                                    }
                                ]
                            }
                        return {}

                adapter = adapter_cls(
                    client=FakeStreamingT3(),
                    thread_file=tf,
                    settings_file=os.path.join(tmp, "none.json"),
                    poll_wait_ms=50,
                    retry_delay=0.0,
                )
                store = chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl"))
                mgr = chat_mod.ChatManager(
                    store=store,
                    engine_fn=lambda e=engine: e,
                    gemini_adapter=adapter if engine == "gemini" else None,
                    claude_adapter=adapter if engine == "claude" else None,
                    clock=lambda: now_box[0],
                    last_channel_file=os.path.join(tmp, "last-channel.json"),
                    progress_min_interval=0.01,
                )

                code, _ = mgr.handle_send({"text": "check status", "client_id": f"cid-{engine}"})
                self.assertEqual(code, 202)
                self.assertTrue(mid_seen.wait(timeout=3.0))

                # Live progress shows the in_progress reasoning step before completion.
                _, mid = mgr.handle_get_messages({})
                self.assertTrue(mid["running"])
                self.assertIsNotNone(mid["progress"])
                self.assertEqual(mid["progress"]["engine"], engine)
                self.assertEqual([s["text"] for s in mid["progress"]["steps"]], ["Checking service"])

                gate.set()
                self.assertTrue(mgr.wait_idle(timeout=3.0))

                _, done = mgr.handle_get_messages({})
                self.assertFalse(done["running"])
                self.assertIsNone(done["progress"])
                asst = done["messages"][-1]
                self.assertEqual(asst["role"], "assistant")
                self.assertEqual(asst["engine"], engine)
                self.assertEqual(asst["text"], f"{engine} all good!")
                # r-1 was updated in place (3 steps total, not 4!), old run & user/checkpoint/assistant excluded
                self.assertEqual(activity_after_positions, [10, 11])
                self.assertEqual(asst["progress"]["duration_s"], 18)
                self.assertEqual(asst["progress"]["step_count"], 3)
                self.assertEqual(
                    [s["text"] for s in asst["progress"]["steps"]],
                    [
                        "Checking service status and recent logs.",
                        "running `systemctl --user is-active pc-api.service`",
                        "reading NOTES.md",
                    ],
                )


class ChatSteeringAndSseTests(unittest.TestCase):
    """Tests for queued message tracking, immediate steering (local + T3 queue), races, and SSE events."""

    def _drain_events(self, q):
        events = []
        while True:
            try:
                events.append(q.get_nowait())
            except Exception:
                break
        return events

    def test_queue_two_messages_and_steer_second_via_t3_mode_steer_for_both_engines(self):
        for engine, adapter_cls in (("gemini", chat_mod.T3GeminiAdapter), ("claude", chat_mod.T3ClaudeAdapter)):
            with self.subTest(engine=engine), tempfile.TemporaryDirectory() as tmp:
                tf = os.path.join(tmp, f"{engine}-thread.json")
                with open(tf, "w", encoding="utf-8") as f:
                    json.dump({"thread_id": f"thr-{engine}", "project_id": "proj-1"}, f)

                first_running = threading.Event()
                release_first = threading.Event()
                send_calls = []

                class FakeT3SteerClient:
                    def call_tool(self, name, args=None):
                        args = args or {}
                        if name == "t3_thread_read" and args.get("limit") == 1:
                            return {"thread": {"latestRunId": "run-prev"}, "items": [{"position": 5}]}
                        if name == "t3_thread_send":
                            send_calls.append(dict(args))
                            if args.get("mode") == "steer":
                                return {"ok": True, "steered": True, "runId": "run-1"}
                            return {"runId": "run-1", "status": "running"}
                        if name == "t3_thread_wait":
                            first_running.set()
                            if not release_first.is_set():
                                release_first.wait(timeout=3.0)
                            return {"status": "completed", "runId": "run-1"}
                        if name == "t3_thread_read":
                            return {
                                "items": [
                                    {
                                        "itemId": "asst-1",
                                        "type": "assistant_message",
                                        "runId": "run-1",
                                        "text": f"{engine} combined steered reply",
                                        "textTruncated": False,
                                    }
                                ],
                                "hasMore": False,
                            }
                        return {}

                adapter = adapter_cls(
                    client=FakeT3SteerClient(),
                    thread_file=tf,
                    settings_file=os.path.join(tmp, "none.json"),
                    poll_wait_ms=50,
                    retry_delay=0.0,
                )
                store = chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl"))
                mgr = chat_mod.ChatManager(
                    store=store,
                    engine_fn=lambda e=engine: e,
                    gemini_adapter=adapter if engine == "gemini" else None,
                    claude_adapter=adapter if engine == "claude" else None,
                    last_channel_file=os.path.join(tmp, "last-channel.json"),
                )
                sub = mgr.subscribe()
                try:
                    # 1. Send first message -> actively running, not queued.
                    c1, r1 = mgr.handle_send({"text": "first prompt", "client_id": f"{engine}-1"})
                    self.assertEqual(c1, 202)
                    self.assertFalse(r1["user_message"]["queued"])
                    self.assertTrue(first_running.wait(timeout=3.0))

                    # 2. Send second message while first is running -> queued=True.
                    c2, r2 = mgr.handle_send({"text": "actually do B instead", "client_id": f"{engine}-2"})
                    self.assertEqual(c2, 202)
                    msg2_id = r2["user_message"]["id"]
                    self.assertTrue(r2["user_message"]["queued"])

                    _, mid = mgr.handle_get_messages({})
                    self.assertTrue(mid["running"])
                    self.assertEqual(mid["queued_ids"], [msg2_id])
                    by_id = {m["id"]: m for m in mid["messages"]}
                    self.assertFalse(by_id[r1["user_message"]["id"]]["queued"])
                    self.assertTrue(by_id[msg2_id]["queued"])

                    # 3. Steer second message immediately.
                    cs, rs = mgr.handle_steer({"message_id": msg2_id})
                    self.assertEqual(cs, 200)
                    self.assertTrue(rs["ok"])
                    self.assertEqual(rs["status"], "steered")
                    self.assertTrue(rs["steered"])
                    self.assertFalse(rs["user_message"]["queued"])
                    self.assertTrue(rs["user_message"]["steered"])
                    self.assertTrue(rs["running"])

                    # Verify mode="steer" was called on the active T3 thread.
                    steer_sends = [c for c in send_calls if c.get("mode") == "steer"]
                    self.assertEqual(len(steer_sends), 1)
                    self.assertEqual(steer_sends[0]["threadId"], f"thr-{engine}")
                    self.assertEqual(steer_sends[0]["message"], "actually do B instead")

                    # 4. Release first turn and wait until idle.
                    release_first.set()
                    self.assertTrue(mgr.wait_idle(timeout=3.0))

                    # Crucial: msg 2 must NOT have been re-executed after msg 1 finished!
                    queue_sends = [c for c in send_calls if c.get("mode") == "queue"]
                    self.assertEqual(len(queue_sends), 1)
                    self.assertEqual(queue_sends[0]["message"], "first prompt")

                    _, final = mgr.handle_get_messages({})
                    self.assertFalse(final["running"])
                    self.assertEqual(final["queued_ids"], [])
                    # Exactly 2 user messages + 1 combined assistant reply (no duplicate second turn).
                    self.assertEqual(
                        [(m["role"], m["text"]) for m in final["messages"]],
                        [
                            ("user", "first prompt"),
                            ("user", "actually do B instead"),
                            ("assistant", f"{engine} combined steered reply"),
                        ],
                    )
                    self.assertFalse(final["messages"][1]["queued"])
                    self.assertTrue(final["messages"][1]["steered"])

                    # Check SSE transitions: queued=True -> steered/queued=False -> assistant done (running=False).
                    events = self._drain_events(sub)
                    msg_events = [payload for ev, payload in events if ev == "message"]
                    msg2_events = [p for p in msg_events if p["message"]["id"] == msg2_id]
                    self.assertGreaterEqual(len(msg2_events), 2)
                    self.assertTrue(msg2_events[0]["message"]["queued"])
                    self.assertFalse(msg2_events[-1]["message"]["queued"])
                    self.assertTrue(msg2_events[-1]["message"]["steered"])
                    asst_events = [p for p in msg_events if p["message"]["role"] == "assistant"]
                    self.assertEqual(len(asst_events), 1)
                    self.assertFalse(asst_events[0]["running"])
                finally:
                    mgr.unsubscribe(sub)

    def test_steer_with_attachments_includes_paths_and_clears_paired_pending_placeholder(self):
        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "t3-thread.json")
            with open(tf, "w", encoding="utf-8") as f:
                json.dump({"thread_id": "thr-att", "project_id": "proj-1"}, f)

            first_running = threading.Event()
            release_first = threading.Event()
            steer_messages = []

            class FakeT3AttSteer:
                def call_tool(self, name, args=None):
                    args = args or {}
                    if name == "t3_thread_read" and args.get("limit") == 1:
                        return {"thread": {"latestRunId": "run-0"}, "items": [{"position": 1}]}
                    if name == "t3_thread_send":
                        if args.get("mode") == "steer":
                            steer_messages.append(args.get("message"))
                            return {"ok": True}
                        return {"runId": "run-1"}
                    if name == "t3_thread_wait":
                        first_running.set()
                        release_first.wait(timeout=3.0)
                        return {"status": "completed", "runId": "run-1"}
                    if name == "t3_thread_read":
                        return {
                            "items": [
                                {"itemId": "a1", "type": "assistant_message", "runId": "run-1", "text": "saw image"}
                            ],
                            "hasMore": False,
                        }
                    return {}

            adapter = chat_mod.T3GeminiAdapter(
                client=FakeT3AttSteer(),
                thread_file=tf,
                settings_file=os.path.join(tmp, "none.json"),
                poll_wait_ms=50,
                retry_delay=0.0,
            )
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                gemini_adapter=adapter,
                uploads_dir=os.path.join(tmp, "uploads"),
                last_channel_file=os.path.join(tmp, "last-channel.json"),
            )
            sub = mgr.subscribe()
            try:
                up_code, up = mgr.handle_upload(
                    {
                        "name": "shot.png",
                        "mime_type": "image/png",
                        "data_base64": base64.b64encode(b"\x89PNG\r\n\x1a\n1234").decode("ascii"),
                    }
                )
                self.assertEqual(up_code, 200)

                mgr.handle_send({"text": "first"})
                self.assertTrue(first_running.wait(timeout=3.0))

                c2, r2 = mgr.handle_send({"text": "look at this", "attachments": [up["id"]]})
                self.assertEqual(c2, 202)
                msg2_id = r2["user_message"]["id"]

                # Simulate a legacy paired pending assistant placeholder for msg2 to verify cleanup.
                store.append(
                    {
                        "id": "pend-placeholder-2",
                        "role": "assistant",
                        "engine": "gemini",
                        "text": "",
                        "created_at": time.time(),
                        "status": "pending",
                        "reply_to": msg2_id,
                    }
                )

                cs, rs = mgr.handle_steer({"message_id": msg2_id})
                self.assertEqual(cs, 200)
                self.assertTrue(rs["steered"])
                self.assertEqual(len(steer_messages), 1)
                self.assertIn("look at this", steer_messages[0])
                self.assertIn("[attachment: ", steer_messages[0])
                self.assertIn("shot.png]", steer_messages[0])

                # Paired pending placeholder must be removed cleanly (not left behind as a stuck shimmer).
                self.assertIsNone(store.get_by_id("pend-placeholder-2"))
                events = self._drain_events(sub)
                steer_ev = [p for ev, p in events if ev == "message" and p.get("steered")]
                self.assertEqual(steer_ev[-1].get("removed_message_id"), "pend-placeholder-2")

                release_first.set()
                self.assertTrue(mgr.wait_idle(timeout=3.0))
            finally:
                mgr.unsubscribe(sub)

    def test_steer_t3_queued_run_via_t3_queue_promote_to_steer(self):
        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "t3-thread.json")
            with open(tf, "w", encoding="utf-8") as f:
                json.dump({"thread_id": "thr-q", "project_id": "proj-1"}, f)

            t3_queued_seen = threading.Event()
            promoted = threading.Event()
            queue_calls = []
            wait_run_ids = []

            class FakeT3QueuedClient:
                def call_tool(self, name, args=None):
                    args = args or {}
                    if name == "t3_thread_read" and args.get("limit") == 1:
                        return {
                            "thread": {"latestRunId": "run-ext-1", "activeRunId": "run-ext-1", "status": "running"},
                            "items": [{"position": 12}],
                        }
                    if name == "t3_thread_send":
                        return {"queuedRunId": "run-q-2", "status": "queued", "activeRunId": "run-ext-1"}
                    if name == "t3_queue":
                        queue_calls.append(dict(args))
                        promoted.set()
                        return {"ok": True, "targetRunId": "run-ext-1"}
                    if name == "t3_thread_wait":
                        rid = args.get("runId")
                        wait_run_ids.append(rid)
                        if rid == "run-q-2":
                            t3_queued_seen.set()
                            promoted.wait(timeout=3.0)
                            # Old queued run is cancelled when promoted to steer run-ext-1
                            return {"status": "cancelled", "runId": "run-q-2"}
                        if rid == "run-ext-1":
                            return {"status": "completed", "runId": "run-ext-1"}
                        return {"timedOut": True}
                    if name == "t3_thread_read":
                        return {
                            "items": [
                                {
                                    "itemId": "it-ext-1",
                                    "type": "assistant_message",
                                    "runId": "run-ext-1",
                                    "text": "Promoted steer handled in run-ext-1",
                                    "textTruncated": False,
                                }
                            ],
                            "hasMore": False,
                        }
                    return {}

            adapter = chat_mod.T3GeminiAdapter(
                client=FakeT3QueuedClient(),
                thread_file=tf,
                settings_file=os.path.join(tmp, "none.json"),
                poll_wait_ms=50,
                retry_delay=0.0,
            )
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                gemini_adapter=adapter,
                last_channel_file=os.path.join(tmp, "last-channel.json"),
            )
            sub = mgr.subscribe()
            try:
                c1, r1 = mgr.handle_send({"text": "steer external run"})
                self.assertEqual(c1, 202)
                msg_id = r1["user_message"]["id"]
                self.assertTrue(t3_queued_seen.wait(timeout=3.0))

                # Because T3 reported queuedRunId behind run-ext-1, message is now marked queued=True.
                _, mid = mgr.handle_get_messages({})
                self.assertTrue(mid["messages"][0]["queued"])
                self.assertEqual(mid["queued_ids"], [msg_id])

                cs, rs = mgr.handle_steer({"message_id": msg_id})
                self.assertEqual(cs, 200)
                self.assertEqual(rs["status"], "steered")
                self.assertTrue(rs["steered"])
                self.assertFalse(rs["user_message"]["queued"])
                self.assertTrue(rs["user_message"]["steered"])

                self.assertEqual(len(queue_calls), 1)
                self.assertEqual(
                    queue_calls[0],
                    {
                        "action": "promote_to_steer",
                        "threadId": "thr-q",
                        "queuedRunId": "run-q-2",
                        "targetRunId": "run-ext-1",
                    },
                )

                self.assertTrue(mgr.wait_idle(timeout=3.0))
                self.assertIn("run-ext-1", wait_run_ids)

                _, after = mgr.handle_get_messages({})
                self.assertFalse(after["running"])
                self.assertEqual(after["messages"][-1]["status"], "done")
                self.assertEqual(after["messages"][-1]["text"], "Promoted steer handled in run-ext-1")
            finally:
                mgr.unsubscribe(sub)

    def test_steer_race_when_active_turn_finishes_first_does_not_lose_or_duplicate(self):
        with tempfile.TemporaryDirectory() as tmp:
            first_started = threading.Event()
            release_first = threading.Event()
            send_calls = []

            class RaceAdapter:
                def send(self, text, *, fresh=False, attachments=None):
                    send_calls.append(text)
                    if text == "turn 1":
                        first_started.set()
                        release_first.wait(timeout=3.0)
                        return "reply 1"
                    return f"reply for {text}"

                def steer(self, text, *, attachments=None, thread_id=None):
                    # Simulate race: active turn finished in T3 milliseconds before steer reached T3!
                    release_first.set()
                    raise RuntimeError("T3 tool error on t3_thread_send: thread is idle (no active run)")

            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                gemini_adapter=RaceAdapter(),
                last_channel_file=os.path.join(tmp, "last-channel.json"),
            )

            mgr.handle_send({"text": "turn 1"})
            self.assertTrue(first_started.wait(timeout=3.0))

            c2, r2 = mgr.handle_send({"text": "turn 2"})
            self.assertEqual(c2, 202)
            msg2_id = r2["user_message"]["id"]
            self.assertTrue(r2["user_message"]["queued"])

            # Steer hits the race error -> falls back to executing turn 2 normally without losing it.
            cs, rs = mgr.handle_steer({"message_id": msg2_id})
            self.assertEqual(cs, 200)
            self.assertTrue(rs["ok"])
            self.assertEqual(rs["status"], "dispatched")
            self.assertFalse(rs["steered"])

            self.assertTrue(mgr.wait_idle(timeout=3.0))
            self.assertEqual(send_calls, ["turn 1", "turn 2"])

            _, final = mgr.handle_get_messages({})
            self.assertFalse(final["running"])
            self.assertEqual(
                [(m["role"], m["text"]) for m in final["messages"]],
                [
                    ("user", "turn 1"),
                    ("assistant", "reply 1"),
                    ("user", "turn 2"),
                    ("assistant", "reply for turn 2"),
                ],
            )
            self.assertFalse(final["messages"][2]["queued"])

            # Steering an already-completed message is idempotent 200 already_completed.
            c_again, r_again = mgr.handle_steer({"message_id": msg2_id})
            self.assertEqual(c_again, 200)
            self.assertEqual(r_again["status"], "already_completed")

    def test_unsteered_queued_message_transitions_over_sse_and_store_recovers_stale_queued(self):
        with tempfile.TemporaryDirectory() as tmp:
            hist_path = os.path.join(tmp, "hist.jsonl")
            first_started = threading.Event()
            release_first = threading.Event()
            second_started = threading.Event()
            release_second = threading.Event()

            class TwoStepAdapter:
                def send(self, text, *, fresh=False, attachments=None):
                    if text == "msg A":
                        first_started.set()
                        release_first.wait(timeout=3.0)
                        return "reply A"
                    second_started.set()
                    release_second.wait(timeout=3.0)
                    return "reply B"

            store = chat_mod.ChatHistoryStore(hist_path)
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "claude",
                claude_adapter=TwoStepAdapter(),
                last_channel_file=os.path.join(tmp, "last-channel.json"),
            )
            sub = mgr.subscribe()
            try:
                mgr.handle_send({"text": "msg A"})
                self.assertTrue(first_started.wait(timeout=3.0))
                _, r2 = mgr.handle_send({"text": "msg B"})
                msg2_id = r2["user_message"]["id"]
                self.assertTrue(r2["user_message"]["queued"])

                # Release msg A -> msg B should immediately transition queued=False when worker starts it.
                release_first.set()
                self.assertTrue(second_started.wait(timeout=3.0))
                _, mid = mgr.handle_get_messages({})
                msg_b = next(m for m in mid["messages"] if m["id"] == msg2_id)
                self.assertFalse(msg_b["queued"])
                self.assertTrue(mid["running"])

                # Steering msg B while it is already actively executing returns already_running.
                c_run, r_run = mgr.handle_steer({"message_id": msg2_id})
                self.assertEqual(c_run, 200)
                self.assertEqual(r_run["status"], "already_running")

                release_second.set()
                self.assertTrue(mgr.wait_idle(timeout=3.0))

                events = self._drain_events(sub)
                msg_b_transitions = [
                    p["message"]["queued"]
                    for ev, p in events
                    if ev == "message" and p["message"]["id"] == msg2_id
                ]
                self.assertEqual(msg_b_transitions, [True, False])
            finally:
                mgr.unsubscribe(sub)

            # Startup recovery clears any stale queued=True user message after a crash/restart.
            store.append(
                {
                    "id": "stale-queued-user",
                    "role": "user",
                    "engine": "claude",
                    "text": "interrupted queued msg",
                    "created_at": time.time(),
                    "status": "done",
                    "queued": True,
                }
            )
            reloaded = chat_mod.ChatHistoryStore(hist_path)
            rec = reloaded.get_by_id("stale-queued-user")
            self.assertIsNotNone(rec)
            self.assertFalse(rec["queued"])

    def test_http_steer_and_sse_events_accept_chat_token_and_tailnet(self):
        with tempfile.TemporaryDirectory() as tmp:
            token_path = os.path.join(tmp, "chat-token")
            secret = "steer-secret-token-xyz"
            with open(token_path, "w", encoding="utf-8") as f:
                f.write(secret + "\n")

            first_started = threading.Event()
            release_first = threading.Event()
            steered_texts = []

            class FakeHttpSteerAdapter:
                def send(self, text, *, fresh=False, attachments=None):
                    first_started.set()
                    release_first.wait(timeout=3.0)
                    return "done with steer"

                def steer(self, text, *, attachments=None, thread_id=None):
                    steered_texts.append(text)
                    return {"ok": True}

            mgr = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl")),
                engine_fn=lambda: "gemini",
                gemini_adapter=FakeHttpSteerAdapter(),
                last_channel_file=os.path.join(tmp, "last-channel.json"),
            )

            patches = [
                mock.patch.object(pcapi, "CHAT", mgr),
                mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayush@example.com"}),
                mock.patch.object(chat_mod, "CHAT_TOKEN_FILE", token_path),
            ]
            for p in patches:
                p.start()
            srv = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            base = f"http://127.0.0.1:{port}"
            cf_headers = {"X-Forwarded-For": "203.0.113.10", "Authorization": f"Bearer {secret}"}
            unauth_headers = {"X-Forwarded-For": "203.0.113.10"}

            try:
                def req(method, path, body=None, headers=None):
                    h = dict(headers or {})
                    data = None
                    if body is not None:
                        data = json.dumps(body).encode("utf-8")
                        h["Content-Type"] = "application/json"
                    r = urllib.request.Request(base + path, data=data, headers=h, method=method)
                    try:
                        with urllib.request.urlopen(r, timeout=5) as resp:
                            return resp.status, json.loads(resp.read().decode("utf-8"))
                    except urllib.error.HTTPError as e:
                        raw = e.read().decode("utf-8", errors="replace")
                        e.close()
                        return e.code, json.loads(raw)

                # Unauthorized requests rejected on both /steer and /events
                code_unauth, _ = req("POST", "/pc/api/chat/steer", {"message_id": "x"}, headers=unauth_headers)
                self.assertEqual(code_unauth, 403)
                try:
                    urllib.request.urlopen(
                        urllib.request.Request(base + "/pc/api/chat/events", headers=unauth_headers), timeout=3
                    )
                    self.fail("Expected 403 for unauthenticated SSE")
                except urllib.error.HTTPError as e:
                    self.assertEqual(e.code, 403)
                    e.close()

                # Validation: 400 on missing message_id, 404 on unknown message_id
                c400, _ = req("POST", "/pc/api/chat/steer", {}, headers=cf_headers)
                self.assertEqual(c400, 400)
                c404, _ = req("POST", "/pc/api/chat/steer", {"message_id": "nope"}, headers=cf_headers)
                self.assertEqual(c404, 404)

                # Open SSE stream using chat bearer token and read initial snapshot + live steer event
                sse_events = []
                sse_ready = threading.Event()
                sse_done = threading.Event()

                def read_sse():
                    r = urllib.request.Request(base + "/pc/api/chat/events", headers=cf_headers)
                    with urllib.request.urlopen(r, timeout=5) as resp:
                        ev_name = None
                        for raw_line in resp:
                            line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                            if line.startswith("event: "):
                                ev_name = line[7:].strip()
                            elif line.startswith("data: "):
                                payload = json.loads(line[6:])
                                sse_events.append((ev_name, payload))
                                if ev_name == "snapshot":
                                    sse_ready.set()
                                if ev_name == "message" and payload.get("steered"):
                                    sse_done.set()
                                    break

                sse_thread = threading.Thread(target=read_sse, daemon=True)
                sse_thread.start()
                self.assertTrue(sse_ready.wait(timeout=3.0))

                c1, _ = req("POST", "/pc/api/chat/send", {"text": "first"}, headers=cf_headers)
                self.assertEqual(c1, 202)
                self.assertTrue(first_started.wait(timeout=3.0))

                c2, r2 = req("POST", "/pc/api/chat/send", {"text": "steer me"}, headers=cf_headers)
                self.assertEqual(c2, 202)
                self.assertTrue(r2["user_message"]["queued"])

                cs, rs = req("POST", "/pc/api/chat/steer", {"message_id": r2["user_message"]["id"]}, headers=cf_headers)
                self.assertEqual(cs, 200)
                self.assertTrue(rs["steered"])
                self.assertEqual(steered_texts, ["steer me"])

                self.assertTrue(sse_done.wait(timeout=3.0))
                sse_thread.join(timeout=2.0)
                self.assertEqual(sse_events[0][0], "snapshot")
                self.assertTrue(any(ev == "message" and p.get("steered") for ev, p in sse_events))

                release_first.set()
                self.assertTrue(mgr.wait_idle(timeout=3.0))
            finally:
                release_first.set()
                srv.shutdown()
                srv.server_close()
                for p in reversed(patches):
                    p.stop()

    def test_t3_client_allows_concurrent_steer_while_thread_wait_is_blocking(self):
        """T3Client.call_tool must not hold its lock across _post_rpc so steer doesn't stall behind t3_thread_wait."""
        with tempfile.TemporaryDirectory() as td:
            creds = os.path.join(td, "creds.json")
            with open(creds, "w", encoding="utf-8") as f:
                json.dump({"mcpOAuth": {"t3|local": {"accessToken": "tok-1"}}}, f)

            client = chat_mod.T3Client(mcp_url="http://127.0.0.1:3773/mcp", credentials_file=creds)

            wait_entered = threading.Event()
            release_wait = threading.Event()
            steer_finished = threading.Event()

            def fake_post_rpc(body, *, token, method_name="tools/call", mcp_name=None):
                name = (body.get("params") or {}).get("name")
                if name == "t3_thread_wait":
                    wait_entered.set()
                    release_wait.wait(timeout=5.0)
                    return {"result": {"content": [{"type": "text", "text": json.dumps({"status": "running"})}]}}
                if name == "t3_thread_send":
                    return {"result": {"content": [{"type": "text", "text": json.dumps({"ok": True, "steered": True})}]}}
                return {"result": {"content": []}}

            client._post_rpc = fake_post_rpc

            wait_result = {}

            def run_wait():
                wait_result["res"] = client.call_tool("t3_thread_wait", {"threadId": "thr-1", "timeoutMs": 2000})

            t = threading.Thread(target=run_wait, daemon=True)
            t.start()
            self.assertTrue(wait_entered.wait(timeout=2.0))

            steer_res = client.call_tool(
                "t3_thread_send",
                {"threadId": "thr-1", "message": "pivot now", "mode": "steer"},
            )
            steer_finished.set()
            self.assertEqual(steer_res, {"ok": True, "steered": True})
            self.assertTrue(t.is_alive(), "t3_thread_wait should still be blocking while steer completed")

            release_wait.set()
            t.join(timeout=2.0)
            self.assertFalse(t.is_alive())
            self.assertEqual(wait_result.get("res"), {"status": "running"})


class ChatStopEndpointTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.tok_file = os.path.join(self.tmp.name, "chat-token")
        self.hist_file = os.path.join(self.tmp.name, "chat-history.jsonl")
        self.gemini_thread_file = os.path.join(self.tmp.name, "gemini-t3-thread.json")
        self.claude_thread_file = os.path.join(self.tmp.name, "claude-t3-thread.json")
        self.last_channel_file = os.path.join(self.tmp.name, "last-channel.json")
        self.secret = "stop-endpoint-chat-token-98765"
        with open(self.tok_file, "w", encoding="utf-8") as f:
            f.write(self.secret + "\n")

        self.engine = "gemini"
        self.notify = FakeNotify()

        class FakeT3StopClient:
            def __init__(self):
                self.calls = []
                self.wait_entered = threading.Event()
                self.interrupted_ev = threading.Event()
                self.interrupt_response = {"interrupted": True}
                self.interrupt_error = None
                self.block_wait = False

            def call_tool(self, name, arguments=None):
                args = dict(arguments or {})
                self.calls.append((name, args))
                if name == "t3_thread_read":
                    return {"thread": {"latestRunId": "run-prev"}, "items": []}
                if name == "t3_thread_send":
                    return {"threadId": args.get("threadId"), "runId": "run-active"}
                if name == "t3_thread_wait":
                    if self.block_wait:
                        self.wait_entered.set()
                        self.interrupted_ev.wait(timeout=5.0)
                        return {
                            "thread": {"threadId": args.get("threadId"), "latestRunId": "run-active"},
                            "run": {"runId": "run-active", "status": "interrupted"},
                            "status": "interrupted",
                            "error": "Stopped by user from PC Control Chat",
                        }
                    return {"status": "completed", "run": {"runId": "run-active", "status": "completed"}}
                if name == "t3_thread_interrupt":
                    if self.interrupt_error is not None:
                        raise self.interrupt_error
                    self.interrupted_ev.set()
                    return dict(self.interrupt_response)
                return {}

        self.gemini_client = FakeT3StopClient()
        self.claude_client = FakeT3StopClient()
        self.gemini_adapter = chat_mod.T3GeminiAdapter(
            client=self.gemini_client,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
        )
        self.claude_adapter = chat_mod.T3ClaudeAdapter(
            client=self.claude_client,
            thread_file=self.claude_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
        )
        self.chat_mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_file),
            engine_fn=lambda: self.engine,
            gemini_adapter=self.gemini_adapter,
            claude_adapter=self.claude_adapter,
            notify=self.notify,
            last_channel_file=self.last_channel_file,
            progress_min_interval=0.0,
        )

        self.orig_chat_tok = chat_mod.CHAT_TOKEN_FILE
        self.orig_allowed = pcapi.ALLOWED_LOGINS
        self.orig_chat = pcapi.CHAT
        chat_mod.CHAT_TOKEN_FILE = self.tok_file
        pcapi.ALLOWED_LOGINS = {"ayush@example.com"}
        pcapi.CHAT = self.chat_mgr

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
        self.port = self.srv.server_address[1]
        self.thread = threading.Thread(target=self.srv.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.gemini_client.interrupted_ev.set()
        self.claude_client.interrupted_ev.set()
        self.chat_mgr.wait_idle(timeout=3.0)
        self.srv.shutdown()
        self.srv.server_close()
        chat_mod.CHAT_TOKEN_FILE = self.orig_chat_tok
        pcapi.ALLOWED_LOGINS = self.orig_allowed
        pcapi.CHAT = self.orig_chat
        self.tmp.cleanup()

    def _req(self, method, path, body=None, headers=None):
        url = f"http://127.0.0.1:{self.port}{path}"
        if body is None:
            data = None
        elif isinstance(body, bytes):
            data = body
        else:
            data = json.dumps(body).encode("utf-8")
        h = dict(headers or {})
        if data is not None and "Content-Type" not in h:
            h["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=h, method=method)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", errors="replace")
            e.close()
            try:
                return e.code, json.loads(raw)
            except ValueError:
                return e.code, {"raw": raw}

    def test_stop_requires_auth_and_accepts_chat_token_or_tailnet(self):
        with open(self.gemini_thread_file, "w", encoding="utf-8") as f:
            json.dump({"thread_id": "gem-thr-auth"}, f)

        # Unauthenticated proxied request -> 403
        code, _ = self._req("POST", "/pc/api/chat/stop", {}, headers={"X-Forwarded-For": "203.0.113.5"})
        self.assertEqual(code, 403)

        # Wrong bearer token -> 403
        code, _ = self._req(
            "POST",
            "/pc/api/chat/stop",
            {},
            headers={"X-Forwarded-For": "203.0.113.5", "Authorization": "Bearer wrong-token"},
        )
        self.assertEqual(code, 403)

        # Valid chat bearer token (Cloudflare Tunnel / agent.neekhar.dev) -> 200
        cf_headers = {"X-Forwarded-For": "203.0.113.5", "Authorization": f"Bearer {self.secret}"}
        code, data = self._req("POST", "/pc/api/chat/stop", b"", headers=cf_headers)
        self.assertEqual(code, 200)
        self.assertTrue(data["ok"])
        self.assertTrue(data["interrupted"])
        self.assertEqual(data["engine"], "gemini")
        self.assertEqual(data["threadId"], "gem-thr-auth")

        # Valid Tailscale identity -> 200
        ts_headers = {"X-Forwarded-For": "100.64.0.2", "Tailscale-User-Login": "ayush@example.com"}
        code, data = self._req("POST", "/pc/api/chat/stop", {}, headers=ts_headers)
        self.assertEqual(code, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["threadId"], "gem-thr-auth")

    def test_stop_interrupts_active_gemini_turn_and_settles_inflight_state(self):
        with open(self.gemini_thread_file, "w", encoding="utf-8") as f:
            json.dump({"thread_id": "gem-thr-42"}, f)
        self.engine = "gemini"
        self.gemini_client.block_wait = True

        cf_headers = {"X-Forwarded-For": "203.0.113.5", "Authorization": f"Bearer {self.secret}"}
        q = self.chat_mgr.subscribe()
        try:
            # Start an active turn and queue a second message behind it.
            code1, _ = self._req("POST", "/pc/api/chat/send", {"text": "long task", "client_id": "s1"}, headers=cf_headers)
            self.assertEqual(code1, 202)
            self.assertTrue(self.gemini_client.wait_entered.wait(timeout=3.0))

            code2, _ = self._req("POST", "/pc/api/chat/send", {"text": "queued follow-up", "client_id": "s2"}, headers=cf_headers)
            self.assertEqual(code2, 202)
            self.assertTrue(self.chat_mgr.is_running())

            # Stop the active turn.
            code_stop, stop_data = self._req("POST", "/pc/api/chat/stop", {}, headers=cf_headers)
            self.assertEqual(code_stop, 200)
            self.assertEqual(stop_data["ok"], True)
            self.assertEqual(stop_data["interrupted"], True)
            self.assertEqual(stop_data["engine"], "gemini")
            self.assertEqual(stop_data["threadId"], "gem-thr-42")
            self.assertEqual(stop_data["running"], False)

            # Verify t3_thread_interrupt was called with exact threadId and reason.
            interrupt_calls = [args for name, args in self.gemini_client.calls if name == "t3_thread_interrupt"]
            self.assertEqual(
                interrupt_calls,
                [{"threadId": "gem-thr-42", "reason": "Stopped by user from PC Control Chat"}],
            )

            # Shimmer/working state settled immediately and worker unwinds cleanly.
            self.assertFalse(self.chat_mgr.is_running())
            self.assertTrue(self.chat_mgr.wait_idle(timeout=3.0))
            snap = self.chat_mgr.snapshot_state()
            self.assertFalse(snap["running"])
            self.assertIsNone(snap["progress"])
            self.assertEqual(snap["queued_ids"], [])

            # SSE emitted a snapshot with running=False and progress=None.
            events = []
            while True:
                try:
                    events.append(q.get_nowait())
                except queue.Empty:
                    break
            snaps = [payload for ev, payload in events if ev == "snapshot"]
            self.assertTrue(any(s.get("running") is False and s.get("progress") is None for s in snaps))

            # No error assistant bubble or error push notification emitted for user-initiated stop.
            msgs, _ = self.chat_mgr.store.get_messages(limit=20)
            self.assertFalse(any(m.get("status") == "error" for m in msgs))
            self.assertEqual(self.notify.calls, [])
        finally:
            self.chat_mgr.unsubscribe(q)

    def test_stop_interrupts_active_claude_thread(self):
        with open(self.claude_thread_file, "w", encoding="utf-8") as f:
            json.dump({"thread_id": "claude-thr-99"}, f)
        self.engine = "claude"
        self.claude_client.block_wait = True

        cf_headers = {"X-Forwarded-For": "203.0.113.5", "Authorization": f"Bearer {self.secret}"}
        code1, _ = self._req("POST", "/pc/api/chat/send", {"text": "claude task", "client_id": "c1"}, headers=cf_headers)
        self.assertEqual(code1, 202)
        self.assertTrue(self.claude_client.wait_entered.wait(timeout=3.0))

        code_stop, stop_data = self._req("POST", "/pc/api/chat/stop", {}, headers=cf_headers)
        self.assertEqual(code_stop, 200)
        self.assertEqual(stop_data["ok"], True)
        self.assertEqual(stop_data["interrupted"], True)
        self.assertEqual(stop_data["engine"], "claude")
        self.assertEqual(stop_data["threadId"], "claude-thr-99")
        self.assertEqual(stop_data["running"], False)

        interrupt_calls = [args for name, args in self.claude_client.calls if name == "t3_thread_interrupt"]
        self.assertEqual(
            interrupt_calls,
            [{"threadId": "claude-thr-99", "reason": "Stopped by user from PC Control Chat"}],
        )
        self.assertEqual(self.gemini_client.calls, [])
        self.assertTrue(self.chat_mgr.wait_idle(timeout=3.0))

    def test_stop_handles_idle_and_missing_thread_cleanly(self):
        cf_headers = {"X-Forwarded-For": "203.0.113.5", "Authorization": f"Bearer {self.secret}"}

        # 1. Missing thread file -> 200 ok=True, interrupted=False, threadId=None, no T3 call
        self.engine = "gemini"
        code, data = self._req("POST", "/pc/api/chat/stop", {}, headers=cf_headers)
        self.assertEqual(code, 200)
        self.assertEqual(data["ok"], True)
        self.assertEqual(data["interrupted"], False)
        self.assertEqual(data["engine"], "gemini")
        self.assertIsNone(data["threadId"])
        self.assertEqual(self.gemini_client.calls, [])

        # 2. Thread exists, T3 returns interrupted=False (idle)
        with open(self.gemini_thread_file, "w", encoding="utf-8") as f:
            json.dump({"thread_id": "gem-idle-1"}, f)
        self.gemini_client.interrupt_response = {"interrupted": False}
        code, data = self._req("POST", "/pc/api/chat/stop", {}, headers=cf_headers)
        self.assertEqual(code, 200)
        self.assertEqual(data["ok"], True)
        self.assertEqual(data["interrupted"], False)
        self.assertEqual(data["engine"], "gemini")
        self.assertEqual(data["threadId"], "gem-idle-1")

        # 3. Thread exists, T3 raises "no active run" error -> treated cleanly as interrupted=False
        self.engine = "claude"
        with open(self.claude_thread_file, "w", encoding="utf-8") as f:
            json.dump({"thread_id": "claude-idle-2"}, f)
        self.claude_client.interrupt_error = RuntimeError("Thread is idle: no active run to interrupt")
        code, data = self._req("POST", "/pc/api/chat/stop", {}, headers=cf_headers)
        self.assertEqual(code, 200)
        self.assertEqual(data["ok"], True)
        self.assertEqual(data["interrupted"], False)
        self.assertEqual(data["engine"], "claude")
        self.assertEqual(data["threadId"], "claude-idle-2")


class QueuedMessageDeleteTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.store = chat_mod.ChatHistoryStore(os.path.join(self.tmp.name, "chat.jsonl"))
        self.uploads_dir = os.path.join(self.tmp.name, "uploads")

    def test_delete_from_local_queue_removes_message_and_broadcasts(self):
        first_started = threading.Event()
        release_first = threading.Event()
        seen_texts = []

        class BlockingAdapter:
            def send(self, text, fresh=False, attachments=None):
                seen_texts.append(text)
                if text == "first":
                    first_started.set()
                    release_first.wait(timeout=5.0)
                return f"reply:{text}"

        mgr = chat_mod.ChatManager(
            store=self.store,
            claude_adapter=BlockingAdapter(),
            gemini_adapter=BlockingAdapter(),
            engine_fn=lambda: "claude",
            uploads_dir=self.uploads_dir,
        )
        q = mgr.subscribe()
        self.addCleanup(mgr.unsubscribe, q)

        c1, r1 = mgr.handle_send({"text": "first"})
        self.assertEqual(c1, 202)
        self.assertTrue(first_started.wait(timeout=3.0))

        _, upload = mgr.handle_upload_binary(b"keep", name="keep.txt", mime_type="text/plain")
        _, edit = mgr.handle_send({"text": "replace", "attachments": [upload]})
        edit_id = edit["user_message"]["id"]
        self.assertEqual(mgr.handle_delete_queued({"id": edit_id, "keep_attachments": True})[0], 200)
        c2, r2 = mgr.handle_send({"text": "queued-second", "attachments": [upload]})
        self.assertEqual(c2, 202)
        queued_id = r2["user_message"]["id"]
        self.assertTrue(r2["user_message"].get("queued"))

        # Delete the locally queued message before the first turn finishes
        cd, rd = mgr.handle_delete_message(queued_id)
        self.assertIsNone(mgr.resolve_file_for_serving(upload["id"]))
        self.assertEqual(cd, 200, rd)
        self.assertTrue(rd["ok"])
        self.assertTrue(rd["deleted"])
        self.assertEqual(rd["id"], queued_id)
        self.assertEqual(rd["queued_ids"], [])

        # Message removed from store and persists removal across reload
        self.assertIsNone(self.store.get_by_id(queued_id))
        reloaded = chat_mod.ChatHistoryStore(os.path.join(self.tmp.name, "chat.jsonl"))
        self.assertIsNone(reloaded.get_by_id(queued_id))

        # SSE events include message_deleted and updated state
        events = []
        while True:
            try:
                events.append(q.get_nowait())
            except Exception:
                break
        deleted_evs = [d for ev, d in events if ev == "message_deleted"]
        self.assertTrue(any(d.get("id") == queued_id for d in deleted_evs), events)
        state_evs = [d for ev, d in events if ev == "state" and d.get("queued_ids") == []]
        self.assertTrue(state_evs, events)

        # Release first turn and confirm deleted queued message NEVER runs
        release_first.set()
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        self.assertEqual(seen_texts, ["first"])

    def test_delete_t3_queued_run_cancels_and_suppresses_worker_output(self):
        queued_ready = threading.Event()
        release_send = threading.Event()
        cancel_calls = []

        class FakeT3Adapter:
            def send(self, text, fresh=False, attachments=None, on_t3_state=None):
                if on_t3_state:
                    on_t3_state(
                        {
                            "thread_id": "thr-42",
                            "run_id": "run-q1",
                            "queued_run_id": "run-q1",
                            "active_run_id": "run-active",
                            "queued": True,
                        }
                    )
                queued_ready.set()
                release_send.wait(timeout=5.0)
                raise RuntimeError("Queued run was cancelled")

            def cancel_queued_run(self, *, thread_id, queued_run_id):
                cancel_calls.append((thread_id, queued_run_id))
                return {"cancelled": True}

        mgr = chat_mod.ChatManager(
            store=self.store,
            claude_adapter=FakeT3Adapter(),
            gemini_adapter=FakeT3Adapter(),
            engine_fn=lambda: "claude",
            uploads_dir=self.uploads_dir,
        )
        q = mgr.subscribe()
        self.addCleanup(mgr.unsubscribe, q)

        c1, r1 = mgr.handle_send({"text": "t3-queued-msg"})
        self.assertEqual(c1, 202)
        msg_id = r1["user_message"]["id"]
        self.assertTrue(queued_ready.wait(timeout=3.0))

        cd, rd = mgr.delete_queued(msg_id)
        self.assertEqual(cd, 200, rd)
        self.assertEqual(cancel_calls, [("thr-42", "run-q1")])
        self.assertIsNone(self.store.get_by_id(msg_id))

        release_send.set()
        self.assertTrue(mgr.wait_idle(timeout=3.0))

        # No error or assistant reply should have been stored for the cancelled job
        msgs, _ = self.store.get_messages()
        self.assertEqual(msgs, [])

    def test_delete_t3_queued_already_running_returns_409_and_non_queued_rejected(self):
        queued_ready = threading.Event()
        release_send = threading.Event()

        class FakeT3RaceAdapter:
            def send(self, text, fresh=False, attachments=None, on_t3_state=None):
                if text == "race":
                    if on_t3_state:
                        on_t3_state(
                            {
                                "thread_id": "thr-99",
                                "run_id": "run-q9",
                                "queued_run_id": "run-q9",
                                "active_run_id": "run-a",
                                "queued": True,
                            }
                        )
                    queued_ready.set()
                    release_send.wait(timeout=5.0)
                return "done"

            def cancel_queued_run(self, *, thread_id, queued_run_id):
                raise RuntimeError("Run is no longer queued")

        mgr = chat_mod.ChatManager(
            store=self.store,
            claude_adapter=FakeT3RaceAdapter(),
            gemini_adapter=FakeT3RaceAdapter(),
            engine_fn=lambda: "claude",
            uploads_dir=self.uploads_dir,
        )

        # Missing id -> 400; unknown id -> 404
        self.assertEqual(mgr.handle_delete_queued({})[0], 400)
        self.assertEqual(mgr.handle_delete_queued({"id": "missing"})[0], 404)

        # Already completed message -> 409
        c_done, r_done = mgr.handle_send({"text": "completed"})
        self.assertEqual(c_done, 202)
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        c_rej, _ = mgr.delete_queued(r_done["user_message"]["id"])
        self.assertEqual(c_rej, 409)

        # T3 race (no longer queued) -> 409
        c_race, r_race = mgr.handle_send({"text": "race"})
        self.assertEqual(c_race, 202)
        self.assertTrue(queued_ready.wait(timeout=3.0))
        c_409, d_409 = mgr.delete_queued(r_race["user_message"]["id"])
        self.assertEqual(c_409, 409)
        self.assertIn("already started running", d_409["error"].lower())

        release_send.set()
        self.assertTrue(mgr.wait_idle(timeout=3.0))


class _FakeEventStreamT3Client:
    """Thread-safe fake T3Client supporting both `call_tool` and SEP-3415 `stream_events`."""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.calls: list[tuple[str, dict]] = []
        self.stream_subscriptions: list[tuple[str, dict, str | None]] = []
        self.stream_connected = threading.Event()
        self._event_queues: dict[str, queue.Queue[tuple[str, dict] | None]] = {}
        self._tool_handler = None

    def _queue_for(self, event_name: str) -> queue.Queue[tuple[str, dict] | None]:
        with self.lock:
            q = self._event_queues.get(event_name)
            if q is None:
                q = queue.Queue()
                self._event_queues[event_name] = q
            return q

    def set_tool_handler(self, fn):
        self._tool_handler = fn

    def call_tool(self, name, arguments=None):
        args = dict(arguments or {})
        with self.lock:
            self.calls.append((name, args))
        if self._tool_handler is not None:
            return self._tool_handler(name, args)
        return {}

    def push_event(self, method: str, params: dict, *, event_name: str | None = None) -> None:
        target = event_name
        if target is None:
            data = params.get("data") if isinstance(params, dict) else None
            ev_type = data.get("type") if isinstance(data, dict) else None
            target = ev_type if isinstance(ev_type, str) and ev_type else "thread.run_settled"
        self._queue_for(target).put((method, params))

    def push_run_settled(self, thread_id: str, run_id: str, outcome: str = "completed", cursor: str | None = None) -> None:
        params: dict = {
            "data": {
                "type": "thread.run_settled",
                "threadId": thread_id,
                "runId": run_id,
                "outcome": outcome,
            }
        }
        if cursor is not None:
            params["cursor"] = cursor
        self._queue_for("thread.run_settled").put(("notifications/events/event", params))

    def stream_events(self, event_name, arguments, *, cursor=None, stop_event=None, timeout=90.0, on_open=None):
        ev_q = self._queue_for(event_name)
        with self.lock:
            self.stream_subscriptions.append((event_name, dict(arguments), cursor))
        closed = threading.Event()

        class _CloseHandle:
            def close(self_inner):
                closed.set()
                ev_q.put(None)

        if on_open is not None:
            on_open(_CloseHandle())
        if event_name == "thread.run_settled":
            self.stream_connected.set()
        yield "notifications/events/active", {"cursor": cursor or "cur-init-1"}
        while not closed.is_set() and (stop_event is None or not stop_event.is_set()):
            try:
                item = ev_q.get(timeout=0.05)
            except queue.Empty:
                continue
            if item is None:
                break
            yield item


class T3RunChainAndUnsolicitedDeliveryTests(unittest.TestCase):
    """Tests for T3 continuation chains, event-driven unsolicited delivery, races, and dedup."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.hist_path = os.path.join(self.tmp.name, "chat-history.jsonl")
        self.delivery_path = os.path.join(self.tmp.name, "chat-t3-delivery.json")
        self.claude_thread_file = os.path.join(self.tmp.name, "claude-t3-thread.json")
        self.gemini_thread_file = os.path.join(self.tmp.name, "gemini-t3-thread.json")
        self.last_channel_file = os.path.join(self.tmp.name, "last-channel.json")

    def _write_thread_file(self, path: str, thread_id: str) -> None:
        with open(path, "w", encoding="utf-8") as f:
            json.dump({"thread_id": thread_id, "project_id": "proj-1"}, f)

    def _wait_for(self, predicate, timeout: float = 3.0) -> bool:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if predicate():
                return True
            time.sleep(0.01)
        return bool(predicate())

    def test_continuation_run_chain_keeps_working_state_and_delivers_full_chain(self):
        """Reproduces run 26 (user_message + DeX output) -> run 27 (no user_message, actual reply)."""
        for engine, adapter_cls, tf_attr in (
            ("claude", chat_mod.T3ClaudeAdapter, "claude_thread_file"),
            ("gemini", chat_mod.T3GeminiAdapter, "gemini_thread_file"),
        ):
            with self.subTest(engine=engine), tempfile.TemporaryDirectory() as sub_tmp:
                tid = f"mcp:{engine}-chain-thread"
                tf = os.path.join(sub_tmp, f"{engine}-thread.json")
                self._write_thread_file(tf, tid)
                hist = os.path.join(sub_tmp, "chat-history.jsonl")
                delivery = os.path.join(sub_tmp, "chat-t3-delivery.json")
                last_ch = os.path.join(sub_tmp, "last-channel.json")

                client = _FakeEventStreamT3Client()
                run27_started = threading.Event()
                release_run27 = threading.Event()
                run27_active = [False]
                run27_done = [False]

                run26_id = f"run:thread:{tid}:ordinal:26"
                run27_id = f"run:thread:{tid}:ordinal:27"

                def handler(name, args):
                    if name == "t3_thread_read" and args.get("limit") == 1:
                        if run27_done[0]:
                            return {
                                "thread": {"status": "completed", "latestRunId": run27_id, "activeRunId": None},
                                "recentRuns": [
                                    {"runId": run27_id, "ordinal": 27, "status": "completed"},
                                    {"runId": run26_id, "ordinal": 26, "status": "completed"},
                                ],
                                "items": [{"position": 270}],
                            }
                        if run27_active[0]:
                            return {
                                "thread": {"status": "running", "latestRunId": run27_id, "activeRunId": run27_id},
                                "recentRuns": [
                                    {"runId": run27_id, "ordinal": 27, "status": "running"},
                                    {"runId": run26_id, "ordinal": 26, "status": "completed"},
                                ],
                                "items": [{"position": 266}],
                            }
                        return {
                            "thread": {"status": "completed", "latestRunId": f"run:thread:{tid}:ordinal:25"},
                            "items": [{"position": 264}],
                        }

                    if name == "t3_thread_send":
                        return {"threadId": tid, "runId": run26_id}

                    if name == "t3_thread_wait":
                        rid = args.get("runId")
                        if rid == run26_id:
                            # Run 26 finishes; run 27 kicks off right after (simulating 0.15s later).
                            def _start_run27():
                                time.sleep(0.03)
                                run27_active[0] = True
                                client.push_run_settled(tid, run26_id, "completed", cursor="c-26")
                            threading.Thread(target=_start_run27, daemon=True).start()
                            return {"status": "completed", "run": {"runId": run26_id, "status": "completed"}}
                        if rid == run27_id:
                            run27_started.set()
                            release_run27.wait(timeout=3.0)
                            run27_done[0] = True
                            client.push_run_settled(tid, run27_id, "completed", cursor="c-27")
                            return {"status": "completed", "run": {"runId": run27_id, "status": "completed"}}

                    if name == "t3_thread_read" and args.get("view") == "messages":
                        after = args.get("afterPosition")
                        items = [
                            {
                                "position": 265,
                                "itemId": "ti-u26",
                                "messageId": "msg-u26",
                                "runId": run26_id,
                                "type": "user_message",
                                "text": "wdyt any this remote UI?",
                            },
                            {
                                "position": 266,
                                "itemId": "ti-a26",
                                "messageId": "msg-a26",
                                "runId": run26_id,
                                "type": "assistant_message",
                                "text": "The DeX update is out as v2.6.0 (41).",
                            },
                        ]
                        if run27_done[0]:
                            items.append(
                                {
                                    "position": 270,
                                    "itemId": "ti-a27",
                                    "messageId": "msg-a27",
                                    "runId": run27_id,
                                    "type": "assistant_message",
                                    "text": "It's a strong screen. Add bottom padding to Stop playback.",
                                }
                            )
                        filtered = [it for it in items if after is None or it["position"] > after]
                        recent = [{"runId": run26_id, "ordinal": 26, "status": "completed"}]
                        if run27_active[0]:
                            recent.insert(
                                0,
                                {
                                    "runId": run27_id,
                                    "ordinal": 27,
                                    "status": "completed" if run27_done[0] else "running",
                                },
                            )
                        return {
                            "thread": {
                                "status": "completed" if not (run27_active[0] and not run27_done[0]) else "running",
                                "latestRunId": run27_id if run27_active[0] else run26_id,
                                "activeRunId": run27_id if (run27_active[0] and not run27_done[0]) else None,
                            },
                            "recentRuns": recent,
                            "items": filtered,
                            "hasMore": False,
                            "nextPosition": filtered[-1]["position"] if filtered else after,
                        }
                    return {}

                client.set_tool_handler(handler)
                adapter = adapter_cls(
                    client=client,
                    thread_file=tf,
                    poll_wait_ms=50,
                    retry_delay=0.01,
                    continuation_grace_s=0.15,
                )
                notify = FakeNotify()
                mgr = chat_mod.ChatManager(
                    store=chat_mod.ChatHistoryStore(hist),
                    engine_fn=lambda e=engine: e,
                    claude_adapter=adapter if engine == "claude" else FakeAdapter(),
                    gemini_adapter=adapter if engine == "gemini" else FakeAdapter(),
                    notify=notify,
                    last_channel_file=last_ch,
                    delivery_state_file=delivery,
                    watch_t3_events=True,
                )
                self.addCleanup(mgr.stop)
                self.assertTrue(client.stream_connected.wait(timeout=2.0))

                code, sent = mgr.handle_send({"text": "wdyt any this remote UI?", "client_id": f"cid-{engine}"})
                self.assertEqual(code, 202)
                user_msg_id = sent["user_message"]["id"]

                # Wait until continuation run 27 is actively running: chat must STILL be in working state,
                # AND run 26's finalized message should already be visible live as its own bubble!
                self.assertTrue(run27_started.wait(timeout=3.0))
                _, mid = mgr.handle_get_messages({})
                self.assertTrue(mid["running"], "Message must stay in working state until continuation settles")
                self.assertEqual([m["role"] for m in mid["messages"]], ["user", "assistant"])
                self.assertEqual(mid["messages"][1]["text"], "The DeX update is out as v2.6.0 (41).")

                # Now let run 27 finish and settle.
                release_run27.set()
                self.assertTrue(mgr.wait_idle(timeout=3.0))
                # Give watcher a moment to verify no duplicate standalone message is emitted.
                time.sleep(0.08)

                _, final = mgr.handle_get_messages({})
                self.assertFalse(final["running"])
                asst_msgs = [m for m in final["messages"] if m["role"] == "assistant"]
                self.assertEqual(len(asst_msgs), 2, f"Expected 2 separate assistant bubbles, got: {asst_msgs}")
                self.assertEqual(asst_msgs[0].get("reply_to"), user_msg_id)
                self.assertEqual(asst_msgs[1].get("reply_to"), user_msg_id)
                self.assertEqual(asst_msgs[0]["text"], "The DeX update is out as v2.6.0 (41).")
                self.assertEqual(
                    asst_msgs[1]["text"],
                    "It's a strong screen. Add bottom padding to Stop playback.",
                )
                # Both messageIds persisted in delivery store to prevent duplicate delivery.
                self.assertTrue(mgr.delivery_store.has_message(tid, "msg-a26"))
                self.assertTrue(mgr.delivery_store.has_message(tid, "msg-a27"))
                self.assertEqual(mgr.delivery_store.last_position(tid), 270)

    def test_continuation_stops_when_next_run_has_user_message(self):
        """A subsequent run that HAS a user_message must NOT be consumed as a continuation."""
        tid = "mcp:claude-stop-chain"
        self._write_thread_file(self.claude_thread_file, tid)
        client = _FakeEventStreamT3Client()

        def handler(name, args):
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {
                    "thread": {"status": "completed", "latestRunId": "run:thread:x:ordinal:10"},
                    "items": [{"position": 10}],
                }
            if name == "t3_thread_send":
                return {"threadId": tid, "runId": "run:thread:x:ordinal:11"}
            if name == "t3_thread_wait":
                return {"status": "completed", "run": {"runId": "run:thread:x:ordinal:11", "status": "completed"}}
            if name == "t3_thread_read" and args.get("view") == "messages":
                after = args.get("afterPosition")
                items = [
                    {"position": 11, "runId": "run:thread:x:ordinal:11", "type": "user_message", "text": "first"},
                    {
                        "position": 12,
                        "messageId": "m-11",
                        "runId": "run:thread:x:ordinal:11",
                        "type": "assistant_message",
                        "text": "First reply",
                    },
                    {"position": 13, "runId": "run:thread:x:ordinal:12", "type": "user_message", "text": "other user"},
                    {
                        "position": 14,
                        "messageId": "m-12",
                        "runId": "run:thread:x:ordinal:12",
                        "type": "assistant_message",
                        "text": "Other user reply",
                    },
                ]
                filtered = [it for it in items if after is None or it["position"] > after]
                return {
                    "thread": {"status": "completed", "latestRunId": "run:thread:x:ordinal:12"},
                    "recentRuns": [
                        {"runId": "run:thread:x:ordinal:12", "ordinal": 12, "status": "completed"},
                        {"runId": "run:thread:x:ordinal:11", "ordinal": 11, "status": "completed"},
                    ],
                    "items": filtered,
                    "hasMore": False,
                }
            return {}

        client.set_tool_handler(handler)
        adapter = chat_mod.T3ClaudeAdapter(
            client=client,
            thread_file=self.claude_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.05,
        )
        reply = adapter.send("first")
        self.assertEqual(reply, "First reply")

    def test_unsolicited_run_while_idle_delivers_standalone_sse_and_notify(self):
        """Provider-initiated run while idle pushes final assistant message with SSE + notify and no reply_to."""
        tid = "mcp:claude-idle-thread"
        self._write_thread_file(self.claude_thread_file, tid)
        client = _FakeEventStreamT3Client()

        def handler(name, args):
            if name == "t3_thread_read" and args.get("view") == "messages":
                return {
                    "items": [
                        {
                            "position": 258,
                            "itemId": "ti-25-interim",
                            "messageId": "msg-25-interim",
                            "runId": "run-25",
                            "type": "assistant_message",
                            "text": "Checking build status...",
                        },
                        {
                            "position": 259,
                            "itemId": "ti-25-final",
                            "messageId": "msg-25-final",
                            "runId": "run-25",
                            "type": "assistant_message",
                            "text": "Release v2.6.0 is live: https://github.com/example/releases/v2.6.0",
                        },
                    ],
                    "hasMore": False,
                    "nextPosition": 259,
                }
            return {}

        client.set_tool_handler(handler)
        adapter = chat_mod.T3ClaudeAdapter(
            client=client,
            thread_file=self.claude_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.05,
        )
        notify = FakeNotify()
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "claude",
            claude_adapter=adapter,
            gemini_adapter=FakeAdapter(),
            notify=notify,
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr.stop)
        self.assertTrue(client.stream_connected.wait(timeout=2.0))

        q = mgr.subscribe()
        self.addCleanup(mgr.unsubscribe, q)

        # Non-completed outcomes (cancelled/interrupted/failed) must be ignored.
        client.push_run_settled(tid, "run-24", "cancelled", cursor="c-24")
        # Completed unsolicited run while idle.
        client.push_run_settled(tid, "run-25", "completed", cursor="c-25")

        self.assertTrue(
            self._wait_for(lambda: len(mgr.store.get_messages()[0]) == 2),
            "Unsolicited messages should be delivered as separate bubbles via events/stream",
        )
        self.assertTrue(mgr.wait_idle(timeout=2.0))

        msgs, _ = mgr.store.get_messages()
        self.assertEqual(len(msgs), 2)
        for m in msgs:
            self.assertEqual(m["role"], "assistant")
            self.assertEqual(m["engine"], "claude")
            self.assertEqual(m["status"], "done")
            self.assertIsNone(m["error"])
            self.assertNotIn("reply_to", m)
        self.assertEqual(msgs[0]["text"], "Checking build status...")
        self.assertEqual(msgs[1]["text"], "Release v2.6.0 is live: https://github.com/example/releases/v2.6.0")

        # SSE emitted matching message events in chronological order.
        ev1_name, ev1_payload = q.get(timeout=2.0)
        ev2_name, ev2_payload = q.get(timeout=2.0)
        self.assertEqual(ev1_name, "message")
        self.assertEqual(ev1_payload["message"]["id"], msgs[0]["id"])
        self.assertEqual(ev2_name, "message")
        self.assertEqual(ev2_payload["message"]["id"], msgs[1]["id"])
        self.assertNotIn("reply_to", ev2_payload["message"])
        self.assertEqual(ev2_payload["engine"], "claude")

        # Notification router / FCM called once for the batch with the final reply (no spam).
        self.assertTrue(notify.event.wait(timeout=2.0))
        self.assertEqual(len(notify.calls), 1)
        cat, title, body, kw = notify.calls[-1]
        self.assertEqual(cat, "chat")
        self.assertEqual(title, "Claude")
        self.assertIn("Release v2.6.0 is live", body)
        self.assertEqual(kw.get("link"), "pccontrol://chat")

    def test_unsolicited_run_racing_queued_user_send(self):
        """Background run settles while a user's queued run is active: both delivered properly, no mis-attachment."""
        tid = "mcp:claude-race-queued"
        self._write_thread_file(self.claude_thread_file, tid)
        client = _FakeEventStreamT3Client()

        user_wait_entered = threading.Event()
        release_user_run = threading.Event()
        user_run_done = [False]

        def handler(name, args):
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {
                    "thread": {"status": "running", "latestRunId": "run-bg", "activeRunId": "run-bg"},
                    "items": [{"position": 100}],
                }
            if name == "t3_thread_send":
                return {
                    "threadId": tid,
                    "queuedRunId": "run-user",
                    "status": "queued",
                    "activeRunId": "run-bg",
                }
            if name == "t3_thread_wait":
                user_wait_entered.set()
                release_user_run.wait(timeout=3.0)
                user_run_done[0] = True
                return {"status": "completed", "run": {"runId": "run-user", "status": "completed"}}
            if name == "t3_thread_read" and args.get("view") == "messages":
                items = [
                    {
                        "position": 101,
                        "itemId": "ti-bg",
                        "messageId": "msg-bg",
                        "runId": "run-bg",
                        "type": "assistant_message",
                        "text": "Background build v2.6.0 passed!",
                    }
                ]
                if user_run_done[0]:
                    items.extend(
                        [
                            {
                                "position": 102,
                                "itemId": "ti-u",
                                "messageId": "msg-u",
                                "runId": "run-user",
                                "type": "user_message",
                                "text": "check disk space",
                            },
                            {
                                "position": 103,
                                "itemId": "ti-a",
                                "messageId": "msg-user-reply",
                                "runId": "run-user",
                                "type": "assistant_message",
                                "text": "Disk has 42% free.",
                            },
                        ]
                    )
                return {"items": items, "hasMore": False, "nextPosition": items[-1]["position"]}
            return {}

        client.set_tool_handler(handler)
        adapter = chat_mod.T3ClaudeAdapter(
            client=client,
            thread_file=self.claude_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.05,
        )
        notify = FakeNotify()
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "claude",
            claude_adapter=adapter,
            gemini_adapter=FakeAdapter(),
            notify=notify,
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr.stop)
        self.assertTrue(client.stream_connected.wait(timeout=2.0))

        code, sent = mgr.handle_send({"text": "check disk space", "client_id": "race-u1"})
        self.assertEqual(code, 202)
        user_id = sent["user_message"]["id"]
        self.assertTrue(user_wait_entered.wait(timeout=2.0))

        # Background run settles BEFORE user's queued run finishes!
        client.push_run_settled(tid, "run-bg", "completed", cursor="c-bg")
        self.assertTrue(
            self._wait_for(
                lambda: any(
                    m.get("role") == "assistant" and "Background build" in m.get("text", "")
                    for m in mgr.store.get_messages()[0]
                )
            ),
            "Background run should be delivered immediately as standalone while user run is still running",
        )
        # User turn is still running!
        self.assertTrue(mgr.is_running())

        # Now user run finishes.
        release_user_run.set()
        client.push_run_settled(tid, "run-user", "completed", cursor="c-user")
        self.assertTrue(mgr.wait_idle(timeout=3.0))
        time.sleep(0.06)

        msgs, _ = mgr.store.get_messages()
        asst = [m for m in msgs if m["role"] == "assistant"]
        self.assertEqual(len(asst), 2, msgs)
        # First assistant message is standalone background run (no reply_to).
        self.assertEqual(asst[0]["text"], "Background build v2.6.0 passed!")
        self.assertNotIn("reply_to", asst[0])
        # Second assistant message is paired reply to user message.
        self.assertEqual(asst[1]["text"], "Disk has 42% free.")
        self.assertEqual(asst[1]["reply_to"], user_id)

    def test_unsolicited_run_racing_send_without_returned_run_id(self):
        """If send returns no runId and first observed run has no user_message while next run has it, split cleanly."""
        tid = "mcp:claude-race-norunid"
        self._write_thread_file(self.claude_thread_file, tid)
        client = _FakeEventStreamT3Client()

        def handler(name, args):
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {
                    "thread": {"status": "completed", "latestRunId": "run:thread:r:ordinal:10"},
                    "items": [{"position": 10}],
                }
            if name == "t3_thread_send":
                # Simulate endpoint returning no runId.
                return {"ok": True}
            if name == "t3_thread_wait":
                rid = args.get("runId")
                if not rid:
                    return {
                        "status": "completed",
                        "run": {"runId": "run:thread:r:ordinal:11", "status": "completed"},
                        "recentRuns": [
                            {"runId": "run:thread:r:ordinal:12", "ordinal": 12, "status": "running"},
                            {"runId": "run:thread:r:ordinal:11", "ordinal": 11, "status": "completed"},
                        ],
                    }
                return {"status": "completed", "run": {"runId": rid, "status": "completed"}}
            if name == "t3_thread_read" and args.get("view") == "messages":
                return {
                    "thread": {"status": "completed", "latestRunId": "run:thread:r:ordinal:12"},
                    "recentRuns": [
                        {"runId": "run:thread:r:ordinal:12", "ordinal": 12, "status": "completed"},
                        {"runId": "run:thread:r:ordinal:11", "ordinal": 11, "status": "completed"},
                    ],
                    "items": [
                        {
                            "position": 11,
                            "messageId": "msg-bg-11",
                            "runId": "run:thread:r:ordinal:11",
                            "type": "assistant_message",
                            "text": "Unsolicited background alert!",
                        },
                        {
                            "position": 12,
                            "messageId": "msg-u-12",
                            "runId": "run:thread:r:ordinal:12",
                            "type": "user_message",
                            "text": "my question",
                        },
                        {
                            "position": 13,
                            "messageId": "msg-a-12",
                            "runId": "run:thread:r:ordinal:12",
                            "type": "assistant_message",
                            "text": "Direct answer to user",
                        },
                    ],
                    "hasMore": False,
                    "nextPosition": 13,
                }
            return {}

        client.set_tool_handler(handler)
        adapter = chat_mod.T3ClaudeAdapter(
            client=client,
            thread_file=self.claude_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.05,
        )
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "claude",
            claude_adapter=adapter,
            gemini_adapter=FakeAdapter(),
            notify=FakeNotify(),
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr.stop)
        self.assertTrue(client.stream_connected.wait(timeout=2.0))

        code, sent = mgr.handle_send({"text": "my question", "client_id": "race-norunid"})
        self.assertEqual(code, 202)
        user_id = sent["user_message"]["id"]
        self.assertTrue(mgr.wait_idle(timeout=3.0))

        msgs, _ = mgr.store.get_messages()
        asst = [m for m in msgs if m["role"] == "assistant"]
        self.assertEqual(len(asst), 2, msgs)
        standalone = [m for m in asst if "reply_to" not in m]
        paired = [m for m in asst if m.get("reply_to") == user_id]
        self.assertEqual(len(standalone), 1)
        self.assertEqual(standalone[0]["text"], "Unsolicited background alert!")
        self.assertEqual(len(paired), 1)
        self.assertEqual(paired[0]["text"], "Direct answer to user")

    def test_deduplication_by_t3_message_id_including_across_restart(self):
        """Duplicate events, duplicate messageIds, and replays after pc-api restart never double-deliver."""
        tid = "mcp:claude-dedup-thread"
        self._write_thread_file(self.claude_thread_file, tid)

        def make_handler(run_map):
            def handler(name, args):
                if name == "t3_thread_read" and args.get("view") == "messages":
                    items = []
                    for rid, (pos, mid, text) in run_map.items():
                        items.append(
                            {
                                "position": pos,
                                "itemId": f"ti-{mid}",
                                "messageId": mid,
                                "runId": rid,
                                "type": "assistant_message",
                                "text": text,
                            }
                        )
                    return {"items": items, "hasMore": False, "nextPosition": max(it["position"] for it in items)}
                return {}
            return handler

        run_map = {
            "run-30": (300, "msg-30", "First build ready"),
            "run-30-alias": (301, "msg-30", "First build ready"),
            "run-31": (310, "msg-31", "Second build ready"),
        }

        # Instance 1: deliver run-30, then replay run-30 and run-30-alias (same messageId).
        client1 = _FakeEventStreamT3Client()
        client1.set_tool_handler(make_handler(run_map))
        adapter1 = chat_mod.T3ClaudeAdapter(
            client=client1,
            thread_file=self.claude_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
        )
        notify1 = FakeNotify()
        mgr1 = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "claude",
            claude_adapter=adapter1,
            gemini_adapter=FakeAdapter(),
            notify=notify1,
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.assertTrue(client1.stream_connected.wait(timeout=2.0))

        client1.push_run_settled(tid, "run-30", "completed", cursor="cur-30")
        self.assertTrue(self._wait_for(lambda: len(mgr1.store.get_messages()[0]) == 1))
        # Replay exact same run AND a different run sharing the same T3 messageId.
        client1.push_run_settled(tid, "run-30", "completed", cursor="cur-30")
        client1.push_run_settled(tid, "run-30-alias", "completed", cursor="cur-30b")
        self.assertTrue(
            self._wait_for(lambda: mgr1.delivery_store.get_stream_cursor([tid]) == "cur-30b")
        )
        self.assertTrue(mgr1.wait_idle(timeout=2.0))
        self.assertEqual(len(mgr1.store.get_messages()[0]), 1)
        self.assertEqual(len(notify1.calls), 1)
        mgr1.stop()

        # Instance 2 (simulated pc-api restart using same history & delivery state files):
        client2 = _FakeEventStreamT3Client()
        client2.set_tool_handler(make_handler(run_map))
        adapter2 = chat_mod.T3ClaudeAdapter(
            client=client2,
            thread_file=self.claude_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
        )
        notify2 = FakeNotify()
        mgr2 = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "claude",
            claude_adapter=adapter2,
            gemini_adapter=FakeAdapter(),
            notify=notify2,
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr2.stop)
        self.assertTrue(client2.stream_connected.wait(timeout=2.0))
        # Stream should resume with persisted cursor from instance 1.
        settled_subs = [s for s in client2.stream_subscriptions if s[0] == "thread.run_settled"]
        self.assertTrue(settled_subs)
        self.assertEqual(settled_subs[0][2], "cur-30b")

        # Replaying run-30 or same messageId after restart must NOT duplicate!
        client2.push_run_settled(tid, "run-30", "completed", cursor="cur-30")
        client2.push_run_settled(tid, "run-30-alias", "completed", cursor="cur-30b")
        # New run-31 with new messageId MUST be delivered!
        client2.push_run_settled(tid, "run-31", "completed", cursor="cur-31")

        self.assertTrue(self._wait_for(lambda: len(mgr2.store.get_messages()[0]) == 2))
        self.assertTrue(mgr2.wait_idle(timeout=2.0))
        msgs, _ = mgr2.store.get_messages()
        self.assertEqual([m["text"] for m in msgs], ["First build ready", "Second build ready"])
        self.assertEqual(len(notify2.calls), 1)

    def test_unsolicited_runs_deliver_with_channel_and_fcm_gating(self):
        """As sole T3 owner, pc-api delivers unsolicited runs (e.g. direct T3 web UI) with last-channel routing."""
        tid = "mcp:gemini-shared-thread"
        self._write_thread_file(self.gemini_thread_file, tid)
        client = _FakeEventStreamT3Client()

        run_items = {
            "run-webui": [
                {"position": 50, "runId": "run-webui", "type": "user_message", "text": "direct web ui msg"},
                {
                    "position": 51,
                    "messageId": "msg-webui",
                    "runId": "run-webui",
                    "type": "assistant_message",
                    "text": "Direct T3 web UI reply",
                },
            ],
            "run-prov-legacy": [
                {
                    "position": 52,
                    "messageId": "msg-prov-legacy",
                    "runId": "run-prov-legacy",
                    "type": "assistant_message",
                    "text": "Provider run with stale last-channel file",
                },
            ],
            "run-prov-app": [
                {
                    "position": 53,
                    "messageId": "msg-prov-app",
                    "runId": "run-prov-app",
                    "type": "assistant_message",
                    "text": "Provider run while App active",
                },
            ],
        }
        all_items = [it for lst in run_items.values() for it in lst]

        def handler(name, args):
            if name == "t3_thread_read" and args.get("view") == "messages":
                return {"items": all_items, "hasMore": False, "nextPosition": 53}
            return {}

        client.set_tool_handler(handler)
        gem_adapter = chat_mod.T3GeminiAdapter(
            client=client,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
        )
        notify = FakeNotify()
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "gemini",
            gemini_adapter=gem_adapter,
            claude_adapter=FakeAdapter(),
            notify=notify,
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr.stop)
        self.assertTrue(client.stream_connected.wait(timeout=2.0))

        # 1. last-channel = app, direct T3 web UI run -> user prompt mirrored, then reply delivered
        # with channel='app' + FCM push!
        with open(self.last_channel_file, "w", encoding="utf-8") as f:
            json.dump({"channel": "app", "ts": 100.0}, f)
        client.push_run_settled(tid, "run-webui", "completed")
        self.assertTrue(self._wait_for(lambda: len(mgr.store.get_messages()[0]) == 2))
        self.assertTrue(mgr.wait_idle(timeout=2.0))
        msgs, _ = mgr.store.get_messages()
        self.assertEqual([(m["role"], m["text"]) for m in msgs], [
            ("user", "direct web ui msg"),
            ("assistant", "Direct T3 web UI reply"),
        ])
        self.assertEqual(len(notify.calls), 1)

        # 2. Stale legacy last-channel = telegram gracefully falls back to channel='app' + FCM push!
        with open(self.last_channel_file, "w", encoding="utf-8") as f:
            json.dump({"channel": "telegram", "ts": 101.0}, f)
        client.push_run_settled(tid, "run-prov-legacy", "completed")
        self.assertTrue(self._wait_for(lambda: len(mgr.store.get_messages()[0]) == 3))
        self.assertTrue(mgr.wait_idle(timeout=2.0))
        msgs, _ = mgr.store.get_messages()
        self.assertEqual(msgs[2]["channel"], "app")
        self.assertEqual(len(notify.calls), 2)

        # 3. last-channel = app, provider-initiated run -> delivered with channel='app' + FCM push!
        with open(self.last_channel_file, "w", encoding="utf-8") as f:
            json.dump({"channel": "app", "ts": 102.0}, f)
        client.push_run_settled(tid, "run-prov-app", "completed")
        self.assertTrue(self._wait_for(lambda: len(mgr.store.get_messages()[0]) == 4))
        self.assertTrue(mgr.wait_idle(timeout=2.0))
        msgs, _ = mgr.store.get_messages()
        self.assertEqual(msgs[3]["engine"], "gemini")
        self.assertEqual(msgs[3]["text"], "Provider run while App active")
        self.assertEqual(msgs[3]["channel"], "app")
        self.assertNotIn("reply_to", msgs[3])
        self.assertEqual(len(notify.calls), 3)

    def test_t3_client_stream_events_parses_sse_and_refreshes_401(self):
        """T3Client.stream_events sends SEP-3415 headers, refreshes 401 token, and yields SSE notifications."""
        from http.server import BaseHTTPRequestHandler

        creds_path = os.path.join(self.tmp.name, "creds.json")
        with open(creds_path, "w", encoding="utf-8") as f:
            json.dump({"mcpOAuth": {"t3|local": {"accessToken": "stale-tok"}}}, f)

        seen_requests = []

        class _FakeMcpEventsHandler(BaseHTTPRequestHandler):
            def log_message(self, _fmt, *_args):
                return

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                seen_requests.append(
                    {
                        "auth": self.headers.get("Authorization"),
                        "mcp_method": self.headers.get("mcp-method"),
                        "mcp_version": self.headers.get("mcp-protocol-version"),
                        "mcp_name": self.headers.get("mcp-name"),
                        "body": body,
                    }
                )
                if self.headers.get("Authorization") == "Bearer stale-tok":
                    # Update credentials file before returning 401 so force_reload reads fresh token.
                    with open(creds_path, "w", encoding="utf-8") as cf:
                        json.dump({"mcpOAuth": {"t3|local": {"accessToken": "fresh-tok"}}}, cf)
                    self.send_response(401)
                    self.end_headers()
                    self.wfile.write(b"unauthorized")
                    return

                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                lines = [
                    {
                        "jsonrpc": "2.0",
                        "method": "notifications/events/active",
                        "params": {"cursor": "c-100"},
                    },
                    {
                        "jsonrpc": "2.0",
                        "method": "notifications/events/event",
                        "params": {
                            "cursor": "c-101",
                            "data": {"threadId": "thr-1", "runId": "run-9", "outcome": "completed"},
                        },
                    },
                    {
                        "jsonrpc": "2.0",
                        "method": "notifications/events/terminated",
                        "params": {"cursor": "c-101"},
                    },
                ]
                for obj in lines:
                    self.wfile.write(f"data: {json.dumps(obj)}\n\n".encode("utf-8"))
                    self.wfile.flush()

        srv = ThreadingHTTPServer(("127.0.0.1", 0), _FakeMcpEventsHandler)
        port = srv.server_address[1]
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)

        client = chat_mod.T3Client(mcp_url=f"http://127.0.0.1:{port}/mcp", credentials_file=creds_path)
        events = list(client.stream_events("thread.run_settled", {"threadIds": ["thr-1"]}, cursor="c-99", timeout=5.0))
        self.assertEqual([m for m, _ in events], [
            "notifications/events/active",
            "notifications/events/event",
            "notifications/events/terminated",
        ])
        self.assertEqual(events[1][1]["data"]["runId"], "run-9")
        self.assertEqual(len(seen_requests), 2)
        self.assertEqual(seen_requests[0]["auth"], "Bearer stale-tok")
        self.assertEqual(seen_requests[1]["auth"], "Bearer fresh-tok")
        self.assertEqual(seen_requests[1]["mcp_method"], "events/stream")
        self.assertEqual(seen_requests[1]["mcp_version"], "2026-07-28")
        self.assertEqual(seen_requests[1]["mcp_name"], "thread.run_settled")
        self.assertEqual(seen_requests[1]["body"]["params"]["cursor"], "c-99")


class ChatSteerOrderingSearchAndTraceTests(unittest.TestCase):
    """Tests for steered/queued causal ordering, /chat/search, include_id pagination, and trace persistence."""

    def test_steer_second_of_two_queued_messages_preserves_causal_order_across_reload(self):
        with tempfile.TemporaryDirectory() as tmp:
            hist_path = os.path.join(tmp, "hist.jsonl")
            first_started = threading.Event()
            release_first = threading.Event()
            steered_texts: list[str] = []

            class OrderingAdapter:
                def send(self, text, *, fresh=False, attachments=None, on_step=None):
                    if text == "U1 active":
                        first_started.set()
                        if on_step is not None:
                            on_step("Thinking about U1", "reasoning", step_id="r1")
                            on_step("running `ls -la`", "tool", step_id="t1")
                        release_first.wait(timeout=3.0)
                        return "A1 reply for U1 + U3"
                    return f"A2 reply for {text}"

                def steer(self, text, *, attachments=None, thread_id=None):
                    steered_texts.append(text)
                    return {"ok": True}

            t = [1000.0]

            def tick():
                t[0] += 1.0
                return t[0]

            store = chat_mod.ChatHistoryStore(hist_path)
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                gemini_adapter=OrderingAdapter(),
                clock=tick,
                last_channel_file=os.path.join(tmp, "last-channel.json"),
            )
            try:
                mgr.handle_send({"text": "U1 active"})
                self.assertTrue(first_started.wait(timeout=3.0))

                _, r2 = mgr.handle_send({"text": "U2 stays queued"})
                _, r3 = mgr.handle_send({"text": "U3 gets steered"})
                u2_id = r2["user_message"]["id"]
                u3_id = r3["user_message"]["id"]
                self.assertTrue(r2["user_message"]["queued"])
                self.assertTrue(r3["user_message"]["queued"])

                # Steer U3 while U2 remains queued behind the active turn.
                cs, rs = mgr.handle_steer({"message_id": u3_id})
                self.assertEqual(cs, 200)
                self.assertTrue(rs["steered"])
                self.assertEqual(steered_texts, ["U3 gets steered"])

                # Release U1 -> A1 finishes, then U2 dequeues and produces A2.
                release_first.set()
                self.assertTrue(mgr.wait_idle(timeout=3.0))

                _, final = mgr.handle_get_messages({})
                self.assertEqual(
                    [(m["role"], m["text"]) for m in final["messages"]],
                    [
                        ("user", "U1 active"),
                        ("user", "U3 gets steered"),
                        ("assistant", "A1 reply for U1 + U3"),
                        ("user", "U2 stays queued"),
                        ("assistant", "A2 reply for U2 stays queued"),
                    ],
                )
                # Timestamps are strictly increasing in causal order.
                timestamps = [m["created_at"] for m in final["messages"]]
                self.assertEqual(timestamps, sorted(timestamps))
                self.assertEqual(len(set(timestamps)), len(timestamps))
                self.assertTrue(final["messages"][1]["steered"])
                self.assertFalse(final["messages"][3]["queued"])
                self.assertEqual(final["messages"][3]["id"], u2_id)

                # Persisted progress trace on A1 includes kind, tool_count, reasoning_count.
                prog = final["messages"][2]["progress"]
                self.assertEqual(prog["tool_count"], 1)
                self.assertEqual(prog["reasoning_count"], 1)
                self.assertEqual([s["kind"] for s in prog["steps"]], ["reasoning", "tool"])

                # Reload from disk and verify exact same order and trace survive restart.
                reloaded = chat_mod.ChatHistoryStore(hist_path)
                reloaded_msgs, _ = reloaded.get_messages(limit=50)
                self.assertEqual(
                    [(m["role"], m["text"]) for m in reloaded_msgs],
                    [
                        ("user", "U1 active"),
                        ("user", "U3 gets steered"),
                        ("assistant", "A1 reply for U1 + U3"),
                        ("user", "U2 stays queued"),
                        ("assistant", "A2 reply for U2 stays queued"),
                    ],
                )
                self.assertNotIn("_repositioned", reloaded_msgs[1])
                self.assertNotIn("_repositioned", reloaded_msgs[3])
            finally:
                mgr.stop()

    def test_steer_after_unsolicited_assistant_message_places_steered_after_unsolicited(self):
        with tempfile.TemporaryDirectory() as tmp:
            first_started = threading.Event()
            release_first = threading.Event()

            class SlowAdapter:
                def send(self, text, *, fresh=False, attachments=None):
                    first_started.set()
                    release_first.wait(timeout=3.0)
                    return "A1 final"

                def steer(self, text, *, attachments=None, thread_id=None):
                    return {"ok": True}

            t = [2000.0]

            def tick():
                t[0] += 1.0
                return t[0]

            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                gemini_adapter=SlowAdapter(),
                clock=tick,
                last_channel_file=os.path.join(tmp, "last-channel.json"),
            )
            try:
                mgr.handle_send({"text": "U1"})
                self.assertTrue(first_started.wait(timeout=3.0))
                _, r2 = mgr.handle_send({"text": "U2 queued"})
                u2_id = r2["user_message"]["id"]

                # An unsolicited assistant message arrives while U2 is still queued.
                mgr.handle_push({"text": "A_unsol update", "engine": "gemini"})

                # Now user steers U2 -> U2 must land AFTER A_unsol, not before it.
                cs, rs = mgr.handle_steer({"message_id": u2_id})
                self.assertEqual(cs, 200)
                self.assertTrue(rs["steered"])

                release_first.set()
                self.assertTrue(mgr.wait_idle(timeout=3.0))

                _, final = mgr.handle_get_messages({})
                self.assertEqual(
                    [(m["role"], m["text"]) for m in final["messages"]],
                    [
                        ("user", "U1"),
                        ("assistant", "A_unsol update"),
                        ("user", "U2 queued"),
                        ("assistant", "A1 final"),
                    ],
                )
            finally:
                mgr.stop()

    def test_search_and_include_id_contiguous_history_loading(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "hist.jsonl"))
            for i in range(60):
                store.append(
                    {
                        "id": f"m{i:02d}",
                        "role": "user" if i % 2 == 0 else "assistant",
                        "engine": "claude",
                        "text": f"message {i}" + (" jellyfin syncplay target" if i in (5, 35, 58) else ""),
                        "created_at": 1000.0 + i,
                        "status": "done",
                        "error": None,
                    }
                )
            store.append(
                {
                    "id": "sys-break",
                    "role": "system",
                    "kind": "session_break",
                    "engine": "claude",
                    "text": "New conversation jellyfin",
                    "created_at": 2000.0,
                    "status": "done",
                    "error": None,
                }
            )
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "claude",
                last_channel_file=os.path.join(tmp, "last-channel.json"),
            )
            try:
                # Search ignores system boundaries and returns chronological hits.
                code, res = mgr.handle_search({"q": ["JELLYFIN"]})
                self.assertEqual(code, 200)
                self.assertEqual(res["total"], 3)
                self.assertEqual([m["id"] for m in res["matches"]], ["m05", "m35", "m58"])
                self.assertIn("jellyfin", res["matches"][0]["snippet"].lower())

                # Empty query returns 200 with empty list.
                code_empty, res_empty = mgr.handle_search({"q": ["   "]})
                self.assertEqual(code_empty, 200)
                self.assertEqual(res_empty["matches"], [])

                # Client initially has latest 10 messages (m51..m59 + sys-break).
                _, latest = mgr.handle_get_messages({"limit": ["10"]})
                oldest_id = latest["messages"][0]["id"]
                self.assertEqual(oldest_id, "m51")

                # Jump to m05 via single contiguous include_id fetch.
                code_inc, older = mgr.handle_get_messages(
                    {"before": [oldest_id], "limit": ["10"], "include_id": ["m05"]}
                )
                self.assertEqual(code_inc, 200)
                older_ids = [m["id"] for m in older["messages"]]
                self.assertIn("m05", older_ids)
                self.assertEqual(older_ids[0], "m00")
                self.assertEqual(older_ids[-1], "m50")
                self.assertFalse(older["has_more"])
            finally:
                mgr.stop()

    def test_include_id_reaches_oldest_match_in_one_request(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = chat_mod.ChatHistoryStore(
                os.path.join(tmp, "hist.jsonl"), keep_messages=3000, max_lines=5000, max_bytes=64 * 1024 * 1024
            )
            for i in range(2500):
                store.append_memory(
                    {
                        "id": f"m{i}",
                        "role": "user",
                        "engine": "claude",
                        "text": "needle" if i in (12, 2400) else f"message {i}",
                        "created_at": 1000.0 + i,
                        "status": "done",
                    }
                )
            matches, _ = store.search("needle")
            oldest = matches[0]["id"]
            self.assertEqual(oldest, "m12")

            page, has_more = store.get_messages(before="m2450", limit=200, include_id=oldest)
            self.assertEqual([m["id"] for m in page], [f"m{i}" for i in range(2, 2450)])
            self.assertTrue(has_more)

            # A cursor the server no longer knows, or one older than the target, must not hide it.
            for cursor in ("gone", "m5"):
                page, _ = store.get_messages(before=cursor, limit=200, include_id=oldest)
                self.assertEqual((page[0]["id"], page[-1]["id"]), ("m2", "m2499"))
            # Without a known target the cursor rules are unchanged.
            self.assertEqual(store.get_messages(before="gone", limit=200, include_id="nope"), ([], False))


class ChatLatencyOptimizationTests(unittest.TestCase):
    """Covers Phases 1, 3 & 4 server optimizations: keep-alive, rotation, streaming deltas, replay, delta sync, binary upload & gzip."""

    def test_delta_sync_after_and_compact_progress_steps(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl"))
            for i in range(15):
                store.append(
                    {
                        "id": f"m{i:02d}",
                        "role": "assistant",
                        "engine": "gemini",
                        "text": f"reply {i}",
                        "created_at": 1000.0 + i,
                        "status": "done",
                        "error": None,
                        "progress": {
                            "started": 1000.0 + i,
                            "duration_s": 2,
                            "step_count": 1,
                            "tool_count": 1,
                            "reasoning_count": 0,
                            "steps": [{"t": 1000.0 + i, "text": f"step {i}", "kind": "tool"}],
                        },
                    }
                )
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                last_channel_file=os.path.join(tmp, "lc.json"),
            )
            try:
                # Delta sync: only messages strictly after m12.
                code, delta = mgr.handle_get_messages({"after": ["m12"], "limit": ["50"]})
                self.assertEqual(code, 200)
                self.assertTrue(delta["delta"])
                self.assertTrue(delta["after_found"])
                self.assertEqual([m["id"] for m in delta["messages"]], ["m13", "m14"])

                # Unknown after id falls back to latest window with after_found=False.
                code_miss, miss = mgr.handle_get_messages({"after": ["does-not-exist"], "limit": ["5"]})
                self.assertEqual(code_miss, 200)
                self.assertFalse(miss["after_found"])
                self.assertEqual([m["id"] for m in miss["messages"]], ["m10", "m11", "m12", "m13", "m14"])

                # Compact mode omits progress.steps on older messages (> tail 10) while keeping counts.
                code_c, compact = mgr.handle_get_messages({"limit": ["15"], "compact": ["1"]})
                self.assertEqual(code_c, 200)
                self.assertEqual(len(compact["messages"]), 15)
                self.assertNotIn("steps", compact["messages"][0]["progress"])
                self.assertEqual(compact["messages"][0]["progress"]["step_count"], 1)
                self.assertIn("steps", compact["messages"][-1]["progress"])
            finally:
                mgr.stop()

    def test_sse_ring_buffer_replay_and_gap_detection(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "claude",
                last_channel_file=os.path.join(tmp, "lc.json"),
            )
            try:
                mgr._emit("state", {"running": True, "ts": 1})
                mgr._emit("delta", {"id": "a1", "text": "hel", "running": True, "ts": 2})
                mgr._emit("state", {"running": False, "ts": 3})

                q, replay, gap, seq = mgr.subscribe_with_replay(last_event_id=1)
                try:
                    self.assertFalse(gap)
                    self.assertEqual(seq, 3)
                    # Ephemeral delta is skipped from durable ring; seq 3 state is replayed.
                    self.assertEqual([(e[0], e[1]) for e in replay], [(3, "state")])
                finally:
                    mgr.unsubscribe(q)

                # Restarted server (client last_event_id > current seq) flags replay_gap.
                q2, replay2, gap2, _ = mgr.subscribe_with_replay(last_event_id=999)
                try:
                    self.assertTrue(gap2)
                    self.assertEqual(replay2, [])
                finally:
                    mgr.unsubscribe(q2)
            finally:
                mgr.stop()

    def test_live_streaming_delta_and_final_message_share_same_id(self):
        with tempfile.TemporaryDirectory() as tmp:
            class _FakeDeltaClient:
                def __init__(self):
                    self.wait_calls = 0
                    self.read_calls = 0
                    self.calls = []

                def call_tool(self, name, args=None):
                    args = args or {}
                    self.calls.append((name, args))
                    if name == "t3_thread_read":
                        self.read_calls += 1
                        if args.get("limit") == 1:
                            return {"thread": {"status": "idle", "latestRunId": "run:1"}, "items": [{"position": 10}]}
                        if args.get("view") == "activity":
                            if self.wait_calls == 1:
                                return {
                                    "items": [
                                        {
                                            "position": 11,
                                            "runId": "run:2",
                                            "itemId": "asst-1",
                                            "type": "assistant_message",
                                            "status": "in_progress",
                                            "text": "Hello ",
                                        }
                                    ],
                                    "hasMore": False,
                                }
                            return {
                                "items": [
                                    {
                                        "position": 11,
                                        "runId": "run:2",
                                        "itemId": "asst-1",
                                        "type": "assistant_message",
                                        "status": "completed",
                                        "text": "Hello world!",
                                    }
                                ],
                                "hasMore": False,
                            }
                        return {
                            "thread": {"status": "idle", "latestRunId": "run:2"},
                            "recentRuns": [{"runId": "run:2", "status": "completed"}],
                            "items": [
                                {"position": 10, "runId": "run:2", "type": "user_message", "text": "hi"},
                                {
                                    "position": 11,
                                    "runId": "run:2",
                                    "itemId": "asst-1",
                                    "messageId": "msg-2",
                                    "type": "assistant_message",
                                    "status": "completed",
                                    "text": "Hello world!",
                                },
                            ],
                            "hasMore": False,
                        }
                    if name == "t3_thread_send":
                        return {"runId": "run:2", "status": "running"}
                    if name == "t3_thread_wait":
                        self.wait_calls += 1
                        if self.wait_calls == 1:
                            return {"runId": "run:2", "timedOut": True, "status": "running"}
                        return {"runId": "run:2", "status": "completed"}
                    return {}

            tfile = os.path.join(tmp, "t3-thread.json")
            Path(tfile).write_text(json.dumps({"thread_id": "mcp:t-stream"}), encoding="utf-8")
            client = _FakeDeltaClient()
            adapter = chat_mod.T3GeminiAdapter(
                client=client,
                thread_file=tfile,
                poll_wait_ms=100,
                activity_poll_interval_s=0.0,
                retry_delay=0.0,
            )
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                gemini_adapter=adapter,
                last_channel_file=os.path.join(tmp, "lc.json"),
            )
            sub = mgr.subscribe()
            try:
                code, _ = mgr.handle_send({"text": "hi", "client_id": "c-stream-1"})
                self.assertEqual(code, 202)
                self.assertTrue(mgr.wait_idle(timeout=3.0))

                events = []
                while True:
                    try:
                        events.append(sub.get_nowait())
                    except queue.Empty:
                        break
                deltas = [p for ev, p in events if ev == "delta"]
                final_msgs = [
                    p["message"]
                    for ev, p in events
                    if ev == "message" and p.get("message", {}).get("role") == "assistant"
                ]
                self.assertGreaterEqual(len(deltas), 1)
                self.assertEqual(deltas[0]["text"], "Hello ")
                self.assertEqual(len(final_msgs), 1)
                self.assertEqual(final_msgs[0]["id"], deltas[0]["id"])
                self.assertEqual(final_msgs[0]["text"], "Hello world!")
                self.assertEqual(final_msgs[0]["status"], "done")

                # Second turn should skip the redundant pre-send t3_thread_read(limit=1) because last_position is cached!
                pre_reads_before = sum(1 for n, a in client.calls if n == "t3_thread_read" and a.get("limit") == 1)
                client.wait_calls = 1
                code2, _ = mgr.handle_send({"text": "second", "client_id": "c-stream-2"})
                self.assertEqual(code2, 202)
                self.assertTrue(mgr.wait_idle(timeout=3.0))
                pre_reads_after = sum(1 for n, a in client.calls if n == "t3_thread_read" and a.get("limit") == 1)
                self.assertEqual(pre_reads_before, pre_reads_after)
            finally:
                mgr.unsubscribe(sub)
                mgr.stop()

    def test_handle_new_rotates_t3_thread_and_archives_old(self):
        with tempfile.TemporaryDirectory() as tmp:
            archived_event = threading.Event()
            calls = []

            class _FakeRotateClient:
                def call_tool(self, name, args=None):
                    args = args or {}
                    calls.append((name, args))
                    if name == "t3_thread_launch":
                        return {"threadId": "mcp:new-fresh-thread"}
                    if name == "t3_thread_organize":
                        archived_event.set()
                        return {"ok": True}
                    return {}

            tfile = os.path.join(tmp, "claude-thread.json")
            Path(tfile).write_text(
                json.dumps({"thread_id": "mcp:old-huge-thread", "project_id": "mcp:proj1"}),
                encoding="utf-8",
            )
            adapter = chat_mod.T3ClaudeAdapter(client=_FakeRotateClient(), thread_file=tfile)
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "claude",
                claude_adapter=adapter,
                last_channel_file=os.path.join(tmp, "lc.json"),
            )
            try:
                code, res = mgr.handle_new({})
                self.assertEqual(code, 200)
                self.assertEqual(res.get("thread_id"), "mcp:new-fresh-thread")
                saved = json.loads(Path(tfile).read_text(encoding="utf-8"))
                self.assertEqual(saved["thread_id"], "mcp:new-fresh-thread")
                self.assertTrue(saved.get("needs_bootstrap"))
                self.assertTrue(archived_event.wait(timeout=2.0))
                self.assertTrue(
                    any(
                        n == "t3_thread_organize" and a.get("threadId") == "mcp:old-huge-thread" and a.get("action") == "archive"
                        for n, a in calls
                    )
                )
            finally:
                mgr.stop()

    def test_binary_upload_gzip_json_and_prewarm_http(self):
        import gzip as gzip_mod

        with tempfile.TemporaryDirectory() as tmp:
            orig_chat = pcapi.CHAT
            orig_allowed = pcapi.ALLOWED_LOGINS
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl"))
            for i in range(25):
                store.append(
                    {
                        "id": f"gz{i:02d}",
                        "role": "assistant",
                        "engine": "gemini",
                        "text": "hello world " * 20,
                        "created_at": 1000.0 + i,
                        "status": "done",
                        "error": None,
                    }
                )
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                uploads_dir=os.path.join(tmp, "uploads"),
                last_channel_file=os.path.join(tmp, "lc.json"),
            )
            pcapi.CHAT = mgr
            pcapi.ALLOWED_LOGINS = {"ayush@example.com"}
            srv = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                # 1) gzip compression on GET /pc/api/chat/messages (>1 KB)
                req_gz = urllib.request.Request(
                    f"http://127.0.0.1:{port}/pc/api/chat/messages?limit=25",
                    headers={"Tailscale-User-Login": "ayush@example.com", "Accept-Encoding": "gzip"},
                    method="GET",
                )
                with urllib.request.urlopen(req_gz, timeout=5) as resp:
                    self.assertEqual(resp.headers.get("Content-Encoding"), "gzip")
                    raw_body = gzip_mod.decompress(resp.read())
                    parsed = json.loads(raw_body.decode("utf-8"))
                    self.assertEqual(len(parsed["messages"]), 25)

                # 2) Raw binary upload on POST /pc/api/chat/upload
                png_stub = b"\x89PNG\r\n\x1a\n" + b"\x00" * 64
                req_bin = urllib.request.Request(
                    f"http://127.0.0.1:{port}/pc/api/chat/upload",
                    data=png_stub,
                    headers={
                        "Tailscale-User-Login": "ayush@example.com",
                        "Content-Type": "image/png",
                        "X-Filename": "snap%201.png",
                    },
                    method="POST",
                )
                with urllib.request.urlopen(req_bin, timeout=5) as resp:
                    self.assertEqual(resp.status, 200)
                    up = json.loads(resp.read().decode("utf-8"))
                    self.assertEqual(up["kind"], "image")
                    self.assertEqual(up["size_bytes"], len(png_stub))
                    self.assertTrue(up["name"].endswith(".png"))

                # 3) Prewarm endpoint returns 200 and rate-limits repeat calls
                req_pw1 = urllib.request.Request(
                    f"http://127.0.0.1:{port}/pc/api/chat/prewarm",
                    data=b"{}",
                    headers={"Tailscale-User-Login": "ayush@example.com", "Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(req_pw1, timeout=5) as resp:
                    pw1 = json.loads(resp.read().decode("utf-8"))
                    self.assertTrue(pw1["ok"])
                with urllib.request.urlopen(req_pw1, timeout=5) as resp:
                    pw2 = json.loads(resp.read().decode("utf-8"))
                    self.assertTrue(pw2["cached"])
            finally:
                srv.shutdown()
                srv.server_close()
                mgr.stop()
                pcapi.CHAT = orig_chat
                pcapi.ALLOWED_LOGINS = orig_allowed


class DroppedReplyRegressionTests(unittest.TestCase):
    """Regression tests for dropped-reply races (Run 213 + queued Run 214 162ms gap, multi-queue, restarts)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.hist_path = os.path.join(self.tmp.name, "chat-history.jsonl")
        self.delivery_path = os.path.join(self.tmp.name, "chat-t3-delivery.json")
        self.gemini_thread_file = os.path.join(self.tmp.name, "gemini-t3-thread.json")
        self.claude_thread_file = os.path.join(self.tmp.name, "claude-t3-thread.json")
        self.last_channel_file = os.path.join(self.tmp.name, "last-channel.json")

    def _write_thread_file(self, path: str, tid: str) -> None:
        with open(path, "w", encoding="utf-8") as f:
            json.dump({"thread_id": tid}, f)

    def _wait_for(self, predicate, timeout: float = 3.0) -> bool:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if predicate():
                return True
            time.sleep(0.01)
        return bool(predicate())

    def test_run213_stop_ignored_by_t3_and_queued_run214_162ms_gap_delivers_both_in_order(self):
        """Exact Run 213 + queued Run 214 (162ms gap) reproduction on shared Gemini thread."""
        tid = "mcp:d6ec73f4-c600-4935-b07b-2f9647cf7e22"
        run213 = f"run:thread:{tid}:ordinal:213"
        run214 = f"run:thread:{tid}:ordinal:214"
        self._write_thread_file(self.gemini_thread_file, tid)

        client = _FakeEventStreamT3Client()
        run213_started = threading.Event()
        run214_queued = threading.Event()
        release_run213 = threading.Event()
        release_run214 = threading.Event()
        state = {"r213_done": False, "r214_started": False, "r214_done": False}

        def handler(name, args):
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {
                    "thread": {"status": "completed", "latestRunId": f"run:thread:{tid}:ordinal:212"},
                    "items": [{"position": 1796}],
                }
            if name == "t3_thread_send":
                msg = args.get("message", "")
                if "erst" in msg:
                    run213_started.set()
                    return {"threadId": tid, "runId": run213, "status": "running"}
                run214_queued.set()
                return {
                    "threadId": tid,
                    "queuedRunId": run214,
                    "status": "queued",
                    "activeRunId": run213,
                }
            if name == "t3_thread_interrupt":
                # Simulate T3/Antigravity acknowledging interrupt but failing to abort Run 213.
                return {"interrupted": True, "threadId": tid}
            if name == "t3_thread_wait":
                rid = args.get("runId")
                if rid == run213:
                    # Wait briefly so handle_stop sets stopped=True while Run 213 keeps running in T3.
                    time.sleep(0.05)
                    return {"timedOut": True, "run": {"runId": run213, "status": "running"}}
                if rid == run214:
                    if not state["r213_done"]:
                        release_run213.wait(timeout=3.0)
                        time.sleep(0.02)
                        return {
                            "timedOut": True,
                            "run": {"runId": run214, "status": "queued"},
                            "thread": {"status": "running", "activeRunId": run213, "latestRunId": run214},
                        }
                    if not state["r214_started"]:
                        state["r214_started"] = True
                        return {
                            "timedOut": True,
                            "run": {"runId": run214, "status": "running"},
                            "thread": {"status": "running", "activeRunId": run214, "latestRunId": run214},
                            "recentRuns": [
                                {"runId": run214, "ordinal": 214, "status": "running"},
                                {"runId": run213, "ordinal": 213, "status": "completed"},
                            ],
                        }
                    release_run214.wait(timeout=3.0)
                    state["r214_done"] = True
                    return {
                        "status": "completed",
                        "run": {"runId": run214, "status": "completed"},
                        "recentRuns": [
                            {"runId": run214, "ordinal": 214, "status": "completed"},
                            {"runId": run213, "ordinal": 213, "status": "completed"},
                        ],
                    }
            if name == "t3_thread_read" and args.get("view") == "messages":
                after = args.get("afterPosition")
                items = [
                    {
                        "position": 1798,
                        "itemId": "ti-u213",
                        "messageId": "msg-u213",
                        "runId": run213,
                        "type": "user_message",
                        "text": "erst server restart?",
                    }
                ]
                if state["r213_done"]:
                    items.append(
                        {
                            "position": 1805,
                            "itemId": "ti-a213",
                            "messageId": "turn:84:assistant:0",
                            "runId": run213,
                            "type": "assistant_message",
                            "text": "No actual server restarted — all services have been up continuously.",
                        }
                    )
                if state["r214_started"]:
                    items.append(
                        {
                            "position": 1807,
                            "itemId": "ti-u214",
                            "messageId": "msg-u214",
                            "runId": run214,
                            "type": "user_message",
                            "text": "what server restart?",
                        }
                    )
                if state["r214_done"]:
                    items.append(
                        {
                            "position": 1808,
                            "itemId": "ti-a214",
                            "messageId": "turn:85:assistant:0",
                            "runId": run214,
                            "type": "assistant_message",
                            "text": "Got it — answered right above!",
                        }
                    )
                filtered = [it for it in items if after is None or it["position"] > after]
                recent = [
                    {
                        "runId": run214,
                        "ordinal": 214,
                        "status": "completed" if state["r214_done"] else ("running" if state["r214_started"] else "queued"),
                    },
                    {
                        "runId": run213,
                        "ordinal": 213,
                        "status": "completed" if state["r213_done"] else "running",
                    },
                ]
                return {
                    "thread": {
                        "status": "completed" if state["r214_done"] else "running",
                        "latestRunId": run214,
                        "activeRunId": None if state["r214_done"] else (run214 if state["r214_started"] else run213),
                    },
                    "recentRuns": recent,
                    "items": filtered,
                    "hasMore": False,
                    "nextPosition": filtered[-1]["position"] if filtered else (after or 1796),
                }
            return {}

        client.set_tool_handler(handler)
        gem_adapter = chat_mod.T3GeminiAdapter(
            client=client,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.05,
        )
        notify = FakeNotify()
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "gemini",
            gemini_adapter=gem_adapter,
            claude_adapter=FakeAdapter(),
            notify=notify,
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr.stop)
        self.assertTrue(client.stream_connected.wait(timeout=2.0))

        q = mgr.subscribe()
        self.addCleanup(mgr.unsubscribe, q)

        # 1. User sends "erst server restart?" -> starts Run 213.
        c1, r1 = mgr.handle_send({"text": "erst server restart?", "client_id": "m213"})
        self.assertEqual(c1, 202)
        u1_id = r1["user_message"]["id"]
        self.assertTrue(run213_started.wait(timeout=2.0))

        # 2. User stops turn 1 (but T3 doesn't abort Run 213), then sends "what server restart?".
        cs, _ = mgr.handle_stop({})
        self.assertEqual(cs, 200)
        c2, r2 = mgr.handle_send({"text": "what server restart?", "client_id": "m214"})
        self.assertEqual(c2, 202)
        u2_id = r2["user_message"]["id"]
        self.assertTrue(run214_queued.wait(timeout=2.0))

        # Wait until Job 2 flips u2 to queued=True via on_t3_state.
        self.assertTrue(
            self._wait_for(lambda: bool((mgr.store.get_by_id(u2_id) or {}).get("queued"))),
            "u2 should become queued=True when T3 queues Run 214 behind active Run 213",
        )

        # 3. Run 213 completes cleanly, then Run 214 starts ~162ms later and completes.
        state["r213_done"] = True
        client.push_run_settled(tid, run213, "completed", cursor="c-213")
        release_run213.set()
        time.sleep(0.16)
        release_run214.set()
        client.push_run_settled(tid, run214, "completed", cursor="c-214")
        # Replay Run 213 settled event to verify zero duplication.
        client.push_run_settled(tid, run213, "completed", cursor="c-213-dup")

        self.assertTrue(mgr.wait_idle(timeout=4.0))
        self.assertTrue(
            self._wait_for(lambda: len([m for m in mgr.store.get_messages()[0] if m["role"] == "assistant"]) == 2),
            f"Expected 2 assistant replies, got: {mgr.store.get_messages()[0]}",
        )
        time.sleep(0.06)

        # Verify persisted history order and reply_to links (including after reload from JSONL).
        reloaded = chat_mod.ChatHistoryStore(self.hist_path)
        msgs, _ = reloaded.get_messages(limit=20)
        self.assertEqual(
            [(m["role"], m["text"]) for m in msgs],
            [
                ("user", "erst server restart?"),
                ("assistant", "No actual server restarted — all services have been up continuously."),
                ("user", "what server restart?"),
                ("assistant", "Got it — answered right above!"),
            ],
        )
        self.assertEqual(msgs[1].get("reply_to"), u1_id)
        self.assertFalse(msgs[2].get("queued"))
        self.assertEqual(msgs[3].get("reply_to"), u2_id)

        # Verify both assistant messages were emitted over SSE without duplicates.
        sse_asst = []
        while True:
            try:
                ev_name, payload = q.get_nowait()
            except queue.Empty:
                break
            if ev_name == "message" and payload.get("message", {}).get("role") == "assistant":
                sse_asst.append(payload["message"]["text"])
        self.assertEqual(
            sse_asst,
            [
                "No actual server restarted — all services have been up continuously.",
                "Got it — answered right above!",
            ],
        )

    def test_run213_and_run214_recovery_even_without_event_watcher(self):
        """Even if events/stream is disconnected/off, Run 213 is recovered before Run 214 repositions u2."""
        tid = "mcp:gemini-no-watcher"
        run213 = f"run:thread:{tid}:ordinal:213"
        run214 = f"run:thread:{tid}:ordinal:214"
        self._write_thread_file(self.gemini_thread_file, tid)

        client = _FakeEventStreamT3Client()
        run213_started = threading.Event()
        run214_queued = threading.Event()
        release_both = threading.Event()
        state = {"done": False}

        def handler(name, args):
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {"thread": {"status": "completed", "latestRunId": f"run:thread:{tid}:ordinal:212"}, "items": [{"position": 10}]}
            if name == "t3_thread_send":
                if "erst" in args.get("message", ""):
                    run213_started.set()
                    return {"threadId": tid, "runId": run213, "status": "running"}
                run214_queued.set()
                return {"threadId": tid, "queuedRunId": run214, "status": "queued", "activeRunId": run213}
            if name == "t3_thread_interrupt":
                return {"interrupted": True, "threadId": tid}
            if name == "t3_thread_wait":
                rid = args.get("runId")
                if rid == run213:
                    time.sleep(0.05)
                    return {"timedOut": True, "run": {"runId": run213, "status": "running"}}
                if rid == run214:
                    release_both.wait(timeout=3.0)
                    state["done"] = True
                    return {
                        "status": "completed",
                        "run": {"runId": run214, "status": "completed"},
                        "recentRuns": [
                            {"runId": run214, "ordinal": 214, "status": "completed"},
                            {"runId": run213, "ordinal": 213, "status": "completed"},
                        ],
                    }
            if name == "t3_thread_read" and args.get("view") == "messages":
                items = [
                    {"position": 11, "runId": run213, "type": "user_message", "text": "erst server restart?"},
                ]
                if state["done"]:
                    items.extend(
                        [
                            {"position": 12, "messageId": "m-213", "runId": run213, "type": "assistant_message", "text": "Reply 213"},
                            {"position": 13, "runId": run214, "type": "user_message", "text": "what server restart?"},
                            {"position": 14, "messageId": "m-214", "runId": run214, "type": "assistant_message", "text": "Reply 214"},
                        ]
                    )
                after = args.get("afterPosition")
                filtered = [it for it in items if after is None or it["position"] > after]
                return {
                    "thread": {"status": "completed", "latestRunId": run214},
                    "recentRuns": [
                        {"runId": run214, "ordinal": 214, "status": "completed" if state["done"] else "queued"},
                        {"runId": run213, "ordinal": 213, "status": "completed" if state["done"] else "running"},
                    ],
                    "items": filtered,
                    "hasMore": False,
                    "nextPosition": filtered[-1]["position"] if filtered else (after or 10),
                }
            return {}

        client.set_tool_handler(handler)
        gem_adapter = chat_mod.T3GeminiAdapter(
            client=client,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.0,
        )
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "gemini",
            gemini_adapter=gem_adapter,
            claude_adapter=FakeAdapter(),
            notify=FakeNotify(),
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=False,
        )
        self.addCleanup(mgr.stop)

        c1, r1 = mgr.handle_send({"text": "erst server restart?"})
        self.assertEqual(c1, 202)
        u1_id = r1["user_message"]["id"]
        self.assertTrue(run213_started.wait(timeout=2.0))

        mgr.handle_stop({})
        c2, r2 = mgr.handle_send({"text": "what server restart?"})
        self.assertEqual(c2, 202)
        u2_id = r2["user_message"]["id"]
        self.assertTrue(run214_queued.wait(timeout=2.0))
        self.assertTrue(self._wait_for(lambda: bool((mgr.store.get_by_id(u2_id) or {}).get("queued"))))

        release_both.set()
        self.assertTrue(mgr.wait_idle(timeout=3.0))

        reloaded = chat_mod.ChatHistoryStore(self.hist_path)
        msgs, _ = reloaded.get_messages(limit=20)
        self.assertEqual(
            [(m["role"], m["text"]) for m in msgs],
            [
                ("user", "erst server restart?"),
                ("assistant", "Reply 213"),
                ("user", "what server restart?"),
                ("assistant", "Reply 214"),
            ],
        )
        self.assertEqual(msgs[1].get("reply_to"), u1_id)
        self.assertEqual(msgs[3].get("reply_to"), u2_id)

    def test_multi_queued_messages_1_2_3_all_replies_persisted_in_order(self):
        """Queueing 2 follow-up messages while Turn 1 runs delivers all 3 replies in exact order via JSONL + SSE."""
        tid = "mcp:gemini-multi-q"
        self._write_thread_file(self.gemini_thread_file, tid)
        client = _FakeEventStreamT3Client()

        run1_started = threading.Event()
        release_run1 = threading.Event()
        seq = {"ord": 100, "pos": 500}
        items: list[dict] = []
        recent_runs: list[dict] = []

        def handler(name, args):
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {"thread": {"status": "completed", "latestRunId": f"run:thread:{tid}:ordinal:100"}, "items": [{"position": 500}]}
            if name == "t3_thread_send":
                seq["ord"] += 1
                rid = f"run:thread:{tid}:ordinal:{seq['ord']}"
                msg = args.get("message", "")
                seq["pos"] += 1
                items.append({"position": seq["pos"], "runId": rid, "type": "user_message", "text": msg})
                recent_runs.insert(0, {"runId": rid, "ordinal": seq["ord"], "status": "running"})
                if seq["ord"] == 101:
                    run1_started.set()
                return {"threadId": tid, "runId": rid, "status": "running"}
            if name == "t3_thread_wait":
                rid = args.get("runId")
                if rid.endswith(":101"):
                    release_run1.wait(timeout=3.0)
                seq["pos"] += 1
                idx = rid.split(":")[-1]
                items.append(
                    {
                        "position": seq["pos"],
                        "messageId": f"msg-{idx}",
                        "runId": rid,
                        "type": "assistant_message",
                        "text": f"Answer for {idx}",
                    }
                )
                for r in recent_runs:
                    if r["runId"] == rid:
                        r["status"] = "completed"
                client.push_run_settled(tid, rid, "completed", cursor=f"c-{idx}")
                return {"status": "completed", "run": {"runId": rid, "status": "completed"}}
            if name == "t3_thread_read" and args.get("view") == "messages":
                after = args.get("afterPosition")
                filtered = [it for it in items if after is None or it["position"] > after]
                return {
                    "thread": {"status": "completed", "latestRunId": recent_runs[0]["runId"] if recent_runs else None},
                    "recentRuns": list(recent_runs),
                    "items": filtered,
                    "hasMore": False,
                    "nextPosition": filtered[-1]["position"] if filtered else (after or 500),
                }
            return {}

        client.set_tool_handler(handler)
        gem_adapter = chat_mod.T3GeminiAdapter(
            client=client,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.0,
        )
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "gemini",
            gemini_adapter=gem_adapter,
            claude_adapter=FakeAdapter(),
            notify=FakeNotify(),
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr.stop)
        self.assertTrue(client.stream_connected.wait(timeout=2.0))

        q = mgr.subscribe()
        self.addCleanup(mgr.unsubscribe, q)

        c1, r1 = mgr.handle_send({"text": "msg one"})
        self.assertEqual(c1, 202)
        self.assertTrue(run1_started.wait(timeout=2.0))

        c2, r2 = mgr.handle_send({"text": "msg two"})
        c3, r3 = mgr.handle_send({"text": "msg three"})
        self.assertEqual((c2, c3), (202, 202))
        self.assertTrue(r2["user_message"]["queued"])
        self.assertTrue(r3["user_message"]["queued"])

        release_run1.set()
        self.assertTrue(mgr.wait_idle(timeout=4.0))
        time.sleep(0.05)

        reloaded = chat_mod.ChatHistoryStore(self.hist_path)
        msgs, _ = reloaded.get_messages(limit=20)
        self.assertEqual(
            [(m["role"], m["text"]) for m in msgs],
            [
                ("user", "msg one"),
                ("assistant", "Answer for 101"),
                ("user", "msg two"),
                ("assistant", "Answer for 102"),
                ("user", "msg three"),
                ("assistant", "Answer for 103"),
            ],
        )
        self.assertEqual(msgs[1]["reply_to"], r1["user_message"]["id"])
        self.assertEqual(msgs[3]["reply_to"], r2["user_message"]["id"])
        self.assertEqual(msgs[5]["reply_to"], r3["user_message"]["id"])

    def test_continuation_probe_never_swallows_queued_run214_during_98ms_gap(self):
        """Run 213's continuation probe must skip queued Run 214 AND release starting Run 214 if its user_message flushes late."""
        tid = "mcp:gemini-98ms-gap"
        run213 = f"run:thread:{tid}:ordinal:213"
        run214 = f"run:thread:{tid}:ordinal:214"
        self._write_thread_file(self.gemini_thread_file, tid)

        # Sub-case A: Run 214 is still 'queued' in recentRuns when Run 213 finishes (no user_message yet).
        client_a = _FakeEventStreamT3Client()

        def handler_a(name, args):
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {"thread": {"status": "completed", "latestRunId": f"run:thread:{tid}:ordinal:212"}, "items": [{"position": 1796}]}
            if name == "t3_thread_send":
                return {"threadId": tid, "runId": run213}
            if name == "t3_thread_wait":
                return {"status": "completed", "run": {"runId": run213, "status": "completed"}}
            if name == "t3_thread_read" and args.get("view") == "messages":
                return {
                    "thread": {"status": "completed", "latestRunId": run214},
                    "recentRuns": [
                        {"runId": run214, "ordinal": 214, "status": "queued"},
                        {"runId": run213, "ordinal": 213, "status": "completed"},
                    ],
                    "items": [
                        {"position": 1798, "runId": run213, "type": "user_message", "text": "erst server restart?"},
                        {"position": 1805, "messageId": "m-213", "runId": run213, "type": "assistant_message", "text": "Reply 213"},
                    ],
                    "hasMore": False,
                    "nextPosition": 1805,
                }
            return {}

        client_a.set_tool_handler(handler_a)
        adp_a = chat_mod.T3GeminiAdapter(
            client=client_a,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.0,
        )
        delivery_a = chat_mod.T3DeliveryStateStore(os.path.join(self.tmp.name, "del-a.json"))
        coord_a = chat_mod.T3RunCoordinator(delivery_a)
        reply_a = adp_a.send("erst server restart?", coordinator=coord_a)
        self.assertEqual(reply_a, "Reply 213")
        self.assertTrue(delivery_a.has_run(tid, run213))
        self.assertFalse(delivery_a.has_run(tid, run214))

        # Sub-case B: Run 214 already flipped to 'starting' BEFORE its user_message flushed, then materializes it on settle.
        client_b = _FakeEventStreamT3Client()
        r214_waited = [False]
        released_events: list[dict] = []

        def handler_b(name, args):
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {"thread": {"status": "completed", "latestRunId": f"run:thread:{tid}:ordinal:212"}, "items": [{"position": 1796}]}
            if name == "t3_thread_send":
                return {"threadId": tid, "runId": run213}
            if name == "t3_thread_wait":
                rid = args.get("runId")
                if rid == run214:
                    r214_waited[0] = True
                return {"status": "completed", "run": {"runId": rid, "status": "completed"}}
            if name == "t3_thread_read" and args.get("view") == "messages":
                items = [
                    {"position": 1798, "runId": run213, "type": "user_message", "text": "erst server restart?"},
                    {"position": 1805, "messageId": "m-213", "runId": run213, "type": "assistant_message", "text": "Reply 213"},
                ]
                if r214_waited[0]:
                    items.extend(
                        [
                            {"position": 1807, "runId": run214, "type": "user_message", "text": "what server restart?"},
                            {"position": 1808, "messageId": "m-214", "runId": run214, "type": "assistant_message", "text": "Reply 214"},
                        ]
                    )
                after = args.get("afterPosition")
                filtered = [it for it in items if after is None or it["position"] > after]
                return {
                    "thread": {"status": "completed" if r214_waited[0] else "running", "latestRunId": run214},
                    "recentRuns": [
                        {"runId": run214, "ordinal": 214, "status": "completed" if r214_waited[0] else "starting"},
                        {"runId": run213, "ordinal": 213, "status": "completed"},
                    ],
                    "items": filtered,
                    "hasMore": False,
                    "nextPosition": filtered[-1]["position"] if filtered else (after or 1805),
                }
            return {}

        client_b.set_tool_handler(handler_b)
        adp_b = chat_mod.T3GeminiAdapter(
            client=client_b,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.0,
        )
        delivery_b = chat_mod.T3DeliveryStateStore(os.path.join(self.tmp.name, "del-b.json"))
        coord_b = chat_mod.T3RunCoordinator(delivery_b)
        reply_b = adp_b.send(
            "erst server restart?",
            coordinator=coord_b,
            on_unsolicited_runs=lambda _t, evs: released_events.extend(evs),
        )
        self.assertEqual(reply_b, "Reply 213")
        self.assertTrue(delivery_b.has_run(tid, run213))
        self.assertFalse(delivery_b.has_run(tid, run214))
        self.assertTrue(any(ev.get("run_id") == run214 for ev in released_events), released_events)

    def test_pcapi_restart_mid_turn_recovers_orphaned_run_on_shared_gemini_thread(self):
        """After a pc-api restart mid-turn, both an orphaned pc-api Gemini run and a direct T3 UI run are recovered."""
        tid = "mcp:gemini-restart-recover"
        run_app = f"run:thread:{tid}:ordinal:50"
        run_ext = f"run:thread:{tid}:ordinal:51"
        self._write_thread_file(self.gemini_thread_file, tid)

        # Instance 1 submits run_app and restarts before it completes.
        store1 = chat_mod.ChatHistoryStore(self.hist_path)
        u1 = store1.append(
            {
                "id": "u-before-restart",
                "role": "user",
                "engine": "gemini",
                "text": "switched to 2.4 check now",
                "created_at": 100.0,
                "status": "done",
                "error": None,
                "queued": False,
            }
        )
        del1 = chat_mod.T3DeliveryStateStore(self.delivery_path)
        del1.record_submitted(tid, run_app, user_id=u1["id"])

        # Instance 2 starts fresh from disk and receives run_settled for both run_app and an external run_ext.
        client2 = _FakeEventStreamT3Client()

        def handler2(name, args):
            if name == "t3_thread_read" and args.get("view") == "messages":
                return {
                    "items": [
                        {"position": 500, "runId": run_app, "type": "user_message", "text": "switched to 2.4 check now"},
                        {"position": 501, "messageId": "m-app-50", "runId": run_app, "type": "assistant_message", "text": "2.4 GHz link looks solid!"},
                        {"position": 502, "runId": run_ext, "type": "user_message", "text": "external msg"},
                        {"position": 503, "messageId": "m-ext-51", "runId": run_ext, "type": "assistant_message", "text": "External reply"},
                    ],
                    "recentRuns": [
                        {"runId": run_ext, "ordinal": 51, "status": "completed"},
                        {"runId": run_app, "ordinal": 50, "status": "completed"},
                    ],
                    "hasMore": False,
                    "nextPosition": 503,
                }
            return {}

        client2.set_tool_handler(handler2)
        gem_adapter2 = chat_mod.T3GeminiAdapter(
            client=client2,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
        )
        mgr2 = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "gemini",
            gemini_adapter=gem_adapter2,
            claude_adapter=FakeAdapter(),
            notify=FakeNotify(),
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr2.stop)
        self.assertTrue(client2.stream_connected.wait(timeout=2.0))

        client2.push_run_settled(tid, run_app, "completed", cursor="c-50")
        client2.push_run_settled(tid, run_ext, "completed", cursor="c-51")

        self.assertTrue(
            self._wait_for(lambda: len([m for m in mgr2.store.get_messages()[0] if m.get("role") == "assistant"]) == 2),
            "Orphaned pc-api Gemini run and direct T3 UI run should both be recovered after restart",
        )
        time.sleep(0.06)
        self.assertTrue(mgr2.wait_idle(timeout=2.0))

        msgs, _ = mgr2.store.get_messages(limit=20)
        asst = [m for m in msgs if m["role"] == "assistant"]
        self.assertEqual(len(asst), 2)
        self.assertEqual(asst[0]["text"], "2.4 GHz link looks solid!")
        self.assertEqual(asst[0]["reply_to"], "u-before-restart")
        self.assertEqual(asst[1]["text"], "External reply")

    def test_stale_cached_position_and_newest_first_fallback_never_drops_reply(self):
        """Stale high cached_pos falls back strictly by runId and sorts newest-first items chronologically."""
        tid = "mcp:gemini-stale-pos"
        run1 = f"run:thread:{tid}:ordinal:88"
        self._write_thread_file(self.gemini_thread_file, tid)
        client = _FakeEventStreamT3Client()

        def handler(name, args):
            if name == "t3_thread_send":
                return {"threadId": tid, "runId": run1}
            if name == "t3_thread_wait":
                return {"status": "completed", "run": {"runId": run1, "status": "completed"}}
            if name == "t3_thread_read" and args.get("view") == "messages":
                after = args.get("afterPosition")
                if after is not None and after >= 900:
                    return {"items": [], "hasMore": False, "nextPosition": after}
                # Newest-first ordering when afterPosition is omitted (plus an untagged legacy item).
                return {
                    "items": [
                        {"position": 852, "messageId": "m-88-b", "runId": run1, "type": "assistant_message", "text": "Part 2 (final)"},
                        {"position": 851, "messageId": "m-88-a", "runId": run1, "type": "assistant_message", "text": "Part 1"},
                        {"position": 850, "runId": run1, "type": "user_message", "text": "hello"},
                        {"position": 800, "messageId": "m-legacy", "type": "assistant_message", "text": "Stale legacy item"},
                    ],
                    "hasMore": True,
                    "nextPosition": 852,
                }
            return {}

        client.set_tool_handler(handler)
        delivery = chat_mod.T3DeliveryStateStore(self.delivery_path)
        delivery.record_consumed(tid, max_position=950)
        coord = chat_mod.T3RunCoordinator(delivery)
        adapter = chat_mod.T3GeminiAdapter(
            client=client,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
            continuation_grace_s=0.0,
        )
        reply = adapter.send("hello", coordinator=coord)
        self.assertEqual(reply, "Part 1\n\nPart 2 (final)")

    def test_stopped_run_that_actually_interrupts_is_not_delivered(self):
        """If a stopped run truly settles as 'interrupted', it is cleared and never delivered."""
        tid = "mcp:gemini-real-interrupt"
        run1 = f"run:thread:{tid}:ordinal:70"
        self._write_thread_file(self.gemini_thread_file, tid)
        client = _FakeEventStreamT3Client()

        def handler(name, args):
            if name == "t3_thread_read" and args.get("view") == "messages":
                return {
                    "recentRuns": [{"runId": run1, "ordinal": 70, "status": "interrupted"}],
                    "items": [
                        {"position": 700, "runId": run1, "type": "user_message", "text": "cancel me"},
                        {"position": 701, "messageId": "m-70", "runId": run1, "type": "assistant_message", "text": "Partial..."},
                    ],
                    "hasMore": False,
                    "nextPosition": 701,
                }
            return {}

        client.set_tool_handler(handler)
        gem_adapter = chat_mod.T3GeminiAdapter(
            client=client,
            thread_file=self.gemini_thread_file,
            poll_wait_ms=50,
            retry_delay=0.01,
        )
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(self.hist_path),
            engine_fn=lambda: "gemini",
            gemini_adapter=gem_adapter,
            claude_adapter=FakeAdapter(),
            notify=FakeNotify(),
            last_channel_file=self.last_channel_file,
            delivery_state_file=self.delivery_path,
            watch_t3_events=True,
        )
        self.addCleanup(mgr.stop)
        self.assertTrue(client.stream_connected.wait(timeout=2.0))

        mgr.delivery_store.record_submitted(tid, run1, user_id="u-70")
        client.push_run_settled(tid, run1, "interrupted", cursor="c-70")
        time.sleep(0.06)
        self.assertTrue(mgr.wait_idle(timeout=2.0))
        self.assertEqual(mgr.store.get_messages()[0], [])
        self.assertEqual(mgr.delivery_store.list_pending_submitted_runs(tid), [])

        # Even direct deliver_unsolicited_run respects recentRuns status='interrupted'.
        mgr.delivery_store.record_submitted(tid, run1, user_id="u-70")
        self.assertFalse(mgr.deliver_unsolicited_run("gemini", gem_adapter, tid, run1))
        self.assertEqual(mgr.store.get_messages()[0], [])
        self.assertEqual(mgr.delivery_store.list_pending_submitted_runs(tid), [])


class KiroChatSupportTests(unittest.TestCase):
    def test_build_kiro_model_selection_handles_effort_and_mode(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg_path = os.path.join(tmp, "kiro-settings.json")

            # Default Auto model omits reasoningEffort and sends mode='vibe'
            with open(cfg_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "instance_id": "kiro",
                        "model": "default",
                        "reasoning_effort": "high",
                        "mode": "vibe",
                    },
                    f,
                )
            sel = chat_mod.build_kiro_model_selection(cfg_path)
            self.assertEqual(sel["instanceId"], "kiro")
            self.assertEqual(sel["model"], "default")
            self.assertEqual(sel["options"], {"mode": "vibe"})

            # Effort-capable Claude model includes reasoningEffort and mode
            with open(cfg_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "instance_id": "kiro-2",
                        "model": "claude-opus-5.5",
                        "reasoning_effort": "xhigh",
                        "mode": "spec",
                    },
                    f,
                )
            sel2 = chat_mod.build_kiro_model_selection(cfg_path)
            self.assertEqual(sel2["instanceId"], "kiro-2")
            self.assertEqual(sel2["model"], "claude-opus-5.5")
            self.assertEqual(
                sel2["options"],
                {"reasoningEffort": "xhigh", "mode": "spec"},
            )

            # Claude model with effort='none' omits reasoningEffort (Claude starts at low)
            with open(cfg_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "instance_id": "kiro",
                        "model": "claude-sonnet-5.5",
                        "reasoning_effort": "none",
                        "mode": "plan",
                    },
                    f,
                )
            sel3 = chat_mod.build_kiro_model_selection(cfg_path)
            self.assertEqual(sel3["options"], {"mode": "plan"})

            # GPT 5.6 model accepts effort='none'
            with open(cfg_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "instance_id": "kiro",
                        "model": "gpt-5.6-sol",
                        "reasoning_effort": "none",
                        "mode": "vibe",
                    },
                    f,
                )
            sel4 = chat_mod.build_kiro_model_selection(cfg_path)
            self.assertEqual(
                sel4["options"],
                {"reasoningEffort": "none", "mode": "vibe"},
            )

    def test_chat_manager_dispatches_kiro_and_peeks_kiro_thread(self):
        with tempfile.TemporaryDirectory() as tmp:
            hist_path = os.path.join(tmp, "chat.jsonl")
            seen_prompts = []

            class FakeKiroAdapter:
                def __init__(self):
                    self.client = self

                def send(self, text, fresh=False, attachments=None):
                    seen_prompts.append(text)
                    return "Hello from Kiro!"

                def active_thread_id(self):
                    return "mcp:kiro-thread-1"

                def call_tool(self, name, arguments=None):
                    if name == "t3_thread_read":
                        return {
                            "thread": {
                                "title": "Kiro work",
                                "status": "completed",
                                "modelSelection": {
                                    "instanceId": "kiro-2",
                                    "model": "claude-opus-5.5",
                                },
                            },
                            "recentRuns": [{"runId": "r1", "status": "completed", "durationMs": 4200}],
                            "items": [
                                {"itemId": "m1", "type": "assistant_message", "text": "Done via Kiro."}
                            ],
                        }
                    return {}

            mgr = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(hist_path),
                engine_fn=lambda: "kiro",
                claude_adapter=FakeAdapter(),
                gemini_adapter=FakeAdapter(),
                kiro_adapter=FakeKiroAdapter(),
                uploads_dir=os.path.join(tmp, "uploads"),
            )
            self.addCleanup(mgr.stop)

            code, sent = mgr.handle_send({"text": "ping kiro", "client_id": "k-1"})
            self.assertEqual(code, 202)
            self.assertEqual(sent["engine"], "kiro")
            self.assertTrue(mgr.wait_idle(timeout=3.0))
            self.assertEqual(seen_prompts, ["ping kiro"])

            _, msgs_payload = mgr.handle_get_messages({})
            self.assertEqual(msgs_payload["engine"], "kiro")
            asst = [m for m in msgs_payload["messages"] if m["role"] == "assistant"]
            self.assertEqual(len(asst), 1)
            self.assertEqual(asst[0]["engine"], "kiro")
            self.assertEqual(asst[0]["text"], "Hello from Kiro!")

            pcode, peek = mgr.handle_t3_thread_peek({"threadId": ["mcp:kiro-thread-1"]})
            self.assertEqual(pcode, 200)
            self.assertEqual(peek["provider"], "kiro-2")
            self.assertEqual(peek["model"], "claude-opus-5.5")
            self.assertEqual(peek["status"], "completed")


class CodexChatTests(unittest.TestCase):
    def test_build_codex_model_selection(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg_path = os.path.join(tmp, "codex-settings.json")
            # Missing settings file falls back cleanly to defaults
            sel0 = chat_mod.build_codex_model_selection(cfg_path)
            self.assertEqual(sel0["instanceId"], "codex")
            self.assertEqual(sel0["model"], chat_mod.DEFAULT_CODEX_MODEL)
            self.assertNotIn("options", sel0)

            # Fast mode maps to serviceTier=priority alongside reasoningEffort
            with open(cfg_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "instance_id": "codex-2",
                        "model": "gpt-6.3-astra",
                        "reasoning_effort": "persistent",
                        "fast_mode": True,
                    },
                    f,
                )
            sel1 = chat_mod.build_codex_model_selection(cfg_path)
            self.assertEqual(sel1["instanceId"], "codex-2")
            self.assertEqual(sel1["model"], "gpt-6.3-astra")
            self.assertEqual(
                sel1["options"],
                {"reasoningEffort": "persistent", "serviceTier": "priority"},
            )

            # Standard service_tier omits serviceTier option
            with open(cfg_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "instance_id": "codex",
                        "model": "gpt-6.2-sol",
                        "reasoning_effort": "high",
                        "fast_mode": False,
                        "service_tier": "default",
                    },
                    f,
                )
            sel2 = chat_mod.build_codex_model_selection(cfg_path)
            self.assertEqual(sel2["options"], {"reasoningEffort": "high"})

    def test_chat_manager_dispatches_codex_and_peeks_codex_thread(self):
        with tempfile.TemporaryDirectory() as tmp:
            hist_path = os.path.join(tmp, "chat.jsonl")
            seen_prompts = []

            class FakeCodexAdapter:
                def __init__(self):
                    self.client = self

                def send(self, text, fresh=False, attachments=None):
                    seen_prompts.append(text)
                    return "Hello from Codex!"

                def active_thread_id(self):
                    return "mcp:codex-thread-1"

                def call_tool(self, name, arguments=None):
                    if name == "t3_thread_read":
                        return {
                            "thread": {
                                "title": "Codex work",
                                "status": "completed",
                                "modelSelection": {
                                    "instanceId": "codex-2",
                                    "model": "gpt-6.3-astra",
                                },
                            },
                            "recentRuns": [{"runId": "r1", "status": "completed", "durationMs": 3100}],
                            "items": [
                                {"itemId": "m1", "type": "assistant_message", "text": "Done via Codex."}
                            ],
                        }
                    return {}

            mgr = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(hist_path),
                engine_fn=lambda: "codex",
                claude_adapter=FakeAdapter(),
                gemini_adapter=FakeAdapter(),
                kiro_adapter=FakeAdapter(),
                codex_adapter=FakeCodexAdapter(),
                uploads_dir=os.path.join(tmp, "uploads"),
            )
            self.addCleanup(mgr.stop)

            code, sent = mgr.handle_send({"text": "ping codex", "client_id": "x-1"})
            self.assertEqual(code, 202)
            self.assertEqual(sent["engine"], "codex")
            self.assertTrue(mgr.wait_idle(timeout=3.0))
            self.assertEqual(seen_prompts, ["ping codex"])

            _, msgs_payload = mgr.handle_get_messages({})
            self.assertEqual(msgs_payload["engine"], "codex")
            asst = [m for m in msgs_payload["messages"] if m["role"] == "assistant"]
            self.assertEqual(len(asst), 1)
            self.assertEqual(asst[0]["engine"], "codex")
            self.assertEqual(asst[0]["text"], "Hello from Codex!")

            pcode, peek = mgr.handle_t3_thread_peek({"threadId": ["mcp:codex-thread-1"]})
            self.assertEqual(pcode, 200)
            self.assertEqual(peek["provider"], "codex-2")
            self.assertEqual(peek["model"], "gpt-6.3-astra")
            self.assertEqual(peek["status"], "completed")


if __name__ == "__main__":
    unittest.main()
