"""Captain role commands, activity projection, direct/unsolicited delivery and native input cards."""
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
import t3rpc
from chat.captain import CaptainMode, visible_item


class T3:
    def __init__(self):
        self.settings = {"captainsEnabled": False}
        self.threads = {"parent": {"id": "parent", "title": "PC"}}
        self.projections = {}
        self.commands = []
        self.items = []
        self.reads = []
        self.rejected = False

    def enable_captains(self):
        self.settings["captainsEnabled"] = True

    def call_rpc(self, name, payload):
        if name == "server.getSettings":
            return self.settings
        if name == "orchestration.getThreadFamily":
            return {"threads": list(self.threads.values())}
        if name == "orchestration.getThreadProjection":
            return {"runs": [{"id": "run", "userMessageId": self.commands[-1]["messageId"], "status": "running"}]}
        assert name == "orchestration.dispatchCommand"
        if self.rejected:
            raise t3rpc.T3RpcError("unsupported")
        self.commands.append(payload)
        if payload["type"] == "thread.captain.set":
            self.threads[payload["threadId"]]["captain"] = {"promotedAt": "now"} if payload["captain"] else None
        return {"sequence": 1}

    def get_thread_projection(self, tid):
        return {"thread": self.threads[tid], **self.projections.get(tid, {})}

    def call_tool(self, name, args):
        if name == "t3_thread_configure":
            return {}
        if name == "t3_thread_wait":
            return {"runId": "run", "status": "completed"}
        if name == "t3_thread_send":
            return {"runId": "run", "status": "running"}
        assert name == "t3_thread_read", name
        self.reads.append(args)
        items = [i for i in self.items if i["position"] > args.get("afterPosition", -1)]
        if args.get("view") == "messages":
            items = [i for i in items if i["type"] in ("user_message", "assistant_message")]
        return {"thread": {"status": "idle"}, "items": items, "hasMore": False}


@pytest.fixture
def env(tmp_path, monkeypatch):
    t3 = T3()
    thread_file = tmp_path / "thread.json"
    thread_file.write_text('{"thread_id":"parent"}')
    adapter = chat.T3GeminiAdapter(client=t3, thread_file=str(thread_file),
                                  settings_file=str(tmp_path / "agent.json"),
                                  retry_delay=0, continuation_grace_s=0)
    mgr = chat.ChatManager(store=chat.ChatHistoryStore(str(tmp_path / "chat.jsonl")),
                           engine_fn=lambda: "gemini", gemini_adapter=adapter,
                           native_client_factory=lambda: t3, notify=Mock(),
                           last_channel_file=str(tmp_path / "channel.json"))
    monkeypatch.setattr(pcapi, "CHAT", mgr)
    try:
        yield mgr, adapter, t3
    finally:
        mgr.stop()


def message(pos=3, text="Ready", **overrides):
    return {"itemId": f"tool:{pos}", "position": pos, "runId": "run", "type": "dynamic_tool",
            "text": json.dumps({"toolName": "mcp__t3_code__message_user",
                                "input": {"message": text, "question": {"text": "Proceed?", "choices": ["Yes"]}},
                                "output": {"structuredContent": {"sentMessage": text, "message": "Sent"}}}),
            "status": "completed", **overrides}


def hidden():
    return [{"type": "user_message", "position": 0, "createdBy": "agent", "text": "worker report", "runId": "run"},
            {"type": "assistant_message", "position": 1, "itemId": "internal", "status": "completed",
             "text": "private notes", "runId": "run"},
            {"type": "reasoning", "position": 2, "status": "completed", "text": "private reasoning", "runId": "run"}]


def test_settings_http_round_trip_and_restart(env, monkeypatch):
    mgr, _, t3 = env
    monkeypatch.setattr(pcapi, "ALLOWED_LOGINS", {"owner@example.com"})
    with ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()

        def api(value=None):
            conn = http.client.HTTPConnection(*server.server_address, timeout=5)
            try:
                body = None if value is None else json.dumps({"t3_captains_enabled": value})
                conn.request("GET" if value is None else "POST", "/pc/api/agent/settings", body,
                             {"Content-Type": "application/json", "Tailscale-User-Login": "owner@example.com"})
                response = conn.getresponse()
                data = json.loads(response.read())
                return response.status, data.get("t3_captains_enabled")
            finally:
                conn.close()

        try:
            assert api() == (200, False)
            assert api("true")[0] == 400
            assert api(True) == api(True) == api() == (200, True)
            assert t3.settings["captainsEnabled"]
            assert CaptainMode(mgr.captains.path, lambda: t3).active("parent")
            assert api(False) == api() == (200, False)
            assert not CaptainMode(mgr.captains.path, lambda: t3).enabled
            assert [(c["type"], c["threadId"], c["captain"]) for c in t3.commands] == [
                ("thread.captain.set", "parent", True), ("thread.captain.set", "parent", False)]
        finally:
            server.shutdown()


def test_unsupported_or_rejected_role_change_preserves_current_mode(env):
    mgr, _, t3 = env
    t3.settings = {}
    status, body = pcapi.AGENT_SETTINGS.update({"t3_captains_enabled": True})
    assert status == 409 and "Restart T3 Code" in body["error"]
    assert not mgr.captains.enabled and not t3.commands
    t3.settings = {"captainsEnabled": True}
    mgr.set_captains(True)
    t3.rejected = True
    assert pcapi.AGENT_SETTINGS.update({"t3_captains_enabled": False})[0] == 409
    assert mgr.captains.active("parent")


@pytest.mark.parametrize("output", [
    {"sentMessage": "OK"},
    {"content": [{"type": "text", "text": '{"sentMessage":"OK"}'}]},
    [{"type": "content", "content": {"text": {"text": '{"sentMessage":"OK"}'}}}],
    {"output": 'exit\nCommand output:\n{"sentMessage":"OK"}'},
])
def test_native_output_envelopes(output):
    item = {"type": "dynamic_tool", "toolName": "t3-code.message_user", "output": output}
    assert visible_item(item, None)["text"] == "OK"
    assert visible_item({**item, "status": "running"}, None) is None
    assert visible_item({**item, "output": {"isError": True, "sentMessage": "failed"}}, None) is None
    assert visible_item({**item, "toolName": "other_tool"}, None) is None


def test_live_and_replayed_wake_are_delivered_exactly_once(env):
    mgr, adapter, t3 = env
    mgr.set_captains(True)
    sub = mgr.subscribe()
    t3.items = hidden() + [message(), message(4, "Second"), message(5, "unconfirmed", status="running")]
    mgr._tail_external_activity_once("gemini", adapter, t3, "parent", "run")
    assert not mgr.deliver_unsolicited_run("gemini", adapter, "parent", "run")
    assert [m["text"] for m in mgr.store.get_messages()[0]] == ["Ready", "Second"]
    events = list(sub.queue)
    assert [e["message"]["text"] for k, e in events if k == "message"] == ["Ready", "Second"]
    assert "private" not in str(events) and "worker report" not in str(events)
    assert [c.kwargs["extra"]["chat_text"] for c in mgr.notify.send_async.call_args_list] == ["Ready", "Second"]


def test_unsolicited_settled_while_phone_offline(env):
    mgr, adapter, t3 = env
    mgr.set_captains(True)
    t3.items = hidden() + [message()]
    assert mgr.deliver_unsolicited_run("gemini", adapter, "parent", "run")
    assert not mgr.deliver_unsolicited_run("gemini", adapter, "parent", "run")
    msg, = mgr.store.get_messages()[0]
    assert msg["text"] == "Ready" and msg["origin"] == "unsolicited"
    assert not msg.get("progress")
    assert mgr.notify.send_async.call_args.kwargs["extra"]["chat_msg_id"] == msg["id"]
    assert mgr.handle_wake({"label": "t3-watch-test", "thread_id": "child"})[1]["skipped"] == "native_captain"


@pytest.mark.parametrize("speak", [False, True])
def test_phone_send_uses_native_user_role_and_no_private_deltas_or_empty_reply(env, speak):
    mgr, _, t3 = env
    mgr.set_captains(True)
    mgr.delivery_store.record_consumed("parent", max_position=-1)
    t3.items = hidden() + ([message()] if speak else [])
    sub = mgr.subscribe()
    assert mgr.handle_send({"text": "go", "client_id": "send-1"})[0] == 202
    assert mgr.wait_idle(timeout=4)
    sent = t3.commands[-1]
    assert (sent["type"], sent["createdBy"], sent["creationSource"], sent["text"]) == (
        "message.dispatch", "user", "mobile", "go")
    assert [m["text"] for m in mgr.store.get_messages()[0]] == (["go", "Ready"] if speak else ["go"])
    assert "private" not in str(list(sub.queue))


def test_status_is_authoritative_even_when_idle_and_clears(env):
    mgr, _, t3 = env
    mgr.set_captains(True)
    sub = mgr.subscribe()
    t3.threads["parent"]["captain"]["status"] = "Checking\n the APK" + ("!" * 50)
    mgr.scan_pending_inputs(force=True)
    mgr.scan_pending_inputs(force=True)
    updates = [v for k, v in list(sub.queue) if k == "state"]
    assert len(updates) == 1
    for data in [updates[0], mgr.snapshot_state(), mgr.handle_get_messages({})[1]]:
        assert data["t3_captains_enabled"] and data["user_status_update"] == ("Checking the APK" + "!" * 19)
    mgr.set_captains(False)
    assert mgr.snapshot_state()["user_status_update"] is None
    assert list(sub.queue)[-1][1]["t3_captains_enabled"] is False


def test_custom_wake_still_uses_messages_and_never_calls_native(env):
    mgr, adapter, t3 = env
    t3.items = hidden()[1:] + [message()]
    assert mgr.deliver_unsolicited_run("gemini", adapter, "parent", "run")
    assert mgr.store.get_messages()[0][0]["text"] == "private notes"
    assert any(r["view"] == "messages" for r in t3.reads)
    assert not t3.commands
    assert "prompt" in mgr.handle_wake({"label": "t3-watch-test", "thread_id": "child", "dry_run": True})[1]


def test_worker_approvals_questions_and_secret_routing(env):
    mgr, _, t3 = env
    mgr.set_captains(True)
    t3.threads["parent"]["pendingRuntimeRequest"] = {"id": "own"}
    for tid, relationship in (("child", "subagent"), ("fork", "fork")):
        t3.threads[tid] = {"id": tid, "title": "Worker", "pendingRuntimeRequest": {"id": "approval"},
                           "lineage": {"relationshipToParent": relationship, "parentThreadId": "parent"}}
    question = {"type": "user_input_request", "requestId": "own", "status": "waiting",
                "responseMode": "message", "questions": [{"id": "question", "question": "Proceed?",
                                                          "options": [{"label": "Yes"}]}]}
    t3.projections["parent"] = {"runtimeRequests": [{"id": "own", "status": "pending"}], "turnItems": [question]}
    t3.projections["child"] = {
        "runtimeRequests": [{"id": rid, "status": "pending"} for rid in ("approval", "ask")],
        "turnItems": [
            {**question, "requestId": "ask"},
            {"type": "approval_request", "status": "waiting", "requestId": "approval", "prompt": "Edit file?"},
            {"type": "secret_request", "status": "waiting", "secretStatus": "pending", "runId": "child-run",
             "id": "secret-id", "label": "Password"},
        ]}
    t3.projections["fork"] = t3.projections["child"]
    t3.answer_secret_request = Mock()
    cards = mgr.scan_pending_inputs(force=True)["pendingInputs"]
    assert sorted(c["requestId"] for c in cards) == ["approval", "ask", "own", "secret-id"]
    approval = next(c for c in cards if c["requestId"] == "approval")
    assert not approval["questions"][0]["allowCustomAnswer"]
    body = {"threadId": "child", "requestId": "approval", "kind": "question"}
    assert mgr.handle_answer_pending_input({**body, "answers": {"decision": "acceptAlways"}})[0] == 400
    assert mgr.handle_answer_pending_input({**body, "answers": {"decision": "accept"}})[0] == 200
    assert t3.commands[-1]["decision"] == "accept" and t3.commands[-1]["threadId"] == "child"
    for target, rid in (("parent", "own"), ("child", "ask")):
        assert mgr.handle_answer_pending_input({**body, "threadId": target, "requestId": rid,
                                                "answers": {"question": "Yes"}})[0] == 200
        assert t3.commands[-1]["threadId"] == target and t3.commands[-1]["answers"] == {"question": "Yes"}
    assert mgr.handle_answer_pending_input({**body, "requestId": "secret-id", "kind": "secret",
                                            "action": "decline"})[0] == 200
    t3.answer_secret_request.assert_called_once_with("child", "secret-id", {"type": "decline"})


def test_event_stream_wake_without_active_app(env):
    mgr, _, t3 = env
    t3.items = hidden() + [message()]
    pushed = threading.Event()
    mgr.notify.send_async.side_effect = lambda *args, **kwargs: pushed.set()

    def stream(name, params, *, stop_event, **kwargs):
        yield "notifications/events/active", {}
        if name == "thread.run_settled":
            assert params["threadIds"] == ["parent"]
            for _ in range(2):
                yield "notifications/events/event", {"cursor": "cursor-1", "data": {
                    "threadId": "parent", "type": name, "outcome": "completed", "runId": "run"}}
        stop_event.wait(4)

    t3.stream_events = stream
    mgr.set_captains(True)
    mgr.start_event_watcher()
    assert pushed.wait(3)
    assert mgr.wait_idle(timeout=3)
    assert mgr.notify.send_async.call_count == 1
    assert mgr.notify.send_async.call_args.kwargs["extra"]["chat_text"] == "Ready"


def test_new_thread_and_switching_engine_preserve_mode(env, tmp_path):
    mgr, _, t3 = env
    mgr.set_captains(True)
    t3.threads["new"] = {"id": "new"}
    adapter = chat.T3CodexAdapter(client=t3, thread_file=str(tmp_path / "other.json"))
    adapter.rotate_thread = Mock(return_value={"thread_id": "new"})
    mgr.captains.configure("codex", adapter, True, ensure=True)
    adapter.rotate_thread.assert_called_once_with(archive_old=False)
    assert mgr.captains.active("new")
    mgr.set_captains(False)
    assert all(row["captain"] is None for row in t3.threads.values())


def test_dynamic_tool_text_pagination_uses_activity_and_checks_tool_namespace(env):
    mgr, adapter, t3 = env
    mgr.set_captains(True)
    item = message()
    tail = {**item, "text": item["text"][25:]}
    item.update(text=item["text"][:25], textTruncated=True, nextTextOffset=25)
    t3.call_tool = Mock(return_value={"items": [tail]})
    assert adapter.visible_item("parent", item)["text"] == "Ready"
    assert t3.call_tool.call_args.args[1]["view"] == "activity"
    assert visible_item(message(text="bad", toolName="other.message_user", output={"sentMessage": "bad"})) is None
