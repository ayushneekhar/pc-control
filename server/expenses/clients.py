"""Thin deterministic I/O clients: Gmail REST (reusing google-workspace-mcp OAuth creds), the local
helium-pilot daemon (/api/tool), and the local wacli store (read-only CLI)."""
from __future__ import annotations

import base64
import json
import os
import re
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from contextlib import contextmanager
from typing import Any, Callable, Iterator, Optional

from .parsers import AuthExpired, CollectorError, NeedsConfig

HOME = os.path.expanduser("~")


# ---------------------------------------------------------------- Gmail

DEFAULT_GMAIL_ACCOUNT = "a.neekhar01@gmail.com"
DEFAULT_GMAIL_CRED_DIR = os.path.join(HOME, ".google_workspace_mcp", "credentials")
TOKEN_URI = "https://oauth2.googleapis.com/token"
GMAIL_API = "https://gmail.googleapis.com/gmail/v1/users/me"


class GmailClient:
    """Read-only Gmail API access. Reads the refresh token from the google-workspace-mcp credential
    file and keeps its own short-lived access token in memory (never writes the shared file)."""

    def __init__(self, account: str = DEFAULT_GMAIL_ACCOUNT, cred_dir: str | None = None,
                 opener: Callable | None = None, timeout: float = 20.0):
        self.account = account
        self.cred_path = os.path.join(cred_dir or os.environ.get("PCAPI_GMAIL_CRED_DIR") or DEFAULT_GMAIL_CRED_DIR,
                                      f"{account}.json")
        self._open = opener or urllib.request.urlopen
        self._timeout = timeout
        self._lock = threading.Lock()
        self._token: Optional[str] = None
        self._token_exp = 0.0

    def _creds(self) -> dict:
        try:
            with open(self.cred_path) as f:
                d = json.load(f)
        except (OSError, ValueError):
            raise NeedsConfig(f"Gmail credentials missing for {self.account}") from None
        if not all(d.get(k) for k in ("refresh_token", "client_id", "client_secret")):
            raise NeedsConfig(f"Gmail credentials incomplete for {self.account}")
        return d

    def _access_token(self) -> str:
        with self._lock:
            if self._token and time.time() < self._token_exp - 60:
                return self._token
            d = self._creds()
            body = urllib.parse.urlencode({
                "client_id": d["client_id"], "client_secret": d["client_secret"],
                "refresh_token": d["refresh_token"], "grant_type": "refresh_token",
            }).encode()
            req = urllib.request.Request(d.get("token_uri") or TOKEN_URI, data=body)
            try:
                with self._open(req, timeout=self._timeout) as r:
                    res = json.loads(r.read().decode())
            except urllib.error.HTTPError as e:
                if e.code in (400, 401):
                    raise AuthExpired(f"Gmail OAuth refresh rejected for {self.account} (re-auth google-workspace-mcp)") from None
                raise CollectorError(f"Gmail token HTTP {e.code}") from None
            except (urllib.error.URLError, TimeoutError, OSError) as e:
                raise CollectorError(f"Gmail token endpoint unreachable: {type(e).__name__}") from None
            self._token = res["access_token"]
            self._token_exp = time.time() + int(res.get("expires_in") or 3000)
            return self._token

    def _get(self, path: str) -> dict:
        req = urllib.request.Request(f"{GMAIL_API}/{path}", headers={"Authorization": f"Bearer {self._access_token()}"})
        try:
            with self._open(req, timeout=self._timeout) as r:
                return json.loads(r.read().decode())
        except urllib.error.HTTPError as e:
            if e.code == 401:
                with self._lock:
                    self._token = None
                raise AuthExpired("Gmail API rejected the access token") from None
            raise CollectorError(f"Gmail API HTTP {e.code}") from None
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            raise CollectorError(f"Gmail API unreachable: {type(e).__name__}") from None

    def search(self, query: str, max_results: int = 50) -> list[str]:
        ids: list[str] = []
        page = None
        while len(ids) < max_results:
            q = {"q": query, "maxResults": min(100, max_results - len(ids))}
            if page:
                q["pageToken"] = page
            res = self._get("messages?" + urllib.parse.urlencode(q))
            ids += [m["id"] for m in res.get("messages") or []]
            page = res.get("nextPageToken")
            if not page:
                break
        return ids

    def message(self, msg_id: str) -> dict:
        if not re.fullmatch(r"[0-9a-fA-F]{6,32}", msg_id or ""):
            raise CollectorError("bad Gmail message id")
        return self._get(f"messages/{msg_id}?format=full")


def gmail_headers(msg: dict) -> dict:
    return {h["name"].lower(): h["value"] for h in (msg.get("payload") or {}).get("headers") or []}


def gmail_body(msg: dict, mime: str = "text/html") -> str:
    def walk(p):
        if p.get("mimeType") == mime and (p.get("body") or {}).get("data"):
            return base64.urlsafe_b64decode(p["body"]["data"] + "==").decode("utf-8", "replace")
        for c in p.get("parts") or []:
            r = walk(c)
            if r:
                return r
        return None
    return walk(msg.get("payload") or {}) or ""


def gmail_epoch(msg: dict) -> int:
    try:
        return int(msg.get("internalDate") or 0) // 1000
    except (TypeError, ValueError):
        return 0


# ---------------------------------------------------------------- helium-pilot

DEFAULT_HELIUM_URL = "http://127.0.0.1:9223"
DEFAULT_HELIUM_TOKEN = os.path.join(HOME, ".config", "rawcdp", "token")
_EVAL_PREFIX = "EVAL: "
IDLE_TAB_URLS = frozenset({"about:blank", "chrome://newtab/", "chrome://new-tab-page/", ""})


class HeliumClient:
    """Deterministic scripted steps against the local helium-pilot daemon. No LLM: every step,
    selector and eval script is fixed in code."""

    _global_lock = threading.Lock()

    def __init__(self, base_url: str | None = None, token_file: str | None = None,
                 opener: Callable | None = None):
        self.base_url = (base_url or os.environ.get("PCAPI_HELIUM_URL") or DEFAULT_HELIUM_URL).rstrip("/")
        self.token_file = token_file or os.environ.get("PCAPI_HELIUM_TOKEN") or DEFAULT_HELIUM_TOKEN
        self._open = opener or urllib.request.urlopen

    def tool(self, name: str, args: dict, timeout: float = 90.0) -> dict:
        try:
            tok = open(self.token_file).read().strip()
        except OSError:
            tok = ""
        headers = {"content-type": "application/json"}
        if tok:
            headers["authorization"] = f"Bearer {tok}"
        req = urllib.request.Request(f"{self.base_url}/api/tool",
                                     data=json.dumps({"name": name, "arguments": args}).encode(), headers=headers)
        try:
            with self._open(req, timeout=timeout) as r:
                return json.loads(r.read().decode())
        except urllib.error.HTTPError as e:
            raise CollectorError(f"helium-pilot HTTP {e.code}") from None
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            raise CollectorError(f"helium-pilot daemon unreachable: {type(e).__name__}") from None

    def act(self, steps: list[dict], tab_id: str | None = None, timeout: float = 90.0, max_chars: int = 200_000) -> str:
        args: dict[str, Any] = {"steps": steps, "return": "none", "max_chars": max_chars}
        if tab_id:
            args["tab_id"] = tab_id
        res = self.tool("browser_act", args, timeout=timeout)
        text = str(res.get("text") or "")
        if '"status": "needs_human"' in text:
            raise AuthExpired("helium-pilot hit a human verification challenge")
        if res.get("isError") or text.startswith("Completed before error") or "\nERROR:" in text[:2000]:
            raise CollectorError("helium step failed: " + text[:300].replace("\n", " "))
        return text

    @staticmethod
    def evals(text: str) -> list[Any]:
        out = []
        for line in text.split("\n"):
            if line.startswith(_EVAL_PREFIX):
                raw = line[len(_EVAL_PREFIX):]
                try:
                    out.append(json.loads(raw))
                except ValueError:
                    out.append(raw)
        return out

    def eval_json(self, steps: list[dict], tab_id: str | None = None, timeout: float = 90.0) -> Any:
        vals = self.evals(self.act(steps, tab_id=tab_id, timeout=timeout))
        if not vals:
            raise CollectorError("helium eval returned nothing")
        v = vals[-1]
        if isinstance(v, str):
            try:
                return json.loads(v)
            except ValueError:
                return v
        return v

    def net_json(self, url_pattern: str, tab_id: str | None = None) -> Any:
        args: dict[str, Any] = {"action": "get", "url_pattern": url_pattern, "max_chars": 2_000_000}
        if tab_id:
            args["tab_id"] = tab_id
        res = self.tool("browser_net", args)
        text = str(res.get("text") or "")
        if res.get("isError") or "\n" not in text:
            raise CollectorError(f"no captured response for /{url_pattern}/")
        body = text.split("\n", 1)[1]
        try:
            return json.loads(body)
        except ValueError:
            raise CollectorError(f"captured /{url_pattern}/ response is not JSON") from None

    def _open_tab(self) -> str:
        text = str(self.tool("browser_tabs", {"action": "open", "url": "about:blank"}).get("text") or "")
        m = re.search(r"Opened tab (\S+)", text)
        if not m:
            raise CollectorError("helium-pilot could not open a tab")
        return m.group(1)

    def _release(self, tab_id: Optional[str]):
        try:
            if tab_id:
                self.tool("browser_tabs", {"action": "close", "tab_id": tab_id}, timeout=15)
            status = self.tool("browser_session", {"action": "status"}, timeout=15)
            st = {}
            try:
                st = json.loads(status.get("text") or "{}")
            except ValueError:
                pass
            busy = int(st.get("activeHandoffs") or 0) > 0 or bool(st.get("waitingForHuman")) \
                or int(st.get("activeDownloads") or 0) > 0
            if st.get("running") and not busy:
                # Only blank tabs left (Helium keeps one about:blank) -> nobody else is browsing.
                listing = str(self.tool("browser_tabs", {"action": "list"}, timeout=15).get("text") or "")
                urls = [ln.rsplit("|", 1)[-1].strip() for ln in listing.splitlines() if "|" in ln]
                busy = any(u not in IDLE_TAB_URLS for u in urls)
            if st.get("running") and not busy:
                self.tool("browser_session", {"action": "sleep"}, timeout=20)
        except CollectorError:
            pass

    @contextmanager
    def session(self) -> Iterator[str]:
        """Serialize browser collectors, run inside a private tab, then close it and put Helium to
        sleep (Browser.close) unless another client still has tabs/handoffs open."""
        with self._global_lock:
            tab = None
            try:
                tab = self._open_tab()
                yield tab
            finally:
                self._release(tab)


# ---------------------------------------------------------------- wacli

class WacliClient:
    def __init__(self, binary: str | None = None, runner: Callable | None = None):
        self.binary = binary or os.environ.get("PCAPI_WACLI_BIN") or os.path.join(HOME, ".local", "bin", "wacli")
        self._run = runner or subprocess.run

    def messages(self, chat: str, after_iso: str, limit: int = 50) -> list[dict]:
        if not re.fullmatch(r"[0-9]{6,20}@s\.whatsapp\.net", chat):
            raise CollectorError("bad WhatsApp chat JID")
        cmd = [self.binary, "--read-only", "--json", "messages", "list", "--chat", chat,
               "--after", after_iso, "--limit", str(int(limit))]
        try:
            p = self._run(cmd, capture_output=True, text=True, timeout=60)
        except (OSError, subprocess.TimeoutExpired) as e:
            raise CollectorError(f"wacli failed: {type(e).__name__}") from None
        out = p.stdout or ""
        start = out.find("{")
        if p.returncode != 0 or start < 0:
            raise CollectorError(f"wacli exited {p.returncode}: {(p.stderr or '')[:200]}")
        try:
            d = json.loads(out[start:])
        except ValueError:
            raise CollectorError("wacli returned invalid JSON") from None
        if not d.get("success"):
            raise CollectorError(f"wacli error: {str(d.get('error'))[:200]}")
        return list((d.get("data") or {}).get("messages") or [])
