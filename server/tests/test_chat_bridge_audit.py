"""Regression tests for the PC Control Chat & T3 Code Bridge audit and optimization pass."""

from __future__ import annotations

import http.server
import io
import json
import os
import socket
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

_SERVER_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _SERVER_DIR not in sys.path:
    sys.path.insert(0, _SERVER_DIR)

import chat as chat_mod
import pcapi
import t3client
import t3rpc
from chat.adapter import T3ThreadAdapter
from chat.delivery import T3DeliveryStateStore, T3RunCoordinator
from chat.state import active_engine
from chat.watcher import T3RunEventWatcher


class _MiniMcpHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):  # noqa: A002
        return

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
        req_id = body.get("id", 1)
        resp = {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {"structuredContent": {"ok": True, "port": self.server.server_port}},
        }
        raw = json.dumps(resp).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def _write_test_creds(directory: str) -> str:
    creds = Path(directory) / "credentials.json"
    creds.write_text(
        json.dumps({"mcpOAuth": {"t3|test": {"accessToken": "tok-test-1"}}}),
        encoding="utf-8",
    )
    return str(creds)


class T3ClientPortRediscoveryAndSseTests(unittest.TestCase):
    def test_t3client_rediscovers_rotated_port_after_connection_refused(self):
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _MiniMcpHandler)
        new_port = srv.server_port
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            s.bind(("127.0.0.1", 0))
            dead_port = s.getsockname()[1]
            s.close()

            with tempfile.TemporaryDirectory() as td:
                creds = _write_test_creds(td)
                rt = Path(td) / "server-runtime.json"
                rt.write_text(
                    json.dumps({"origin": f"http://127.0.0.1:{dead_port}"}),
                    encoding="utf-8",
                )
                with t3client.T3Client(credentials_file=creds, runtime_file=rt, timeout=2.0) as cli:
                    self.assertEqual(cli._port, dead_port)
                    # Simulate T3 server restarting on new_port.
                    rt.write_text(
                        json.dumps({"origin": f"http://127.0.0.1:{new_port}"}),
                        encoding="utf-8",
                    )
                    res = cli.call_tool("t3_thread_read", {"threadId": "thr-1"})
                    self.assertEqual(res, {"ok": True, "port": new_port})
                    self.assertEqual(cli._port, new_port)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_t3client_post_rpc_does_not_retry_on_timeout(self):
        with tempfile.TemporaryDirectory() as td:
            creds = _write_test_creds(td)
            cli = t3client.T3Client(mcp_url="http://127.0.0.1:19999/mcp", credentials_file=creds)
            attempts = 0

            class _TimeoutConn:
                sock = object()

                def request(self, *a, **kw):
                    nonlocal attempts
                    attempts += 1
                    raise TimeoutError("read timed out")

                def close(self):
                    pass

            cli._acquire_conn = lambda force_fresh=False: (_TimeoutConn(), True)
            cli._release_conn = lambda c: None
            with self.assertRaisesRegex(RuntimeError, "timed out"):
                cli._post_rpc(
                    {"jsonrpc": "2.0", "id": 1, "method": "tools/call"},
                    token="tok-test-1",
                    method_name="tools/call",
                )
            self.assertEqual(attempts, 1)

    def test_stream_events_exits_cleanly_on_idle_read_timeout(self):
        class _IdleTimeoutResp:
            def __init__(self):
                self._lines = [
                    b'data: {"method":"notifications/events/active","params":{"cursor":"c1"}}\n',
                    b"\n",
                ]
                self.closed = False

            def readline(self):
                if self._lines:
                    return self._lines.pop(0)
                raise socket.timeout("timed out")

            def close(self):
                self.closed = True

        with tempfile.TemporaryDirectory() as td:
            creds = _write_test_creds(td)
            cli = t3client.T3Client(mcp_url="http://127.0.0.1:3773/mcp", credentials_file=creds)
            fake_resp = _IdleTimeoutResp()
            with mock.patch.object(t3client.urllib.request, "urlopen", return_value=fake_resp):
                events = list(cli.stream_events("thread.run_settled", {"threadIds": ["t1"]}, timeout=2.0))
            self.assertEqual(events, [("notifications/events/active", {"cursor": "c1"})])
            self.assertTrue(fake_resp.closed)

    def test_t3native_client_rediscovers_port_on_oserror(self):
        with tempfile.TemporaryDirectory() as td:
            rt = Path(td) / "server-runtime.json"
            rt.write_text(json.dumps({"origin": "http://127.0.0.1:3773"}), encoding="utf-8")
            client = t3rpc.T3NativeClient(runtime_file=str(rt))
            self.assertEqual(client.base_url, "http://127.0.0.1:3773")

            # Rotate runtime file to 3779; first HTTP call raises ConnectionRefusedError,
            # triggering re-discovery and a clean retry on 3779.
            rt.write_text(json.dumps({"origin": "http://127.0.0.1:3779"}), encoding="utf-8")
            seen_urls: list[str] = []

            class _FakeHttpResp:
                def __enter__(self):
                    return self

                def __exit__(self, *a):
                    return False

                def read(self):
                    return json.dumps({"projection": {"ok": True}}).encode("utf-8")

            def _fake_urlopen(req, timeout=8.0):
                seen_urls.append(req.full_url)
                if ":3773" in req.full_url:
                    raise ConnectionRefusedError("old port dead")
                return _FakeHttpResp()

            with mock.patch.object(client, "_get_token", return_value="tok-native"), \
                 mock.patch.object(t3rpc.urllib.request, "urlopen", side_effect=_fake_urlopen):
                res = client.get_thread_projection("thr-1")
            self.assertEqual(res, {"ok": True})
            self.assertEqual(len(seen_urls), 2)
            self.assertIn(":3773", seen_urls[0])
            self.assertIn(":3779", seen_urls[1])
            self.assertEqual(client.base_url, "http://127.0.0.1:3779")


class WatcherIsolationTests(unittest.TestCase):
    def test_external_watch_add_and_remove_does_not_reconnect_main_chat_stream(self):
        class _TrackingClient:
            supports_multi_event_streams = False

            def __init__(self):
                self._lock = threading.Lock()
                self.opens: list[tuple[str, tuple[str, ...]]] = []
                self.chat_stream_opened = threading.Event()
                self.chat_stream_closed = threading.Event()

            def stream_events(self, event_name, arguments, *, cursor=None, stop_event=None, timeout=90.0, on_open=None):
                tids = tuple(sorted((arguments or {}).get("threadIds") or []))
                with self._lock:
                    self.opens.append((event_name, tids))
                is_chat = "mcp:main-chat" in tids
                if on_open is not None:
                    on_open(self)
                yield "notifications/events/active", {"cursor": "cur-chat-1" if is_chat else "cur-ext-1"}
                if is_chat:
                    self.chat_stream_opened.set()
                try:
                    while stop_event is None or not stop_event.is_set():
                        time.sleep(0.02)
                finally:
                    if is_chat:
                        self.chat_stream_closed.set()

            def close(self):
                pass

        with tempfile.TemporaryDirectory() as td:
            store = T3DeliveryStateStore(os.path.join(td, "delivery.json"))
            coord = T3RunCoordinator(store)
            cli = _TrackingClient()

            class _FakeAdapter:
                client = cli

            watcher = T3RunEventWatcher(
                get_watched_threads=lambda: {"mcp:main-chat": ("gemini", _FakeAdapter())},
                coordinator=coord,
                delivery_store=store,
                on_unsolicited_run=lambda *a: None,
                on_external_event=lambda *a: None,
                reconnect_base_s=0.05,
                stream_timeout_s=5.0,
            )
            watcher.start()
            try:
                self.assertTrue(cli.chat_stream_opened.wait(timeout=3.0))
                time.sleep(0.05)
                self.assertEqual(store.get_stream_cursor(["mcp:main-chat"]), "cur-chat-1")
                chat_gen_before = watcher.diagnostics()["chat_watch_generation"]

                # Add and remove multiple external watches -> main chat SSE MUST stay untouched!
                self.assertTrue(watcher.register_external_watch("mcp:child-1", {"label": "c1"}, ready_timeout=3.0))
                self.assertTrue(watcher.register_external_watch("mcp:child-2", {"label": "c2"}, ready_timeout=3.0))
                watcher.unregister_external_watch("mcp:child-1")
                watcher.unregister_external_watch("mcp:child-2")
                time.sleep(0.1)

                self.assertFalse(cli.chat_stream_closed.is_set(), "Main chat SSE was torn down by external watch churn!")
                chat_opens = [x for x in cli.opens if "mcp:main-chat" in x[1]]
                self.assertEqual(len(chat_opens), 1)
                self.assertEqual(watcher.diagnostics()["chat_watch_generation"], chat_gen_before)
                self.assertGreater(watcher.diagnostics()["ext_watch_generation"], 0)
                self.assertEqual(store.get_stream_cursor(["mcp:main-chat"]), "cur-chat-1")
            finally:
                watcher.stop(timeout=2.0)


class DeliveryStoreAndStateCacheTests(unittest.TestCase):
    def test_delivery_store_prunes_old_threads_preserving_active_and_submitted(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "delivery.json")
            store = T3DeliveryStateStore(path, max_threads=8)
            store.set_stream_cursor(["t-active"], "cur-1")
            store.record_consumed("t-active", run_ids=["r-active"])
            store.record_submitted("t-pending", "r-pending", user_id="u-1")
            for i in range(15):
                store.record_consumed(f"t-{i}", run_ids=[f"r-{i}"])

            raw = json.loads(Path(path).read_text(encoding="utf-8"))
            threads = raw["threads"]
            # Must keep protected/submitted + latest MRU threads, bounded by max_threads.
            self.assertLessEqual(len(threads), 8)
            self.assertIn("t-active", threads)
            self.assertIn("t-pending", threads)
            self.assertIn("t-14", threads)
            self.assertNotIn("t-0", threads)
            self.assertEqual(store.last_delivered_run_id("t-14"), "r-14")
            self.assertIsNone(store.last_delivered_run_id("t-missing"))

            # Reloading an oversized file from disk also prunes cleanly while preserving protected threads.
            oversized = {
                "threads": {f"old-{i}": {"delivered_run_ids": [f"r-{i}"]} for i in range(30)},
                "stream_cursor": "cur-x",
                "stream_thread_ids": ["old-0"],
                "external_watches": {},
            }
            Path(path).write_text(json.dumps(oversized), encoding="utf-8")
            reloaded = T3DeliveryStateStore(path, max_threads=8)
            self.assertLessEqual(len(reloaded._threads), 8)
            self.assertEqual(reloaded.last_delivered_run_id("old-0"), "r-0")
            self.assertEqual(reloaded.last_delivered_run_id("old-29"), "r-29")
            self.assertIsNone(reloaded.last_delivered_run_id("old-1"))

    def test_active_engine_stat_cache_and_invalidation(self):
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "engine"
            p.write_text("gemini\n", encoding="utf-8")
            self.assertEqual(active_engine(str(p)), "gemini")

            # Second call hits stat cache without reading file contents.
            with mock.patch("builtins.open", side_effect=AssertionError("should use stat cache")):
                self.assertEqual(active_engine(str(p)), "gemini")

            # Atomic update invalidates cache immediately.
            tmp = Path(td) / "engine.tmp"
            tmp.write_text("codex\n", encoding="utf-8")
            os.replace(tmp, p)
            self.assertEqual(active_engine(str(p)), "codex")


class AdapterAndExternalTailTests(unittest.TestCase):
    def test_poll_activity_cursor_does_not_stall_when_next_position_trails(self):
        pages_requested: list[int] = []

        class _FakeClient:
            def call_tool(self, name, args):
                assert name == "t3_thread_read"
                after = int(args.get("afterPosition", -1))
                pages_requested.append(after)
                if after == 0:
                    return {
                        "items": [{"position": 1, "type": "command_execution", "status": "completed", "title": "a"}],
                        "hasMore": True,
                        # Intentionally stale nextPosition equal to page_cursor!
                        "nextPosition": 0,
                    }
                return {
                    "items": [{"position": 2, "type": "command_execution", "status": "completed", "title": "b"}],
                    "hasMore": False,
                    "nextPosition": 2,
                }

        adapter = T3ThreadAdapter(client=_FakeClient())
        new_pos = adapter._poll_activity(
            "thr-1",
            after_pos=0,
            run_id=None,
            prev_latest_run_id=None,
            seen_items={},
            on_step=None,
            accepts_kw=False,
            accepts_pos3=False,
        )
        self.assertEqual(pages_requested, [0, 1])
        self.assertEqual(new_pos, 2)

    def test_external_tail_dedupes_send_file_deltas_keeps_reasoning_fulltext_and_paginates(self):
        with tempfile.TemporaryDirectory() as td:
            img_path = os.path.join(td, "chart.png")
            Path(img_path).write_bytes(b"\x89PNG\r\n\x1a\n" + b"\x00" * 32)
            raw_text = f"Here is the chart:\nSEND_FILE: {img_path}"

            class _FakeClient:
                def call_tool(self, name, args):
                    assert name == "t3_thread_read"
                    after = int(args.get("afterPosition", -1))
                    thread_hdr = {"status": "running", "activeRunId": "run-ext-1"}
                    if after == 0:
                        # Page 1: in_progress tool at pos 1 + reasoning item at pos 2, hasMore=True
                        return {
                            "thread": thread_hdr,
                            "items": [
                                {
                                    "position": 1,
                                    "itemId": "tool-1",
                                    "runId": "run-ext-1",
                                    "type": "command_execution",
                                    "status": "in_progress",
                                    "title": "Running build",
                                },
                                {
                                    "position": 2,
                                    "itemId": "reason-1",
                                    "runId": "run-ext-1",
                                    "type": "reasoning",
                                    "status": "completed",
                                    "text": "Deep reasoning paragraph explaining root cause and fix.",
                                },
                            ],
                            "hasMore": True,
                            "nextPosition": 2,
                        }
                    # Page 2: assistant text containing SEND_FILE
                    return {
                        "thread": thread_hdr,
                        "items": [
                            {
                                "position": 3,
                                "itemId": "asst-1",
                                "runId": "run-ext-1",
                                "type": "assistant_message",
                                "status": "in_progress",
                                "text": raw_text,
                            },
                        ],
                        "hasMore": False,
                        "nextPosition": 3,
                    }

            fake_client = _FakeClient()

            class _FakeAdapter:
                client = fake_client

                def active_thread_id(self):
                    return "mcp:main-chat"

            adapter = _FakeAdapter()
            mgr = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(os.path.join(td, "h.jsonl")),
                engine_fn=lambda: "gemini",
                gemini_adapter=adapter,
                claude_adapter=adapter,
                last_channel_file=os.path.join(td, "ch.json"),
                delivery_state_file=os.path.join(td, "delivery.json"),
                watch_t3_events=False,
            )
            try:
                # Seed max_position=0 so external tail paginates forward via afterPosition.
                mgr.delivery_store.record_consumed("mcp:main-chat", max_position=0)

                emitted: list[tuple[str, dict]] = []
                orig_emit = mgr._emit

                def _capture(ev, data):
                    emitted.append((ev, data))
                    orig_emit(ev, data)

                mgr._emit = _capture

                # First poll: paginates page 1 -> page 2, emits reasoning with fullText, emits 1 delta.
                mgr._tail_external_activity_once(
                    "gemini",
                    adapter,
                    fake_client,
                    "mcp:main-chat",
                    "run-ext-1",
                    busy_since=100.0,
                )
                deltas_1 = [d for ev, d in emitted if ev == "delta"]
                progs_1 = [d for ev, d in emitted if ev == "progress"]
                self.assertEqual(len(deltas_1), 1)
                self.assertNotIn("SEND_FILE:", deltas_1[0]["text"])
                self.assertTrue(progs_1)
                reasoning_steps = [
                    s for s in progs_1[-1]["progress"]["steps"] if s.get("kind") == "reasoning"
                ]
                self.assertEqual(len(reasoning_steps), 1)
                self.assertIn("root cause and fix", reasoning_steps[0].get("fullText", ""))

                # Second poll with identical raw_text: MUST NOT spam duplicate delta SSE!
                mgr._tail_external_activity_once(
                    "gemini",
                    adapter,
                    fake_client,
                    "mcp:main-chat",
                    "run-ext-1",
                    busy_since=100.0,
                )
                deltas_2 = [d for ev, d in emitted if ev == "delta"]
                self.assertEqual(len(deltas_2), 1)
            finally:
                mgr.stop()


class ChatManagerSseAndWakeSafetyTests(unittest.TestCase):
    def test_subscribe_with_replay_detects_server_boot_mismatch_even_when_seq_higher(self):
        with tempfile.TemporaryDirectory() as td:
            mgr = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(os.path.join(td, "h.jsonl")),
                engine_fn=lambda: "gemini",
                last_channel_file=os.path.join(td, "ch.json"),
                delivery_state_file=os.path.join(td, "delivery.json"),
                watch_t3_events=False,
            )
            try:
                for i in range(5):
                    mgr._emit("state", {"running": False, "engine": "gemini", "queued_ids": [], "ts": i})

                # Same boot, last_event_id=3 -> replays events 4 and 5, replay_gap=False.
                q1, replay1, gap1, seq1 = mgr.subscribe_with_replay(3, server_id=mgr._boot_id)
                mgr.unsubscribe(q1)
                self.assertFalse(gap1)
                self.assertEqual([ev_id for ev_id, _, _ in replay1], [4, 5])
                self.assertEqual(seq1, 5)

                # Different boot ID, even with last_event_id=3 < current_seq=5 -> MUST force replay_gap=True!
                q2, replay2, gap2, seq2 = mgr.subscribe_with_replay(3, server_id="deadbeef")
                mgr.unsubscribe(q2)
                self.assertTrue(gap2)
                self.assertEqual(replay2, [])
                self.assertEqual(seq2, 5)

                snap = mgr.snapshot_state()
                self.assertEqual(snap["server_id"], mgr._boot_id)
                code, msgs_body = mgr.handle_get_messages({})
                self.assertEqual(code, 200)
                self.assertEqual(msgs_body["server_id"], mgr._boot_id)
            finally:
                mgr.stop()

    def test_handle_send_emits_user_message_before_assistant_and_wake_preserves_queued_ids(self):
        with tempfile.TemporaryDirectory() as td:
            hold = threading.Event()
            started = threading.Event()

            class _SlowAdapter:
                def send(self, text, **kw):
                    started.set()
                    hold.wait(timeout=3.0)
                    return f"reply:{text}"

            mgr = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(os.path.join(td, "h.jsonl")),
                engine_fn=lambda: "gemini",
                gemini_adapter=_SlowAdapter(),
                claude_adapter=_SlowAdapter(),
                last_channel_file=os.path.join(td, "ch.json"),
                delivery_state_file=os.path.join(td, "delivery.json"),
                watch_t3_events=False,
            )
            try:
                q, _, _, _ = mgr.subscribe_with_replay()
                code, _ = mgr.handle_send({"text": "first prompt", "client_id": "c-1"})
                self.assertEqual(code, 202)
                self.assertTrue(started.wait(timeout=2.0))

                # Queue a second user message while first turn is running.
                code2, body2 = mgr.handle_send({"text": "queued follow-up", "client_id": "c-2"})
                self.assertEqual(code2, 202)
                queued_id = body2["user_message"]["id"]

                # Trigger a wake while running -> emitted "state" frame MUST preserve queued_ids!
                wcode, _ = mgr.handle_wake({"text": "child done", "label": "child"})
                self.assertEqual(wcode, 202)

                # emit_state_change() must also preserve queued_ids.
                mgr.emit_state_change(engine="gemini")

                hold.set()
                self.assertTrue(mgr.wait_idle(timeout=3.0))

                events = []
                while not q.empty():
                    events.append(q.get_nowait())
                mgr.unsubscribe(q)

                # First emitted event MUST be the user message for c-1 (never assistant/progress first).
                first_ev_name, first_ev_data = events[0][1], events[0][2]
                self.assertEqual(first_ev_name, "message")
                self.assertEqual(first_ev_data["message"]["role"], "user")
                self.assertEqual(first_ev_data["message"]["client_id"], "c-1")

                # Emitted running "state" frames from handle_wake and emit_state_change preserved queued_id.
                running_states = [
                    ev[2] for ev in events
                    if ev[1] == "state" and ev[2].get("running") is True
                ]
                self.assertGreaterEqual(len(running_states), 2)
                self.assertTrue(all(queued_id in (st.get("queued_ids") or []) for st in running_states))
            finally:
                hold.set()
                mgr.stop()


class NotifyHotPathTests(unittest.TestCase):
    def test_notify_wants_does_not_probe_push_or_echo_status(self):
        with tempfile.TemporaryDirectory() as td:
            push = mock.MagicMock()
            push.status.side_effect = AssertionError("Notify.wants must not call push.status()")
            echo = mock.MagicMock()
            echo.status.side_effect = AssertionError("Notify.wants must not call echo.status()")
            echo.is_configured.return_value = False
            notify = pcapi.Notify(push, data_dir=td, echo=echo)

            self.assertEqual(notify.wants("chat"), {"app": True, "echo": False})
            with self.assertRaises(StopIteration):
                notify.wants("nonexistent")

            # Direct update of settings file without invoking settings() (which intentionally calls push.status).
            with notify.lock:
                notify.s["categories"] = {"chat": {"app": False, "echo": False}}
            self.assertEqual(notify.wants("chat"), {"app": False, "echo": False})
            push.status.assert_not_called()
            echo.status.assert_not_called()


if __name__ == "__main__":
    unittest.main()
