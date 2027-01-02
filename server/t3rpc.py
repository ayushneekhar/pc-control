"""Minimal client for T3 Code's native environment API (HTTP + Effect RPC over WebSocket).

T3 Code exposes `secrets.answerRequest` (the `SecretRequestAnswerInput` RPC behind the
desktop's secret card) only on its `/ws` RPC socket, not over MCP. MCP bearer sessions are
rejected outside `/mcp`, so this module keeps its own scoped bearer session, minted once with
the bundled CLI (`t3 auth session issue --scope orchestration:read --scope orchestration:operate`)
and cached 0600 under `~/.config/pc-control/`.

SECURITY: secret values pass through `answer_secret_request()` only. They are never logged,
never stored, and never included in returned values or raised exception messages.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import socket
import struct
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any

HOME = os.path.expanduser("~")


T3_RUNTIME_FILE = os.path.join(HOME, ".t3", "userdata", "server-runtime.json")


def _discover_t3_base_url(
    default: str = "http://127.0.0.1:3773",
    runtime_file: str | None = None,
) -> str:
    runtime_path = os.path.expanduser(runtime_file) if runtime_file is not None else T3_RUNTIME_FILE
    try:
        with open(runtime_path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        origin = data.get("origin") if isinstance(data, dict) else None
        if isinstance(origin, str) and origin.strip().startswith(("http://", "https://")):
            return origin.strip().rstrip("/")
    except Exception:
        pass
    return default


_INITIAL_AUTO_BASE_URL = _discover_t3_base_url()
T3_BASE_URL = (os.environ.get("PCAPI_T3_BASE_URL") or _INITIAL_AUTO_BASE_URL).rstrip("/")
T3_CLI_PATH = os.environ.get("T3CODE_CLI_PATH") or os.path.join(HOME, ".t3", "bin", "t3")
T3_RPC_SESSION_FILE = os.environ.get(
    "PCAPI_T3_RPC_SESSION_FILE",
    os.path.join(HOME, ".config", "pc-control", "t3-rpc-session.json"),
)
T3_RPC_SCOPES = ("orchestration:read", "orchestration:operate")
T3_RPC_SESSION_TTL = "30d"
T3_RPC_SESSION_LABEL = "PC Control (chat input cards)"
ORCHESTRATION_PROTOCOL = "2"

_WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_ISSUE_MIN_GAP_S = 60.0
_EXPIRY_MARGIN_S = 6 * 3600.0


class T3RpcError(RuntimeError):
    """Failure talking to T3's environment API. Messages never carry secret values."""

    def __init__(self, message: str, *, reason: str | None = None, status: int | None = None) -> None:
        super().__init__(message)
        self.reason = reason
        self.status = status


class T3RpcAuthError(T3RpcError):
    pass


def _parse_iso_epoch(value: Any) -> float | None:
    if not isinstance(value, str) or not value.strip():
        return None
    from datetime import datetime

    try:
        return datetime.fromisoformat(value.strip().replace("Z", "+00:00")).timestamp()
    except ValueError:
        return None


class _MiniWebSocket:
    """Stdlib-only RFC 6455 text-frame client (pc-api runs with `python3 -I`, no site-packages)."""

    def __init__(self, sock: socket.socket, leftover: bytes) -> None:
        self._sock = sock
        self._buf = bytearray(leftover)

    @classmethod
    def connect(cls, url: str, headers: dict[str, str], timeout: float) -> "_MiniWebSocket":
        parts = urllib.parse.urlsplit(url)
        host = parts.hostname or "127.0.0.1"
        port = parts.port or 80
        path = parts.path or "/"
        if parts.query:
            path = f"{path}?{parts.query}"
        sock = socket.create_connection((host, port), timeout=timeout)
        try:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
            key = base64.b64encode(os.urandom(16)).decode("ascii")
            lines = [
                f"GET {path} HTTP/1.1",
                f"Host: {host}:{port}",
                "Upgrade: websocket",
                "Connection: Upgrade",
                f"Sec-WebSocket-Key: {key}",
                "Sec-WebSocket-Version: 13",
            ]
            lines.extend(f"{k}: {v}" for k, v in headers.items())
            sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode("latin-1"))
            buf = bytearray()
            while b"\r\n\r\n" not in buf:
                chunk = sock.recv(4096)
                if not chunk:
                    raise T3RpcError("T3 WebSocket closed during handshake")
                buf.extend(chunk)
                if len(buf) > 65536:
                    raise T3RpcError("T3 WebSocket handshake too large")
            idx = buf.index(b"\r\n\r\n")
            head = bytes(buf[:idx]).decode("latin-1", errors="replace").split("\r\n")
            status_line = head[0] if head else ""
            try:
                status = int(status_line.split(" ", 2)[1])
            except (IndexError, ValueError):
                status = 0
            if status != 101:
                if status in (401, 403):
                    raise T3RpcAuthError(f"T3 WebSocket auth rejected ({status})", status=status)
                raise T3RpcError(f"T3 WebSocket upgrade failed ({status or 'no status'})", status=status)
            hdrs = {}
            for line in head[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    hdrs[k.strip().lower()] = v.strip()
            expected = base64.b64encode(hashlib.sha1((key + _WS_GUID).encode("ascii")).digest()).decode("ascii")
            if hdrs.get("sec-websocket-accept") != expected:
                raise T3RpcError("T3 WebSocket accept mismatch")
            return cls(sock, bytes(buf[idx + 4:]))
        except Exception:
            try:
                sock.close()
            except OSError:
                pass
            raise

    def _read_exact(self, n: int) -> bytes:
        while len(self._buf) < n:
            chunk = self._sock.recv(max(4096, n - len(self._buf)))
            if not chunk:
                raise T3RpcError("T3 WebSocket closed")
            self._buf.extend(chunk)
        out = bytes(self._buf[:n])
        del self._buf[:n]
        return out

    def send_frame(self, opcode: int, data: bytes) -> None:
        header = bytearray([0x80 | (opcode & 0x0F)])
        n = len(data)
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header.extend(struct.pack("!H", n))
        else:
            header.append(0x80 | 127)
            header.extend(struct.pack("!Q", n))
        mask = os.urandom(4)
        header.extend(mask)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(data))
        self._sock.sendall(bytes(header) + masked)

    def send_text(self, text: str) -> None:
        self.send_frame(0x1, text.encode("utf-8"))

    def recv_text(self) -> str:
        parts: list[bytes] = []
        while True:
            b0, b1 = self._read_exact(2)
            fin = bool(b0 & 0x80)
            opcode = b0 & 0x0F
            n = b1 & 0x7F
            if n == 126:
                n = struct.unpack("!H", self._read_exact(2))[0]
            elif n == 127:
                n = struct.unpack("!Q", self._read_exact(8))[0]
            mask = self._read_exact(4) if (b1 & 0x80) else b""
            payload = self._read_exact(n) if n else b""
            if mask:
                payload = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
            if opcode == 0x8:
                raise T3RpcError("T3 WebSocket closed by server")
            if opcode == 0x9:
                self.send_frame(0xA, payload)
                continue
            if opcode == 0xA:
                continue
            parts.append(payload)
            if fin:
                return b"".join(parts).decode("utf-8", errors="replace")

    def close(self) -> None:
        try:
            self.send_frame(0x8, struct.pack("!H", 1000))
        except OSError:
            pass
        try:
            self._sock.close()
        except OSError:
            pass


class T3NativeClient:
    """Bearer-session client for T3's `/api/orchestration/*` HTTP routes and `/ws` RPC."""

    def __init__(
        self,
        *,
        base_url: str | None = None,
        session_file: str = T3_RPC_SESSION_FILE,
        cli_path: str = T3_CLI_PATH,
        timeout: float = 10.0,
        runtime_file: str | None = None,
    ) -> None:
        self._runtime_file = os.path.expanduser(runtime_file) if runtime_file is not None else T3_RUNTIME_FILE
        env_base = os.environ.get("PCAPI_T3_BASE_URL")
        if base_url is not None:
            self.base_url = base_url.rstrip("/")
            self._auto_discover = False
        elif runtime_file is not None:
            self.base_url = _discover_t3_base_url(runtime_file=self._runtime_file).rstrip("/")
            self._auto_discover = True
        elif env_base:
            self.base_url = env_base.rstrip("/")
            self._auto_discover = False
        elif T3_BASE_URL != _INITIAL_AUTO_BASE_URL:
            self.base_url = T3_BASE_URL.rstrip("/")
            self._auto_discover = False
        else:
            self.base_url = _discover_t3_base_url(runtime_file=self._runtime_file).rstrip("/")
            self._auto_discover = True
        self.session_file = session_file
        self.cli_path = cli_path
        self.timeout = timeout
        self._lock = threading.Lock()
        self._token: str | None = None
        self._expires_at: float | None = None
        self._last_issue_attempt = 0.0
        self._rpc_seq = 0

    def _maybe_refresh_base_url(self) -> bool:
        """Re-read `~/.t3/userdata/server-runtime.json` if T3 Code restarted on a new port."""
        if not self._auto_discover:
            return False
        new_base = _discover_t3_base_url(default="", runtime_file=self._runtime_file).rstrip("/")
        if not new_base:
            return False
        with self._lock:
            if new_base == self.base_url:
                return False
            self.base_url = new_base
            return True

    # ---------------------------------------------------------------- session token

    def _load_cached_locked(self) -> None:
        env_tok = (os.environ.get("PCAPI_T3_RPC_TOKEN") or "").strip()
        if env_tok:
            self._token, self._expires_at = env_tok, None
            return
        try:
            with open(self.session_file, "r", encoding="utf-8") as fh:
                data = json.load(fh)
        except (OSError, ValueError):
            return
        tok = data.get("token") if isinstance(data, dict) else None
        if isinstance(tok, str) and tok.strip():
            self._token = tok.strip()
            self._expires_at = _parse_iso_epoch(data.get("expiresAt"))

    def _issue_locked(self) -> None:
        now = time.monotonic()
        if self._last_issue_attempt and now - self._last_issue_attempt < _ISSUE_MIN_GAP_S:
            raise T3RpcAuthError("T3 session issue rate-limited; retry shortly")
        self._last_issue_attempt = now
        record = self._issue_session(T3_RPC_SCOPES, T3_RPC_SESSION_TTL, T3_RPC_SESSION_LABEL)
        os.makedirs(os.path.dirname(self.session_file), mode=0o700, exist_ok=True)
        tmp = f"{self.session_file}.tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(record, fh)
        os.replace(tmp, self.session_file)
        self._token = record["token"]
        self._expires_at = _parse_iso_epoch(record.get("expiresAt"))

    def _issue_session(self, scopes, ttl, label):
        cmd = [self.cli_path, "auth", "session", "issue"]
        for scope in scopes:
            cmd += ["--scope", scope]
        cmd += ["--ttl", ttl, "--label", label, "--json"]
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=60, check=False)
        except (OSError, subprocess.SubprocessError) as exc:
            raise T3RpcAuthError(f"T3 CLI unavailable: {type(exc).__name__}") from None
        if proc.returncode != 0:
            raise T3RpcAuthError(f"T3 CLI session issue failed (exit {proc.returncode})")
        out = proc.stdout or ""
        start, end = out.find("{"), out.rfind("}")
        try:
            data = json.loads(out[start:end + 1]) if 0 <= start < end else {}
        except ValueError:
            raise T3RpcAuthError("T3 CLI returned unreadable session JSON") from None
        tok = data.get("token") if isinstance(data, dict) else None
        if not isinstance(tok, str) or not tok.strip():
            raise T3RpcAuthError("T3 CLI returned no session token")
        return {
            "token": tok.strip(),
            "sessionId": data.get("sessionId"),
            "expiresAt": data.get("expiresAt"),
            "scopes": data.get("scopes"),
            "issuedAt": int(time.time()),
        }

    def _get_token(self, *, force_new: bool = False) -> str:
        with self._lock:
            if force_new:
                self._token = None
                self._expires_at = None
            if self._token is None and not force_new:
                self._load_cached_locked()
            expiring = self._expires_at is not None and self._expires_at - time.time() < _EXPIRY_MARGIN_S
            if self._token is None or expiring:
                self._issue_locked()
            assert self._token is not None
            return self._token

    def _with_auth_retry(self, fn):
        try:
            return fn(self._get_token())
        except T3RpcAuthError as exc:
            if exc.status not in (401, 403):
                raise
            return fn(self._get_token(force_new=True))

    # ---------------------------------------------------------------- HTTP

    def get_thread_projection(self, thread_id: str) -> dict[str, Any]:
        """GET /api/orchestration/threads/:id/bounded → `projection` (runs, turnItems, runtimeRequests …)."""
        quoted = urllib.parse.quote(thread_id, safe="")

        def _do(token: str) -> dict[str, Any]:
            for attempt in range(2):
                with self._lock:
                    base = self.base_url
                url = f"{base}/api/orchestration/threads/{quoted}/bounded"
                req = urllib.request.Request(
                    url,
                    headers={
                        "Authorization": f"Bearer {token}",
                        "x-t3-orchestration-protocol": ORCHESTRATION_PROTOCOL,
                        "Accept": "application/json",
                    },
                )
                try:
                    with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                        data = json.loads(resp.read())
                except urllib.error.HTTPError as exc:
                    if exc.code in (401, 403):
                        raise T3RpcAuthError(f"T3 API auth rejected ({exc.code})", status=exc.code) from None
                    raise T3RpcError(f"T3 API error {exc.code}", status=exc.code) from None
                except (OSError, ValueError) as exc:
                    if attempt == 0 and isinstance(exc, OSError) and self._maybe_refresh_base_url():
                        continue
                    raise T3RpcError(f"T3 API unreachable: {type(exc).__name__}") from None
                proj = data.get("projection") if isinstance(data, dict) else None
                return proj if isinstance(proj, dict) else {}
            return {}

        return self._with_auth_retry(_do)

    # ---------------------------------------------------------------- WS RPC

    def call_rpc(self, tag: str, payload: dict[str, Any], *, timeout: float | None = None,
                 token: str | None = None) -> Any:
        """Send one Effect RPC request on `/ws` and return the success value.

        Raises `T3RpcError` with the typed failure `reason` (never the payload) on failure.
        """
        wait_s = float(timeout if timeout is not None else self.timeout)

        def _do(token: str) -> Any:
            with self._lock:
                self._rpc_seq += 1
                req_id = str(self._rpc_seq)
            ws: _MiniWebSocket | None = None
            for attempt in range(2):
                with self._lock:
                    base = self.base_url
                url = f"{base.replace('http://', 'ws://', 1).replace('https://', 'wss://', 1)}/ws?orchestrationProtocol={ORCHESTRATION_PROTOCOL}"
                try:
                    ws = _MiniWebSocket.connect(url, {"Authorization": f"Bearer {token}"}, timeout=wait_s)
                    break
                except OSError as exc:
                    if attempt == 0 and self._maybe_refresh_base_url():
                        continue
                    raise T3RpcError(f"T3 RPC {tag} transport error: {type(exc).__name__}") from None
            assert ws is not None
            try:
                ws.send_text(
                    json.dumps(
                        {"_tag": "Request", "id": req_id, "tag": tag, "payload": payload, "headers": []},
                        separators=(",", ":"),
                    )
                )
                deadline = time.monotonic() + wait_s
                while True:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        raise T3RpcError(f"T3 RPC {tag} timed out", reason="timeout")
                    ws._sock.settimeout(remaining)
                    try:
                        raw = ws.recv_text()
                    except socket.timeout:
                        raise T3RpcError(f"T3 RPC {tag} timed out", reason="timeout") from None
                    try:
                        msg = json.loads(raw)
                    except ValueError:
                        continue
                    if not isinstance(msg, dict):
                        continue
                    if msg.get("_tag") == "Ping":
                        ws.send_text('{"_tag":"Pong"}')
                        continue
                    if msg.get("_tag") != "Exit" or str(msg.get("requestId")) != req_id:
                        continue
                    exit_obj = msg.get("exit") if isinstance(msg.get("exit"), dict) else {}
                    if exit_obj.get("_tag") == "Success":
                        return exit_obj.get("value")
                    raise _rpc_failure(tag, exit_obj)
            except OSError as exc:
                raise T3RpcError(f"T3 RPC {tag} transport error: {type(exc).__name__}") from None
            finally:
                ws.close()

        return _do(token) if token else self._with_auth_retry(_do)

    def enable_captains(self) -> None:
        # Only this one-time machine preference requires settings:write.
        # Never persist that permission in the ordinary chat session.
        session = self._issue_session(("settings:write",), "5m", "PC Control (enable Captains)")
        self.call_rpc("server.updateSettings", {"patch": {"captainsEnabled": True}}, token=session["token"])

    def answer_secret_request(self, thread_id: str, turn_item_id: str, answer: dict[str, Any]) -> dict[str, Any]:
        """`secrets.answerRequest` with `{type:"save",secret}`, `{type:"save",values}` or `{type:"decline"}`.

        Returns only `{"ok": True, "answer": "<type>"}`; the RPC result is discarded so no value echoes back.
        """
        a_type = answer.get("type") if isinstance(answer, dict) else None
        if a_type not in ("save", "decline"):
            raise T3RpcError("answer.type must be save or decline", reason="invalid_answer")
        self.call_rpc(
            "secrets.answerRequest",
            {"threadId": thread_id, "turnItemId": turn_item_id, "answer": answer},
        )
        return {"ok": True, "answer": a_type}


def _rpc_failure(tag: str, exit_obj: dict[str, Any]) -> T3RpcError:
    cause = exit_obj.get("cause")
    entries = cause if isinstance(cause, list) else [cause] if isinstance(cause, dict) else []
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        err = entry.get("error") if isinstance(entry.get("error"), dict) else None
        if err is not None:
            reason = str(err.get("reason") or err.get("code") or err.get("_tag") or "failed")
            return T3RpcError(f"T3 RPC {tag} failed: {reason}", reason=reason)
        if entry.get("_tag") in ("Die", "Interrupt"):
            return T3RpcError(f"T3 RPC {tag} failed: {entry.get('_tag').lower()}", reason="internal_error")
    return T3RpcError(f"T3 RPC {tag} failed", reason="failed")


_shared: T3NativeClient | None = None
_shared_lock = threading.Lock()


def get_shared_native_client() -> T3NativeClient:
    global _shared
    with _shared_lock:
        if _shared is None:
            _shared = T3NativeClient()
        return _shared
