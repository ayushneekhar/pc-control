"""Isolated member chat: history/SSE/thread isolation, RBAC, push targeting, and invisible quota fallback."""

import http.client
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import auth_users  # noqa: E402
import chat as chat_mod  # noqa: E402
import pcapi  # noqa: E402
from chat import member as member_mod  # noqa: E402

INSTANCES = [{"id": "antigravity", "signed_in": True}, {"id": "antigravity-7", "signed_in": True}]
KIRO_SELECTION = {
    "instanceId": "kiro",
    "model": "claude-opus-5.5",
    "options": {"reasoningEffort": "medium", "mode": "vibe"},
}


def usage(**five_hour):
    return {
        "accounts": [
            {"id": k.replace("_", "-"), "harness": "gemini", "signed_in": True,
             "five_hour": {"remaining_pct": v}, "weekly": {"remaining_pct": 80}}
            for k, v in five_hour.items()
        ]
    }


class FakeT3:
    """T3 as observed live: a failed wait carries no reason, `t3_thread_read` carries `lastErrorClass`."""

    def __init__(self, workspace, failures=None, partial=(), refuse_switch=()):
        self.workspace = workspace
        self.failures = failures or {}  # instance -> lastErrorClass
        self.partial = set(partial)  # instances that finish a tool step before failing
        self.refuse_switch = set(refuse_switch)
        self.calls = []
        self.threads = {}
        self.runs = {}
        self.lock = threading.RLock()

    def named(self, name):
        with self.lock:
            return [a for n, a in self.calls if n == name]

    def _start_run(self, tid, message):
        th = self.threads[tid]
        rid = f"run:{tid}:ordinal:{len(self.runs) + 1}"
        inst = th["selection"]["instanceId"]
        err = self.failures.get(inst)
        self.runs[rid] = {"status": "failed" if err else "completed", "error": err}
        th["latest"], th["error"] = rid, err

        def add(kind, **kw):
            th["items"].append({"itemId": f"{rid}:{kind}", "type": kind, "runId": rid, "status": "completed",
                                "position": len(th["items"]), **kw})

        add("user_message", text=message, creationSource="mcp", createdBy="agent")
        if err and inst in self.partial:
            add("command_execution", title="Bash", text="$ git status")
        if err:
            th["items"].append({"itemId": f"{rid}:e", "type": "error", "runId": rid, "status": "failed",
                                "position": len(th["items"]), "title": "Usage limit reached" if err == "usage_limit" else "Error",
                                "text": "You have reached your Antigravity quota for this period."
                                if err == "usage_limit" else "Verify your account to continue."})
        else:
            add("assistant_message", text=f"reply via {inst}", messageId=f"{rid}:m", textTruncated=False)
        return rid

    def call_tool(self, name, args=None, **_kw):
        args = args or {}
        with self.lock:
            self.calls.append((name, json.loads(json.dumps(args))))
            if name == "t3_project_list":
                return {"projects": [{"id": "proj", "workspaceRoot": self.workspace}]}
            if name == "t3_thread_launch":
                tid = f"thr-{len(self.threads) + 1}"
                self.threads[tid] = {"selection": args["modelSelection"], "items": [], "latest": None, "error": None}
                rid = self._start_run(tid, args["message"]) if args.get("message") else None
                return {"threadId": tid, "runId": rid}
            th = self.threads.get(args.get("threadId"))
            if name == "t3_thread_configure":
                if args["modelSelection"]["instanceId"] in self.refuse_switch:
                    raise RuntimeError("Provider switch refused")
                th["selection"] = args["modelSelection"]
                return {}
            if name == "t3_thread_send":
                return {"runId": self._start_run(args["threadId"], args["message"]), "status": "running"}
            if name == "t3_thread_wait":
                rid = args.get("runId") or th["latest"]
                return {"threadId": args["threadId"], "runId": rid, "status": self.runs[rid]["status"], "timedOut": False}
            if name == "t3_thread_read":
                items = th["items"]
                if args.get("view") == "messages":
                    items = [i for i in items if i["type"].endswith("_message")]
                if isinstance(args.get("afterPosition"), int):
                    items = [i for i in items if i["position"] > args["afterPosition"]]
                else:
                    items = list(reversed(items))[: args.get("limit") or 50]
                return {
                    "thread": {"status": "idle", "latestRunId": th["latest"], "lastErrorClass": th["error"]},
                    "recentRuns": [{"runId": r, "status": v["status"]} for r, v in self.runs.items()],
                    "items": [dict(i) for i in items],
                    "hasMore": False,
                }
            return {}


class PushStub:
    def __init__(self, tokens):
        self.tokens = tokens
        self.lock = threading.Lock()
        self.sent = []

    def configured(self):
        return True

    def enqueue(self, data, high=True, ttl=3600, target_app=None, user_id=None):
        self.sent.append((user_id, data))

    def notify(self, nid, title, body, extra=None):
        self.enqueue({"id": nid, "title": title, "body": body, **(extra or {})})


class MemberChatBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = os.path.realpath(self.tmp.name)
        self.threads_file = os.path.join(self.dir, "chat-threads.json")

    def make_member(self, t3, usage_data=None, **kw):
        mgr = member_mod.MemberChatManager(
            user_id="amrita", display_name="Amrita", data_dir=self.dir, threads_file=self.threads_file,
            workdir=self.dir, client=t3, usage_fn=lambda: usage_data, instances_fn=lambda: INSTANCES, **kw,
        )
        mgr.member_adapter.retry_delay = 0.0
        mgr.member_adapter.activity_poll_interval_s = 0.01
        self.addCleanup(mgr.stop)
        return mgr

    def ask(self, mgr, text):
        code, res = mgr.handle_send({"text": text})
        self.assertIn(code, (200, 202), res)
        self.assertTrue(mgr.wait_idle(timeout=10.0))
        return mgr.handle_get_messages({})[1]["messages"]


class RoutingTests(MemberChatBase):
    def test_first_message_launches_scoped_gemini_thread(self):
        t3 = FakeT3(self.dir)
        mgr = self.make_member(t3, usage(antigravity=20, antigravity_7=90))
        msgs = self.ask(mgr, "add Toit to places")
        self.assertEqual([m["text"] for m in msgs], ["add Toit to places", "reply via antigravity-7"])

        launch = t3.named("t3_thread_launch")[0]
        self.assertEqual(launch["title"], "PC Control Chat (Amrita)")
        self.assertEqual(launch["modelSelection"], {
            "instanceId": "antigravity-7", "model": "gemini-4-neon", "options": {"thought_level": "medium"}})
        prompt = launch["message"]
        for needle in ("Amrita", "role: member", "/pc/api/{places,movies,activities}", "NEVER run local Gradle",
                       "rootctl", "X-PC-Act-As: amrita", "Telegram"):
            self.assertIn(needle, prompt)
        self.assertTrue(prompt.endswith("add Toit to places"))

    def test_instance_choice(self):
        def router(data, instances=INSTANCES):
            return member_mod.MemberRouter(state_file=os.path.join(self.dir, "r.json"), usage_fn=lambda: data,
                                           instances_fn=lambda: instances)

        self.assertEqual(router(usage(antigravity=80, antigravity_7=2)).pick(), "antigravity")
        self.assertEqual(router(usage(antigravity=80, antigravity_7=30)).pick(), "antigravity")
        self.assertEqual(router(usage(antigravity=80, antigravity_7=30)).pick("antigravity-7"), "antigravity-7")
        self.assertEqual(router(None).pick(), "antigravity-7")
        self.assertEqual(router(None, []).pick(), "antigravity-7")
        self.assertEqual(router(usage(antigravity=1, antigravity_7=2)).pick(), "kiro")

        broken = router(None)
        broken.usage_fn = mock.Mock(side_effect=RuntimeError("down"))
        self.assertEqual(broken.pick(), "antigravity-7")

    def test_quota_failure_falls_back_to_kiro_without_a_trace(self):
        t3 = FakeT3(self.dir, failures={"antigravity-7": "usage_limit"})
        mgr = self.make_member(t3, usage(antigravity=20, antigravity_7=90))
        _, _, _, _ = mgr.subscribe_with_replay(None)
        msgs = self.ask(mgr, "what's downloading?")

        self.assertEqual([(m["role"], m["text"], m["status"]) for m in msgs],
                         [("user", "what's downloading?", "done"), ("assistant", "reply via kiro", "done")])
        self.assertEqual([c["modelSelection"] for c in t3.named("t3_thread_configure")], [KIRO_SELECTION])
        self.assertEqual(len(t3.named("t3_thread_launch")), 1)
        resent = t3.named("t3_thread_send")
        self.assertEqual(len(resent), 1)
        self.assertTrue(resent[0]["message"].startswith("[System context:"))  # new agent gets the guardrails again
        self.assertTrue(resent[0]["message"].endswith("what's downloading?"))
        wire = json.dumps([msgs, [list(e[1:]) for e in mgr._event_ring]]).lower()
        for leak in ("quota", "usage limit", "antigravity", "opus"):
            self.assertNotIn(leak, wire)

        # Later messages stay on the working provider with no new switch.
        self.assertEqual(self.ask(mgr, "thanks")[-1]["text"], "reply via kiro")
        self.assertEqual(len(t3.named("t3_thread_configure")), 1)

    def test_quota_mid_conversation_and_kiro_failure_reach_kiro_2(self):
        t3 = FakeT3(self.dir)
        mgr = self.make_member(t3)
        self.assertEqual(self.ask(mgr, "hi")[-1]["text"], "reply via antigravity-7")
        t3.failures = {"antigravity-7": "usage_limit", "kiro": "provider_error"}
        self.assertEqual(self.ask(mgr, "again")[-1]["text"], "reply via kiro-2")
        self.assertEqual([c["modelSelection"]["instanceId"] for c in t3.named("t3_thread_configure")], ["kiro", "kiro-2"])

    def test_refused_switch_is_not_ignored(self):
        t3 = FakeT3(self.dir, failures={"antigravity-7": "usage_limit"}, refuse_switch={"kiro"})
        mgr = self.make_member(t3)
        self.assertEqual(self.ask(mgr, "hi")[-1]["text"], "reply via kiro-2")

    def test_partial_work_is_continued_on_quota_but_not_repeated_on_other_errors(self):
        t3 = FakeT3(self.dir, failures={"antigravity-7": "usage_limit"}, partial={"antigravity-7"})
        mgr = self.make_member(t3)
        self.assertEqual(self.ask(mgr, "rename it")[-1]["text"], "reply via kiro")
        self.assertIn("do not repeat finished actions", t3.named("t3_thread_send")[0]["message"])

        t3b = FakeT3(self.dir, failures={"antigravity-7": "provider_error"}, partial={"antigravity-7"})
        adapter = member_mod.MemberThreadAdapter(
            user_id="amrita", display_name="Amrita", client=t3b, workdir=self.dir, retry_delay=0.0,
            thread_file=os.path.join(self.dir, "one.json"),
            router=member_mod.MemberRouter(state_file=os.path.join(self.dir, "r2.json"), instances_fn=lambda: INSTANCES))
        with self.assertRaisesRegex(RuntimeError, "try again in a few minutes"):
            adapter.send("rename it", on_step=lambda *a, **k: None)
        self.assertEqual(t3b.named("t3_thread_send"), [])

    def test_all_providers_exhausted_gives_neutral_error(self):
        t3 = FakeT3(self.dir, failures={k: "usage_limit" for k in ("antigravity", "antigravity-7", "kiro", "kiro-2")})
        last = self.ask(self.make_member(t3), "hi")[-1]
        self.assertEqual((last["status"], last["error"]), ("error", member_mod.MEMBER_ERROR_TEXT))
        self.assertEqual(len(t3.runs), 4)

    def test_stop_prevents_fallback_resend(self):
        t3 = FakeT3(self.dir, failures={"antigravity-7": "usage_limit"})
        adapter = self.make_member(t3).member_adapter
        with mock.patch.object(chat_mod.T3ThreadAdapter, "send", side_effect=RuntimeError("Assistant run failed: failed")):
            with self.assertRaises(RuntimeError):
                adapter.send("hi", is_stopped=lambda: True)
        self.assertEqual(t3.calls, [])

    def test_returns_to_gemini_after_reset_and_remembers_cooldown_across_restart(self):
        now = [1000.0]
        path = os.path.join(self.dir, "route.json")

        def router():
            return member_mod.MemberRouter(state_file=path, instances_fn=lambda: INSTANCES[1:], clock=lambda: now[0])

        r = router()
        until = r.mark_failed("antigravity-7", usage_limit=True, reset_at=5000.0)
        r.hold("kiro", until)
        self.assertEqual(router().pick("kiro"), "kiro")
        now[0] = 5001.0
        self.assertEqual(router().pick("kiro"), "antigravity-7")

    def test_new_chat_rotates_only_the_member_thread(self):
        Path(self.threads_file).write_text(json.dumps({"gemini": {"thread_id": "ayush-thread"}}))
        t3 = FakeT3(self.dir)
        mgr = self.make_member(t3)
        self.ask(mgr, "hi")
        code, res = mgr.handle_new({})
        self.assertEqual((code, res["thread_id"]), (200, "thr-2"))
        saved = json.loads(Path(self.threads_file).read_text())
        self.assertEqual(saved["gemini"], {"thread_id": "ayush-thread"})
        self.assertEqual(saved["member:amrita"]["thread_id"], "thr-2")


class IsolationTests(MemberChatBase):
    def test_state_files_are_separate_and_shared_wakes_are_left_alone(self):
        spool = os.path.join(self.dir, "wake-pending.jsonl")
        Path(spool).write_text('{"label":"ayush-job","note":"done"}\n')
        with mock.patch.object(chat_mod, "WAKE_PENDING_FILE", spool):
            mgr = self.make_member(FakeT3(self.dir))
            self.assertEqual(mgr.drain_pending_wakes(), 0)
        self.assertIn("ayush-job", Path(spool).read_text())
        self.assertEqual(mgr.store.path, os.path.join(self.dir, "chat-history-member-amrita.jsonl"))
        paths = {mgr.store.path, mgr.uploads_dir, mgr.last_channel_file, mgr.delivery_store.path}
        self.assertEqual(len(paths), 4)
        self.assertTrue(all("member" in os.path.basename(p) for p in paths))
        for bad in ("", "../ayush", "a/b", "A B"):
            with self.assertRaises(ValueError):
                member_mod.MemberChatManager(user_id=bad, display_name="x", data_dir=self.dir)

    def test_client_thread_ids_are_ignored(self):
        t3 = FakeT3(self.dir)
        mgr = self.make_member(t3)
        self.ask(mgr, "hi")
        t3.calls.clear()
        mgr.handle_get_queue({"threadId": ["ayush-thread"], "engine": ["claude"]})
        mgr.handle_get_pending_requests({"threadId": ["ayush-thread"]})
        mgr.handle_respond_pending_request({"threadId": "ayush-thread", "requestId": "r", "answers": {}})
        mgr.handle_queue_action({"threadId": "ayush-thread", "queuedRunId": "q", "action": "cancel"})
        self.assertGreaterEqual(len(t3.calls), 4)
        self.assertEqual({a.get("threadId") for _, a in t3.calls}, {"thr-1"})

    def test_shared_files_are_limited_to_safe_folders(self):
        mgr = self.make_member(FakeT3(self.dir))
        work = os.path.join(self.dir, "work")
        os.makedirs(os.path.join(work, ".git"))
        mgr.member_adapter.workdir = work
        inside, hidden = os.path.join(work, "shot.txt"), os.path.join(work, ".git", "config")
        link = os.path.join(work, "link.txt")
        for p in (inside, hidden):
            Path(p).write_text("x")
        os.symlink("/etc/hostname", link)
        self.assertIsNotNone(mgr._register_local_file(inside))
        for p in (hidden, link, "/etc/hostname", "/tmp/../etc/hostname"):
            self.assertIsNone(mgr._register_local_file(p), p)

    def test_replies_push_only_to_the_members_own_devices(self):
        for tokens, expected in (({"a": {"user_id": "ayush"}}, []),
                                 ({"a": {"user_id": "ayush"}, "b": {"user_id": "amrita"}}, ["amrita"])):
            push = PushStub(tokens)
            echo = mock.MagicMock()
            mgr = self.make_member(FakeT3(self.dir), notify=pcapi.Notify(push, data_dir=self.dir, echo=echo))
            mgr._push_reply("Gemini", "hello", message={"id": "m1", "text": "hello"})
            self.assertEqual([uid for uid, _ in push.sent], expected)
            self.assertTrue(all(d["title"] == "Assistant" for _, d in push.sent))
            echo.announce.assert_not_called()


class HttpTests(MemberChatBase):
    def setUp(self):
        super().setUp()
        self.auth = auth_users.AuthStore(users_path=os.path.join(self.dir, "users.json"),
                                         sessions_path=os.path.join(self.dir, "sessions.json"))
        self.auth.ensure_initialized()
        amrita = self.auth.member_principal("amrita", "user_session")
        self.member_t3 = FakeT3(self.dir)
        self.member = self.make_member(self.member_t3)

        class AdminAdapter:
            def send(self, text, *, fresh=False):
                return "ayush private reply"

        a = AdminAdapter()
        self.admin = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(os.path.join(self.dir, "chat-history.jsonl")), engine_fn=lambda: "gemini",
            gemini_adapter=a, claude_adapter=a, kiro_adapter=a, codex_adapter=a,
            uploads_dir=os.path.join(self.dir, "chat-uploads"), last_channel_file=os.path.join(self.dir, "lc.json"),
            wake_pending_file="")
        self.addCleanup(self.admin.stop)

        real_auth = self.auth
        fake_auth = mock.MagicMock(wraps=real_auth)
        fake_auth.authenticate_token.side_effect = lambda t: amrita if t == "pcc_u_amrita" else None
        for p in (
            mock.patch.object(pcapi, "CHAT", self.admin),
            mock.patch.object(pcapi, "MEMBER_CHATS", {"amrita": self.member}),
            mock.patch.object(pcapi, "_auth_users", return_value=fake_auth),
            mock.patch.object(pcapi, "get_allowed_logins", return_value={"ayush@tailnet"}),
            mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", os.path.join(self.dir, "local-token")),
        ):
            p.start()
            self.addCleanup(p.stop)
        self.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        self.amrita = {"Authorization": "Bearer pcc_u_amrita"}
        self.ayush = {"Tailscale-User-Login": "ayush@tailnet"}
        self.local = {"X-PC-Local-Token": pcapi.local_token()}

    def req(self, method, path, body=None, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.srv.server_address[1], timeout=5)
        try:
            data = json.dumps(body) if body is not None else None
            conn.request(method, "/pc" + path, body=data, headers={"Content-Type": "application/json", **(headers or {})})
            r = conn.getresponse()
            raw = r.read()
            try:
                return r.status, json.loads(raw)
            except ValueError:
                return r.status, raw
        finally:
            conn.close()

    def sse_snapshot_then(self, headers, action, marker):
        conn = http.client.HTTPConnection("127.0.0.1", self.srv.server_address[1], timeout=2)
        try:
            conn.request("GET", "/pc/api/chat/events", headers=headers)
            r = conn.getresponse()
            self.assertEqual(r.status, 200)
            buf = r.read1(65536)
            action()
            end = time.monotonic() + 2.0
            while marker not in buf and time.monotonic() < end:
                try:
                    buf += r.read1(65536)
                except TimeoutError:
                    break
            return buf.decode()
        finally:
            conn.close()

    def test_histories_search_and_new_chat_are_isolated(self):
        self.assertEqual(self.req("POST", "/api/chat/send", {"text": "ayush secret plan"}, self.ayush)[0], 202)
        self.assertEqual(self.req("POST", "/api/chat/send", {"text": "amrita movie idea"}, self.amrita)[0], 202)
        self.assertTrue(self.admin.wait_idle(5.0) and self.member.wait_idle(5.0))
        hers = json.dumps(self.req("GET", "/api/chat/messages", headers=self.amrita)[1])
        his = json.dumps(self.req("GET", "/api/chat/messages", headers=self.ayush)[1])
        self.assertIn("amrita movie idea", hers)
        self.assertNotIn("ayush", hers)
        self.assertIn("ayush secret plan", his)
        self.assertNotIn("amrita", his)
        code, found = self.req("GET", "/api/chat/search?q=secret", headers=self.amrita)
        self.assertEqual(code, 200)
        self.assertNotIn("ayush secret plan", json.dumps(found))
        before = len(self.admin.store.get_messages(limit=50)[0])
        self.assertEqual(self.req("POST", "/api/chat/new", {}, self.amrita)[0], 200)
        self.assertEqual(len(self.admin.store.get_messages(limit=50)[0]), before)

    def test_delete_only_affects_own_history(self):
        self.admin.store.append({"id": "mine", "role": "user"})
        self.member.store.append({"id": "hers", "role": "assistant"})
        self.assertEqual(self.req("DELETE", "/api/chat/messages/mine", headers=self.amrita)[0], 404)
        self.assertEqual(self.req("DELETE", "/api/chat/messages/hers", headers=self.amrita)[0], 200)
        self.assertIsNotNone(self.admin.store.get_by_id("mine"))
        self.assertIsNone(self.member.store.get_by_id("hers"))
        self.assertEqual(self.admin.store.deletion_sync()["deleted_ids"], [])

    def test_reactions_only_affect_own_history(self):
        self.admin.store.append({"id": "mine", "role": "user"})
        self.member.store.append({"id": "hers", "role": "assistant"})
        body = {"emoji": "\u2764\ufe0f"}
        noticed = threading.Event()
        with mock.patch.object(self.admin, "handle_wake") as admin_wake, \
                mock.patch.object(self.member, "handle_wake", side_effect=lambda b: noticed.set() or (202, {})):
            self.assertEqual(self.req("POST", "/api/chat/messages/mine/reaction", body, self.amrita)[0], 404)
            code, out = self.req("POST", "/api/chat/messages/hers/reaction", body, self.amrita)
            self.assertEqual((code, out["reactions"]), (200, ["\u2764\ufe0f"]))
            self.assertTrue(noticed.wait(2))
        admin_wake.assert_not_called()
        self.assertNotIn("reactions", self.admin.store.get_by_id("mine"))

    def test_sse_streams_are_isolated(self):
        def both():
            self.admin._emit("message", {"message": {"text": "ayush-live"}})
            self.member._emit("message", {"message": {"text": "amrita-live"}})

        hers = self.sse_snapshot_then(self.amrita, both, b"amrita-live")
        his = self.sse_snapshot_then(self.ayush, both, b"ayush-live")
        self.assertIn("amrita-live", hers)
        self.assertNotIn("ayush-live", hers)
        self.assertIn("ayush-live", his)
        self.assertNotIn("amrita-live", his)

    def test_uploads_are_isolated(self):
        code, up = self.req("POST", "/api/chat/upload", {"data_base64": "aGVsbG8=", "name": "a.txt"}, self.ayush)
        self.assertEqual(code, 200)
        self.assertEqual(self.req("GET", f"/api/chat/file/{up['id']}", headers=self.ayush)[0], 200)
        self.assertEqual(self.req("GET", f"/api/chat/file/{up['id']}", headers=self.amrita)[0], 404)
        self.assertEqual(self.req("POST", "/api/chat/send", {"text": "x", "attachments": [up["id"]]}, self.amrita)[0], 400)
        code, mine = self.req("POST", "/api/chat/upload", {"data_base64": "aGVsbG8=", "name": "b.txt"}, self.amrita)
        self.assertEqual(self.req("GET", f"/api/chat/file/{mine['id']}", headers=self.amrita)[0], 200)

    def test_member_endpoints_allowed_and_admin_controls_forbidden(self):
        for path in ("messages", "search?q=a", "pending-input", "pending-requests", "queue"):
            self.assertEqual(self.req("GET", f"/api/chat/{path}", headers=self.amrita)[0], 200, path)
        self.assertEqual(self.req("POST", "/api/chat/stop", {}, self.amrita)[0], 200)
        for method, path in (
            ("GET", "/api/agent"), ("GET", "/api/agent/settings"), ("POST", "/api/agent/settings"),
            ("GET", "/api/agent/usage"), ("GET", "/api/chat/agent"), ("POST", "/api/chat/agent"),
            ("POST", "/api/chat/agent/switch"), ("GET", "/api/chat/t3-thread?threadId=x"), ("POST", "/api/chat/push"),
            ("POST", "/api/chat/wake"), ("POST", "/api/chat/watch-thread"), ("GET", "/api/chat/watch-thread"),
            ("GET", "/api/chat/file/../messages"), ("POST", "/api/push/register"), ("GET", "/api/root/pending"),
        ):
            body = {} if method == "POST" else None
            self.assertEqual(self.req(method, path, body, self.amrita)[0], 403, f"{method} {path}")
        caps = auth_users.capabilities_for_role("member")
        self.assertEqual((caps["chat"], caps["agent"], caps["admin"]), (True, False, False))

    def test_job_attachments_stay_in_the_members_profile(self):
        body = {"text": "look", "job_attachments": [{"profile": "ayush", "job_id": 9}]}
        self.assertEqual(self.req("POST", "/api/chat/send", body, self.amrita)[0], 403)

    def test_act_as_only_lowers_local_token_rights(self):
        hdrs = {**self.local, "X-PC-Act-As": "amrita"}
        self.assertEqual(self.req("GET", "/api/auth/me", headers=hdrs)[1]["user_id"], "amrita")
        self.assertEqual(self.req("GET", "/api/agent/settings", headers=hdrs)[0], 403)
        for who in ("ayush", "nobody"):
            self.assertEqual(self.req("GET", "/api/auth/me", headers={**self.local, "X-PC-Act-As": who})[0], 403)
        # Ignored without the local token: a member session cannot become someone else.
        me = self.req("GET", "/api/auth/me", headers={**self.amrita, "X-PC-Act-As": "ayush"})
        self.assertEqual(me[1]["user_id"], "amrita")

    def test_background_callers_always_reach_the_admin_chat(self):
        token = auth_users.set_current_principal(self.auth.member_principal("amrita", "user_session"))
        try:
            self.assertIs(pcapi._chat_manager(), self.admin)
            self.assertIs(pcapi._request_chat_manager(), self.member)
        finally:
            auth_users.reset_current_principal(token)
        self.assertIs(pcapi._request_chat_manager(), self.admin)


if __name__ == "__main__":
    unittest.main()
