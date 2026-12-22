"""Targeted tests for the modular `server/chat/` package, bug fixes, and perf/concurrency wins."""

from __future__ import annotations

import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SERVER_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if SERVER_DIR not in sys.path:
    sys.path.insert(0, SERVER_DIR)

import chat as chat_mod  # noqa: E402
from chat import activity as chat_activity  # noqa: E402
from chat import state as chat_state  # noqa: E402
from chat.store import ChatHistoryStore  # noqa: E402


class ModularFacadeTests(unittest.TestCase):
    def test_package_facade_reexports_and_propagates_patches(self):
        self.assertIs(chat_mod.ChatHistoryStore, ChatHistoryStore)
        self.assertTrue(hasattr(chat_mod, "ChatManager"))
        self.assertTrue(hasattr(chat_mod, "T3RunEventWatcher"))
        self.assertTrue(hasattr(chat_mod, "T3GeminiAdapter"))
        self.assertTrue(hasattr(chat_mod, "T3ClaudeAdapter"))
        self.assertTrue(hasattr(chat_mod, "T3KiroAdapter"))
        self.assertTrue(hasattr(chat_mod, "T3CodexAdapter"))

        # Patching a function on the top-level `chat` facade propagates into owning submodules.
        orig = chat_mod.parse_t3_activity_step
        calls: list[str] = []

        def _spy(item, *a, **kw):
            calls.append(str(item.get("itemId")))
            return orig(item, *a, **kw)

        with mock.patch.object(chat_mod, "parse_t3_activity_step", side_effect=_spy):
            self.assertIs(chat_activity.parse_t3_activity_step, chat_mod.parse_t3_activity_step)
            chat_activity.parse_t3_activity_step({"itemId": "x1", "type": "reasoning", "text": "thinking..."})
            self.assertEqual(calls, ["x1"])
        self.assertIs(chat_activity.parse_t3_activity_step, orig)

        # Patching CHAT_TOKEN_FILE propagates into `chat.state` used by load_chat_token().
        with tempfile.TemporaryDirectory() as td:
            tok_path = os.path.join(td, "tok")
            Path(tok_path).write_text("secret-token-123\n", encoding="utf-8")
            with mock.patch.object(chat_mod, "CHAT_TOKEN_FILE", tok_path):
                self.assertEqual(chat_mod.load_chat_token(), "secret-token-123")
                self.assertTrue(chat_mod.chat_token_authorized({"Authorization": "Bearer secret-token-123"}))


class PersistenceAndCacheFixTests(unittest.TestCase):
    def test_persist_record_does_not_resurrect_deleted_or_clobber_updated_message(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "chat.jsonl")
            store = ChatHistoryStore(path)

            # Case 1: deleted between append_memory and persist_record -> must stay deleted on reload.
            snap_del = store.append_memory(
                {"id": "m-del", "role": "assistant", "text": "draft", "created_at": 100.0, "status": "done"}
            )
            store.delete_message("m-del")
            store.persist_record(snap_del)

            # Case 2: updated between append_memory and persist_record -> latest state must survive reload.
            snap_upd = store.append_memory(
                {"id": "m-upd", "role": "user", "text": "v1", "created_at": 101.0, "status": "done", "queued": True}
            )
            store.update("m-upd", text="v2", queued=False)
            store.persist_record(snap_upd)

            reloaded = ChatHistoryStore(path)
            self.assertIsNone(reloaded.get_by_id("m-del"))
            upd = reloaded.get_by_id("m-upd")
            self.assertIsNotNone(upd)
            self.assertEqual(upd["text"], "v2")
            self.assertFalse(upd["queued"])

    def test_json_dict_cache_deep_copies_nested_values(self):
        with tempfile.TemporaryDirectory() as td:
            p = os.path.join(td, "threads.json")
            chat_state._write_json_dict_atomic(p, {"claude": {"thread_id": "thr-1", "meta": {"a": 1}}})
            d1 = chat_state._read_json_dict(p)
            d1["claude"]["thread_id"] = "MUTATED"
            d1["claude"]["meta"]["a"] = 999
            d2 = chat_state._read_json_dict(p)
            self.assertEqual(d2["claude"]["thread_id"], "thr-1")
            self.assertEqual(d2["claude"]["meta"]["a"], 1)

    def test_load_chat_token_detects_atomic_inode_rotation_with_same_mtime_and_size(self):
        with tempfile.TemporaryDirectory() as td:
            tok_path = os.path.join(td, "chat-token")
            tmp_path = os.path.join(td, "chat-token.new")
            Path(tok_path).write_text("aaaa1111\n", encoding="utf-8")
            st1 = os.stat(tok_path)
            self.assertEqual(chat_mod.load_chat_token(tok_path), "aaaa1111")

            # Replace atomically with a same-size file stamped to the exact same mtime_ns.
            Path(tmp_path).write_text("bbbb2222\n", encoding="utf-8")
            os.utime(tmp_path, ns=(st1.st_atime_ns, st1.st_mtime_ns))
            os.replace(tmp_path, tok_path)
            self.assertEqual(chat_mod.load_chat_token(tok_path), "bbbb2222")


class ActivityAndSignatureFixTests(unittest.TestCase):
    def test_html_render_enforces_utf8_byte_cap_on_multibyte_chars(self):
        # 4-byte emoji characters would exceed MAX_HTML_RENDER_BYTES by 4x if sliced by char count.
        big_emoji = "🚀" * (chat_mod.MAX_HTML_RENDER_BYTES // 2)
        item = {
            "itemId": "hr-1",
            "type": "html_render",
            "title": "Big",
            "html": f"<p>{big_emoji}</p>",
            "height": 300,
        }
        render = chat_mod.extract_html_render_from_activity_item(item)
        self.assertIsNotNone(render)
        self.assertLessEqual(len(render["html"].encode("utf-8")), chat_mod.MAX_HTML_RENDER_BYTES)

    def test_inspect_callable_sig_does_not_count_kwonly_as_positional(self):
        def cb_kwonly(text, kind, *, step_id=None, meta=None):
            return text, kind, step_id, meta

        has_kw, has_pos3 = chat_activity._callback_accepts_step_id(cb_kwonly)
        self.assertTrue(has_kw)
        self.assertFalse(has_pos3)
        self.assertTrue(chat_activity._callback_accepts_kwarg(cb_kwonly, "meta"))

        def cb_pos3(text, kind, step_id=None):
            return text, kind, step_id

        has_kw2, has_pos3_2 = chat_activity._callback_accepts_step_id(cb_pos3)
        self.assertTrue(has_kw2)
        self.assertTrue(has_pos3_2)


class SseBusyAndCoordinatorFixTests(unittest.TestCase):
    def test_delta_burst_does_not_evict_replayable_sse_frames(self):
        with tempfile.TemporaryDirectory() as td:
            mgr = chat_mod.ChatManager(
                store=ChatHistoryStore(os.path.join(td, "h.jsonl")),
                engine_fn=lambda: "claude",
            )
            try:
                q, _, _, _ = mgr.subscribe_with_replay()
                mgr._emit("message", {"message": {"id": "m1", "text": "hello"}})
                msg_seq = mgr._event_seq
                self.assertIn(msg_seq, mgr._frame_cache)

                # Emit far more deltas than _frame_cache_max.
                for i in range(mgr._frame_cache_max + 50):
                    mgr._emit("delta", {"id": "s1", "text": f"chunk-{i}", "delta": "x"})

                # Replayable message frame must still be cached in _frame_cache!
                self.assertIn(msg_seq, mgr._frame_cache)
                self.assertLessEqual(len(mgr._delta_frame_cache), mgr._delta_frame_cache_max)
                mgr.unsubscribe(q)
            finally:
                mgr.stop()

    def test_probe_t3_thread_busy_preserves_state_on_transient_rpc_error(self):
        class FlakyClient:
            def __init__(self):
                self.fail = False

            def call_tool(self, name, args):
                if self.fail:
                    raise RuntimeError("transient connection reset")
                return {
                    "thread": {"status": "running", "activeRunId": "run-1"},
                    "recentRuns": [{"runId": "run-1", "status": "running", "startedAt": 1700000000}],
                    "items": [],
                }

        with tempfile.TemporaryDirectory() as td:
            client = FlakyClient()
            tf = os.path.join(td, "t.json")
            chat_state._write_json_dict_atomic(tf, {"thread_id": "mcp:flaky-1"})
            adp = chat_mod.T3ClaudeAdapter(client=client, thread_file=tf)
            mgr = chat_mod.ChatManager(
                store=ChatHistoryStore(os.path.join(td, "h.jsonl")),
                engine_fn=lambda: "claude",
                claude_adapter=adp,
                t3_busy_cache_ttl=0.0,
            )
            try:
                q = mgr.subscribe()
                p1 = mgr._probe_t3_thread_busy("claude", force=True, emit_on_change=True)
                self.assertTrue(p1["busy"])

                # Transient RPC error should preserve busy=True and NOT emit a spurious idle event.
                client.fail = True
                p2 = mgr._probe_t3_thread_busy("claude", force=True, emit_on_change=True)
                self.assertTrue(p2["busy"])
                self.assertEqual(p2["active_run_id"], "run-1")
                self.assertTrue(q.empty())
                mgr.unsubscribe(q)
            finally:
                mgr.stop()

    def test_handle_new_clears_stale_external_progress_on_rotation(self):
        class RotatingAdapter:
            def rotate_thread(self, *, archive_old=True):
                return {"thread_id": "mcp:fresh-2"}

        with tempfile.TemporaryDirectory() as td:
            mgr = chat_mod.ChatManager(
                store=ChatHistoryStore(os.path.join(td, "h.jsonl")),
                engine_fn=lambda: "claude",
                claude_adapter=RotatingAdapter(),
            )
            try:
                with mgr._lock:
                    mgr._ext_progress["claude"] = {"engine": "claude", "started": 1.0, "steps": [{"text": "old"}]}
                    mgr._ext_stream["claude"] = {"id": "s1", "text": "old"}
                    mgr._ext_tail_state["claude"] = {"thread_id": "mcp:old-1", "run_id": "r1"}
                code, body = mgr.handle_new({})
                self.assertEqual(code, 200)
                self.assertEqual(body["thread_id"], "mcp:fresh-2")
                with mgr._lock:
                    self.assertNotIn("claude", mgr._ext_progress)
                    self.assertNotIn("claude", mgr._ext_stream)
                    self.assertNotIn("claude", mgr._ext_tail_state)
            finally:
                mgr.stop()

    def test_coordinator_fast_settling_primary_sets_checking_continuation(self):
        with tempfile.TemporaryDirectory() as td:
            ds = chat_mod.T3DeliveryStateStore(os.path.join(td, "d.json"))
            coord = chat_mod.T3RunCoordinator(ds)
            session = coord.begin_send("thr-1")
            # Primary run settles before register_run is called (while phase == "submitting").
            self.assertFalse(coord.on_run_settled("thr-1", "run-primary", "completed"))
            released = coord.register_run(session, "run-primary", is_primary=True)
            self.assertEqual(released, [])
            self.assertEqual(session.phase, "checking_continuation")

    def test_watcher_cleans_up_timed_out_ready_waiter(self):
        with tempfile.TemporaryDirectory() as td:
            ds = chat_mod.T3DeliveryStateStore(os.path.join(td, "d.json"))
            coord = chat_mod.T3RunCoordinator(ds)
            watcher = chat_mod.T3RunEventWatcher(
                get_watched_threads=lambda: {},
                coordinator=coord,
                delivery_store=ds,
                on_unsolicited_run=lambda *a: None,
            )
            # Don't start supervisor -> wait times out, waiter entry must be pruned.
            ok = watcher.register_external_watch("mcp:timeout-1", {"label": "x"}, ready_timeout=0.1)
            self.assertFalse(ok)
            self.assertEqual(len(watcher._external_ready_waiters), 0)

    def test_chat_manager_stop_unblocks_sse_subscribers(self):
        with tempfile.TemporaryDirectory() as td:
            mgr = chat_mod.ChatManager(
                store=ChatHistoryStore(os.path.join(td, "h.jsonl")),
                engine_fn=lambda: "claude",
            )
            q1 = mgr.subscribe()
            q2, _, _, _ = mgr.subscribe_with_replay()
            mgr.stop()
            self.assertIsNone(q1.get(timeout=1.0))
            self.assertIsNone(q2.get(timeout=1.0))


if __name__ == "__main__":
    unittest.main()
