"""Tests for T3 pending-input cards (questions + secret requests) and live background agent status."""

from __future__ import annotations

import contextlib
import io
import json
import os
import socket
import sys
import threading
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

import pytest

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import chat as chat_mod  # noqa: E402
import pcapi  # noqa: E402
import t3rpc  # noqa: E402

PARENT = "mcp:parent-1"
CHILD = "thread:delegated-task:child-1"
SECRET_ITEM = "turn-item:secret-request:child-1:run-c1:abc"
SECRET_VALUE = "hunter2-SUPER-secret-value-XYZ"
EMAIL_VALUE = "ayush-private@example.invalid"


class FakeT3Client:
    """MCP fake: parent waiting on one child; parent has a question, child has a secret card."""

    def __init__(self) -> None:
        self.calls: list[tuple[str, dict]] = []
        self.question_pending = True
        self.secret_pending = True
        self.lock = threading.Lock()

    def call_tool(self, name, args=None):
        args = dict(args or {})
        with self.lock:
            self.calls.append((name, args))
        tid = args.get("threadId")
        if name == "t3_thread_read":
            if tid == PARENT:
                return {
                    "thread": {
                        "threadId": PARENT,
                        "title": "PC Agent",
                        "status": "running",
                        "activeRunId": "run-p1",
                        "pendingRequestCount": 1 if self.question_pending else 0,
                        "model": "gemini-4-neon",
                        "pendingBackgroundTasks": [
                            {
                                "taskId": "task-1",
                                "kind": "subagent",
                                "description": "Build the thing",
                                "childThreadId": CHILD,
                            }
                        ],
                    },
                    "items": [],
                }
            if tid == CHILD:
                items = [
                    {"position": 10, "type": "command_execution", "status": "completed", "title": "Ran command",
                     "text": "$ ./gradlew test\nok"},
                ]
                if self.secret_pending:
                    items.append(
                        {"position": 11, "itemId": SECRET_ITEM, "type": "secret_request", "status": "waiting",
                         "title": "GitHub login", "text": "Asked the user for GitHub login: pending."}
                    )
                return {
                    "thread": {
                        "threadId": CHILD,
                        "title": "Build the thing",
                        "status": "running",
                        "activeRunId": "run-c1",
                        "model": "claude-opus-5.5",
                        "pendingRequestCount": 0,
                    },
                    "items": items,
                }
            return {"thread": {}, "items": []}
        if name == "t3_pending_request":
            action = args.get("action")
            if action == "list":
                return {"requestIds": ["req-q1"] if self.question_pending and tid == PARENT else []}
            if action == "read":
                return {
                    "requestId": args.get("requestId"),
                    "questions": [
                        {
                            "id": "deploy",
                            "header": "Deploy",
                            "question": "Ship to prod now?",
                            "options": [
                                {"label": "Yes", "description": "Ship it"},
                                {"label": "No", "description": "Wait"},
                            ],
                            "multiSelect": False,
                        },
                        {
                            "id": "targets",
                            "header": "Targets",
                            "question": "Which targets?",
                            "options": [{"label": "phone"}, {"label": "tv"}],
                            "multiSelect": True,
                        },
                    ],
                }
            if action == "respond":
                self.question_pending = False
                return {"sequence": 5}
        return {}


class FakeNative:
    def __init__(self, client: FakeT3Client) -> None:
        self.client = client
        self.answers: list[tuple[str, str, dict]] = []
        self.projection_calls = 0
        self.fail_reason: str | None = None

    def get_thread_projection(self, thread_id):
        self.projection_calls += 1
        items = []
        if self.client.secret_pending and thread_id == CHILD:
            items.append(
                {
                    "id": SECRET_ITEM,
                    "threadId": CHILD,
                    "runId": "run-c1",
                    "type": "secret_request",
                    "status": "waiting",
                    "secretStatus": "pending",
                    "label": "GitHub login",
                    "reason": "Sign in to push the release",
                    "url": "https://github.com/login",
                    "fields": [
                        {"name": "email", "label": "Email", "secret": False},
                        {"name": "password", "label": "Password", "secret": True},
                        {"name": "otp", "label": "OTP", "secret": True, "optional": True},
                    ],
                    "startedAt": "2026-12-15T04:50:29.557Z",
                }
            )
        return {"runs": [{"id": "run-c1", "status": "running"}], "turnItems": items}

    def answer_secret_request(self, thread_id, turn_item_id, answer):
        if self.fail_reason:
            raise t3rpc.T3RpcError(f"T3 RPC secrets.answerRequest failed: {self.fail_reason}", reason=self.fail_reason)
        self.answers.append((thread_id, turn_item_id, answer))
        self.client.secret_pending = False
        return {"ok": True, "answer": answer["type"]}


class Notify:
    def __init__(self) -> None:
        self.calls: list[tuple] = []

    def send_async(self, cat, title, body="", **kw):
        self.calls.append((cat, title, body, kw))


@pytest.fixture
def env(tmp_path):
    tf = tmp_path / "gemini-thread.json"
    tf.write_text(json.dumps({"thread_id": PARENT, "project_id": "proj-1"}), encoding="utf-8")
    client = FakeT3Client()
    native = FakeNative(client)
    notify = Notify()
    adapter = chat_mod.T3GeminiAdapter(client=client, thread_file=str(tf), settings_file=str(tmp_path / "none.json"))
    hist = tmp_path / "hist.jsonl"
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(hist)),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        notify=notify,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        t3_busy_cache_ttl=0.0,
        native_client_factory=lambda: native,
    )
    try:
        yield {"mgr": mgr, "client": client, "native": native, "notify": notify, "tmp": tmp_path, "hist": hist}
    finally:
        mgr.stop()


def _by_kind(inputs, kind):
    return [i for i in inputs if i["kind"] == kind]


# ---------------------------------------------------------------- pure helpers


def test_latest_activity_step_formats_newest_item():
    items = [
        {"position": 2, "type": "command_execution", "text": "$ git status\nclean"},
        {"position": 1, "type": "reasoning", "text": "thinking"},
    ]
    assert chat_mod._latest_activity_step(items) == "$ git status"
    assert chat_mod._latest_activity_step([{"position": 1, "type": "reasoning", "text": "\nPlan the fix\nmore"}]) == "Plan the fix"
    assert chat_mod._latest_activity_step([{"position": 1, "type": "secret_request", "title": "API key"}]) == "Waiting for secret: API key"
    assert chat_mod._latest_activity_step([{"position": 3, "type": "dynamic_tool", "title": "Read file", "text": "a.kt"}]) == "Read file: a.kt"
    assert chat_mod._latest_activity_step([]) is None
    assert chat_mod._latest_activity_step(None) is None


def test_pending_secret_items_filters_answered_and_stopped_runs():
    proj = {
        "runs": [{"id": "r1", "status": "running"}, {"id": "r2", "status": "completed"}],
        "turnItems": [
            {"id": "a", "type": "secret_request", "status": "waiting", "secretStatus": "pending", "runId": "r1"},
            {"id": "b", "type": "secret_request", "status": "completed", "secretStatus": "saved", "runId": "r1"},
            {"id": "c", "type": "secret_request", "status": "waiting", "secretStatus": "pending", "runId": "r2"},
            {"id": "d", "type": "user_message", "status": "waiting", "runId": "r1"},
        ],
    }
    assert [i["id"] for i in chat_mod._pending_secret_items(proj)] == ["a"]


def test_build_secret_answer_single_multi_and_decline():
    single = {"fields": []}
    assert chat_mod._build_secret_answer(single, {"action": "save", "secret": "s3"}) == {"type": "save", "secret": "s3"}
    assert chat_mod._build_secret_answer(single, {"action": "decline"}) == {"type": "decline"}
    multi = {"fields": [{"name": "email", "label": "Email"}, {"name": "otp", "label": "OTP", "optional": True}]}
    assert chat_mod._build_secret_answer(multi, {"values": {"email": "e", "otp": ""}}) == {
        "type": "save", "values": {"email": "e"},
    }
    bad_cases = [
        (single, {"action": "save", "secret": ""}),
        (single, {"action": "bogus"}),
        (multi, {"values": {"otp": SECRET_VALUE}}),
        (multi, {"values": {"email": "e", "extra": SECRET_VALUE}}),
        (multi, {"values": {"email": 5}}),
        (single, {"secret": "x" * (64 * 1024)}),
    ]
    for entry, body in bad_cases:
        with pytest.raises(ValueError) as exc:
            chat_mod._build_secret_answer(entry, body)
        assert SECRET_VALUE not in str(exc.value)


def test_busy_info_keeps_background_tasks_while_main_agent_runs():
    info = chat_mod._extract_t3_thread_busy_info(
        {
            "thread": {
                "status": "running",
                "activeRunId": "run-1",
                "pendingBackgroundTasks": [
                    {"taskId": "t1", "kind": "subagent", "description": "Child", "childThreadId": CHILD, "model": "m"}
                ],
            }
        }
    )
    assert info["busy_kind"] == "running"
    assert [t["thread_id"] for t in info["background_tasks"]] == [CHILD]


# ---------------------------------------------------------------- discovery


def test_scan_discovers_parent_question_and_child_secret_with_bg_status(env):
    mgr, notify = env["mgr"], env["notify"]
    sub = mgr.subscribe()
    res = mgr.scan_pending_inputs(force=True)
    assert res["threadId"] == PARENT

    qs = _by_kind(res["pendingInputs"], "question")
    assert len(qs) == 1
    q = qs[0]
    assert q["threadId"] == PARENT and q["requestId"] == "req-q1" and q["isChild"] is False
    assert [x["id"] for x in q["questions"]] == ["deploy", "targets"]
    assert q["questions"][1]["multiSelect"] is True
    assert q["questions"][0]["options"][0] == {"label": "Yes", "description": "Ship it"}

    ss = _by_kind(res["pendingInputs"], "secret")
    assert len(ss) == 1
    s = ss[0]
    assert s["threadId"] == CHILD and s["requestId"] == SECRET_ITEM and s["isChild"] is True
    assert s["label"] == "GitHub login" and s["url"] == "https://github.com/login"
    assert [(f["name"], f["secret"], f["optional"]) for f in s["fields"]] == [
        ("email", False, False), ("password", True, False), ("otp", True, True),
    ]

    bg = res["backgroundTasks"]
    assert len(bg) == 1
    assert bg[0]["model"] == "claude-opus-5.5"
    assert bg[0]["status"] == "running"
    assert bg[0]["latest_step"] == "Waiting for secret: GitHub login"

    ev, payload = sub.get(timeout=2.0)
    assert ev == "pending_inputs"
    assert {i["kind"] for i in payload["pendingInputs"]} == {"question", "secret"}

    # One push per new input; rescans don't re-notify.
    assert len(notify.calls) == 2
    titles = [c[1] for c in notify.calls]
    assert any(t.startswith("🔒 Agent needs GitHub login") for t in titles)
    assert any(t.startswith("Agent asked a question") for t in titles)
    assert all(c[0] == "chat" and c[3].get("link") == "pccontrol://chat" for c in notify.calls)
    mgr.scan_pending_inputs(force=True)
    assert len(notify.calls) == 2

    # Snapshot (SSE initial frame) carries the cached cards.
    snap = mgr.snapshot_state()
    assert len(snap["pendingInputs"]) == 2


def test_scan_cache_and_projection_gating(env):
    mgr, native, client = env["mgr"], env["native"], env["client"]
    mgr.scan_pending_inputs(force=True)
    assert native.projection_calls == 1
    mgr.scan_pending_inputs()  # within TTL -> no new reads
    assert native.projection_calls == 1
    # No hinted secret item and thread not 'waiting' -> projection is never fetched.
    client.secret_pending = False
    mgr._projection_cache.clear()
    mgr._child_cache.clear()
    res = mgr.scan_pending_inputs(force=True)
    assert native.projection_calls == 1
    assert _by_kind(res["pendingInputs"], "secret") == []


def test_secret_card_falls_back_to_activity_when_native_api_fails(env, capsys):
    mgr = env["mgr"]

    class Broken:
        def get_thread_projection(self, _tid):
            raise t3rpc.T3RpcAuthError("T3 CLI unavailable")

    mgr.native_client_factory = lambda: Broken()
    res = mgr.scan_pending_inputs(force=True)
    ss = _by_kind(res["pendingInputs"], "secret")
    assert len(ss) == 1 and ss[0]["label"] == "GitHub login" and ss[0]["fields"] == []


# ---------------------------------------------------------------- answering


def test_answer_question_calls_t3_pending_request_respond(env):
    mgr, client = env["mgr"], env["client"]
    mgr.scan_pending_inputs(force=True)
    code, res = mgr.handle_answer_pending_input(
        {"kind": "question", "threadId": PARENT, "requestId": "req-q1",
         "answers": {"deploy": "Yes", "targets": ["phone", "tv"]}}
    )
    assert code == 200 and res["ok"] is True
    responds = [a for n, a in client.calls if n == "t3_pending_request" and a.get("action") == "respond"]
    assert responds == [
        {"action": "respond", "threadId": PARENT, "requestId": "req-q1",
         "answers": {"deploy": "Yes", "targets": ["phone", "tv"]}}
    ]
    assert _by_kind(res["pendingInputs"], "question") == []


def test_answer_question_rejects_bad_payloads(env):
    mgr = env["mgr"]
    mgr.scan_pending_inputs(force=True)
    assert mgr.handle_answer_pending_input({"kind": "nope"})[0] == 400
    assert mgr.handle_answer_pending_input({"kind": "question", "threadId": PARENT})[0] == 400
    assert mgr.handle_answer_pending_input(
        {"kind": "question", "threadId": PARENT, "requestId": "req-q1", "answers": {"deploy": {"x": 1}}}
    )[0] == 400
    code, res = mgr.handle_answer_pending_input(
        {"kind": "question", "threadId": PARENT, "requestId": "stale", "answers": {"a": "b"}}
    )
    assert code == 410 and res["reason"] == "not_pending"


def test_answer_secret_multi_field_never_leaks_value(env):
    mgr, native, hist = env["mgr"], env["native"], env["hist"]
    mgr.scan_pending_inputs(force=True)
    sub = mgr.subscribe()
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code, res = mgr.handle_answer_pending_input(
            {"kind": "secret", "threadId": CHILD, "requestId": SECRET_ITEM, "action": "save",
             "values": {"email": EMAIL_VALUE, "password": SECRET_VALUE, "otp": ""}}
        )
    assert code == 200 and res["ok"] is True and res["action"] == "save"
    assert native.answers == [
        (CHILD, SECRET_ITEM, {"type": "save", "values": {"email": EMAIL_VALUE, "password": SECRET_VALUE}})
    ]
    blob = json.dumps(res)
    events = []
    while not sub.empty():
        events.append(sub.get_nowait())
    blob += json.dumps(events, default=str) + out.getvalue() + err.getvalue()
    blob += json.dumps(mgr.snapshot_state(), default=str)
    blob += json.dumps(mgr.store.get_messages()[0], default=str)
    if hist.exists():
        blob += hist.read_text(encoding="utf-8")
    for p in env["tmp"].rglob("*"):
        if p.is_file():
            blob += p.read_text(encoding="utf-8", errors="replace")
    assert SECRET_VALUE not in blob
    assert EMAIL_VALUE not in blob
    assert any(ev == "pending_inputs" and not _by_kind(p["pendingInputs"], "secret") for ev, p in events)


def test_answer_secret_decline_and_t3_rejection(env):
    mgr, native = env["mgr"], env["native"]
    mgr.scan_pending_inputs(force=True)
    native.fail_reason = "already_answered"
    code, res = mgr.handle_answer_pending_input(
        {"kind": "secret", "threadId": CHILD, "requestId": SECRET_ITEM, "action": "save",
         "values": {"email": EMAIL_VALUE, "password": SECRET_VALUE}}
    )
    assert code == 410 and res["reason"] == "already_answered"
    assert SECRET_VALUE not in json.dumps(res)
    native.fail_reason = None
    code, res = mgr.handle_answer_pending_input(
        {"kind": "secret", "threadId": CHILD, "requestId": SECRET_ITEM, "action": "decline"}
    )
    assert code == 200 and res["action"] == "decline"
    assert native.answers[-1][2] == {"type": "decline"}


def test_answer_secret_validation_error_has_no_value(env):
    mgr = env["mgr"]
    mgr.scan_pending_inputs(force=True)
    code, res = mgr.handle_answer_pending_input(
        {"kind": "secret", "threadId": CHILD, "requestId": SECRET_ITEM, "action": "save",
         "values": {"password": SECRET_VALUE}}
    )
    assert code == 400 and "Email" in res["error"]
    assert SECRET_VALUE not in json.dumps(res)


# ---------------------------------------------------------------- HTTP routes


def test_http_routes_require_auth_and_round_trip(env):
    mgr = env["mgr"]
    orig_chat, orig_allowed = pcapi.CHAT, pcapi.ALLOWED_LOGINS
    pcapi.CHAT = mgr
    pcapi.ALLOWED_LOGINS = {"ayush@example.com"}
    srv = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    def req(method, path, body=None, login=True):
        data = json.dumps(body).encode() if body is not None else None
        h = {"Content-Type": "application/json"} if data else {}
        if login:
            h["Tailscale-User-Login"] = "ayush@example.com"
        r = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, headers=h, method=method)
        try:
            with urllib.request.urlopen(r, timeout=5) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read() or b"{}")

    try:
        assert req("GET", "/pc/api/chat/pending-input", login=False)[0] == 403
        code, res = req("GET", "/pc/api/chat/pending-input?refresh=1")
        assert code == 200 and len(res["pendingInputs"]) == 2 and len(res["backgroundTasks"]) == 1
        assert req("POST", "/pc/api/chat/pending-input/answer", {"kind": "secret"}, login=False)[0] == 403
        code, res = req(
            "POST", "/pc/api/chat/pending-input/answer",
            {"kind": "secret", "threadId": CHILD, "requestId": SECRET_ITEM, "action": "save",
             "values": {"email": EMAIL_VALUE, "password": SECRET_VALUE}},
        )
        assert code == 200 and SECRET_VALUE not in json.dumps(res)
    finally:
        srv.shutdown()
        srv.server_close()
        pcapi.CHAT, pcapi.ALLOWED_LOGINS = orig_chat, orig_allowed


# ---------------------------------------------------------------- t3rpc wire protocol


def test_t3rpc_answer_over_websocket_and_failure_reason(tmp_path):
    """Spin a tiny WS server that speaks T3's Effect RPC JSON framing."""
    import base64
    import hashlib
    import struct

    received: list[dict] = []
    srv_sock = socket.socket()
    srv_sock.bind(("127.0.0.1", 0))
    srv_sock.listen(4)
    port = srv_sock.getsockname()[1]

    def read_frame(conn):
        hdr = conn.recv(2)
        n = hdr[1] & 0x7F
        if n == 126:
            n = struct.unpack("!H", conn.recv(2))[0]
        mask = conn.recv(4)
        data = b""
        while len(data) < n:
            data += conn.recv(n - len(data))
        return hdr[0] & 0x0F, bytes(b ^ mask[i & 3] for i, b in enumerate(data))

    def send_text(conn, text):
        data = text.encode()
        hdr = bytes([0x81, len(data)]) if len(data) < 126 else bytes([0x81, 126]) + struct.pack("!H", len(data))
        conn.sendall(hdr + data)

    def serve():
        for _ in range(2):
            conn, _ = srv_sock.accept()
            raw = b""
            while b"\r\n\r\n" not in raw:
                raw += conn.recv(4096)
            head = raw.decode().split("\r\n")
            assert head[0].startswith("GET /ws?orchestrationProtocol=2 ")
            hdrs = {l.split(":", 1)[0].lower(): l.split(":", 1)[1].strip() for l in head[1:] if ":" in l}
            assert hdrs["authorization"] == "Bearer tok-1"
            accept = base64.b64encode(hashlib.sha1((hdrs["sec-websocket-key"] + t3rpc._WS_GUID).encode()).digest()).decode()
            conn.sendall(
                f"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {accept}\r\n\r\n".encode()
            )
            _, payload = read_frame(conn)
            msg = json.loads(payload)
            received.append(msg)
            send_text(conn, '{"_tag":"Ping"}')
            if msg["payload"]["turnItemId"] == "ok":
                send_text(conn, json.dumps({"_tag": "Exit", "requestId": msg["id"], "exit": {"_tag": "Success", "value": {"echo": "x"}}}))
            else:
                send_text(conn, json.dumps({"_tag": "Exit", "requestId": msg["id"], "exit": {"_tag": "Failure", "cause": [
                    {"_tag": "Fail", "error": {"_tag": "SecretRequestError", "reason": "agent_stopped"}}]}}))
            try:
                read_frame(conn)  # pong
                read_frame(conn)  # close
            except Exception:
                pass
            conn.close()

    threading.Thread(target=serve, daemon=True).start()
    os.environ["PCAPI_T3_RPC_TOKEN"] = "tok-1"
    try:
        c = t3rpc.T3NativeClient(base_url=f"http://127.0.0.1:{port}", session_file=str(tmp_path / "s.json"), timeout=5)
        assert c.answer_secret_request("th", "ok", {"type": "save", "secret": SECRET_VALUE}) == {"ok": True, "answer": "save"}
        with pytest.raises(t3rpc.T3RpcError) as exc:
            c.answer_secret_request("th", "bad", {"type": "save", "secret": SECRET_VALUE})
        assert exc.value.reason == "agent_stopped"
        assert SECRET_VALUE not in str(exc.value)
    finally:
        os.environ.pop("PCAPI_T3_RPC_TOKEN", None)
        srv_sock.close()
    assert received[0]["tag"] == "secrets.answerRequest"
    assert received[0]["payload"] == {"threadId": "th", "turnItemId": "ok", "answer": {"type": "save", "secret": SECRET_VALUE}}


def test_t3rpc_issues_and_caches_session_with_0600(tmp_path, monkeypatch):
    calls = []

    class P:
        returncode = 0
        stdout = 'note\n{\n "sessionId": "s1",\n "token": "tok-new",\n "expiresAt": "2099-01-01T00:00:00.000Z"\n}\n'

    def fake_run(cmd, **kw):
        calls.append(cmd)
        return P()

    monkeypatch.setattr(t3rpc.subprocess, "run", fake_run)
    monkeypatch.delenv("PCAPI_T3_RPC_TOKEN", raising=False)
    sf = tmp_path / "cfg" / "s.json"
    c = t3rpc.T3NativeClient(session_file=str(sf), cli_path="/bin/t3")
    assert c._get_token() == "tok-new"
    assert calls[0][:4] == ["/bin/t3", "auth", "session", "issue"]
    assert "orchestration:operate" in calls[0]
    assert (os.stat(sf).st_mode & 0o777) == 0o600
    c2 = t3rpc.T3NativeClient(session_file=str(sf), cli_path="/bin/t3")
    assert c2._get_token() == "tok-new"
    assert len(calls) == 1
