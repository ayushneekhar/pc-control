"""Unit tests for external/background T3 busy state sync in server/chat.py."""

from __future__ import annotations

import json
import os
import queue
import sys
import threading
import time
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import chat as chat_mod  # noqa: E402


class FakeBusyT3Client:
    """Minimal mock T3 MCP client supporting t3_thread_read and stream_events."""

    def __init__(self, thread_state_fn) -> None:
        self._thread_state_fn = thread_state_fn
        self.read_calls = 0
        self.stream_connected = threading.Event()
        self._events: queue.Queue[tuple[str, dict] | None] = queue.Queue()

    def call_tool(self, name: str, args=None):
        if name == "t3_thread_read":
            self.read_calls += 1
            return self._thread_state_fn(args or {})
        return {}

    def push_settled(self, thread_id: str, run_id: str, outcome: str = "completed") -> None:
        self._events.put(
            (
                "notifications/events/event",
                {
                    "cursor": f"cur-{run_id}",
                    "data": {
                        "threadId": thread_id,
                        "runId": run_id,
                        "outcome": outcome,
                    },
                },
            )
        )

    def stream_events(self, event_name: str, filt: dict, *, cursor=None, stop_event=None, timeout=90.0, on_open=None):
        self.stream_connected.set()
        yield ("notifications/events/active", {"cursor": cursor or "init"})
        while stop_event is None or not stop_event.is_set():
            try:
                item = self._events.get(timeout=0.05)
            except queue.Empty:
                continue
            if item is None:
                return
            yield item


def _write_thread_file(path: Path, thread_id: str) -> str:
    path.write_text(json.dumps({"thread_id": thread_id, "project_id": "proj-1"}), encoding="utf-8")
    return str(path)


def test_external_active_run_surfaces_running_and_busy_reason_and_caches(tmp_path):
    tid = "mcp:ext-busy-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    state = {
        "thread": {
            "status": "running",
            "activeRunId": "run-ext-99",
        },
        "items": [],
    }
    client = FakeBusyT3Client(lambda _args: state)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        t3_busy_cache_ttl=10.0,
    )
    try:
        code, res = mgr.handle_get_messages({})
        assert code == 200
        assert res["running"] is True
        assert res["busy_reason"] == "Agent is working…"
        assert isinstance(res["busy_since"], float) and res["busy_since"] > 0

        snap = mgr.snapshot_state()
        assert snap["running"] is True
        assert snap["busy_reason"] == "Agent is working…"
        assert snap["busy_since"] == res["busy_since"]
        assert mgr.is_running() is True

        # Cached within TTL — only 1 t3_thread_read call made across all three checks!
        assert client.read_calls == 1
    finally:
        mgr.stop()


def test_pending_background_tasks_surfaces_busy_reason(tmp_path):
    tid = "mcp:bg-tasks-1"
    tf = _write_thread_file(tmp_path / "claude-thread.json", tid)
    bg_tasks = [{"id": "bg-1"}, {"id": "bg-2"}]
    client = FakeBusyT3Client(
        lambda _args: {
            "thread": {
                "status": "idle",
                "activeRunId": None,
                "workState": "waiting_for_children",
                "pendingBackgroundTasks": bg_tasks,
            },
            "items": [],
        }
    )
    adapter = chat_mod.T3ClaudeAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "claude",
        claude_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        t3_busy_cache_ttl=0.0,
    )
    try:
        code, res = mgr.handle_get_messages({})
        assert code == 200
        assert res["running"] is True
        assert res["busy_reason"] == "Waiting on 2 background tasks…"
        assert isinstance(res["busy_since"], float) and res["busy_since"] > 0

        bg_tasks.pop()
        _, res2 = mgr.handle_get_messages({})
        assert res2["running"] is True
        assert res2["busy_reason"] == "Waiting on background task…"
        assert res2["busy_since"] == res["busy_since"]
    finally:
        mgr.stop()


def test_run_settled_broadcasts_idle_state_over_sse(tmp_path):
    tid = "mcp:settle-sse-1"
    tf = _write_thread_file(tmp_path / "claude-thread.json", tid)
    busy_flag = [True]

    def _state(args):
        if args.get("view") == "messages":
            return {"items": [], "hasMore": False}
        if busy_flag[0]:
            return {
                "thread": {"status": "running", "activeRunId": "run-ext-7"},
                "items": [],
            }
        return {
            "thread": {"status": "idle", "activeRunId": None},
            "items": [],
        }

    client = FakeBusyT3Client(_state)
    adapter = chat_mod.T3ClaudeAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "claude",
        claude_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        watch_t3_events=True,
        t3_busy_cache_ttl=30.0,
    )
    try:
        assert client.stream_connected.wait(timeout=2.0)

        # Prime busy state as external run is active
        _, before = mgr.handle_get_messages({})
        assert before["running"] is True
        assert before["busy_reason"] == "Agent is working…"

        sub = mgr.subscribe()
        try:
            # T3 thread settles -> pc-api must broadcast SSE state(running=False) immediately
            busy_flag[0] = False
            client.push_settled(tid, "run-ext-7", outcome="cancelled")

            ev_name, ev_payload = sub.get(timeout=3.0)
            assert ev_name == "state"
            assert ev_payload["running"] is False
            assert ev_payload["busy_reason"] is None
            assert ev_payload["busy_since"] is None
            assert ev_payload["engine"] == "claude"

            # Subsequent get_messages immediately sees idle even though cache TTL is 30s
            _, after = mgr.handle_get_messages({})
            assert after["running"] is False
            assert after["busy_reason"] is None
            assert after["busy_since"] is None
        finally:
            mgr.unsubscribe(sub)
    finally:
        mgr.stop()


def test_consumed_run_id_not_falsely_reported_busy(tmp_path):
    tid = "mcp:stale-rid-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    client = FakeBusyT3Client(
        lambda _args: {
            "thread": {"status": "running", "activeRunId": "run-done-1"},
            "items": [],
        }
    )
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        t3_busy_cache_ttl=0.0,
    )
    try:
        mgr.delivery_store.record_consumed(tid, run_ids=["run-done-1"])
        _, res = mgr.handle_get_messages({})
        assert res["running"] is False
        assert res["busy_reason"] is None
        assert res["busy_since"] is None
    finally:
        mgr.stop()


def test_busy_since_extracts_iso_timestamps_and_persists_across_reopens(tmp_path):
    """ISO-8601 completedAt from latestRunId yields stable busy_since across probes and fresh managers."""
    tid = "mcp:bg-iso-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    payload = {
        "thread": {
            "status": "waiting",
            "latestRunId": "run-4",
            "activeRunId": None,
            "pendingBackgroundTasks": [
                {"taskId": "t1", "kind": "subagent"},
                {"taskId": "t2", "kind": "subagent"},
            ],
            "updatedAt": "2026-12-07T21:00:17.536Z",
        },
        "recentRuns": [
            {
                "runId": "run-4",
                "status": "completed",
                "startedAt": "2026-12-07T20:59:46.184Z",
                "completedAt": "2026-12-07T21:00:17.523Z",
            }
        ],
        "items": [],
    }
    client = FakeBusyT3Client(lambda _args: payload)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        t3_busy_cache_ttl=0.0,
    )
    try:
        _, res1 = mgr.handle_get_messages({})
        expected = chat_mod._extract_epoch_seconds("2026-12-07T21:00:17.523Z")
        assert expected is not None
        assert abs(res1["busy_since"] - expected) < 0.001

        # One background task completes and thread.updatedAt advances, but latestRunId is unchanged:
        # busy_since must stay anchored to when waiting actually started.
        payload["thread"]["pendingBackgroundTasks"].pop()
        payload["thread"]["updatedAt"] = "2026-12-07T21:03:00.000Z"
        _, res2 = mgr.handle_get_messages({})
        assert res2["busy_reason"] == "Waiting on background task…"
        assert abs(res2["busy_since"] - expected) < 0.001

        snap = mgr.snapshot_state()
        assert abs(snap["busy_since"] - expected) < 0.001

        # New run completes -> new waiting episode updates busy_since.
        payload["thread"]["latestRunId"] = "run-5"
        payload["recentRuns"].insert(
            0,
            {
                "runId": "run-5",
                "status": "completed",
                "completedAt": "2026-12-07T21:05:10.000Z",
            },
        )
        _, res3 = mgr.handle_get_messages({})
        expected_new = chat_mod._extract_epoch_seconds("2026-12-07T21:05:10.000Z")
        assert abs(res3["busy_since"] - expected_new) < 0.001
    finally:
        mgr.stop()


def test_busy_since_prefers_earliest_pending_task_started_at(tmp_path):
    """If T3 includes startedAt on pendingBackgroundTasks items, use the earliest one."""
    tid = "mcp:bg-task-ts-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    payload = {
        "thread": {
            "status": "waiting",
            "activeRunId": None,
            "pendingBackgroundTasks": [
                {"taskId": "t1", "startedAt": "2026-12-07T20:55:00.000Z"},
                {"taskId": "t2", "startedAt": "2026-12-07T20:52:00.000Z"},
            ],
            "updatedAt": "2026-12-07T21:00:00.000Z",
        },
        "items": [],
    }
    client = FakeBusyT3Client(lambda _args: payload)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        t3_busy_cache_ttl=0.0,
    )
    try:
        _, res = mgr.handle_get_messages({})
        expected = chat_mod._extract_epoch_seconds("2026-12-07T20:52:00.000Z")
        assert abs(res["busy_since"] - expected) < 0.001
    finally:
        mgr.stop()
