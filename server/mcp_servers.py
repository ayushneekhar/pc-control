"""MCP server management for PC Control: list T3 Code's MCP servers, toggle them, count their tools.

Source of truth is T3 Code's ``mcpServers`` block in ``~/.t3/userdata/settings.json``. Toggles go through
``t3_mcp_server_update`` (via ``~/agent/t3call.py``) so T3 Code owns the write and hot-reloads cleanly.

Tool counts never block a GET: they come from the probe cache file or Antigravity's materialized
per-tool schema dirs, and anything still unknown is probed (``initialize`` + ``tools/list``) in a
background thread with a hard timeout, then persisted to the cache.
"""

from __future__ import annotations

import glob
import hashlib
import json
import os
import select
import signal
import subprocess
import tempfile
import threading
import time
import urllib.request

HOME = os.path.expanduser("~")
SETTINGS_PATH = os.environ.get("PC_T3_SETTINGS_PATH") or os.path.join(HOME, ".t3", "userdata", "settings.json")
CACHE_PATH = os.environ.get("PC_MCP_TOOL_CACHE") or os.path.join(
    HOME, ".local", "state", "pc-control", "mcp-tool-counts.json")
ANTIGRAVITY_GLOB = os.path.join(HOME, ".t3", "userdata", "providers", "antigravity", "*", "antigravity-acp", "mcp")
T3CALL = os.environ.get("PC_T3CALL") or os.path.join(HOME, "agent", "t3call.py")

PROBE_TIMEOUT = 12.0
MAX_TOOL_NAMES = 100
PROTOCOL_VERSION = "2025-06-18"
NAME_MAX = 120


class McpError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status
        self.message = message


def _read_json(path, default=None):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return default


def _write_json_atomic(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".mcp-", dir=os.path.dirname(path))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        os.replace(tmp, path)
    except Exception:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def _env_pairs(raw):
    """Settings may store env/headers as a dict or a list of {name|key, value}; keep plain strings only."""
    out = {}
    if isinstance(raw, dict):
        items = raw.items()
    elif isinstance(raw, list):
        items = []
        for e in raw:
            if isinstance(e, dict):
                k = e.get("name") or e.get("key")
                if k:
                    items.append((k, e.get("value")))
    else:
        items = []
    for k, v in items:
        if isinstance(k, str) and isinstance(v, str):
            out[k] = v
    return out


def _transport(entry):
    t = entry.get("transport") if isinstance(entry.get("transport"), dict) else entry
    kind = str(t.get("type") or "").lower()
    if t.get("url") or kind in ("http", "sse", "streamable-http", "streamablehttp"):
        return {"type": "http", "url": str(t.get("url") or ""), "headers": _env_pairs(t.get("headers"))}
    return {
        "type": "stdio",
        "command": str(t.get("command") or ""),
        "args": [str(a) for a in (t.get("args") or []) if isinstance(a, (str, int, float))],
        "env": _env_pairs(t.get("env")),
    }


def _fingerprint(transport):
    if transport["type"] == "http":
        key = ["http", transport["url"]]
    else:
        key = ["stdio", transport["command"], transport["args"]]
    return hashlib.sha256(json.dumps(key).encode()).hexdigest()[:16]


def _summary(transport):
    if transport["type"] == "http":
        url = transport["url"]
        for p in ("https://", "http://"):
            if url.startswith(p):
                url = url[len(p):]
        return url[:80]
    cmd = os.path.basename(transport["command"]) or transport["command"]
    parts = [cmd]
    for a in transport["args"]:
        if a.startswith("http://") or a.startswith("https://"):
            a = a.split("://", 1)[1]
        parts.append(a)
        if len(" ".join(parts)) > 60:
            break
    s = " ".join(parts)
    return s if len(s) <= 64 else s[:63] + "…"


def _jsonrpc_msgs(initialize_id=1):
    init = {"jsonrpc": "2.0", "id": initialize_id, "method": "initialize", "params": {
        "protocolVersion": PROTOCOL_VERSION, "capabilities": {},
        "clientInfo": {"name": "pc-control-mcp-probe", "version": "1"}}}
    initialized = {"jsonrpc": "2.0", "method": "notifications/initialized"}
    return init, initialized


def _tools_list(req_id, cursor=None):
    params = {"cursor": cursor} if cursor else {}
    return {"jsonrpc": "2.0", "id": req_id, "method": "tools/list", "params": params}


def probe_stdio(transport, timeout=PROBE_TIMEOUT):
    """Spawn the server, run initialize + tools/list (following cursors), return tool names."""
    if not transport["command"]:
        raise RuntimeError("no command")
    env = dict(os.environ)
    env.update(transport["env"])
    proc = subprocess.Popen(
        [transport["command"], *transport["args"]],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        env=env, cwd=HOME, start_new_session=True,
    )
    deadline = time.monotonic() + timeout
    buf = b""

    def send(msg):
        proc.stdin.write((json.dumps(msg) + "\n").encode())
        proc.stdin.flush()

    def recv(want_id):
        nonlocal buf
        while True:
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                line = line.strip()
                if not line:
                    continue
                try:
                    msg = json.loads(line)
                except ValueError:
                    continue
                if isinstance(msg, dict) and msg.get("id") == want_id and ("result" in msg or "error" in msg):
                    if "error" in msg:
                        raise RuntimeError(str((msg["error"] or {}).get("message") or "error")[:200])
                    return msg.get("result") or {}
            left = deadline - time.monotonic()
            if left <= 0:
                raise TimeoutError("probe timed out")
            r, _, _ = select.select([proc.stdout], [], [], min(left, 0.5))
            if r:
                chunk = os.read(proc.stdout.fileno(), 65536)
                if not chunk:
                    raise RuntimeError("server exited")
                buf += chunk
                if len(buf) > 32 * 1024 * 1024:
                    raise RuntimeError("response too large")

    try:
        init, initialized = _jsonrpc_msgs()
        send(init)
        recv(1)
        send(initialized)
        names, cursor, req_id = [], None, 2
        while True:
            send(_tools_list(req_id, cursor))
            res = recv(req_id)
            names.extend(str(t.get("name")) for t in (res.get("tools") or []) if isinstance(t, dict))
            cursor = res.get("nextCursor")
            req_id += 1
            if not cursor or req_id > 50:
                return names
    finally:
        try:
            os.killpg(proc.pid, signal.SIGTERM)
        except (ProcessLookupError, PermissionError, OSError):
            pass
        try:
            proc.wait(timeout=2)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except OSError:
                pass
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                pass
        for s in (proc.stdin, proc.stdout):
            try:
                s.close()
            except Exception:
                pass


def probe_http(transport, timeout=PROBE_TIMEOUT):
    """Streamable-HTTP probe; accepts JSON or single-event SSE responses."""
    url = transport["url"]
    if not url.startswith(("http://", "https://")):
        raise RuntimeError("bad url")
    deadline = time.monotonic() + timeout
    session = {"id": None}

    def post(msg, want_reply=True):
        headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream",
                   "MCP-Protocol-Version": PROTOCOL_VERSION, **transport["headers"]}
        if session["id"]:
            headers["Mcp-Session-Id"] = session["id"]
        req = urllib.request.Request(url, data=json.dumps(msg).encode(), headers=headers, method="POST")
        left = max(1.0, deadline - time.monotonic())
        with urllib.request.urlopen(req, timeout=left) as r:
            sid = r.headers.get("Mcp-Session-Id")
            if sid:
                session["id"] = sid
            if not want_reply:
                return None
            ctype = (r.headers.get("Content-Type") or "").lower()
            raw = r.read(16 * 1024 * 1024).decode("utf-8", "replace")
        candidates = []
        if "text/event-stream" in ctype:
            for line in raw.splitlines():
                if line.startswith("data:"):
                    candidates.append(line[5:].strip())
        else:
            candidates.append(raw)
        for c in candidates:
            try:
                m = json.loads(c)
            except ValueError:
                continue
            if isinstance(m, dict) and m.get("id") == msg.get("id"):
                if "error" in m:
                    raise RuntimeError(str((m["error"] or {}).get("message") or "error")[:200])
                return m.get("result") or {}
        raise RuntimeError("no reply")

    init, initialized = _jsonrpc_msgs()
    post(init)
    try:
        post(initialized, want_reply=False)
    except Exception:
        pass
    names, cursor, req_id = [], None, 2
    while True:
        res = post(_tools_list(req_id, cursor))
        names.extend(str(t.get("name")) for t in (res.get("tools") or []) if isinstance(t, dict))
        cursor = res.get("nextCursor")
        req_id += 1
        if not cursor or req_id > 50:
            return names


def antigravity_tools():
    """{server name: sorted tool names} from the most recently materialized Antigravity schema dir."""
    best = {}
    for root in glob.glob(ANTIGRAVITY_GLOB):
        try:
            entries = os.listdir(root)
        except OSError:
            continue
        for name in entries:
            d = os.path.join(root, name)
            files = glob.glob(os.path.join(d, "*.json"))
            if not files:
                continue
            try:
                mtime = max(os.path.getmtime(f) for f in files)
            except OSError:
                continue
            prev = best.get(name)
            if prev is None or mtime > prev[0]:
                best[name] = (mtime, sorted(os.path.splitext(os.path.basename(f))[0] for f in files))
    return {k: v[1] for k, v in best.items()}


def _default_t3call(tool, args, timeout=30):
    r = subprocess.run(["python3", T3CALL, tool, json.dumps(args)], capture_output=True, text=True,
                       timeout=timeout)
    if r.returncode != 0:
        raise RuntimeError((r.stderr or r.stdout or "t3call failed").strip()[-240:])
    out = r.stdout.strip()
    try:
        return json.loads(out) if out else {}
    except ValueError:
        return {"text": out}


class McpServers:
    def __init__(self, settings_path=None, cache_path=None, t3call=None, prober=None, antigravity=None, on_change=None):
        self.settings_path = settings_path or SETTINGS_PATH
        self.cache_path = cache_path or CACHE_PATH
        self.t3call = t3call or _default_t3call
        self.prober = prober or self._probe
        self.antigravity = antigravity or antigravity_tools
        self.on_change = on_change
        self.lock = threading.Lock()
        self.toggle_lock = threading.Lock()
        self.probing = set()
        self.failed = {}  # fingerprint -> monotonic time of last failed probe
        self.cache = _read_json(self.cache_path, {}) or {}
        if not isinstance(self.cache, dict):
            self.cache = {}

    def _emit_change(self, payload=None):
        cb = self.on_change
        if cb is None:
            return
        try:
            cb(self.list() if payload is None else payload)
        except Exception:
            pass

    # ---- data ----
    def _servers(self):
        data = _read_json(self.settings_path, {}) or {}
        raw = data.get("mcpServers") if isinstance(data, dict) else None
        if not isinstance(raw, dict):
            return {}
        return {str(k): v for k, v in raw.items() if isinstance(v, dict)}

    @staticmethod
    def _probe(transport):
        return probe_http(transport) if transport["type"] == "http" else probe_stdio(transport)

    def _save_cache(self):
        try:
            _write_json_atomic(self.cache_path, self.cache)
        except OSError:
            pass

    def _run_probe(self, name, transport, fp):
        try:
            names = self.prober(transport)
            with self.lock:
                self.cache[name] = {"fingerprint": fp, "toolCount": len(names),
                                    "tools": names[:MAX_TOOL_NAMES], "ts": int(time.time())}
                self.failed.pop(fp, None)
                self._save_cache()
        except Exception:
            with self.lock:
                self.failed[fp] = time.monotonic()
        finally:
            with self.lock:
                self.probing.discard(name)
            self._emit_change()

    def _start_probe(self, name, transport, fp):
        # Caller holds self.lock.
        if name in self.probing:
            return
        self.probing.add(name)
        threading.Thread(target=self._run_probe, args=(name, transport, fp),
                         name=f"mcp-probe-{name}"[:40], daemon=True).start()

    def list(self, force_probe=False):
        servers = self._servers()
        ag = self.antigravity()
        rows = []
        with self.lock:
            for name, entry in servers.items():
                transport = _transport(entry)
                fp = _fingerprint(transport)
                cached = self.cache.get(name)
                tools = None
                if isinstance(cached, dict) and cached.get("fingerprint") == fp and isinstance(cached.get("toolCount"), int):
                    tools = list(cached.get("tools") or [])
                    count = cached["toolCount"]
                elif name in ag:
                    tools = ag[name]
                    count = len(tools)
                else:
                    count = None
                recently_failed = time.monotonic() - self.failed.get(fp, -1e9) < 300
                if force_probe or (count is None and not recently_failed):
                    self._start_probe(name, transport, fp)
                rows.append({
                    "name": name,
                    "enabled": entry.get("enabled", True) is not False,
                    "transport": transport["type"],
                    "summary": _summary(transport),
                    "toolCount": count,
                    "tools": (tools or [])[:MAX_TOOL_NAMES] if count is not None else [],
                    "probing": name in self.probing,
                })
            probing = bool(self.probing & set(servers))
        rows.sort(key=lambda r: r["name"].lower())
        enabled = [r for r in rows if r["enabled"]]
        return {
            "servers": rows,
            "enabledCount": len(enabled),
            "totalCount": len(rows),
            "totalEnabledTools": sum(r["toolCount"] or 0 for r in enabled),
            "probing": probing,
            "ts": int(time.time()),
        }

    def refresh(self):
        with self.lock:
            self.failed.clear()
        res = self.list(force_probe=True)
        self._emit_change(res)
        return res

    def toggle(self, name, enabled):
        if not isinstance(name, str) or not name or len(name) > NAME_MAX:
            raise McpError(400, "name is required")
        if not isinstance(enabled, bool):
            raise McpError(400, "enabled must be true or false")
        if name not in self._servers():
            raise McpError(404, f"unknown MCP server: {name}")
        with self.toggle_lock:
            current = None
            try:
                res = self.t3call("t3_mcp_servers_read", {})
                current = ((res or {}).get("servers") or {}).get(name)
            except Exception:
                current = None
            if not isinstance(current, dict):
                # Fall back to the settings.json definition (only plain-string env/header values survive).
                t = _transport(self._servers()[name])
                if t["type"] == "http":
                    current = {"url": t["url"], "headers": t["headers"]}
                else:
                    current = {"command": t["command"], "args": t["args"], "env": t["env"]}
            server = {**current, "enabled": enabled}
            try:
                self.t3call("t3_mcp_server_update", {"name": name, "server": server})
            except subprocess.TimeoutExpired:
                raise McpError(504, "T3 Code did not answer in time")
            except Exception as e:
                raise McpError(502, f"T3 Code rejected the change: {e}"[:240])
        # T3 Code writes settings.json itself; give it a moment so the reply reflects the new state.
        for _ in range(20):
            entry = self._servers().get(name)
            if entry is not None and (entry.get("enabled", True) is not False) == enabled:
                break
            time.sleep(0.1)
        res = self.list()
        self._emit_change(res)
        return res
