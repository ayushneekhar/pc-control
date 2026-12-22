"""Unit and HTTP integration tests for Remote Browser Handoff (server/browser_handoff.py + pcapi + chat)."""

from __future__ import annotations

import base64
import contextlib
import io
import json
import os
import re
import socket
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import pytest

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import browser_handoff as bh_mod  # noqa: E402
import chat as chat_mod  # noqa: E402
import pcapi  # noqa: E402


SECRET_PASSWORD = "Sup3r-S3cr3t-P@ssw0rd-991!"
HELIUM_TOKEN = "hp_test_token_abcdef1234567890"
API_TOKEN = "pcapi_test_bearer_token_abcdef123456"
CHAT_TOKEN = "pcchat_test_bearer_token_abcdef123456"


def _sample_session(
    sid: str = "ho_a1b2c3d4",
    *,
    status: str = "active",
    timed_out_wait: bool = False,
    captcha_rect: dict[str, Any] | None = None,
    expires_offset_ms: int = 300_000,
) -> dict[str, Any]:
    now_ms = int(time.time() * 1000)
    return {
        "id": sid,
        "tab_id": "target-tab-1",
        "url": "https://hsbc.mandatehq.com/login",
        "title": "HSBC Mandate Sign In",
        "domain": "hsbc.mandatehq.com",
        "reason": "Solve reCAPTCHA & log in",
        "status": status,
        "viewport": {"width": 1280, "height": 800},
        "captcha_rect": captcha_rect if captcha_rect is not None else {"x": 400, "y": 320, "width": 304, "height": 78},
        "created_at": now_ms,
        "expires_at": now_ms + expires_offset_ms,
        "timed_out_wait": timed_out_wait,
    }


class MockHeliumPilot:
    """Local HTTP + SSE mock for `helium-pilot` (`127.0.0.1:<ephemeral>`)."""

    def __init__(self, expected_token: str = HELIUM_TOKEN) -> None:
        self.expected_token = expected_token
        self.lock = threading.Lock()
        self.sessions: dict[str, dict[str, Any]] = {}
        self.received_inputs: list[tuple[str, dict[str, Any]]] = []
        self.received_completes: list[tuple[str, dict[str, Any]]] = []
        self.auth_failures: int = 0
        self.stream_connected = threading.Event()
        self.stream_disconnected = threading.Event()
        self.stream_keep_open = threading.Event()
        self.stream_keep_open.set()
        self.server: ThreadingHTTPServer | None = None
        self.thread: threading.Thread | None = None
        self.url: str = ""

    def start(self) -> "MockHeliumPilot":
        parent = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, fmt, *args):
                return

            def _check_auth(self) -> bool:
                auth = (self.headers.get("Authorization") or "").strip()
                if auth != f"Bearer {parent.expected_token}":
                    with parent.lock:
                        parent.auth_failures += 1
                    body = json.dumps({"error": "unauthorized"}).encode("utf-8")
                    self.send_response(401)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return False
                return True

            def _send_json(self, code: int, data: dict[str, Any]) -> None:
                body = json.dumps(data).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                if not self._check_auth():
                    return
                path = self.path.split("?", 1)[0]
                if path == "/handoff":
                    with parent.lock:
                        items = [dict(v) for v in parent.sessions.values() if v.get("status") == "active"]
                    return self._send_json(200, {"sessions": items})
                m = re.fullmatch(r"/handoff/([^/]+)/stream", path)
                if m:
                    sid = m.group(1)
                    with parent.lock:
                        sess = dict(parent.sessions.get(sid) or {})
                    if not sess:
                        return self._send_json(404, {"error": "not found"})
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.close_connection = True
                    parent.stream_connected.set()
                    try:
                        # Initial state + 2 JPEG frames + ping, then hold open until client disconnects
                        frame_b64 = base64.b64encode(b"\xff\xd8\xff\xd9").decode("ascii")
                        self.wfile.write(f"event: state\ndata: {json.dumps(sess)}\n\n".encode("utf-8"))
                        self.wfile.flush()
                        for seq in (1, 2):
                            frame = {
                                "seq": seq,
                                "b64": frame_b64,
                                "width": 640,
                                "height": 400,
                                "device_width": 1280,
                                "device_height": 800,
                                "timestamp_ms": int(time.time() * 1000),
                            }
                            self.wfile.write(f"event: frame\ndata: {json.dumps(frame)}\n\n".encode("utf-8"))
                            self.wfile.flush()
                        self.wfile.write(b": ping\n\n")
                        self.wfile.flush()

                        # Wait for client disconnect or test stop
                        while parent.stream_keep_open.is_set():
                            time.sleep(0.05)
                            self.wfile.write(b": ping\n\n")
                            self.wfile.flush()
                    except (BrokenPipeError, ConnectionResetError, OSError):
                        pass
                    finally:
                        parent.stream_disconnected.set()
                    return

                m = re.fullmatch(r"/handoff/([^/]+)", path)
                if m:
                    sid = m.group(1)
                    with parent.lock:
                        sess = parent.sessions.get(sid)
                    if not sess:
                        return self._send_json(404, {"error": "not found"})
                    return self._send_json(200, dict(sess))
                return self._send_json(404, {"error": "not found"})

            def do_POST(self):
                if not self._check_auth():
                    return
                path = self.path.split("?", 1)[0]
                n = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(n) if n > 0 else b"{}"
                try:
                    body = json.loads(raw.decode("utf-8"))
                except ValueError:
                    return self._send_json(400, {"error": "bad json"})

                m = re.fullmatch(r"/handoff/([^/]+)/input", path)
                if m:
                    sid = m.group(1)
                    with parent.lock:
                        if sid not in parent.sessions:
                            return self._send_json(404, {"error": "not found"})
                        parent.received_inputs.append((sid, body))
                    return self._send_json(200, {"ok": True})

                m = re.fullmatch(r"/handoff/([^/]+)/complete", path)
                if m:
                    sid = m.group(1)
                    with parent.lock:
                        if sid not in parent.sessions:
                            return self._send_json(404, {"error": "not found"})
                        st = str(body.get("status") or "done")
                        parent.sessions[sid]["status"] = st
                        parent.received_completes.append((sid, body))
                    return self._send_json(200, {"ok": True, "id": sid, "status": st})

                return self._send_json(404, {"error": "not found"})

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        port = self.server.server_address[1]
        self.url = f"http://127.0.0.1:{port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        return self

    def stop(self) -> None:
        self.stream_keep_open.clear()
        if self.server is not None:
            self.server.shutdown()
            self.server.server_close()
            self.server = None


class FakeHub:
    def __init__(self) -> None:
        self.events: list[tuple[str, dict[str, Any]]] = []
        self.clients: set[Any] = set()
        self.lock = threading.Lock()

    def subscribe(self):
        import queue

        q: queue.Queue[Any] = queue.Queue(maxsize=64)
        with self.lock:
            self.clients.add(q)
        return q

    def unsubscribe(self, q):
        with self.lock:
            self.clients.discard(q)

    def publish(self, event: str, data: dict[str, Any]) -> None:
        with self.lock:
            self.events.append((event, data))
            for q in list(self.clients):
                q.put_nowait((event, data))


class FakePush:
    def __init__(self) -> None:
        self.enqueued: list[tuple[dict[str, Any], bool, int]] = []
        self.tokens = {"fake_phone_token_1234567890abcdef": {"name": "Phone"}}

    def configured(self) -> bool:
        return True

    def status(self, token=None) -> dict[str, Any]:
        return {"configured": True, "devices": len(self.tokens)}

    def enqueue(self, data: dict[str, Any], high: bool = True, ttl: int = 3600) -> None:
        self.enqueued.append((dict(data), high, ttl))


class _TestPcApiEnv:
    """Isolated live pc-api HTTP server wired to MockHeliumPilot, FakeHub, FakePush, and ChatManager."""

    def __init__(self, tmp_path: Path, helium: MockHeliumPilot) -> None:
        self.tmp_path = tmp_path
        self.helium = helium
        self.hp_token_file = tmp_path / "helium-token"
        self.hp_token_file.write_text(HELIUM_TOKEN + "\n", encoding="utf-8")
        self.api_token_file = tmp_path / "api-token"
        self.api_token_file.write_text(API_TOKEN + "\n", encoding="utf-8")
        self.chat_token_file = tmp_path / "chat-token"
        self.chat_token_file.write_text(CHAT_TOKEN + "\n", encoding="utf-8")
        self.local_token_file = tmp_path / "local-token"
        self.local_token = "local_secret_token_xyz987654321"
        self.local_token_file.write_text(self.local_token + "\n", encoding="utf-8")

        self.fake_hub = FakeHub()
        self.fake_push = FakePush()
        self.notify = pcapi.Notify(self.fake_push, data_dir=str(tmp_path / "data"))
        self.wakes: list[dict[str, Any]] = []

        self.store = chat_mod.ChatHistoryStore(str(tmp_path / "chat-history.jsonl"))
        self.chat_mgr = chat_mod.ChatManager(
            store=self.store,
            notify=self.notify,
            watch_t3_events=False,
            uploads_dir=str(tmp_path / "uploads"),
            delivery_state_file=str(tmp_path / "delivery.json"),
            browser_handoffs_fn=lambda: self.handoff_mgr.list_active_cached(),
        )

        self.handoff_mgr = bh_mod.BrowserHandoffManager(
            base_url=helium.url,
            token_file=str(self.hp_token_file),
            push_notify_fn=lambda sess, ev: self.notify.send_browser_handoff(sess, ev),
            hub_publish_fn=lambda ev, data: self.fake_hub.publish(ev, data),
            chat_emit_fn=lambda _ev, data: self.chat_mgr.emit_browser_handoff(data),
            wake_fn=lambda payload: self.wakes.append(dict(payload)),
        )

        self._saved: dict[str, Any] = {}
        self.server: pcapi.Server | None = None
        self.thread: threading.Thread | None = None
        self.base_url: str = ""

    def __enter__(self) -> "_TestPcApiEnv":
        self._saved = {
            "HUB": pcapi.HUB,
            "PUSH": pcapi.PUSH,
            "NOTIFY": pcapi.NOTIFY,
            "CHAT": pcapi.CHAT,
            "BROWSER_HANDOFF": pcapi.BROWSER_HANDOFF,
            "LOCAL_TOKEN_FILE": pcapi.LOCAL_TOKEN_FILE,
            "API_TOKEN_FILE": pcapi.API_TOKEN_FILE,
            "CHAT_TOKEN_FILE": chat_mod.CHAT_TOKEN_FILE,
            "ALLOWED_LOGINS": pcapi.ALLOWED_LOGINS,
            "AUTH_USERS": pcapi.AUTH_USERS,
            "ENV_API_TOK": os.environ.get("PCAPI_API_TOKEN"),
            "ENV_CHAT_TOK": os.environ.get("PCAPI_CHAT_TOKEN"),
        }
        pcapi.HUB = self.fake_hub
        pcapi.PUSH = self.fake_push
        pcapi.NOTIFY = self.notify
        pcapi.CHAT = self.chat_mgr
        pcapi.BROWSER_HANDOFF = self.handoff_mgr
        pcapi.LOCAL_TOKEN_FILE = str(self.local_token_file)
        pcapi.API_TOKEN_FILE = str(self.api_token_file)
        chat_mod.CHAT_TOKEN_FILE = str(self.chat_token_file)
        pcapi.ALLOWED_LOGINS = {"ayush@example.com"}
        pcapi.AUTH_USERS = pcapi.auth_users_mod.AuthStore(
            users_path=str(self.tmp_path / "users.json"),
            sessions_path=str(self.tmp_path / "sessions.json"),
        )
        pcapi.AUTH_USERS.ensure_initialized()
        os.environ["PCAPI_API_TOKEN"] = str(self.api_token_file)
        os.environ["PCAPI_CHAT_TOKEN"] = str(self.chat_token_file)
        with pcapi._TOKEN_FILE_CACHE_LOCK:
            pcapi._TOKEN_FILE_CACHE.clear()

        self.server = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        port = self.server.server_address[1]
        self.base_url = f"http://127.0.0.1:{port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        return self

    def __exit__(self, *_exc) -> None:
        if self.server is not None:
            self.server.shutdown()
            self.server.server_close()
        self.chat_mgr.stop()
        for k in ("HUB", "PUSH", "NOTIFY", "CHAT", "BROWSER_HANDOFF", "LOCAL_TOKEN_FILE", "API_TOKEN_FILE", "ALLOWED_LOGINS", "AUTH_USERS"):
            setattr(pcapi, k, self._saved[k])
        chat_mod.CHAT_TOKEN_FILE = self._saved["CHAT_TOKEN_FILE"]
        if self._saved["ENV_API_TOK"] is None:
            os.environ.pop("PCAPI_API_TOKEN", None)
        else:
            os.environ["PCAPI_API_TOKEN"] = self._saved["ENV_API_TOK"]
        if self._saved["ENV_CHAT_TOK"] is None:
            os.environ.pop("PCAPI_CHAT_TOKEN", None)
        else:
            os.environ["PCAPI_CHAT_TOKEN"] = self._saved["ENV_CHAT_TOK"]
        with pcapi._TOKEN_FILE_CACHE_LOCK:
            pcapi._TOKEN_FILE_CACHE.clear()

    def req(
        self,
        method: str,
        path: str,
        *,
        body: Any = None,
        headers: dict[str, str] | None = None,
        raw_body: bytes | None = None,
    ) -> tuple[int, dict[str, str], bytes]:
        hdrs = dict(headers or {})
        data: bytes | None = raw_body
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        r = urllib.request.Request(f"{self.base_url}{path}", data=data, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(r, timeout=5) as resp:
                return resp.status, dict(resp.headers.items()), resp.read()
        except urllib.error.HTTPError as e:
            raw = e.read()
            e.close()
            return e.code, dict(e.headers.items()), raw


@pytest.fixture
def env(tmp_path: Path):
    helium = MockHeliumPilot().start()
    try:
        with _TestPcApiEnv(tmp_path, helium) as test_env:
            yield test_env
    finally:
        helium.stop()


def test_auth_enforcement_client_and_local_hook(env: _TestPcApiEnv):
    sess = _sample_session("ho_auth0001")
    env.helium.sessions[sess["id"]] = dict(sess)

    # 1. Client endpoints require auth -> 401 without token or with bad token
    for method, path, body in [
        ("GET", "/pc/api/browser-handoff/active", None),
        ("GET", "/pc/api/browser-handoff/ho_auth0001", None),
        ("GET", "/pc/api/browser-handoff/ho_auth0001/stream", None),
        ("GET", "/pc/api/browser-handoff/ho_auth0001/view", None),
        ("POST", "/pc/api/browser-handoff/ho_auth0001/input", {"event": {"type": "click", "x": 10, "y": 20}}),
        ("POST", "/pc/api/browser-handoff/ho_auth0001/complete", {"status": "done"}),
    ]:
        code, _, _ = env.req(method, path, body=body)
        assert code == 401, f"expected 401 for unauth {method} {path}, got {code}"
        code_bad, _, _ = env.req(
            method, path, body=body, headers={"Authorization": "Bearer wrong-token"}
        )
        assert code_bad == 401, f"expected 401 for bad bearer on {method} {path}, got {code_bad}"

    # 2. Local webhook requires X-PC-Local-Token (401 without / wrong token; 403 if proxied)
    code, _, _ = env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "created", "session": sess, "timed_out_wait": False},
    )
    assert code == 401
    code, _, _ = env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "created", "session": sess, "timed_out_wait": False},
        headers={"X-PC-Local-Token": "wrong"},
    )
    assert code == 401
    code, _, _ = env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "created", "session": sess, "timed_out_wait": False},
        headers={"X-PC-Local-Token": env.local_token, "X-Forwarded-For": "203.0.113.5"},
    )
    assert code == 403

    # 3. Non-admin member user session is strictly denied (403)
    with pcapi.AUTH_USERS._lock:
        udata = pcapi.AUTH_USERS._load_users_locked()
        member_tok, _ = pcapi.AUTH_USERS._mint_session_locked(udata["users"]["amrita"], "Phone")
    code, _, _ = env.req(
        "GET",
        "/pc/api/browser-handoff/active",
        headers={"Authorization": f"Bearer {member_tok}"},
    )
    assert code == 403

    # 4. Both unified api-token and chat-token succeed on client routes
    for tok in (API_TOKEN, CHAT_TOKEN):
        code, _, raw = env.req(
            "GET",
            "/pc/api/browser-handoff/active",
            headers={"Authorization": f"Bearer {tok}"},
        )
        assert code == 200
        payload = json.loads(raw)
        assert len(payload["sessions"]) == 1
        assert payload["sessions"][0]["id"] == "ho_auth0001"
    assert env.helium.auth_failures == 0


def test_webhook_notify_fcm_sse_and_chat_hydration(env: _TestPcApiEnv):
    sess = _sample_session("ho_notify01")
    chat_q = env.chat_mgr.subscribe()
    try:
        code, _, raw = env.req(
            "POST",
            "/pc/api/local/browser-handoff/notify",
            body={"event": "created", "session": sess, "timed_out_wait": False},
            headers={"X-PC-Local-Token": env.local_token},
        )
        assert code == 200
        res = json.loads(raw)
        assert res["ok"] is True
        assert res["active_count"] == 1
        assert res["woke"] is False

        # FCM high-priority push queued with required fields
        assert len(env.fake_push.enqueued) == 1
        fcm_data, high, ttl = env.fake_push.enqueued[0]
        assert high is True
        assert ttl > 0
        assert fcm_data["kind"] == "browser_handoff"
        assert fcm_data["handoff_id"] == "ho_notify01"
        assert fcm_data["id"] == "ho_notify01"
        assert fcm_data["domain"] == "hsbc.mandatehq.com"
        assert fcm_data["title"] == "Browser action needed"
        assert fcm_data["body"] == "hsbc.mandatehq.com — Solve reCAPTCHA & log in"

        # Broadcast to /pc/api/events HUB
        assert len(env.fake_hub.events) == 1
        hub_ev, hub_data = env.fake_hub.events[0]
        assert hub_ev == "browser_handoff"
        assert hub_data["type"] == "browser_handoff"
        assert hub_data["event"] == "created"
        assert hub_data["session"]["id"] == "ho_notify01"
        assert len(hub_data["sessions"]) == 1

        # Broadcast to active chat SSE listeners (/pc/api/chat/events)
        chat_ev, chat_data = chat_q.get(timeout=2.0)
        assert chat_ev == "browser_handoff"
        assert chat_data["type"] == "browser_handoff"
        assert chat_data["session"]["id"] == "ho_notify01"

        # Chat hydration & waiting-for-user-input guard
        snap = env.chat_mgr.snapshot_state()
        assert len(snap["browser_handoffs"]) == 1
        assert snap["browser_handoffs"][0]["id"] == "ho_notify01"
        assert env.chat_mgr._has_pending_inputs_for_active_turn() is True

        m_code, _, m_raw = env.req(
            "GET",
            "/pc/api/chat/messages",
            headers={"Authorization": f"Bearer {API_TOKEN}"},
        )
        assert m_code == 200
        m_payload = json.loads(m_raw)
        assert len(m_payload["browser_handoffs"]) == 1
        assert m_payload["browser_handoffs"][0]["id"] == "ho_notify01"
    finally:
        env.chat_mgr.unsubscribe(chat_q)


def test_timed_out_wait_wake_and_no_double_wake(env: _TestPcApiEnv):
    # Case 1: timed_out_wait=False -> MUST NOT wake when completed
    s1 = _sample_session("ho_nowake01", timed_out_wait=False)
    env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "created", "session": s1, "timed_out_wait": False},
        headers={"X-PC-Local-Token": env.local_token},
    )
    code, _, raw = env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "completed", "session": {**s1, "status": "done"}, "timed_out_wait": False},
        headers={"X-PC-Local-Token": env.local_token},
    )
    assert code == 200
    assert json.loads(raw)["woke"] is False
    assert env.wakes == []
    assert env.chat_mgr._has_pending_inputs_for_active_turn() is False

    # Case 2: timed_out_wait=True -> MUST wake ONCE on completed
    s2 = _sample_session("ho_wake0002", timed_out_wait=True)
    env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "created", "session": s2, "timed_out_wait": False},
        headers={"X-PC-Local-Token": env.local_token},
    )
    code, _, raw = env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "completed", "session": {**s2, "status": "done"}, "timed_out_wait": True},
        headers={"X-PC-Local-Token": env.local_token},
    )
    assert code == 200
    assert json.loads(raw)["woke"] is True
    assert len(env.wakes) == 1
    assert "ho_wake0002" in env.wakes[0]["text"]
    assert "hsbc.mandatehq.com" in env.wakes[0]["text"]

    # Duplicate completed webhook for same id -> MUST NOT double-wake
    code_dup, _, raw_dup = env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "completed", "session": {**s2, "status": "done"}, "timed_out_wait": True},
        headers={"X-PC-Local-Token": env.local_token},
    )
    assert code_dup == 200
    assert json.loads(raw_dup)["woke"] is False
    assert len(env.wakes) == 1

    # Case 3: cancelled / expired with timed_out_wait=True -> MUST NOT wake
    s3 = _sample_session("ho_cancel03", timed_out_wait=True)
    env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "cancelled", "session": {**s3, "status": "cancelled"}, "timed_out_wait": True},
        headers={"X-PC-Local-Token": env.local_token},
    )
    assert len(env.wakes) == 1


def test_sse_stream_proxy_and_clean_upstream_disconnect(env: _TestPcApiEnv):
    sess = _sample_session("ho_stream01")
    env.helium.sessions[sess["id"]] = dict(sess)

    req = urllib.request.Request(
        f"{env.base_url}/pc/api/browser-handoff/ho_stream01/stream",
        headers={"Authorization": f"Bearer {API_TOKEN}"},
        method="GET",
    )
    resp = urllib.request.urlopen(req, timeout=5)
    try:
        assert resp.status == 200
        assert "text/event-stream" in (resp.headers.get("Content-Type") or "")
        assert resp.headers.get("X-Accel-Buffering") == "no"
        assert "no-cache" in (resp.headers.get("Cache-Control") or "")

        received_events: list[tuple[str, dict[str, Any]]] = []
        ev_name = ""
        while len(received_events) < 3:
            line = resp.readline().decode("utf-8")
            assert line != "", "stream closed prematurely"
            s = line.strip()
            if s.startswith("event:"):
                ev_name = s[6:].strip()
            elif s.startswith("data:"):
                received_events.append((ev_name, json.loads(s[5:].strip())))

        assert received_events[0][0] == "state"
        assert received_events[0][1]["id"] == "ho_stream01"
        assert received_events[1][0] == "frame"
        assert received_events[1][1]["seq"] == 1
        assert received_events[1][1]["device_width"] == 1280
        assert received_events[2][0] == "frame"
        assert received_events[2][1]["seq"] == 2
        assert env.helium.stream_connected.is_set()
    finally:
        # Disconnect client and verify upstream helium-pilot socket closes promptly
        resp.close()

    assert env.helium.stream_disconnected.wait(timeout=3.0), "upstream SSE socket did not close on client disconnect"


def test_input_proxy_and_keystroke_privacy(env: _TestPcApiEnv):
    sess = _sample_session("ho_input001")
    env.helium.sessions[sess["id"]] = dict(sess)

    stdout_buf = io.StringIO()
    stderr_buf = io.StringIO()
    with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
        # 1. Valid text password input
        code, _, raw = env.req(
            "POST",
            "/pc/api/browser-handoff/ho_input001/input",
            body={"event": {"type": "text", "text": SECRET_PASSWORD}},
            headers={"Authorization": f"Bearer {API_TOKEN}"},
        )
        assert code == 200
        assert json.loads(raw)["ok"] is True

        # 2. Batch input (drag sequence + key)
        code, _, _ = env.req(
            "POST",
            "/pc/api/browser-handoff/ho_input001/input",
            body={
                "events": [
                    {"type": "mousedown", "x": 100, "y": 200},
                    {"type": "mousemove", "x": 250, "y": 200},
                    {"type": "mouseup", "x": 250, "y": 200},
                    {"type": "key", "key": "Enter"},
                ]
            },
            headers={"Authorization": f"Bearer {API_TOKEN}"},
        )
        assert code == 200

        # 3. Malformed JSON containing secret must NOT echo or log secret
        code_bad, _, raw_bad = env.req(
            "POST",
            "/pc/api/browser-handoff/ho_input001/input",
            raw_body=f'{{"event":{{"type":"text","text":"{SECRET_PASSWORD}"'.encode("utf-8"),
            headers={"Authorization": f"Bearer {API_TOKEN}", "Content-Type": "application/json"},
        )
        assert code_bad == 400
        assert SECRET_PASSWORD not in raw_bad.decode("utf-8", errors="replace")

        # 4. Invalid event type containing secret must NOT echo or log secret
        code_inv, _, raw_inv = env.req(
            "POST",
            "/pc/api/browser-handoff/ho_input001/input",
            body={"event": {"type": "evil", "text": SECRET_PASSWORD}},
            headers={"Authorization": f"Bearer {API_TOKEN}"},
        )
        assert code_inv == 400
        assert SECRET_PASSWORD not in raw_inv.decode("utf-8", errors="replace")

    assert SECRET_PASSWORD not in stdout_buf.getvalue()
    assert SECRET_PASSWORD not in stderr_buf.getvalue()
    assert len(env.helium.received_inputs) == 2
    assert env.helium.received_inputs[0][1]["event"]["text"] == SECRET_PASSWORD


def test_complete_and_cancel_flow_and_unreachable_graceful(env: _TestPcApiEnv):
    sess = _sample_session("ho_done0001")
    env.helium.sessions[sess["id"]] = dict(sess)
    env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "created", "session": sess, "timed_out_wait": False},
        headers={"X-PC-Local-Token": env.local_token},
    )

    # Invalid status -> 400
    code, _, _ = env.req(
        "POST",
        "/pc/api/browser-handoff/ho_done0001/complete",
        body={"status": "bogus"},
        headers={"Authorization": f"Bearer {API_TOKEN}"},
    )
    assert code == 400

    # Valid complete -> proxies & removes from local active cache & broadcasts SSE
    code, _, raw = env.req(
        "POST",
        "/pc/api/browser-handoff/ho_done0001/complete",
        body={"status": "done", "note": "Solved captcha"},
        headers={"Authorization": f"Bearer {API_TOKEN}"},
    )
    assert code == 200
    assert json.loads(raw)["status"] == "done"
    assert env.handoff_mgr.list_active_cached() == []
    assert env.helium.received_completes[-1] == ("ho_done0001", {"status": "done", "note": "Solved captcha"})
    assert env.fake_hub.events[-1][0] == "browser_handoff"
    assert env.fake_hub.events[-1][1]["event"] == "completed"
    assert env.fake_hub.events[-1][1]["sessions"] == []

    # When helium-pilot is unreachable, /active gracefully returns 200 + empty sessions list
    env.helium.stop()
    code_down, _, raw_down = env.req(
        "GET",
        "/pc/api/browser-handoff/active",
        headers={"Authorization": f"Bearer {API_TOKEN}"},
    )
    assert code_down == 200
    data_down = json.loads(raw_down)
    assert data_down["sessions"] == []
    assert data_down["reachable"] is False


def test_mobile_html5_viewer_and_scoped_view_token(env: _TestPcApiEnv):
    s1 = _sample_session("ho_view0001")
    s2 = _sample_session("ho_view0002")
    env.helium.sessions[s1["id"]] = dict(s1)
    env.helium.sessions[s2["id"]] = dict(s2)

    # Authenticated GET /view returns dark mobile HTML5 fallback + minted scoped view token
    code, hdrs, raw = env.req(
        "GET",
        "/pc/api/browser-handoff/ho_view0001/view",
        headers={"Authorization": f"Bearer {API_TOKEN}"},
    )
    assert code == 200
    assert "text/html" in (hdrs.get("Content-Type") or "")
    doc = raw.decode("utf-8")
    assert "#000000" in doc
    assert "#141414" in doc
    assert "#3DDC97" in doc
    assert "Zoom CAPTCHA" in doc
    assert "hsbc.mandatehq.com" in doc
    assert 'type="password"' in doc

    # Extract minted hvt_ token from HTML boot JSON and verify scoped auth works on ho_view0001 ONLY
    m = re.search(r'"token"\s*:\s*"(hvt_[A-Za-z0-9_-]+)"', doc)
    assert m is not None, "expected minted hvt_ viewer token in HTML"
    vt = m.group(1)

    # Works on ho_view0001 /view, /input, /complete
    c_view, _, _ = env.req("GET", f"/pc/api/browser-handoff/ho_view0001/view?ht={vt}")
    assert c_view == 200
    c_in, _, _ = env.req(
        "POST",
        "/pc/api/browser-handoff/ho_view0001/input",
        body={"event": {"type": "reload"}},
        headers={"X-Handoff-Token": vt},
    )
    assert c_in == 200

    # Rejected (401) on a different handoff ID and on /active
    c_other, _, _ = env.req(
        "POST",
        "/pc/api/browser-handoff/ho_view0002/input",
        body={"event": {"type": "reload"}},
        headers={"X-Handoff-Token": vt},
    )
    assert c_other == 401
    c_active, _, _ = env.req(
        "GET",
        "/pc/api/browser-handoff/active",
        headers={"X-Handoff-Token": vt},
    )
    assert c_active == 401

    # Query ?token=<api_token> also works on /view (for direct mobile browser link fallback)
    c_qtok, _, _ = env.req("GET", f"/pc/api/browser-handoff/ho_view0001/view?token={API_TOKEN}")
    assert c_qtok == 200


def test_reconcile_stale_sessions_and_chat_sse_delivery(env: _TestPcApiEnv):
    # Inject a stale session via webhook that helium-pilot no longer knows about
    stale = _sample_session("ho_stale001")
    env.req(
        "POST",
        "/pc/api/local/browser-handoff/notify",
        body={"event": "created", "session": stale, "timed_out_wait": False},
        headers={"X-PC-Local-Token": env.local_token},
    )
    assert len(env.handoff_mgr.list_active_cached()) == 1

    # helium-pilot has only ho_live0002 active -> /active reconciles and drops ho_stale001
    live = _sample_session("ho_live0002")
    env.helium.sessions[live["id"]] = dict(live)
    code, _, raw = env.req(
        "GET",
        "/pc/api/browser-handoff/active",
        headers={"Authorization": f"Bearer {API_TOKEN}"},
    )
    assert code == 200
    sessions = json.loads(raw)["sessions"]
    assert [s["id"] for s in sessions] == ["ho_live0002"]
    assert [s["id"] for s in env.handoff_mgr.list_active_cached()] == ["ho_live0002"]

    # GET /pc/api/browser-handoff/<id> proxies 200 for live and 404 for unknown
    c_ok, _, r_ok = env.req(
        "GET",
        "/pc/api/browser-handoff/ho_live0002",
        headers={"Authorization": f"Bearer {API_TOKEN}"},
    )
    assert c_ok == 200
    assert json.loads(r_ok)["domain"] == "hsbc.mandatehq.com"

    c_404, _, _ = env.req(
        "GET",
        "/pc/api/browser-handoff/ho_missing9",
        headers={"Authorization": f"Bearer {API_TOKEN}"},
    )
    assert c_404 == 404

    # Live HTTP SSE client on /pc/api/chat/events sees initial snapshot + live browser_handoff update
    req = urllib.request.Request(
        f"{env.base_url}/pc/api/chat/events",
        headers={"Authorization": f"Bearer {API_TOKEN}"},
        method="GET",
    )
    resp = urllib.request.urlopen(req, timeout=5)
    try:
        ev_name = ""
        snap_data = None
        while snap_data is None:
            line = resp.readline().decode("utf-8").strip()
            if line.startswith("event:"):
                ev_name = line[6:].strip()
            elif line.startswith("data:") and ev_name == "snapshot":
                snap_data = json.loads(line[5:].strip())
        assert [s["id"] for s in snap_data["browser_handoffs"]] == ["ho_live0002"]

        # Trigger completed webhook -> chat SSE immediately pushes browser_handoff dismissal
        env.req(
            "POST",
            "/pc/api/local/browser-handoff/notify",
            body={"event": "completed", "session": {**live, "status": "done"}, "timed_out_wait": False},
            headers={"X-PC-Local-Token": env.local_token},
        )
        ho_data = None
        ev_name = ""
        while ho_data is None:
            line = resp.readline().decode("utf-8").strip()
            if line.startswith("event:"):
                ev_name = line[6:].strip()
            elif line.startswith("data:") and ev_name == "browser_handoff":
                ho_data = json.loads(line[5:].strip())
        assert ho_data["type"] == "browser_handoff"
        assert ho_data["event"] == "completed"
        assert ho_data["sessions"] == []
    finally:
        resp.close()


def test_active_uses_live_status_even_before_expiry(env: _TestPcApiEnv):
    # A completed session is retained by helium but immediately leaves GET /handoff.
    session = {
        **_sample_session("ho_0123456789abcdef"),
        "created_at": 1797957102179,
        "expires_at": 1797957402179,
        "timed_out_wait": True,
    }
    env.handoff_mgr._clock_ms = lambda: 1797957256126
    env.helium.sessions[session["id"]] = session
    headers = {"X-PC-Local-Token": env.local_token}

    def active():
        code, _, raw = env.req("GET", "/pc/api/browser-handoff/active", headers=headers)
        assert code == 200
        return json.loads(raw)

    assert active() == {"reachable": True, "sessions": [session]}
    session["status"] = "done"
    assert active() == {"reachable": True, "sessions": []}
    assert env.handoff_mgr.list_active_cached() == []


@pytest.mark.parametrize("event", ["created", "completed"])
def test_inflight_listing_cannot_undo_a_webhook(monkeypatch, event):
    mgr = bh_mod.BrowserHandoffManager()
    session = _sample_session()
    other = _sample_session("ho_other")
    other["created_at"] = session["created_at"] + 1
    if event == "completed":
        mgr.handle_notify({"event": "created", "session": session})

    def delayed_response(*args, **kwargs):
        before = mgr.list_active_cached()
        mgr.handle_notify({"event": event, "session": session})
        return 200, {"sessions": before + [other]}

    monkeypatch.setattr(mgr, "_upstream_json", delayed_response)
    expected = [session, other] if event == "created" else [other]
    assert mgr.list_active() == (200, {"reachable": True, "sessions": expected})
    assert mgr.list_active_cached() == expected


@pytest.mark.parametrize("response", [(503, {}), (401, {}), (200, {"sessions": None})])
def test_failed_listing_preserves_only_unexpired_webhooks(monkeypatch, response):
    session = _sample_session()
    now = session["created_at"]
    mgr = bh_mod.BrowserHandoffManager(clock_ms=lambda: now)
    mgr.handle_notify({"event": "created", "session": session})
    monkeypatch.setattr(mgr, "_upstream_json", lambda *args, **kwargs: response)
    assert mgr.list_active() == (200, {"reachable": False, "sessions": [session]})
    assert mgr.list_active_cached() == [session]
    now = session["expires_at"]
    assert mgr.list_active() == (200, {"reachable": False, "sessions": []})


def test_inflight_detail_cannot_restore_completed_session(monkeypatch):
    mgr = bh_mod.BrowserHandoffManager()
    session = _sample_session()

    def delayed_response(*args, **kwargs):
        mgr.handle_notify({"event": "completed", "session": session})
        return 200, session

    monkeypatch.setattr(mgr, "_upstream_json", delayed_response)
    assert mgr.get_session(session["id"])[0] == 404
    assert mgr.list_active_cached() == []
