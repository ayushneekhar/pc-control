"""Background thread projection, ordered SSE changes and phone controls."""
import http.client
import json
import sys
import threading
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest.mock import Mock

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import chat
import pcapi


def worker(tid, parent="parent", relationship="subagent", **fields):
    return {"id": tid, "lineage": {"parentThreadId": parent, "relationshipToParent": relationship},
            "status": "running", **fields}


def delegate(tid):
    return {"kind": "subagent", "childThreadId": tid, "taskId": "task-" + tid}


class T3:
    def __init__(self):
        self.parent = {"id": "parent", "pendingBackgroundTasks": []}
        self.family = [self.parent]
        self.activity = {}
        self.calls = []
        self.commands = []
        self.watches = {}
        self.now = 100000

    def call_tool(self, name, args):
        self.calls.append((name, args))
        if name == "t3_thread_read":
            tid = args["threadId"]
            if tid == "parent":
                return {"thread": self.parent}
            return self.activity.get(tid, {"thread": {"status": "running", "createdAt": 60000}})
        assert name in ("task_cancel", "t3_thread_interrupt")
        return {}

    def call_rpc(self, name, args):
        if name == "orchestration.getThreadFamily":
            return {"threads": self.family}
        assert name == "orchestration.dispatchCommand"
        self.commands.append(args)

    def get_thread_projection(self, tid):
        return {"runtimeRequests": [{"id": "ask", "status": "pending"}],
                "turnItems": [{"type": "approval_request", "status": "waiting", "requestId": "ask"}]}


@pytest.fixture
def env(tmp_path):
    t3 = T3()
    thread = tmp_path / "thread.json"
    thread.write_text('{"thread_id":"parent"}')
    adapter = chat.T3GeminiAdapter(client=t3, thread_file=str(thread))
    mgr = chat.ChatManager(store=chat.ChatHistoryStore(str(tmp_path / "chat.jsonl")), gemini_adapter=adapter,
                           engine_fn=lambda: "gemini", native_client_factory=lambda: t3, clock=lambda: t3.now)
    mgr._event_watcher = Mock()
    mgr._event_watcher.list_external_watches.side_effect = lambda: dict(t3.watches)
    mgr._event_watcher.unregister_external_watch.side_effect = lambda tid: t3.watches.pop(tid, None) is not None
    mgr.handle_wake = Mock()
    try:
        yield mgr, t3
    finally:
        mgr.stop()


def refresh(mgr):
    return mgr.handle_get_threads({"force": ["1"]})[1]["threads"]


def test_projection_and_snapshots(env):
    mgr, t3 = env
    mgr.captains.threads["gemini"] = "parent"
    t3.parent["pendingBackgroundTasks"] = [delegate("both"), delegate("delegate"), delegate("parent"),
                                           {**delegate("cmd"), "kind": "command"}]
    t3.family += [
        worker("both", modelSelection={"model": "opus"}, providerInstanceId="claude", projectId="pc",
               latestRunStartedAt=98000, title="Native"),
        worker("child", "both", pendingRuntimeRequest={"id": "ask"}),
        worker("fork", relationship="fork"), worker("unrelated", "fork"),
        worker("expired", status="completed", latestRunCompletedAt=70000),
        worker("failed", status="failed", latestRunCompletedAt=95000),
        worker("done", status="completed", latestRunCompletedAt=99000),
    ]
    t3.watches = {tid: {"label": tid} for tid in ["both", "delegate", "watch", "parent"]}
    t3.activity["watch"] = {"thread": {"title": "Build", "model": "test", "createdAt": 80000,
                                       "providerInstanceId": "codex", "projectId": "app", "link": "link"},
                            "items": [{"type": "command_execution", "text": "$ test"}]}
    rows = mgr.handle_get_messages({})[1]["threads"]
    assert [r["thread_id"] for r in rows] == ["child", "delegate", "watch", "both", "done", "failed"]
    child, delegated, watch, both, done, failed = rows
    assert child["needs_input_id"] == "question:child:ask" and child["state"] == "needs_input"
    assert not child["can_stop"] and not child["can_unwatch"]
    assert both["source"] == "captain" and both["can_unwatch"] and both["task_id"] == "task-both"
    assert (both["project"], both["provider"], both["model"]) == ("pc", "claude", "opus")
    assert delegated["source"] == "delegate" and delegated["can_unwatch"]
    assert (watch["source"], watch["title"], watch["model"], watch["latest_step"]) == ("watch", "Build", "test", "$ test")
    assert watch["link"] == "link" and watch["can_stop"]
    assert done["state"] == "completed" and failed["state"] == "failed"
    assert mgr.snapshot_state()["threads"] == rows
    assert mgr.handle_get_messages({})[1]["threads_rev"] == mgr.snapshot_state()["threads_rev"] > 0
    assert not any(args.get("threadId") == "expired" for _, args in t3.calls)


def test_sse_signature_and_delegate_completion(env):
    mgr, t3 = env
    t3.parent["pendingBackgroundTasks"] = [delegate("agent")]
    events = lambda: [payload for _, name, payload in mgr._event_ring if name == "threads"]
    refresh(mgr)
    refresh(mgr)
    assert len(events()) == 1 and set(events()[0]) == {"threads", "threads_rev", "ts"}
    t3.activity["agent"] = {"thread": {"status": "running", "updatedAt": 95000}}
    mgr._child_cache.clear()
    refresh(mgr)
    assert len(events()) == 1
    t3.activity["agent"]["items"] = [{"type": "assistant_message", "text": "Building"}]
    refresh(mgr)
    assert len(events()) == 2 and events()[-1]["threads"][0]["latest_step"] == "Building"
    t3.parent["pendingBackgroundTasks"] = []
    t3.activity["agent"] = {"thread": {"status": "cancelled", "updatedAt": 99000}}
    assert refresh(mgr)[0]["state"] == "stopped"
    assert events()[-1]["threads_rev"] > events()[-2]["threads_rev"]
    mgr.handle_clear_recent()
    assert events()[-1]["threads"] == []


def test_watched_settlement_before_wake_and_expiry(env):
    mgr, t3 = env
    seen = []
    mgr.handle_wake.side_effect = lambda body: seen.append(mgr._threads_snapshot()["threads"][0]["thread_id"])
    for i in range(10):
        t3.now += 1
        mgr._on_watched_thread_event(str(i), "thread.run_settled",
                                     {"status": "interrupted" if i == 9 else "failed"},
                                     {"label": "Test", "registered_at": 91000}, _already_consumed=True)
    assert seen == list(map(str, range(9)))
    rows = refresh(mgr)
    assert [r["thread_id"] for r in rows] == list(map(str, range(9, 1, -1)))
    assert rows[0]["state"] == "stopped" and not rows[0]["can_unwatch"]
    t3.now += 21600
    assert not refresh(mgr)


def test_cap_and_clear_family_history(env):
    mgr, t3 = env
    mgr.captains.threads["gemini"] = "parent"
    t3.family.append(worker("done", status="completed", latestRunCompletedAt=99000))
    assert refresh(mgr)[0]["thread_id"] == "done"
    mgr.handle_clear_recent()
    assert not refresh(mgr)
    t3.watches = {str(i): {"label": str(i)} for i in range(25)}
    assert len(refresh(mgr)) == 20


def test_captain_worker_only_and_standalone_delegate_stop(env):
    mgr, t3 = env
    mgr.captains.threads["gemini"] = "parent"
    t3.family.append(worker("native"))
    assert mgr.handle_thread_action({"thread_id": "parent"})[0] == 404
    assert mgr.handle_thread_action({"thread_id": "native"})[0] == 200
    assert t3.calls[-1] == ("t3_thread_interrupt", {"threadId": "native", "reason": "Stopped from PC Control"})
    t3.parent["pendingBackgroundTasks"] = [delegate("agent")]
    t3.list_tools = lambda: [{"name": "t3_thread_interrupt"}]
    assert mgr.handle_thread_action({"thread_id": "agent"})[0] == 200
    cmd, = t3.commands
    assert (cmd["type"], cmd["threadId"], cmd["expectedParentThreadId"]) == ("thread.stop", "agent", "parent")


def test_phone_routes(env, monkeypatch):
    mgr, t3 = env
    t3.parent["pendingBackgroundTasks"] = [delegate("agent")]
    t3.watches = {"watch": {"label": "Watched"}}
    mgr._on_watched_thread_event("old", "thread.run_settled", {"status": "failed"}, {}, _already_consumed=True)
    monkeypatch.setattr(pcapi, "CHAT", mgr)
    monkeypatch.setattr(pcapi, "ALLOWED_LOGINS", {"me@example.com"})
    with ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()

        def request(path, tid=None, auth=True):
            conn = http.client.HTTPConnection(*server.server_address, timeout=5)
            headers = {"Content-Type": "application/json"}
            if auth:
                headers["Tailscale-User-Login"] = "me@example.com"
            body = json.dumps({"thread_id": tid}) if tid is not None else None
            conn.request("POST" if body else "GET", "/pc/api/chat/threads" + path, body, headers)
            response = conn.getresponse()
            data = json.loads(response.read() or b"{}")
            conn.close()
            return response.status, data

        try:
            for path in ["", "/stop", "/unwatch", "/clear-recent"]:
                assert request(path, "agent" if path else None, auth=False)[0] == 403
            code, payload = request("?force=1")
            assert code == 200 and len(payload["threads"]) == 3
            assert request("/stop", "unknown")[0] == 404
            assert request("/stop", "old")[0] == 409
            assert request("/stop", "agent") == (200, {"ok": True, "state": "stopping"})
            assert t3.calls[-1][0] == "task_cancel" and t3.calls[-1][1]["taskId"] == "task-agent"
            assert request("/stop", "watch")[0] == 200
            assert t3.calls[-1][0] == "t3_thread_interrupt" and t3.calls[-1][1]["threadId"] == "watch"
            assert request("/unwatch", "watch")[1]["unwatched"] and not t3.watches
            assert request("/clear-recent", "")[0] == 200
            assert [r["thread_id"] for r in request("")[1]["threads"]] == ["agent"]
        finally:
            server.shutdown()


def test_native_fallback_metadata_and_reconnect(env):
    mgr, t3 = env
    mgr.captains.threads["gemini"] = "parent"
    t3.family.append(worker("agent"))
    t3.activity["agent"] = {"thread": {"projectId": "pc", "providerInstanceId": "codex", "model": "astra",
                                        "link": "https://app.t3.codes/threads/env/agent"}}
    row, = refresh(mgr)
    assert (row["project"], row["provider"], row["model"]) == ("pc", "codex", "astra")
    assert row["link"].endswith("/agent")
    t3.call_rpc = Mock(side_effect=RuntimeError("disconnected"))
    assert mgr.handle_thread_action({"thread_id": "agent"})[0] == 503
    assert all(name == "t3_thread_read" for name, _ in t3.calls)
    assert refresh(mgr) == [row]


def test_watches_wake_reconcile_for_new_subscriber(env):
    mgr, t3 = env
    t3.watches["watch"] = {"registered_at": 90000}
    mgr._pending_poll_wake.clear()
    sub, *_ = mgr.subscribe_with_replay()
    assert mgr._pending_poll_wake.is_set()
    mgr.unsubscribe(sub)
    assert mgr.snapshot_state()["threads"][0]["source"] == "watch"


def test_input_changes_and_unwatch_preserve_captain(env):
    mgr, t3 = env
    mgr.captains.threads["gemini"] = "parent"
    t3.family.append(worker("agent", pendingRuntimeRequest={"id": "ask"}))
    t3.watches["agent"] = {"label": "Test"}
    assert refresh(mgr)[0]["can_unwatch"]
    assert mgr.handle_thread_action({"thread_id": "agent"})[0] == 409
    mgr.handle_thread_action({"thread_id": "agent"}, unwatch=True)
    assert not refresh(mgr)[0]["can_unwatch"]
    t3.get_thread_projection = lambda tid: {
        "runtimeRequests": [{"id": "other", "status": "pending"}],
        "turnItems": [{"type": "approval_request", "status": "waiting", "requestId": "other"}],
    }
    refresh(mgr)
    changes = [p["threads"][0]["needs_input_id"] for _, name, p in mgr._event_ring if name == "threads"]
    assert changes == ["question:agent:ask", "question:agent:other"]


def test_already_interrupted_watch_keeps_link_and_suppresses_wake(env):
    mgr, t3 = env
    t3.activity["watch"] = {"thread": {"status": "interrupted", "link": "link", "title": "Agent"}}
    mgr._event_watcher.consume_external_watch.return_value = {"label": "Agent"}
    code, result = mgr._inspect_registered_watch(mgr._event_watcher, t3, "watch", {"label": "Agent"})
    assert code == 200 and not result["notified"]
    mgr.handle_wake.assert_not_called()
    row, = refresh(mgr)
    assert row["link"] == "link" and row["state"] == "stopped"


def test_clear_undated_worker(env):
    mgr, t3 = env
    mgr.captains.threads["gemini"] = "parent"
    t3.family.append(worker("old", status="completed"))
    assert refresh(mgr)[0]["state"] == "completed"
    mgr.handle_clear_recent()
    t3.now += 1
    assert not refresh(mgr)
