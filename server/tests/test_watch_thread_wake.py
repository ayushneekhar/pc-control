"""Tests for T3 thread-watcher premature-wake suppression, DELETE unwatch, interrupted filtering, and wake coalescing."""

from __future__ import annotations

import importlib.machinery
import importlib.util
import json
import os
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import chat as chat_mod
import pcapi


class FakeStreamClient:
    """Thread-safe fake T3 MCP client supporting t3_thread_read and live SSE stream_events."""

    def __init__(self) -> None:
        self.thread_states: dict[str, dict] = {}
        self.read_calls: list[str] = []
        self._lock = threading.Lock()
        self._queues: list[tuple[str, set[str], list]] = []
        self._cond = threading.Condition(self._lock)

    def call_tool(self, name: str, arguments: dict | None = None) -> dict:
        args = arguments or {}
        if name == "t3_thread_read":
            tid = str(args.get("threadId") or "")
            with self._lock:
                self.read_calls.append(tid)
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


class GateableFakeAdapter:
    """Fake chat adapter that can hold a turn open so queued wakes accumulate deterministically."""

    def __init__(self, client: FakeStreamClient | None = None) -> None:
        self.client = client
        self.prompts: list[str] = []
        self.started_first = threading.Event()
        self.release_first: threading.Event | None = None
        self._lock = threading.Lock()

    def active_thread_id(self) -> str:
        return "mcp:main-chat"

    def send(self, text: str, **kw) -> str:
        with self._lock:
            idx = len(self.prompts)
            self.prompts.append(text)
        if idx == 0 and self.release_first is not None:
            self.started_first.set()
            self.release_first.wait(timeout=5.0)
        return f"ack-{idx}"


def _wait_for_read_count(client: FakeStreamClient, tid: str, target: int, timeout: float = 3.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        with client._lock:
            if sum(1 for x in client.read_calls if x == tid) >= target:
                return True
        time.sleep(0.02)
    return False


def _wait_no_pending_deliveries(mgr: chat_mod.ChatManager, timeout: float = 3.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        w = mgr._event_watcher
        if w is not None and not w.has_pending_deliveries():
            return True
        time.sleep(0.02)
    return False


def test_run_settled_suppressed_while_pending_bg_tasks_waiting_or_active_then_fires_when_truly_completed():
    """Premature thread.run_settled during background tasks/waiting/active run stays watched; fires once truly done."""
    with tempfile.TemporaryDirectory() as tmp:
        client = FakeStreamClient()
        tid = "mcp:child-bg"
        client.thread_states[tid] = {"status": "running", "activeRunId": "run-1", "pendingRequestCount": 0}
        adapter = GateableFakeAdapter(client)
        delivery_file = os.path.join(tmp, "delivery.json")
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl")),
            engine_fn=lambda: "gemini",
            gemini_adapter=adapter,
            claude_adapter=adapter,
            last_channel_file=os.path.join(tmp, "ch.json"),
            delivery_state_file=delivery_file,
            watch_t3_events=True,
        )
        try:
            code, body = mgr.handle_watch_thread({"thread_id": tid, "label": "bg-worker"})
            assert code == 200
            assert body["watching"] is True
            assert _wait_for_read_count(client, tid, 1)

            # 1. Antigravity backgrounds a long command -> status=waiting + pendingBackgroundTasks non-empty.
            client.thread_states[tid] = {
                "status": "waiting",
                "activeRunId": None,
                "pendingRequestCount": 0,
                "pendingBackgroundTasks": [{"taskId": "cmd-1", "kind": "command", "description": "pytest"}],
            }
            client.emit_event("thread.run_settled", {"threadId": tid, "status": "completed"})
            assert _wait_for_read_count(client, tid, 2)
            assert _wait_no_pending_deliveries(mgr)
            assert mgr.wait_idle(timeout=2.0)
            assert adapter.prompts == []
            assert tid in mgr._event_watcher.list_external_watches()
            assert tid in mgr.delivery_store.get_external_watches()

            # 2. Pure status=waiting (even without pendingBackgroundTasks populated) also stays watched.
            client.thread_states[tid] = {
                "status": "waiting",
                "activeRunId": None,
                "pendingRequestCount": 0,
                "pendingBackgroundTasks": [],
            }
            client.emit_event("thread.run_settled", {"threadId": tid, "status": "completed"})
            assert _wait_for_read_count(client, tid, 3)
            assert _wait_no_pending_deliveries(mgr)
            assert adapter.prompts == []
            assert tid in mgr._event_watcher.list_external_watches()

            # 3. Child already started next turn (activeRunId set / status=preparing) -> stays watched.
            client.thread_states[tid] = {
                "status": "preparing",
                "activeRunId": "run-2",
                "pendingRequestCount": 0,
                "pendingBackgroundTasks": [],
            }
            client.emit_event("thread.run_settled", {"threadId": tid, "status": "completed"})
            assert _wait_for_read_count(client, tid, 4)
            assert _wait_no_pending_deliveries(mgr)
            assert adapter.prompts == []
            assert tid in mgr._event_watcher.list_external_watches()

            # 4. Child truly completes -> fires exactly one wake and cleans up watcher + persisted file.
            client.thread_states[tid] = {
                "status": "completed",
                "activeRunId": None,
                "pendingRequestCount": 0,
                "pendingBackgroundTasks": [],
            }
            client.emit_event("thread.run_settled", {"threadId": tid, "status": "completed"})
            deadline = time.monotonic() + 3.0
            while not adapter.prompts and time.monotonic() < deadline:
                time.sleep(0.02)
            assert mgr.wait_idle(timeout=3.0)
            assert len(adapter.prompts) == 1
            assert f'thread_id="{tid}"' in adapter.prompts[0]
            assert 'label="bg-worker"' in adapter.prompts[0]
            assert tid not in mgr._event_watcher.list_external_watches()
            assert tid not in mgr.delivery_store.get_external_watches()
        finally:
            mgr.stop()


def test_delete_watch_thread_cancels_watcher_and_purges_pending_queued_wake():
    """DELETE /pc/api/chat/watch-thread unregisters watcher and purges any un-dispatched queued wake."""
    saved = (pcapi.ALLOWED_LOGINS, pcapi.LOCAL_TOKEN_FILE, pcapi.CHAT)
    with tempfile.TemporaryDirectory() as tmp:
        tok_file = Path(tmp) / "local-token"
        tok_file.write_text("cancel-tok\n", encoding="utf-8")
        client = FakeStreamClient()
        client.thread_states["mcp:cancel-live"] = {"status": "running", "activeRunId": "r1", "pendingRequestCount": 0}
        client.thread_states["mcp:cancel-queued"] = {"status": "running", "activeRunId": "r2", "pendingRequestCount": 0}
        client.thread_states["mcp:keep-queued"] = {"status": "running", "activeRunId": "r3", "pendingRequestCount": 0}

        adapter = GateableFakeAdapter(client)
        adapter.release_first = threading.Event()
        delivery_file = os.path.join(tmp, "delivery.json")
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl")),
            engine_fn=lambda: "gemini",
            gemini_adapter=adapter,
            claude_adapter=adapter,
            last_channel_file=os.path.join(tmp, "ch.json"),
            delivery_state_file=delivery_file,
            watch_t3_events=True,
        )
        pcapi.ALLOWED_LOGINS = {"me@example.com"}
        pcapi.LOCAL_TOKEN_FILE = str(tok_file)
        pcapi.CHAT = mgr

        srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{srv.server_address[1]}"

        def http_call(method: str, path: str, body=None, headers=None):
            req = urllib.request.Request(
                base + path,
                method=method,
                headers={"Content-Type": "application/json", **(headers or {})},
                data=json.dumps(body).encode("utf-8") if body is not None else None,
            )
            try:
                with urllib.request.urlopen(req, timeout=5) as r:
                    return r.status, json.load(r)
            except urllib.error.HTTPError as e:
                return e.code, json.load(e)

        try:
            hdrs = {"X-PC-Local-Token": "cancel-tok"}

            # Register watch on mcp:cancel-live via HTTP POST, then cancel it via HTTP DELETE before it settles.
            code, res = http_call("POST", "/pc/api/chat/watch-thread", {"thread_id": "mcp:cancel-live", "label": "live"}, hdrs)
            assert code == 200 and res["watching"] is True
            assert "mcp:cancel-live" in mgr._event_watcher.list_external_watches()
            assert "mcp:cancel-live" in mgr.delivery_store.get_external_watches()

            code, dres = http_call("DELETE", "/pc/api/chat/watch-thread", {"thread_id": "mcp:cancel-live"}, hdrs)
            assert code == 200
            assert dres == {"ok": True, "thread_id": "mcp:cancel-live", "unwatched": True, "purged_wakes": 0}
            assert "mcp:cancel-live" not in mgr._event_watcher.list_external_watches()
            assert "mcp:cancel-live" not in mgr.delivery_store.get_external_watches()

            # A late SSE event for the cancelled thread must NOT fire any wake.
            client.thread_states["mcp:cancel-live"] = {"status": "completed", "activeRunId": None, "pendingRequestCount": 0}
            client.emit_event("thread.run_settled", {"threadId": "mcp:cancel-live", "status": "completed"})
            time.sleep(0.15)
            assert adapter.prompts == []

            # Now occupy the main chat turn so two wakes accumulate in pc-api's queue.
            code, _ = mgr.handle_send({"text": "blocking main turn", "origin": "app"})
            assert code == 202
            assert adapter.started_first.wait(timeout=3.0)

            code, _ = mgr.handle_wake({"label": "drop-me", "thread_id": "mcp:cancel-queued", "event": "thread.run_settled", "status": "completed"})
            assert code == 202
            code, _ = mgr.handle_wake({"label": "keep-me", "thread_id": "mcp:keep-queued", "event": "thread.run_settled", "status": "completed"})
            assert code == 202

            # Cancel mcp:cancel-queued via DELETE (using query param form too) -> purges its queued wake!
            code, dres2 = http_call("DELETE", "/pc/api/chat/watch-thread?thread_id=mcp:cancel-queued", None, hdrs)
            assert code == 200
            assert dres2 == {"ok": True, "thread_id": "mcp:cancel-queued", "unwatched": False, "purged_wakes": 1}

            # Release main turn -> only mcp:keep-queued should be delivered!
            adapter.release_first.set()
            assert mgr.wait_idle(timeout=3.0)
            assert len(adapter.prompts) == 2
            assert 'thread_id="mcp:keep-queued"' in adapter.prompts[1]
            assert 'thread_id="mcp:cancel-queued"' not in adapter.prompts[1]
        finally:
            adapter.release_first.set()
            mgr.stop()
            srv.shutdown()
            srv.server_close()
            pcapi.ALLOWED_LOGINS, pcapi.LOCAL_TOKEN_FILE, pcapi.CHAT = saved


def test_interrupted_suppressed_by_default_and_wakes_when_opt_in():
    """status=interrupted silently cleans up watcher by default, and still wakes when notify_interrupted=True."""
    with tempfile.TemporaryDirectory() as tmp:
        client = FakeStreamClient()
        client.thread_states["mcp:int-default"] = {"status": "running", "activeRunId": "r1", "pendingRequestCount": 0}
        client.thread_states["mcp:int-optin"] = {"status": "running", "activeRunId": "r2", "pendingRequestCount": 0}
        client.thread_states["mcp:int-already"] = {"status": "interrupted", "activeRunId": None, "pendingRequestCount": 0}
        client.thread_states["mcp:fail-default"] = {"status": "running", "activeRunId": "r3", "pendingRequestCount": 0}

        adapter = GateableFakeAdapter(client)
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl")),
            engine_fn=lambda: "gemini",
            gemini_adapter=adapter,
            claude_adapter=adapter,
            last_channel_file=os.path.join(tmp, "ch.json"),
            watch_t3_events=True,
        )
        try:
            # 1. Default watch (notify_interrupted=False) -> interrupted SSE cleans up silently with 0 wakes.
            code, b1 = mgr.handle_watch_thread({"thread_id": "mcp:int-default", "label": "quiet-int"})
            assert code == 200 and b1["watching"] is True and b1["notify_interrupted"] is False
            client.thread_states["mcp:int-default"] = {"status": "interrupted", "activeRunId": None, "pendingRequestCount": 0}
            client.emit_event("thread.run_settled", {"threadId": "mcp:int-default", "status": "interrupted"})
            deadline = time.monotonic() + 3.0
            while "mcp:int-default" in mgr._event_watcher.list_external_watches() and time.monotonic() < deadline:
                time.sleep(0.02)
            assert _wait_no_pending_deliveries(mgr)
            assert mgr.wait_idle(timeout=2.0)
            assert "mcp:int-default" not in mgr._event_watcher.list_external_watches()
            assert "mcp:int-default" not in mgr.delivery_store.get_external_watches()
            assert adapter.prompts == []

            # 2. Already-interrupted thread at registration time -> also silently returns without waking.
            code, b_alr = mgr.handle_watch_thread({"thread_id": "mcp:int-already", "label": "already-int"})
            assert code == 200
            assert b_alr["already_settled"] is True
            assert b_alr["notified"] is False
            assert mgr.wait_idle(timeout=2.0)
            assert adapter.prompts == []

            # 3. Opt-in notify_interrupted=True -> DOES wake chat when interrupted.
            code, b2 = mgr.handle_watch_thread(
                {"thread_id": "mcp:int-optin", "label": "loud-int", "notify_interrupted": True}
            )
            assert code == 200 and b2["watching"] is True and b2["notify_interrupted"] is True
            client.thread_states["mcp:int-optin"] = {"status": "interrupted", "activeRunId": None, "pendingRequestCount": 0}
            client.emit_event("thread.run_settled", {"threadId": "mcp:int-optin", "status": "interrupted"})
            deadline = time.monotonic() + 3.0
            while len(adapter.prompts) < 1 and time.monotonic() < deadline:
                time.sleep(0.02)
            assert mgr.wait_idle(timeout=3.0)
            assert len(adapter.prompts) == 1
            assert 'thread_id="mcp:int-optin"' in adapter.prompts[0]
            assert 'status="interrupted"' in adapter.prompts[0]

            # 4. status=failed still wakes even with default notify_interrupted=False.
            code, b3 = mgr.handle_watch_thread({"thread_id": "mcp:fail-default", "label": "fail-job"})
            assert code == 200 and b3["watching"] is True
            client.thread_states["mcp:fail-default"] = {"status": "failed", "activeRunId": None, "pendingRequestCount": 0}
            client.emit_event("thread.run_settled", {"threadId": "mcp:fail-default", "status": "failed"})
            deadline = time.monotonic() + 3.0
            while len(adapter.prompts) < 2 and time.monotonic() < deadline:
                time.sleep(0.02)
            assert mgr.wait_idle(timeout=3.0)
            assert len(adapter.prompts) == 2
            assert 'thread_id="mcp:fail-default"' in adapter.prompts[1]
            assert 'status="failed"' in adapter.prompts[1]
        finally:
            mgr.stop()


def test_multiple_queued_wakes_coalesce_into_single_turn():
    """Multiple wakes queued while the main agent is busy coalesce into one combined turn with multiple <wake> blocks."""
    with tempfile.TemporaryDirectory() as tmp:
        adapter = GateableFakeAdapter()
        adapter.release_first = threading.Event()
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl")),
            engine_fn=lambda: "gemini",
            gemini_adapter=adapter,
            claude_adapter=adapter,
            last_channel_file=os.path.join(tmp, "ch.json"),
        )
        try:
            # Start a blocking user turn so the worker loop is busy.
            code, _ = mgr.handle_send({"text": "long user turn", "origin": "app"})
            assert code == 202
            assert adapter.started_first.wait(timeout=3.0)

            # Queue 4 wakes (and interleave a user message) while main agent is busy.
            for idx in range(1, 4):
                c, _ = mgr.handle_wake(
                    {
                        "label": f"worker-{idx}",
                        "thread_id": f"mcp:t{idx}",
                        "event": "thread.run_settled",
                        "status": "completed",
                        "note": f"thread.run_settled thread=mcp:t{idx} status=completed",
                    }
                )
                assert c == 202

            # Interleave a real user message, then a 4th wake — user message stays its own turn!
            c_user, _ = mgr.handle_send({"text": "follow up user msg", "origin": "app"})
            assert c_user == 202
            c4, _ = mgr.handle_wake(
                {
                    "label": "worker-4",
                    "thread_id": "mcp:t4",
                    "event": "thread.needs_input",
                    "status": "waiting",
                    "note": "thread.needs_input thread=mcp:t4 status=waiting",
                }
            )
            assert c4 == 202

            # Unblock the initial turn and wait for everything to drain.
            adapter.release_first.set()
            assert mgr.wait_idle(timeout=4.0)

            # Expect exactly 3 total turns: initial user turn + 1 coalesced wake turn (all 4 wakes) + follow-up user turn.
            assert len(adapter.prompts) == 3
            wake_prompt = adapter.prompts[1]
            assert wake_prompt.count("<wake ") == 4
            assert wake_prompt.count("</wake>") == 4
            for idx in range(1, 5):
                assert f'label="worker-{idx}"' in wake_prompt
                assert f'thread_id="mcp:t{idx}"' in wake_prompt
            assert "Multiple watched T3 Code threads settled" in wake_prompt
            assert "follow up user msg" in adapter.prompts[2]
        finally:
            adapter.release_first.set()
            mgr.stop()


def test_t3_watch_cli_cancel_flag():
    """Verify /home/ayushlive/agent/t3-watch --cancel sends DELETE /pc/api/chat/watch-thread for each --thread."""
    cli_path = Path("/home/ayushlive/agent/t3-watch")
    if not cli_path.is_file():
        pytest.skip("t3-watch CLI not present on this machine")

    loader = importlib.machinery.SourceFileLoader("t3_watch_cli", str(cli_path))
    spec = importlib.util.spec_from_loader("t3_watch_cli", loader)
    assert spec is not None
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)

    saved = (pcapi.ALLOWED_LOGINS, pcapi.LOCAL_TOKEN_FILE, pcapi.CHAT)
    with tempfile.TemporaryDirectory() as tmp:
        tok_file = Path(tmp) / "local-token"
        tok_file.write_text("cli-tok\n", encoding="utf-8")
        client = FakeStreamClient()
        client.thread_states["mcp:cli-1"] = {"status": "running", "activeRunId": "r1", "pendingRequestCount": 0}
        client.thread_states["mcp:cli-2"] = {"status": "running", "activeRunId": "r2", "pendingRequestCount": 0}
        adapter = GateableFakeAdapter(client)
        mgr = chat_mod.ChatManager(
            store=chat_mod.ChatHistoryStore(os.path.join(tmp, "h.jsonl")),
            engine_fn=lambda: "gemini",
            gemini_adapter=adapter,
            claude_adapter=adapter,
            last_channel_file=os.path.join(tmp, "ch.json"),
            watch_t3_events=True,
        )
        pcapi.ALLOWED_LOGINS = {"me@example.com"}
        pcapi.LOCAL_TOKEN_FILE = str(tok_file)
        pcapi.CHAT = mgr
        srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{srv.server_address[1]}"
        old_url, old_tok = mod.PCAPI_URL, mod.TOKEN_FILE
        mod.PCAPI_URL = base
        mod.TOKEN_FILE = str(tok_file)
        try:
            assert mod.main(["--thread", "mcp:cli-1", "--thread", "mcp:cli-2", "--label", "batch"]) == 0
            assert set(mgr._event_watcher.list_external_watches().keys()) == {"mcp:cli-1", "mcp:cli-2"}

            assert mod.main(["--cancel", "--thread", "mcp:cli-1", "--thread", "mcp:cli-2"]) == 0
            assert mgr._event_watcher.list_external_watches() == {}
        finally:
            mod.PCAPI_URL, mod.TOKEN_FILE = old_url, old_tok
            mgr.stop()
            srv.shutdown()
            srv.server_close()
            pcapi.ALLOWED_LOGINS, pcapi.LOCAL_TOKEN_FILE, pcapi.CHAT = saved
