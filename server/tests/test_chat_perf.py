"""Unit & regression tests for the PC Control Chat + T3 Bridge optimization pass."""

from __future__ import annotations

import concurrent.futures
import http.server
import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest import mock

_SERVER_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _SERVER_DIR not in sys.path:
    sys.path.insert(0, _SERVER_DIR)

import chat
import pcapi
import t3client


class T3ClientPerfTests(unittest.TestCase):
    def _make_mock_client(self, raw_bytes: bytes, content_type: str = "application/json") -> t3client.T3Client:
        class _FakeResp:
            status = 200
            reason = "OK"
            will_close = False

            def read(self):
                return raw_bytes

            def getheader(self, name, default=None):
                if name.lower() == "content-type":
                    return content_type
                return default

        class _FakeConn:
            sock = object()

            def request(self, *a, **kw):
                pass

            def getresponse(self):
                return _FakeResp()

            def close(self):
                pass

        cli = t3client.T3Client()
        cli._token = "test-token"
        cli._acquire_conn = lambda force_fresh=False: (_FakeConn(), True)
        cli._release_conn = lambda c: None
        return cli

    def test_call_tool_uses_structured_content_without_reparse(self):
        payload = {
            "jsonrpc": "2.0",
            "id": 1,
            "result": {
                "structuredContent": {"thread": {"status": "idle"}, "items": [{"position": 7}]},
                # If call_tool redundantly reparsed content[0].text, this would raise or return wrong data.
                "content": [{"type": "text", "text": "NOT_JSON_SHOULD_NOT_BE_PARSED"}],
            },
        }
        cli = self._make_mock_client(json.dumps(payload).encode("utf-8"))
        res = cli.call_tool("t3_thread_read", {"threadId": "thr-1"})
        self.assertEqual(res, {"thread": {"status": "idle"}, "items": [{"position": 7}]})

    def test_call_tool_handles_is_error_and_sse_fallback(self):
        err_payload = {
            "jsonrpc": "2.0",
            "id": 1,
            "result": {
                "isError": True,
                "structuredContent": {"ignored": True},
                "content": [{"type": "text", "text": "thread_not_found"}],
            },
        }
        cli_err = self._make_mock_client(json.dumps(err_payload).encode("utf-8"))
        with self.assertRaises(RuntimeError):
            cli_err.call_tool("t3_thread_read", {"threadId": "missing"})

        sse_body = (
            b"event: message\n"
            b'data: {"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"{\\"ok\\":true,\\"n\\":42}"}]}}\n\n'
        )
        cli_sse = self._make_mock_client(sse_body, content_type="text/event-stream")
        res = cli_sse.call_tool("t3_queue", {"action": "list"})
        self.assertEqual(res, {"ok": True, "n": 42})

    def test_list_t3_antigravity_instances_stat_cache_and_invalidation(self):
        with tempfile.TemporaryDirectory() as td:
            settings_path = Path(td) / "settings.json"
            providers_dir = Path(td) / "providers"
            settings_data = {
                "providerInstances": {
                    "antigravity-test": {
                        "driver": "antigravity",
                        "displayName": "Test Ultra",
                        "enabled": True,
                    }
                }
            }
            settings_path.write_text(json.dumps(settings_data), encoding="utf-8")

            t3client._INSTANCES_CACHE.clear()
            first = t3client.list_t3_antigravity_instances(
                settings_path, providers_dir, include_paths=True
            )
            self.assertEqual(len(first), 1)
            self.assertEqual(first[0]["id"], "antigravity-test")
            self.assertEqual(first[0]["label"], "Test Ultra")
            self.assertFalse(first[0]["signed_in"])
            token_path = Path(first[0]["token_path"])

            # Second call hits stat cache without calling json.loads again.
            with mock.patch.object(t3client.json, "loads", side_effect=AssertionError("should use cache")):
                second = t3client.list_t3_antigravity_instances(settings_path, providers_dir)
            self.assertEqual(second[0]["id"], "antigravity-test")
            self.assertFalse(second[0]["signed_in"])

            # Adding token file reflects live signed_in=True even while settings.json stays cached!
            token_path.parent.mkdir(parents=True, exist_ok=True)
            token_path.write_text("{}", encoding="utf-8")
            with mock.patch.object(t3client.json, "loads", side_effect=AssertionError("settings should stay cached")):
                third = t3client.list_t3_antigravity_instances(settings_path, providers_dir)
            self.assertTrue(third[0]["signed_in"])

            # Updating settings.json invalidates the stat cache.
            settings_data["providerInstances"]["antigravity-test"]["displayName"] = "Updated Ultra"
            settings_path.write_text(json.dumps(settings_data), encoding="utf-8")
            st = os.stat(settings_path)
            os.utime(settings_path, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000_000))
            fourth = t3client.list_t3_antigravity_instances(settings_path, providers_dir)
            self.assertEqual(fourth[0]["label"], "Updated Ultra")


class ChatStoreAndDeliveryPerfTests(unittest.TestCase):
    def test_chat_history_store_indices_and_search_consistency(self):
        with tempfile.TemporaryDirectory() as td:
            store = chat.ChatHistoryStore(os.path.join(td, "history.jsonl"))
            self.assertFalse(store.has_pending())
            self.assertEqual(store.latest_timestamp(), 0.0)

            u1 = store.append({"id": "u1", "role": "user", "text": "hello alpha", "created_at": 100.0, "status": "done"})
            a1 = store.append(
                {
                    "id": "a1",
                    "role": "assistant",
                    "reply_to": "u1",
                    "text": "",
                    "created_at": 101.0,
                    "status": "pending",
                }
            )
            self.assertTrue(store.has_pending())
            self.assertEqual(store.latest_timestamp(), 101.0)
            self.assertEqual(store.get_by_id("u1")["text"], "hello alpha")

            # Update pending -> done clears _pending_ids
            store.update("a1", status="done", text="reply beta")
            self.assertFalse(store.has_pending())
            hits, total = store.search("beta")
            self.assertEqual(total, 1)
            self.assertEqual([m["id"] for m in hits], ["a1"])

            # Update text invalidates cached search haystack
            store.update("a1", text="reply gamma")
            hits_old, total_old = store.search("beta")
            self.assertEqual((hits_old, total_old), ([], 0))
            hits_new, total_new = store.search("gamma")
            self.assertEqual(total_new, 1)
            self.assertEqual([m["id"] for m in hits_new], ["a1"])

            # Add more messages and verify O(1) slice lookups
            store.append({"id": "u2", "role": "user", "text": "second prompt", "created_at": 102.0, "status": "done"})
            store.append({"id": "a2", "role": "assistant", "reply_to": "u2", "text": "second reply", "created_at": 103.0, "status": "done"})
            after_u1, more_after, found_u1 = store.get_messages_after("u1", limit=10)
            self.assertTrue(found_u1)
            self.assertEqual([m["id"] for m in after_u1], ["a1", "u2", "a2"])
            self.assertFalse(more_after)

            before_a2, more_before = store.get_messages(limit=2, before="a2")
            self.assertEqual([m["id"] for m in before_a2], ["a1", "u2"])
            self.assertTrue(more_before)

            # Reposition u1 to end updates indices and max_ts
            store.reposition_to_end("u1", created_at=200.0)
            self.assertEqual(store.latest_timestamp(), 200.0)
            after_a2, _, found_a2 = store.get_messages_after("a2", limit=10)
            self.assertTrue(found_a2)
            self.assertEqual([m["id"] for m in after_a2], ["u1"])

            # Pending removal + delete keep indices exact
            store.append({"id": "p_del", "role": "assistant", "reply_to": "u1", "text": "", "created_at": 201.0, "status": "pending"})
            self.assertTrue(store.has_pending())
            removed_id = store.remove_pending_assistant_for("u1")
            self.assertEqual(removed_id, "p_del")
            self.assertFalse(store.has_pending())
            self.assertIsNone(store.get_by_id("p_del"))

            self.assertTrue(store.delete_message("u1"))
            self.assertIsNone(store.get_by_id("u1"))
            self.assertEqual(store.latest_timestamp(), 103.0)
            self.assertEqual(u1["id"], "u1")
            self.assertEqual(a1["id"], "a1")

    def test_delivery_store_cursor_coalescing_and_atomic_claim_consume(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "delivery.json")
            ds = chat.T3DeliveryStateStore(path, cursor_save_interval_s=60.0)
            save_calls = {"n": 0}
            orig_save = ds._save_locked

            def counted_save():
                save_calls["n"] += 1
                orig_save()

            ds._save_locked = counted_save

            # Burst of 10 cursor updates -> only 1 initial disk write; latest kept in memory.
            for i in range(10):
                ds.set_stream_cursor(["t1", "t2"], f"cur-{i}")
            self.assertEqual(save_calls["n"], 1)
            self.assertEqual(ds.get_stream_cursor(["t1", "t2"]), "cur-9")

            # Explicit flush persists the coalesced latest cursor.
            ds.flush()
            self.assertEqual(save_calls["n"], 2)
            ds_reloaded = chat.T3DeliveryStateStore(path)
            self.assertEqual(ds_reloaded.get_stream_cursor(["t1", "t2"]), "cur-9")

            # claim_messages_and_consume claims multiple groups + records run in 1 save.
            save_calls["n"] = 0
            claimed = ds.claim_messages_and_consume(
                "t1",
                [["m1", "m1_alt"], ["m2"], ["m1_alt"]],
                run_ids=["run-1"],
                all_message_ids=["m1", "m2", "m3"],
                max_position=42,
            )
            self.assertEqual(claimed, [0, 1])  # index 2 overlaps m1_alt
            self.assertEqual(save_calls["n"], 1)
            self.assertTrue(ds.has_run("t1", "run-1"))
            self.assertTrue(ds.has_any_message("t1", ["m3"]))
            self.assertEqual(ds.last_position("t1"), 42)


class ChatManagerAndHttpPerfTests(unittest.TestCase):
    def test_probe_t3_thread_busy_single_flight_coalescing(self):
        class SlowClient:
            def __init__(self):
                self.calls = 0
                self._lock = threading.Lock()

            def call_tool(self, name, args=None):
                with self._lock:
                    self.calls += 1
                time.sleep(0.03)
                return {
                    "thread": {"status": "idle", "latestRunId": "run-1"},
                    "items": [],
                    "recentRuns": [],
                }

        with tempfile.TemporaryDirectory() as td:
            cli = SlowClient()
            adp = chat.T3GeminiAdapter(client=cli, threads_file=os.path.join(td, "threads.json"))
            chat.write_engine_thread_state("gemini", {"thread_id": "thr-sf"}, threads_file=os.path.join(td, "threads.json"))
            mgr = chat.ChatManager(
                store=chat.ChatHistoryStore(os.path.join(td, "hist.jsonl")),
                engine_fn=lambda: "gemini",
                gemini_adapter=adp,
                claude_adapter=adp,
                delivery_state_file=os.path.join(td, "deliv.json"),
                uploads_dir=os.path.join(td, "uploads"),
                watch_t3_events=False,
            )
            try:
                with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
                    futs = [ex.submit(mgr._probe_t3_thread_busy, "gemini") for _ in range(4)]
                    results = [f.result() for f in futs]
                self.assertEqual(cli.calls, 1)
                for r in results:
                    self.assertFalse(r["busy"])
                    self.assertEqual(r["thread_id"], "thr-sf")
            finally:
                mgr.stop()

    def test_sse_preencoded_frame_cache_and_upload_index_and_etag_304(self):
        with tempfile.TemporaryDirectory() as td:
            uploads_dir = os.path.join(td, "uploads")
            mgr = chat.ChatManager(
                store=chat.ChatHistoryStore(os.path.join(td, "hist.jsonl")),
                engine_fn=lambda: "gemini",
                delivery_state_file=os.path.join(td, "deliv.json"),
                uploads_dir=uploads_dir,
                watch_t3_events=False,
            )
            try:
                q1, _, _, _ = mgr.subscribe_with_replay()
                q2, _, _, _ = mgr.subscribe_with_replay()
                mgr._emit("delta", {"id": "d1", "text": "hello world", "ts": 1})
                ev1 = q1.get_nowait()
                ev2 = q2.get_nowait()
                f1 = mgr.encode_sse_frame(*ev1)
                f2 = mgr.encode_sse_frame(*ev2)
                self.assertIs(f1, f2)  # exact same cached bytes object!
                self.assertIn(b"event: delta\n", f1)
                mgr.unsubscribe(q1)
                mgr.unsubscribe(q2)

                # Upload index hit & invalidation on delete
                code, meta = mgr.handle_upload_binary(b"png-bytes-123", name="snap.png", mime_type="image/png")
                self.assertEqual(code, 200)
                att_id = meta["id"]
                with mock.patch("os.listdir", side_effect=AssertionError("should use O(1) upload index")):
                    resolved = mgr._resolve_uploaded_file(att_id)
                self.assertIsNotNone(resolved)
                file_path, orig_name = resolved
                self.assertEqual(orig_name, "snap.png")

                # Real pcapi.H.do_GET ETag + If-None-Match 304 on /pc/api/chat/file/<att_id>
                class QuietHandler(pcapi.H):
                    def log_message(self, *args):
                        pass

                with mock.patch.object(pcapi, "_chat_manager", return_value=mgr), mock.patch.object(
                    pcapi, "get_allowed_logins", return_value={"test@local"}
                ):
                    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), QuietHandler)
                    port = srv.server_address[1]
                    t = threading.Thread(target=srv.serve_forever, daemon=True)
                    t.start()
                    try:
                        url = f"http://127.0.0.1:{port}/pc/api/chat/file/{att_id}"
                        req1 = urllib.request.Request(url, headers={"Tailscale-User-Login": "test@local"})
                        with urllib.request.urlopen(req1, timeout=5) as resp:
                            self.assertEqual(resp.status, 200)
                            etag = resp.headers.get("ETag")
                            self.assertEqual(etag, f'"{att_id}"')
                            self.assertIn("immutable", resp.headers.get("Cache-Control", ""))
                            self.assertEqual(resp.read(), b"png-bytes-123")

                        req304 = urllib.request.Request(
                            url,
                            headers={"Tailscale-User-Login": "test@local", "If-None-Match": etag},
                        )
                        with self.assertRaises(urllib.error.HTTPError) as ctx:
                            urllib.request.urlopen(req304, timeout=5)
                        self.assertEqual(ctx.exception.code, 304)
                        self.assertEqual(ctx.exception.headers.get("ETag"), etag)
                    finally:
                        srv.shutdown()
                        srv.server_close()

                # Deleting file cleanly invalidates upload index
                os.remove(file_path)
                self.assertIsNone(mgr._resolve_uploaded_file(att_id))
            finally:
                mgr.stop()

    def test_claude_email_stat_cache_and_invalidation(self):
        with tempfile.TemporaryDirectory() as td:
            cpath = os.path.join(td, ".claude.json")
            with open(cpath, "w", encoding="utf-8") as f:
                json.dump({"oauthAccount": {"emailAddress": "one@example.com"}}, f)

            pcapi._CLAUDE_EMAIL_CACHE.clear()
            self.assertEqual(pcapi._read_claude_email(cpath), "one@example.com")
            with mock.patch.object(pcapi, "_read_json_file", side_effect=AssertionError("should hit stat cache")):
                self.assertEqual(pcapi._read_claude_email(cpath), "one@example.com")

            with open(cpath, "w", encoding="utf-8") as f:
                json.dump({"oauthAccount": {"emailAddress": "two@example.com"}}, f)
            st = os.stat(cpath)
            os.utime(cpath, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000_000))
            self.assertEqual(pcapi._read_claude_email(cpath), "two@example.com")

    def test_poll_activity_skips_finalized_items_behind_in_progress(self):
        class FakeClient:
            def call_tool(self, name, args=None):
                return {
                    "items": [
                        {
                            "itemId": "it-1",
                            "position": 1,
                            "type": "command_execution",
                            "status": "in_progress",
                            "text": "$ sleep 10",
                        },
                        {
                            "itemId": "it-2",
                            "position": 2,
                            "type": "command_execution",
                            "status": "completed",
                            "text": "$ echo done\ndone",
                        },
                    ],
                    "hasMore": False,
                }

        adp = chat.T3GeminiAdapter(client=FakeClient())
        seen_items: dict[str, str] = {}
        seen_done: set[str] = set()
        steps: list[tuple[str, str]] = []
        parse_calls: list[str] = []
        orig_parse = chat.parse_t3_activity_step

        def spy_parse(item, *a, **kw):
            parse_calls.append(str(item.get("itemId")))
            return orig_parse(item, *a, **kw)

        with mock.patch.object(chat, "parse_t3_activity_step", side_effect=spy_parse):
            adp._poll_activity(
                "thr-1",
                after_pos=0,
                run_id=None,
                prev_latest_run_id=None,
                seen_items=seen_items,
                on_step=lambda text, kind: steps.append((text, kind)),
                accepts_kw=False,
                accepts_pos3=False,
                seen_done_items=seen_done,
            )
            self.assertEqual(parse_calls, ["it-1", "it-2"])
            self.assertIn("it-2", seen_done)
            self.assertNotIn("it-1", seen_done)

            parse_calls.clear()
            adp._poll_activity(
                "thr-1",
                after_pos=0,
                run_id=None,
                prev_latest_run_id=None,
                seen_items=seen_items,
                on_step=lambda text, kind: steps.append((text, kind)),
                accepts_kw=False,
                accepts_pos3=False,
                seen_done_items=seen_done,
            )
            # Second poll re-parses only the in_progress item; skips already-done it-2!
            self.assertEqual(parse_calls, ["it-1"])


if __name__ == "__main__":
    unittest.main()
