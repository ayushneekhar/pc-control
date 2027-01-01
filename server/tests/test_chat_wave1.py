"""Tests for Wave 1 T3 Code Chat UI Adaptation backend plumbing."""

import json
import os
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import chat as chat_mod  # noqa: E402
import pcapi  # noqa: E402


class HtmlRenderAndStepParsingTests(unittest.TestCase):
    def test_extract_html_render_from_mcp_and_direct_items(self):
        item_mcp = {
            "type": "mcp_tool_call",
            "itemId": "item-html-1",
            "position": 14,
            "title": "html_render",
            "text": json.dumps(
                {
                    "toolName": "mcp_t3-code_html_render",
                    "input": {
                        "title": "CPU Trend",
                        "html": "<div><svg width='100' height='40'></svg></div>",
                        "height": 360,
                    },
                }
            ),
        }
        got = chat_mod.extract_html_render_from_activity_item(item_mcp)
        self.assertIsNotNone(got)
        self.assertEqual(got["id"], "item-html-1")
        self.assertEqual(got["title"], "CPU Trend")
        self.assertEqual(got["height"], 360)
        self.assertIn("<svg", got["html"])

        # Direct html_render item with out-of-bounds height clamped
        item_direct = {
            "type": "html_render",
            "position": 22,
            "title": "Huge Chart",
            "html": "<div>chart</div>",
            "height": 9999,
        }
        got2 = chat_mod.extract_html_render_from_activity_item(item_direct)
        self.assertEqual(got2["id"], "html-pos-22")
        self.assertEqual(got2["height"], 2000)

        # Path-based HTML file under /tmp
        with tempfile.NamedTemporaryFile("w", suffix=".html", dir="/tmp", delete=False) as tf:
            tf.write("<section>from file</section>")
            tmp_path = tf.name
        try:
            item_path = {
                "type": "dynamic_tool",
                "itemId": "item-path",
                "text": json.dumps(
                    {
                        "toolName": "html_render",
                        "arguments": {"title": "File Chart", "path": tmp_path, "height": 50},
                    }
                ),
            }
            got3 = chat_mod.extract_html_render_from_activity_item(item_path)
            self.assertEqual(got3["id"], "item-path")
            self.assertEqual(got3["height"], 80)  # clamped to min 80
            self.assertIn("from file", got3["html"])
        finally:
            os.unlink(tmp_path)

        # Deferred tool_call wrapper invoking html_render (used by Antigravity)
        item_wrapped = {
            "type": "dynamic_tool",
            "itemId": "item-wrapped-1",
            "title": "t3-code.tool_call",
            "text": json.dumps(
                {
                    "toolName": "t3-code.tool_call",
                    "input": {
                        "name": "html_render",
                        "arguments": {
                            "title": "Wrapped Chart",
                            "html": "<div>wrapped</div>",
                            "height": 340,
                        },
                    },
                }
            ),
        }
        got4 = chat_mod.extract_html_render_from_activity_item(item_wrapped)
        self.assertIsNotNone(got4)
        self.assertEqual(got4["id"], "item-wrapped-1")
        self.assertEqual(got4["title"], "Wrapped Chart")
        self.assertEqual(got4["height"], 340)
        self.assertIn("wrapped", got4["html"])

        # Dotted MCP tool name (actual T3 Code format: "t3-code.html_render")
        item_dotted = {
            "type": "dynamic_tool",
            "itemId": "item-dotted-1",
            "text": json.dumps(
                {
                    "toolName": "t3-code.html_render",
                    "input": {
                        "title": "Dotted Chart",
                        "html": "<div>dotted</div>",
                        "height": 365,
                    },
                }
            ),
        }
        got5 = chat_mod.extract_html_render_from_activity_item(item_dotted)
        self.assertIsNotNone(got5)
        self.assertEqual(got5["id"], "item-dotted-1")
        self.assertEqual(got5["title"], "Dotted Chart")
        self.assertEqual(got5["height"], 365)
        self.assertIn("dotted", got5["html"])

        # Non-html_render tool returns None
        self.assertIsNone(
            chat_mod.extract_html_render_from_activity_item(
                {
                    "type": "dynamic_tool",
                    "text": json.dumps({"toolName": "Read", "input": {"Path": "/tmp/a.py"}}),
                }
            )
        )

    def test_parse_t3_activity_step_structured_categories_and_shell_output(self):
        # Shell command with ANSI output and running/done status
        cmd_step = chat_mod.parse_t3_activity_step(
            {
                "type": "command_execution",
                "title": "Ran command",
                "status": "completed",
                "createdAt": 1700000000000,
                "completedAt": 1700000001250,
                "text": "$ pytest server/tests\n\x1b[32m12 passed\x1b[0m\n",
            }
        )
        self.assertIsNotNone(cmd_step)
        self.assertEqual(cmd_step["kind"], "tool")
        self.assertEqual(cmd_step["category"], "shell")
        self.assertEqual(cmd_step["toolName"], "Bash")
        self.assertEqual(cmd_step["command"], "pytest server/tests")
        self.assertEqual(cmd_step["output"], "12 passed")
        self.assertEqual(cmd_step["status"], "done")
        self.assertEqual(cmd_step["elapsedMs"], 1250)
        self.assertAlmostEqual(cmd_step["startedAt"], 1700000000.0)

        # Read / Edit / Search / Web / MCP / Reasoning categories
        cases = [
            ({"type": "dynamic_tool", "text": json.dumps({"toolName": "Read", "input": {"file_path": "/a/b.py"}})}, "read"),
            ({"type": "file_change", "text": "/a/b.py"}, "edit"),
            ({"type": "dynamic_tool", "text": json.dumps({"toolName": "Grep", "input": {"pattern": "foo"}})}, "search"),
            ({"type": "web_search", "title": "Web search"}, "web"),
            ({"type": "mcp_tool_call", "text": json.dumps({"toolName": "mcp__t3-code__html_render", "input": {}})}, "mcp"),
            ({"type": "reasoning", "text": "Checking files."}, "other"),
        ]
        for item, expected_cat in cases:
            step = chat_mod.parse_t3_activity_step(item)
            self.assertIsNotNone(step, f"Failed for {item}")
            self.assertEqual(step["category"], expected_cat)

        # In-progress and error statuses
        running_step = chat_mod.parse_t3_activity_step(
            {"type": "command_execution", "status": "in_progress", "text": "$ sleep 5"}
        )
        self.assertEqual(running_step["status"], "running")
        err_step = chat_mod.parse_t3_activity_step(
            {"type": "command_execution", "status": "failed", "text": "$ false\nexit 1"}
        )
        self.assertEqual(err_step["status"], "error")

    def test_parse_t3_reasoning_step_preserves_full_multiline_trace(self):
        long_thought = (
            "First sentence explaining the root cause in detail.\n\n"
            "Second paragraph inspecting WatchPlayerViewModel and SyncPlayManager "
            + ("with additional diagnostic context " * 15)
            + "\nFinal conclusion line."
        )
        step = chat_mod.parse_t3_activity_step(
            {"type": "reasoning", "status": "in_progress", "text": long_thought}
        )
        self.assertIsNotNone(step)
        self.assertEqual(step["kind"], "reasoning")
        self.assertEqual(step["summary"], "First sentence explaining the root cause in detail.")
        self.assertIn("Second paragraph inspecting WatchPlayerViewModel", step["fullText"])
        self.assertTrue(step["fullText"].endswith("Final conclusion line."))
        self.assertGreater(len(step["fullText"]), 500)

    def test_compute_followup_suggestions_disabled(self):
        self.assertEqual(chat_mod.compute_followup_suggestions("Timeout", is_error=True), [])
        self.assertEqual(chat_mod.compute_followup_suggestions("Done."), [])
        self.assertEqual(
            chat_mod.compute_followup_suggestions(
                "Pushed commit abc1234 and triggered GitHub Actions workflow run to build the APK.",
                progress={"steps": [{"category": "edit"}]},
            ),
            [],
        )
        self.assertEqual(
            chat_mod.compute_followup_suggestions(
                "Here is the weekly breakdown of CPU usage across your services over the last seven days.",
                html_renders=[{"id": "h1", "title": "CPU", "html": "<div></div>", "height": 300}],
            ),
            [],
        )


class ChatManagerWave1EndToEndTests(unittest.TestCase):
    def test_html_render_and_structured_steps_stream_and_persist(self):
        with tempfile.TemporaryDirectory() as tmp:
            tf = os.path.join(tmp, "claude-thread.json")
            with open(tf, "w", encoding="utf-8") as f:
                json.dump({"thread_id": "thr-wave1", "project_id": "proj-1"}, f)

            wait_calls = [0]

            class FakeT3:
                def call_tool(self, name, args=None):
                    args = args or {}
                    if name == "t3_thread_read" and args.get("view") == "messages":
                        if args.get("limit") == 1:
                            return {"thread": {"latestRunId": "r-prev"}, "items": [{"position": 5}]}
                        return {
                            "thread": {"latestRunId": "r-now", "status": "idle"},
                            "recentRuns": [{"runId": "r-now", "status": "completed"}],
                            "items": [
                                {"position": 6, "type": "user_message", "runId": "r-now", "text": "show chart"},
                                {
                                    "position": 9,
                                    "type": "assistant_message",
                                    "runId": "r-now",
                                    "itemId": "msg-a-1",
                                    "text": "Committed the chart update and triggered GitHub Actions CI run.",
                                },
                            ],
                        }
                    if name == "t3_thread_read" and args.get("view") == "activity":
                        return {
                            "items": [
                                {
                                    "position": 7,
                                    "itemId": "step-shell-1",
                                    "runId": "r-now",
                                    "type": "command_execution",
                                    "status": "completed",
                                    "createdAt": 1700000000000,
                                    "completedAt": 1700000000800,
                                    "text": "$ git diff --stat\n server/chat.py | 12 +++",
                                },
                                {
                                    "position": 8,
                                    "itemId": "step-html-1",
                                    "runId": "r-now",
                                    "type": "mcp_tool_call",
                                    "status": "completed",
                                    "title": "html_render",
                                    "text": json.dumps(
                                        {
                                            "toolName": "mcp_t3-code_html_render",
                                            "input": {
                                                "title": "Build Timing",
                                                "html": "<div id='chart'>42s</div>",
                                                "height": 320,
                                            },
                                        }
                                    ),
                                },
                            ],
                            "hasMore": False,
                        }
                    if name == "t3_thread_send":
                        return {"runId": "r-now"}
                    if name == "t3_thread_wait":
                        wait_calls[0] += 1
                        if wait_calls[0] == 1:
                            return {"timedOut": True, "runId": "r-now"}
                        return {"status": "completed", "runId": "r-now"}
                    return {}

            adapter = chat_mod.T3ClaudeAdapter(
                client=FakeT3(),
                thread_file=tf,
                poll_wait_ms=10,
                activity_poll_interval_s=0.0,
            )
            store = chat_mod.ChatHistoryStore(os.path.join(tmp, "history.jsonl"))
            mgr = chat_mod.ChatManager(
                store=store,
                claude_adapter=adapter,
                gemini_adapter=adapter,
                engine_fn=lambda: "claude",
                progress_min_interval=0.0,
                watch_t3_events=False,
            )
            q = mgr.subscribe()
            try:
                code, res = mgr.handle_send({"text": "show chart", "client_id": "cid-w1"})
                self.assertEqual(code, 202)
                self.assertTrue(mgr.wait_idle(timeout=5.0))

                events = []
                while not q.empty():
                    events.append(q.get_nowait())

                delta_events = [p for ev, p in events if ev == "delta"]
                self.assertTrue(
                    any(d.get("htmlRenders") and d["htmlRenders"][0]["title"] == "Build Timing" for d in delta_events),
                    f"Expected htmlRenders in delta events, got: {delta_events}",
                )

                code_m, msgs_res = mgr.handle_get_messages({})
                self.assertEqual(code_m, 200)
                assist = [m for m in msgs_res["messages"] if m["role"] == "assistant"][-1]
                self.assertEqual(len(assist.get("htmlRenders") or []), 1)
                self.assertEqual(assist["htmlRenders"][0]["title"], "Build Timing")
                self.assertEqual(assist["htmlRenders"][0]["height"], 320)
                self.assertFalse(assist.get("suggestions"))

                steps = assist["progress"]["steps"]
                shell_step = next(s for s in steps if s.get("category") == "shell")
                self.assertEqual(shell_step["toolName"], "Bash")
                self.assertEqual(shell_step["command"], "git diff --stat")
                self.assertIn("server/chat.py", shell_step["output"])
                self.assertEqual(shell_step["status"], "done")
                self.assertEqual(shell_step["elapsedMs"], 800)
            finally:
                mgr.unsubscribe(q)
                mgr.stop()


class ChatWave1HttpEndpointsTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.token = "wave1-secret-token"
        self.token_file = os.path.join(self.tmp.name, "chat-token")
        with open(self.token_file, "w", encoding="utf-8") as f:
            f.write(self.token)

        self.t3_calls = []

        class MockT3:
            def __init__(self, calls):
                self.calls = calls

            def call_tool(self, name, args=None):
                args = dict(args or {})
                self.calls.append((name, args))
                if name == "t3_thread_read":
                    tid = args.get("threadId")
                    if tid == "missing-thr":
                        raise RuntimeError("Thread not found")
                    return {
                        "thread": {
                            "threadId": tid,
                            "title": "Build Wave 1",
                            "status": "running" if tid == "thr-working" else "idle",
                            "activeRunId": "run-live" if tid == "thr-working" else None,
                            "modelSelection": {"provider": "claude", "model": "claude-opus-5-5"},
                        },
                        "recentRuns": [
                            {
                                "runId": "run-live" if tid == "thr-working" else "run-1",
                                "status": "running" if tid == "thr-working" else "completed",
                                "durationMs": 4200,
                            }
                        ],
                        "items": [
                            {"itemId": "u1", "type": "user_message", "text": "Fix bug", "createdAt": 1700000000000},
                            {
                                "itemId": "a1",
                                "type": "assistant_message",
                                "text": "Fixed the bug and ran tests.",
                                "createdAt": 1700000004000,
                            },
                        ],
                    }
                if name == "t3_pending_request":
                    act = args.get("action")
                    if act == "list":
                        return {"requests": ["req-1"]}
                    if act == "read":
                        return {
                            "requestId": args.get("requestId"),
                            "questions": [{"question": "Deploy now?", "options": ["Yes", "No"]}],
                        }
                    if act == "respond":
                        return {"accepted": True, "requestId": args.get("requestId")}
                if name == "t3_queue":
                    act = args.get("action")
                    if act == "list":
                        return {"items": [{"queuedRunId": "q-1", "text": "Follow up"}]}
                    return {"ok": True, "action": act, "queuedRunId": args.get("queuedRunId")}
                return {}

        tf = os.path.join(self.tmp.name, "claude-thread.json")
        with open(tf, "w", encoding="utf-8") as f:
            json.dump({"thread_id": "thr-active", "project_id": "proj-1"}, f)

        adapter = chat_mod.T3ClaudeAdapter(client=MockT3(self.t3_calls), thread_file=tf)
        store = chat_mod.ChatHistoryStore(os.path.join(self.tmp.name, "history.jsonl"))
        self.mgr = chat_mod.ChatManager(
            store=store,
            claude_adapter=adapter,
            gemini_adapter=adapter,
            engine_fn=lambda: "claude",
            watch_t3_events=False,
        )

        self.patches = [
            mock.patch.object(pcapi, "_chat_manager", return_value=self.mgr),
            mock.patch.object(chat_mod, "CHAT_TOKEN_FILE", self.token_file),
        ]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.mgr.stop()
        self.tmp.cleanup()

    def _req(self, method, path, body=None):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Authorization": f"Bearer {self.token}"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read().decode("utf-8"))

    def test_t3_thread_peek_endpoint(self):
        code, body = self._req("GET", "/pc/api/chat/t3-thread")
        self.assertEqual(code, 400)

        code, body = self._req("GET", "/pc/api/chat/t3-thread?threadId=missing-thr")
        self.assertEqual(code, 404)

        code, body = self._req("GET", "/pc/api/chat/t3-thread?threadId=thr-working")
        self.assertEqual(code, 200)
        self.assertEqual(body["status"], "working")
        self.assertEqual(body["title"], "Build Wave 1")
        self.assertEqual(body["model"], "claude-opus-5-5")
        self.assertEqual(body["elapsedMs"], 4200)
        self.assertEqual(len(body["messages"]), 2)

        code, body2 = self._req("GET", "/pc/api/chat/t3-thread?threadId=thr-done")
        self.assertEqual(code, 200)
        self.assertEqual(body2["status"], "completed")
        self.assertIn("Fixed the bug", body2["lastAssistantMessage"])

    def test_pending_requests_and_queue_endpoints(self):
        code, body = self._req("GET", "/pc/api/chat/pending-requests")
        self.assertEqual(code, 200)
        self.assertEqual(body["threadId"], "thr-active")
        self.assertEqual(len(body["requests"]), 1)
        self.assertEqual(body["requests"][0]["requestId"], "req-1")

        code, bad = self._req("POST", "/pc/api/chat/pending-requests/respond", {"requestId": "req-1"})
        self.assertEqual(code, 400)

        code, resp = self._req(
            "POST",
            "/pc/api/chat/pending-requests/respond",
            {"requestId": "req-1", "answers": {"0": "Yes"}},
        )
        self.assertEqual(code, 200)
        self.assertTrue(resp["result"]["accepted"])

        code, qres = self._req("GET", "/pc/api/chat/queue")
        self.assertEqual(code, 200)
        self.assertEqual(len(qres["items"]), 1)
        self.assertEqual(qres["items"][0]["queuedRunId"], "q-1")

        code, bad_q = self._req("POST", "/pc/api/chat/queue/action", {"action": "edit", "queuedRunId": "q-1"})
        self.assertEqual(code, 400)

        code, ok_edit = self._req(
            "POST",
            "/pc/api/chat/queue/action",
            {"action": "edit", "queuedRunId": "q-1", "text": "Updated follow-up"},
        )
        self.assertEqual(code, 200)
        self.assertEqual(ok_edit["action"], "edit")

        code, ok_steer = self._req(
            "POST",
            "/pc/api/chat/queue/action",
            {"action": "promote_to_steer", "queuedRunId": "q-1", "targetRunId": "r-live"},
        )
        self.assertEqual(code, 200)
        self.assertEqual(ok_steer["action"], "promote_to_steer")


if __name__ == "__main__":
    unittest.main()
