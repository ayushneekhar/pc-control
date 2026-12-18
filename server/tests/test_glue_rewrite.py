"""Tests for Glue & Orchestration Stack Rewrite Phases 1-3:
- Stateless MCP 2026-07-28 t3client.py + list_t3_antigravity_instances + OAuth expiry reader
- Unified chat-threads.json with seamless legacy migration
- Native POST /pc/api/chat/wake + wake-pending.jsonl spool drain
- Native POST /pc/api/chat/watch-thread (zero-TOCTOU SSE registration + run_settled & needs_input)
- origin ('app'|'wake') & channel-aware delivery (FCM push + SSE metadata)
- T3OAuthExpiryWatcher (72h / 24h / 4h / expired deduped alerts)
- Direct in-process server/usage.py (no tmux, no subprocess fork)
"""

from __future__ import annotations

import hashlib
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

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import chat as chat_mod  # noqa: E402
import pcapi  # noqa: E402
import t3client as t3client_mod  # noqa: E402
import usage as usage_mod  # noqa: E402


class _RecordingNotify:
    def __init__(self) -> None:
        self.sent: list[tuple[str, str, str, dict]] = []

    def send_async(self, cat: str, title: str, body: str, **kw) -> None:
        self.sent.append((cat, title, body, kw))

    def send(self, cat: str, title: str, body: str, **kw) -> tuple[int, dict]:
        self.sent.append((cat, title, body, kw))
        return 200, {"ok": True}


class StatelessT3ClientTests(unittest.TestCase):
    def test_stateless_tools_call_and_list_with_401_reload_and_zero_initialize(self):
        received: list[tuple[dict, dict]] = []
        auth_state = {"valid": "tok-v2"}

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, fmt, *args):
                pass

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(n).decode("utf-8"))
                hdrs = {k.lower(): v for k, v in self.headers.items()}
                received.append((hdrs, body))
                if hdrs.get("authorization") != f"Bearer {auth_state['valid']}":
                    out = b'{"error":"unauthorized"}'
                    self.send_response(401)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(out)))
                    self.end_headers()
                    self.wfile.write(out)
                    return
                if body.get("method") == "tools/list":
                    resp = {"jsonrpc": "2.0", "id": body["id"], "result": {"tools": [{"name": "t3_ping"}]}}
                else:
                    resp = {
                        "jsonrpc": "2.0",
                        "id": body["id"],
                        "result": {"content": [{"type": "text", "text": json.dumps({"pong": True})}]},
                    }
                out = json.dumps(resp).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                creds = Path(tmp) / "creds.json"
                creds.write_text(
                    json.dumps({"mcpOAuth": {"t3|abc": {"accessToken": "tok-v1", "expiresAt": 1798540788613}}}),
                    encoding="utf-8",
                )
                self.assertEqual(t3client_mod.read_t3_oauth_expiry_ms(creds), 1798540788613)
                client = t3client_mod.T3Client(
                    mcp_url=f"http://127.0.0.1:{srv.server_address[1]}/mcp",
                    credentials_file=str(creds),
                )
                # Prime stale token, then update credentials on disk before calling.
                with client._lock:
                    client._token = "tok-v1"
                creds.write_text(
                    json.dumps({"mcpOAuth": {"t3|abc": {"accessToken": "tok-v2", "expiresAt": 1798540788613}}}),
                    encoding="utf-8",
                )
                res = client.call_tool("t3_ping", {"a": 1})
                self.assertEqual(res, {"pong": True})
                tools = client.list_tools()
                self.assertEqual(tools, [{"name": "t3_ping"}])

                # Never sent initialize or mcp-session-id!
                methods = [b.get("method") for _, b in received]
                self.assertNotIn("initialize", methods)
                self.assertNotIn("notifications/initialized", methods)
                for hdrs, body in received:
                    self.assertNotIn("mcp-session-id", hdrs)
                    self.assertEqual(hdrs.get("mcp-protocol-version"), "2026-07-28")
                    meta = (body.get("params") or {}).get("_meta") or {}
                    self.assertEqual(meta.get("io.modelcontextprotocol/protocolVersion"), "2026-07-28")
        finally:
            srv.shutdown()
            srv.server_close()

    def test_list_t3_antigravity_instances_shared_helper(self):
        with tempfile.TemporaryDirectory() as tmp:
            settings = Path(tmp) / "settings.json"
            providers = Path(tmp) / "providers"
            settings.write_text(
                json.dumps(
                    {
                        "providerInstances": {
                            "antigravity": {"driver": "antigravity", "displayName": "AGY 1", "enabled": True},
                            "antigravity-2": {"driver": "antigravity", "displayName": "AGY 2", "enabled": True},
                            "antigravity-off": {"driver": "antigravity", "displayName": "Off", "enabled": False},
                            "claudeAgent": {"driver": "claude", "displayName": "Claude", "enabled": True},
                        }
                    }
                ),
                encoding="utf-8",
            )
            h2 = hashlib.sha256(b"antigravity-2").hexdigest()
            tok2 = providers / h2 / "antigravity-acp" / "antigravity-oauth-token"
            tok2.parent.mkdir(parents=True)
            tok2.write_text('{"access_token":"x"}', encoding="utf-8")

            rows = t3client_mod.list_t3_antigravity_instances(
                settings, providers, email_map={"antigravity-2": "u2@example.com"}
            )
            self.assertEqual([r["id"] for r in rows], ["antigravity", "antigravity-2"])
            self.assertFalse(rows[0]["signed_in"])
            self.assertTrue(rows[1]["signed_in"])
            self.assertEqual(rows[1]["email"], "u2@example.com")
            self.assertNotIn("token_path", rows[0])

            rows_with_paths = t3client_mod.list_t3_antigravity_instances(
                settings, providers, include_paths=True
            )
            self.assertEqual(rows_with_paths[1]["token_path"], tok2)


class UnifiedThreadsOriginWakeWatchTests(unittest.TestCase):
    def test_unified_chat_threads_migrates_legacy_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            unified = Path(tmp) / "chat-threads.json"
            leg_gem = Path(tmp) / "t3-thread.json"
            leg_cld = Path(tmp) / "claude-t3-thread.json"
            leg_gem.write_text(json.dumps({"thread_id": "mcp:gem-1", "project_id": "p1"}), encoding="utf-8")
            leg_cld.write_text(json.dumps({"thread_id": "mcp:cld-1", "project_id": "p1"}), encoding="utf-8")

            g = chat_mod.read_engine_thread_state("gemini", threads_file=str(unified), legacy_thread_file=str(leg_gem))
            c = chat_mod.read_engine_thread_state("claude", threads_file=str(unified), legacy_thread_file=str(leg_cld))
            self.assertEqual(g["thread_id"], "mcp:gem-1")
            self.assertEqual(c["thread_id"], "mcp:cld-1")

            saved = json.loads(unified.read_text(encoding="utf-8"))
            self.assertEqual(saved["gemini"]["thread_id"], "mcp:gem-1")
            self.assertEqual(saved["claude"]["thread_id"], "mcp:cld-1")

            # Subsequent write updates only one engine without clobbering the other.
            chat_mod.write_engine_thread_state("gemini", {"thread_id": "mcp:gem-2"}, threads_file=str(unified))
            saved2 = json.loads(unified.read_text(encoding="utf-8"))
            self.assertEqual(saved2["gemini"]["thread_id"], "mcp:gem-2")
            self.assertEqual(saved2["claude"]["thread_id"], "mcp:cld-1")

    def test_origin_channel_delivery_fcm_gating_and_wake_spool(self):
        class FakeAdapter:
            def __init__(self, tag: str) -> None:
                self.tag = tag
                self.prompts: list[str] = []

            def send(self, text: str, **kw) -> str:
                self.prompts.append(text)
                return f"{self.tag} reply to: {text[:40]}"

        with tempfile.TemporaryDirectory() as tmp:
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "history.jsonl"))
            last_ch = os.path.join(tmp, "last-channel.json")
            spool = os.path.join(tmp, "wake-pending.jsonl")
            notify = _RecordingNotify()
            eng_box = ["gemini"]
            gem = FakeAdapter("gem")
            cld = FakeAdapter("cld")
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: eng_box[0],
                gemini_adapter=gem,
                claude_adapter=cld,
                notify=notify,
                last_channel_file=last_ch,
                wake_pending_file=spool,
            )
            try:
                # 1. Deprecated telegram origin is rejected cleanly
                code, _ = mgr.handle_send({"text": "hello from tg", "origin": "telegram"})
                self.assertEqual(code, 400)

                # 2. App send -> records channel='app', sends FCM push
                code, ares = mgr.handle_send({"text": "hello from app", "origin": "app"})
                self.assertEqual(code, 202)
                self.assertEqual(ares["user_message"]["origin"], "app")
                self.assertEqual(ares["user_message"]["channel"], "app")
                self.assertTrue(mgr.wait_idle(timeout=3.0))
                self.assertEqual(len(notify.sent), 1)
                self.assertEqual(mgr._read_last_channel(), "app")

                # 3. Wake without explicit channel defaults to 'app' and works on Claude too
                eng_box[0] = "claude"
                code, wres = mgr.handle_wake({"label": "ci-job", "exit_code": 0, "duration_s": 12.3, "output_tail": "all green"})
                self.assertEqual(code, 202)
                self.assertEqual(wres["engine"], "claude")
                self.assertEqual(wres["channel"], "app")
                self.assertTrue(mgr.wait_idle(timeout=3.0))
                self.assertEqual(len(cld.prompts), 1)
                self.assertIn('<wake label="ci-job" exit_code="0" duration_s="12.3" channel="app">all green</wake>', cld.prompts[0])
                self.assertEqual(len(notify.sent), 2)

                # 4. Spooled wake-pending.jsonl drains cleanly on demand
                Path(spool).write_text(json.dumps({"label": "spooled-1", "note": "check logs"}) + "\n", encoding="utf-8")
                drained = mgr.drain_pending_wakes()
                self.assertEqual(drained, 1)
                self.assertTrue(mgr.wait_idle(timeout=3.0))
                self.assertEqual(Path(spool).read_text(encoding="utf-8"), "")
                self.assertEqual(len(notify.sent), 3)
            finally:
                mgr.stop()

    def test_watch_thread_zero_toctou_active_settled_needs_input_and_404(self):
        class FakeStreamClient:
            def __init__(self) -> None:
                self.thread_states: dict[str, dict] = {}
                self.stream_calls: list[tuple[str, list[str]]] = []
                self.read_log: list[tuple[str, list[tuple[str, list[str]]]]] = []
                self._lock = threading.Lock()
                self._queues: list[tuple[str, set[str], "list"]] = []
                self._cond = threading.Condition(self._lock)

            def call_tool(self, name: str, arguments: dict | None = None) -> dict:
                args = arguments or {}
                if name == "t3_thread_read":
                    tid = str(args.get("threadId") or "")
                    with self._lock:
                        self.read_log.append((tid, list(self.stream_calls)))
                        st = self.thread_states.get(tid)
                    if st is None:
                        raise RuntimeError("T3 tool error on t3_thread_read: thread_not_found")
                    return {"thread": dict(st), "items": []}
                return {}

            def emit_event(self, event_name: str, data: dict) -> None:
                with self._lock:
                    for ev, tids, buf in self._queues:
                        if ev == event_name and (not tids or data.get("threadId") in tids):
                            buf.append(("notifications/events/event", {"data": data}))
                    self._cond.notify_all()

            def stream_events(self, event_name, arguments, *, cursor=None, stop_event=None, timeout=90.0, on_open=None):
                tids = set(arguments.get("threadIds") or [])
                buf: list = []
                entry = (event_name, tids, buf)
                with self._lock:
                    self.stream_calls.append((event_name, sorted(tids)))
                    self._queues.append(entry)
                if on_open is not None:
                    on_open(self)
                yield "notifications/events/active", {}
                try:
                    while stop_event is None or not stop_event.is_set():
                        with self._lock:
                            if not buf:
                                self._cond.wait(timeout=0.05)
                            items = list(buf)
                            buf.clear()
                        for it in items:
                            yield it
                finally:
                    with self._lock:
                        if entry in self._queues:
                            self._queues.remove(entry)

            def close(self) -> None:
                with self._lock:
                    self._cond.notify_all()

        class FakeAdapter:
            def __init__(self, client) -> None:
                self.client = client
                self.prompts: list[str] = []

            def active_thread_id(self) -> str:
                return "mcp:main-chat"

            def send(self, text: str, **kw) -> str:
                self.prompts.append(text)
                return "acknowledged wake"

        with tempfile.TemporaryDirectory() as tmp:
            client = FakeStreamClient()
            client.thread_states["mcp:active-1"] = {"status": "running", "activeRunId": "r1", "pendingRequestCount": 0}
            client.thread_states["mcp:done-1"] = {"status": "completed", "activeRunId": None, "pendingRequestCount": 0}
            client.thread_states["mcp:ask-1"] = {"status": "running", "activeRunId": "r2", "pendingRequestCount": 1}

            adapter = FakeAdapter(client)
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                engine_fn=lambda: "gemini",
                gemini_adapter=adapter,
                claude_adapter=adapter,
                last_channel_file=os.path.join(tmp, "ch.json"),
                watch_t3_events=True,
            )
            try:
                # 1. Missing thread returns 404 and unregisters watch
                code, body = mgr.handle_watch_thread({"thread_id": "mcp:missing"})
                self.assertEqual(code, 404)
                self.assertNotIn("mcp:missing", mgr._event_watcher.list_external_watches())

                # 2. Active thread registers SSE BEFORE t3_thread_read (zero TOCTOU!)
                code, body = mgr.handle_watch_thread({"thread_id": "mcp:active-1", "label": "build-job"})
                self.assertEqual(code, 200)
                self.assertTrue(body["watching"])
                self.assertFalse(body["already_settled"])
                # Verify both run_settled and needs_input streams included mcp:active-1 BEFORE read!
                read_entry = [sc for tid, sc in client.read_log if tid == "mcp:active-1"][-1]
                self.assertTrue(any(ev == "thread.run_settled" and "mcp:active-1" in tids for ev, tids in read_entry))
                self.assertTrue(any(ev == "thread.needs_input" and "mcp:active-1" in tids for ev, tids in read_entry))

                # Transition thread state to completed, then fire SSE thread.run_settled -> triggers wake turn!
                client.thread_states["mcp:active-1"] = {"status": "completed", "activeRunId": None, "pendingRequestCount": 0}
                client.emit_event("thread.run_settled", {"threadId": "mcp:active-1", "status": "completed"})
                deadline = time.monotonic() + 3.0
                while not adapter.prompts and time.monotonic() < deadline:
                    time.sleep(0.02)
                self.assertTrue(mgr.wait_idle(timeout=3.0))
                self.assertEqual(len(adapter.prompts), 1)
                self.assertIn('thread_id="mcp:active-1"', adapter.prompts[0])
                self.assertIn('label="build-job"', adapter.prompts[0])

                # 3. Already-settled thread immediately triggers wake once
                code, body = mgr.handle_watch_thread({"thread_id": "mcp:done-1", "label": "fast-job"})
                self.assertEqual(code, 200)
                self.assertTrue(body["already_settled"])
                self.assertEqual(body["event"], "thread.run_settled")
                self.assertTrue(mgr.wait_idle(timeout=3.0))
                self.assertEqual(len(adapter.prompts), 2)

                # 4. Already-needs-input thread immediately triggers needs_input wake
                code, body = mgr.handle_watch_thread({"thread_id": "mcp:ask-1", "label": "ask-job"})
                self.assertEqual(code, 200)
                self.assertTrue(body["already_settled"])
                self.assertEqual(body["event"], "thread.needs_input")
                self.assertTrue(mgr.wait_idle(timeout=3.0))
                self.assertEqual(len(adapter.prompts), 3)
                self.assertIn('event="thread.needs_input"', adapter.prompts[2])

                # 5. Thread waiting on pendingBackgroundTasks stays watched (not prematurely settled)
                client.thread_states["mcp:bg-1"] = {
                    "status": "waiting",
                    "activeRunId": None,
                    "pendingRequestCount": 0,
                    "pendingBackgroundTasks": [{"taskId": "t1", "kind": "command", "description": "pytest"}],
                }
                code, body = mgr.handle_watch_thread({"thread_id": "mcp:bg-1", "label": "bg-job"})
                self.assertEqual(code, 200)
                self.assertTrue(body["watching"])
                self.assertFalse(body["already_settled"])
                mgr._event_watcher.unregister_external_watch("mcp:bg-1")
            finally:
                mgr.stop()

    def test_watch_thread_persists_across_restart_and_reconciles_settled(self):
        """Watches survive pc-api restart and immediately wake if settled while pc-api was restarting."""
        class FakeClient:
            def __init__(self) -> None:
                self.thread_states: dict[str, dict] = {}
                self._lock = threading.Lock()
                self._cond = threading.Condition(self._lock)
                self._queues: list[tuple[str, set[str], list]] = []

            def stream_events(self, event_name, arguments, *, cursor=None, stop_event=None, timeout=90.0, on_open=None):
                tids = set((arguments or {}).get("threadIds") or [])
                buf: list = []
                entry = (event_name, tids, buf)
                with self._lock:
                    self._queues.append(entry)
                if on_open is not None:
                    on_open(self)
                yield "notifications/events/active", {}
                try:
                    while stop_event is None or not stop_event.is_set():
                        with self._lock:
                            if not buf:
                                self._cond.wait(timeout=0.05)
                            items = list(buf)
                            buf.clear()
                        for it in items:
                            yield it
                finally:
                    with self._lock:
                        if entry in self._queues:
                            self._queues.remove(entry)

            def close(self) -> None:
                with self._lock:
                    self._cond.notify_all()

            def call_tool(self, name: str, args: dict):
                if name == "t3_thread_read":
                    tid = args["threadId"]
                    st = self.thread_states[tid]
                    return {"thread": dict(st, threadId=tid)}
                return {}

        class FakeAdapter:
            def __init__(self, client) -> None:
                self.client = client
                self.prompts: list[str] = []

            def active_thread_id(self) -> str:
                return "mcp:main-chat"

            def send(self, text: str, **kw) -> str:
                self.prompts.append(text)
                return "ok"

        with tempfile.TemporaryDirectory() as tmp:
            delivery_file = os.path.join(tmp, "delivery.json")
            hist_file = os.path.join(tmp, "h.jsonl")
            ch_file = os.path.join(tmp, "ch.json")

            c1 = FakeClient()
            c1.thread_states["mcp:job-finished-during-restart"] = {
                "status": "running",
                "activeRunId": "r1",
                "pendingRequestCount": 0,
            }
            c1.thread_states["mcp:job-still-running"] = {
                "status": "running",
                "activeRunId": "r2",
                "pendingRequestCount": 0,
            }
            a1 = FakeAdapter(c1)
            mgr1 = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(hist_file),
                engine_fn=lambda: "gemini",
                gemini_adapter=a1,
                claude_adapter=a1,
                last_channel_file=ch_file,
                delivery_state_file=delivery_file,
                watch_t3_events=True,
            )
            try:
                code1, b1 = mgr1.handle_watch_thread({"thread_id": "mcp:job-finished-during-restart", "label": "sniper"})
                code2, b2 = mgr1.handle_watch_thread({"thread_id": "mcp:job-still-running", "label": "opus"})
                self.assertEqual((code1, b1["watching"]), (200, True))
                self.assertEqual((code2, b2["watching"]), (200, True))
            finally:
                mgr1.stop()

            # Simulate pc-api restart: first thread settled while pc-api was down; second still running.
            c2 = FakeClient()
            c2.thread_states["mcp:job-finished-during-restart"] = {
                "status": "completed",
                "activeRunId": None,
                "pendingRequestCount": 0,
            }
            c2.thread_states["mcp:job-still-running"] = {
                "status": "running",
                "activeRunId": "r2",
                "pendingRequestCount": 0,
            }
            a2 = FakeAdapter(c2)
            mgr2 = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(hist_file),
                engine_fn=lambda: "gemini",
                gemini_adapter=a2,
                claude_adapter=a2,
                last_channel_file=ch_file,
                delivery_state_file=delivery_file,
                watch_t3_events=True,
            )
            try:
                deadline = time.monotonic() + 4.0
                while not a2.prompts and time.monotonic() < deadline:
                    time.sleep(0.05)
                self.assertTrue(mgr2.wait_idle(timeout=3.0))
                self.assertEqual(len(a2.prompts), 1)
                self.assertIn('thread_id="mcp:job-finished-during-restart"', a2.prompts[0])
                self.assertIn('label="sniper"', a2.prompts[0])
                remaining = mgr2._event_watcher.list_external_watches()
                self.assertNotIn("mcp:job-finished-during-restart", remaining)
                self.assertIn("mcp:job-still-running", remaining)
            finally:
                mgr2.stop()


class T3OAuthExpiryWatcherTests(unittest.TestCase):
    def test_alerts_at_72h_24h_4h_and_resets_on_new_token(self):
        with tempfile.TemporaryDirectory() as tmp:
            creds = Path(tmp) / "creds.json"
            state = Path(tmp) / "state.json"
            notify = _RecordingNotify()
            now_box = [1_700_000_000.0]

            exp1_s = now_box[0] + 100 * 3600  # 100h left -> no alert
            creds.write_text(json.dumps({"mcpOAuth": {"t3|x": {"expiresAt": int(exp1_s * 1000)}}}), encoding="utf-8")

            w = pcapi.T3OAuthExpiryWatcher(
                notify, credentials_file=str(creds), state_file=str(state), clock=lambda: now_box[0]
            )
            self.assertEqual(w.check_once(), [])

            # Drop to 60h left -> 72h tier fires once
            now_box[0] = exp1_s - 60 * 3600
            sent = w.check_once()
            self.assertEqual(len(sent), 1)
            self.assertEqual(sent[0][0], "72h")
            self.assertEqual(w.check_once(), [])  # deduped

            # Drop to 20h left -> 24h tier fires once
            now_box[0] = exp1_s - 20 * 3600
            sent = w.check_once()
            self.assertEqual(len(sent), 1)
            self.assertEqual(sent[0][0], "24h")
            self.assertEqual(w.check_once(), [])

            # Drop to 2h left -> 4h tier fires once
            now_box[0] = exp1_s - 2 * 3600
            sent = w.check_once()
            self.assertEqual(len(sent), 1)
            self.assertEqual(sent[0][0], "4h")

            # New token installed with new expiresAt -> state resets and fires again when <72h
            exp2_s = now_box[0] + 50 * 3600
            creds.write_text(json.dumps({"mcpOAuth": {"t3|x": {"expiresAt": int(exp2_s * 1000)}}}), encoding="utf-8")
            sent = w.check_once()
            self.assertEqual(len(sent), 1)
            self.assertEqual(sent[0][0], "72h")
            self.assertEqual(notify.sent[-1][0], "system")


class WakeWatchHttpAuthTests(unittest.TestCase):
    def test_wake_and_watch_require_local_token(self):
        saved = (pcapi.ALLOWED_LOGINS, pcapi.LOCAL_TOKEN_FILE, pcapi.CHAT)
        with tempfile.TemporaryDirectory() as tmp:
            tok_file = Path(tmp) / "local-token"
            tok_file.write_text("secret-local-tok\n", encoding="utf-8")
            pcapi.ALLOWED_LOGINS = {"me@example.com"}
            pcapi.LOCAL_TOKEN_FILE = str(tok_file)
            pcapi.CHAT = chat_mod.ChatManager(
                store=chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl")),
                engine_fn=lambda: "gemini",
                gemini_adapter=object(),
                claude_adapter=object(),
                last_channel_file=os.path.join(tmp, "ch.json"),
            )
            srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
            threading.Thread(target=srv.serve_forever, daemon=True).start()
            base = f"http://127.0.0.1:{srv.server_address[1]}"
            try:
                def call(method: str, path: str, body=None, headers=None):
                    req = urllib.request.Request(
                        base + path,
                        method=method,
                        headers={"Content-Type": "application/json", **(headers or {})},
                        data=json.dumps(body).encode() if body is not None else None,
                    )
                    try:
                        with urllib.request.urlopen(req, timeout=5) as r:
                            return r.status, json.load(r)
                    except urllib.error.HTTPError as e:
                        return e.code, json.load(e)

                # Rejected without local token (even with Tailscale header!)
                self.assertEqual(
                    call("POST", "/pc/api/chat/wake", {"label": "x", "dry_run": True}, {"Tailscale-User-Login": "me@example.com"})[0],
                    403,
                )
                self.assertEqual(
                    call("POST", "/pc/api/chat/watch-thread", {"thread_id": "mcp:1"}, {"Tailscale-User-Login": "me@example.com"})[0],
                    403,
                )
                self.assertEqual(
                    call("DELETE", "/pc/api/chat/watch-thread", {"thread_id": "mcp:1"}, {"Tailscale-User-Login": "me@example.com"})[0],
                    403,
                )
                # Accepted with local token
                code, del_res = call(
                    "DELETE",
                    "/pc/api/chat/watch-thread",
                    {"thread_id": "mcp:1"},
                    {"X-PC-Local-Token": "secret-local-tok"},
                )
                self.assertEqual(code, 200)
                self.assertTrue(del_res["ok"])
                self.assertEqual(del_res["thread_id"], "mcp:1")
                self.assertFalse(del_res["unwatched"])
                self.assertEqual(del_res["purged_wakes"], 0)
                code, res = call(
                    "POST",
                    "/pc/api/chat/wake",
                    {"label": "probe", "note": "hi", "dry_run": True},
                    {"X-PC-Local-Token": "secret-local-tok"},
                )
                self.assertEqual(code, 200)
                self.assertTrue(res["dry_run"])
                self.assertIn('label="probe"', res["prompt"])
            finally:
                pcapi.CHAT.stop()
                srv.shutdown()
                srv.server_close()
                pcapi.ALLOWED_LOGINS, pcapi.LOCAL_TOKEN_FILE, pcapi.CHAT = saved


class UsageModuleTests(unittest.TestCase):
    def test_direct_api_usage_module_no_tmux(self):
        self.assertFalse(hasattr(usage_mod, "_tmux_run"))
        self.assertFalse(hasattr(usage_mod, "_fetch_claude_tmux"))
        self.assertFalse(hasattr(usage_mod, "fetch_antigravity_usage"))

        sample_agy = {
            "quotaSummary": {
                "groups": [
                    {
                        "displayName": "Gemini Models",
                        "buckets": [
                            {"refreshWindowLabel": "5h", "remainingFraction": 0.85, "resetTime": "2099-01-01T05:00:00Z"},
                            {"refreshWindowLabel": "Weekly", "remainingFraction": 0.92, "resetTime": "2099-01-07T00:00:00Z"},
                        ],
                    }
                ]
            }
        }
        parsed = usage_mod.parse_agy_quota_status(sample_agy)
        self.assertEqual(parsed["source"], "api")
        self.assertEqual(parsed["sections"]["gemini"]["five_hour"]["remaining_pct"], 85.0)
        self.assertEqual(parsed["sections"]["gemini"]["weekly"]["remaining_pct"], 92.0)

        summary = usage_mod.format_usage_summary(
            {
                "antigravity_accounts": [
                    {"instance_id": "antigravity", "display_name": "Pro", "signed_in": True, "sections": parsed["sections"]}
                ],
                "claude": {
                    "signed_in": True,
                    "five_hour": {"remaining_pct": 70.0, "used_pct": 30.0, "refreshes_in": "2h"},
                    "weekly": {"remaining_pct": 80.0, "used_pct": 20.0, "refreshes_in": "4d"},
                },
                "opencode": {"deepseek": {"currency": "USD", "total_balance": 4.25}, "zen": {"status": "n/a"}},
            }
        )
        self.assertIn("Pro", summary)
        self.assertIn("Claude Code", summary)
        self.assertIn("$4.25", summary)


if __name__ == "__main__":
    unittest.main()
