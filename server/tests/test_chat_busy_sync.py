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
        assert res2["busy_reason"] == "Waiting on background agent…"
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


def test_sending_followup_while_externally_busy_preserves_timer_and_queue_action_steer_syncs_state(tmp_path):
    """Sending a follow-up while externally busy must preserve the external busy_since timer
    while queued in T3, and POST /pc/api/chat/queue/action promote_to_steer must auto-resolve
    targetRunId, sync _active_job + local message state, and preserve the external timer."""
    tid = "mcp:ext-steer-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    ext_started = 1765141000.0
    now_clock = [ext_started + 300.0]  # 5 minutes elapsed on external run

    t3_queued_seen = threading.Event()
    promoted = threading.Event()
    ext_done = threading.Event()
    queue_calls: list[dict] = []

    class FakeSteerBusyClient:
        def call_tool(self, name: str, args=None):
            args = args or {}
            if name == "t3_thread_read" and args.get("limit") == 1:
                if ext_done.is_set():
                    return {
                        "thread": {"status": "idle", "activeRunId": None, "latestRunId": "run-ext-1"},
                        "items": [],
                    }
                return {
                    "thread": {
                        "status": "running",
                        "activeRunId": "run-ext-1",
                        "latestRunId": "run-q-2" if t3_queued_seen.is_set() else "run-ext-1",
                    },
                    "recentRuns": [
                        {
                            "runId": "run-ext-1",
                            "status": "running",
                            "startedAt": ext_started,
                        }
                    ],
                    "items": [{"position": 5}],
                }
            if name == "t3_thread_send":
                return {"queuedRunId": "run-q-2", "status": "queued", "activeRunId": "run-ext-1"}
            if name == "t3_queue":
                queue_calls.append(dict(args))
                promoted.set()
                return {"ok": True, "targetRunId": "run-ext-1"}
            if name == "t3_thread_wait":
                rid = args.get("runId")
                if rid == "run-q-2":
                    t3_queued_seen.set()
                    promoted.wait(timeout=3.0)
                    return {"status": "cancelled", "runId": "run-q-2"}
                if rid == "run-ext-1":
                    ext_done.wait(timeout=3.0)
                    return {"status": "completed", "runId": "run-ext-1"}
                return {"timedOut": True}
            if name == "t3_thread_read":
                return {
                    "items": [
                        {
                            "itemId": "it-1",
                            "type": "assistant_message",
                            "runId": "run-ext-1",
                            "text": "Steered reply",
                            "textTruncated": False,
                        }
                    ],
                    "hasMore": False,
                }
            return {}

    adapter = chat_mod.T3GeminiAdapter(
        client=FakeSteerBusyClient(),
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=50,
        retry_delay=0.0,
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        clock=lambda: now_clock[0],
        t3_busy_cache_ttl=0.0,
    )
    try:
        # 1. Initial state: externally busy for 5 minutes (ext_started).
        _, initial = mgr.handle_get_messages({})
        assert initial["running"] is True
        assert abs(initial["busy_since"] - ext_started) < 0.001
        assert initial["progress"] is None

        # 2. User sends a follow-up -> queued in T3 behind run-ext-1.
        c_send, r_send = mgr.handle_send({"text": "steer this"})
        assert c_send == 202
        msg_id = r_send["user_message"]["id"]
        assert t3_queued_seen.wait(timeout=3.0)

        # While queued in T3, busy_since MUST stay anchored to ext_started (5m), NOT reset to now!
        _, queued_state = mgr.handle_get_messages({})
        assert queued_state["running"] is True
        assert queued_state["progress"] is None
        assert abs(queued_state["busy_since"] - ext_started) < 0.001
        assert queued_state["queued_ids"] == [msg_id]

        snap_queued = mgr.snapshot_state()
        assert snap_queued["progress"] is None
        assert abs(snap_queued["busy_since"] - ext_started) < 0.001

        # 3. User taps "Steer now" in QueuedRunsBar -> POST /pc/api/chat/queue/action (no targetRunId!).
        c_act, r_act = mgr.handle_queue_action(
            {"action": "promote_to_steer", "queuedRunId": "run-q-2"}
        )
        assert c_act == 200
        assert r_act["ok"] is True
        assert r_act["user_message"]["id"] == msg_id
        assert r_act["user_message"]["queued"] is False
        assert r_act["user_message"]["steered"] is True
        assert len(queue_calls) == 1
        assert queue_calls[0] == {
            "action": "promote_to_steer",
            "threadId": tid,
            "queuedRunId": "run-q-2",
            "targetRunId": "run-ext-1",
        }

        # Local message is immediately unqueued and progress timer preserves ext_started.
        _, after_steer = mgr.handle_get_messages({})
        assert after_steer["queued_ids"] == []
        assert after_steer["progress"] is not None
        assert abs(after_steer["progress"]["started"] - ext_started) < 0.001

        # Complete external run and verify clean idle transition.
        ext_done.set()
        assert mgr.wait_idle(timeout=3.0)
        _, final_state = mgr.handle_get_messages({})
        assert final_state["running"] is False
    finally:
        ext_done.set()
        promoted.set()
        mgr.stop()


def test_probe_keeps_busy_since_when_active_run_unchanged_despite_latest_run_change(tmp_path):
    """Adding a queued run changes latestRunId while activeRunId stays the same; busy_since must not jump."""
    tid = "mcp:active-stable-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    started_orig = chat_mod._extract_epoch_seconds("2026-12-07T21:00:00.000Z")
    payload = {
        "thread": {
            "status": "running",
            "activeRunId": "run-active-1",
            "latestRunId": "run-active-1",
            "updatedAt": "2026-12-07T21:00:00.000Z",
        },
        "recentRuns": [
            {"runId": "run-active-1", "status": "running", "startedAt": "2026-12-07T21:00:00.000Z"},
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
        assert abs(res1["busy_since"] - started_orig) < 0.001

        # Queued run arrives: latestRunId changes and thread.updatedAt advances, but activeRunId is unchanged.
        payload["thread"]["latestRunId"] = "run-queued-2"
        payload["thread"]["updatedAt"] = "2026-12-07T21:03:00.000Z"
        payload["recentRuns"] = []
        _, res2 = mgr.handle_get_messages({})
        assert abs(res2["busy_since"] - started_orig) < 0.001
    finally:
        mgr.stop()


def test_pending_background_tasks_exposes_named_tasks_and_busy_kind(tmp_path):
    """Named pendingBackgroundTasks populate busy_kind, background_tasks, named busy_reason,
    and emit an SSE state update when a child completes even though running stays True."""
    tid = "mcp:bg-named-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    bg_tasks = [
        {
            "taskId": "turn-item:delegated-task:1",
            "kind": "subagent",
            "description": "Stream live mid-turn assistant summaries in PC Control",
            "childThreadId": "thread:delegated-task:child-1",
            "model": "gemini-4-neon",
        },
        {
            "taskId": "turn-item:delegated-task:2",
            "kind": "subagent",
            "description": "Audit Android chat tests",
            "childThreadId": "thread:delegated-task:child-2",
        },
    ]
    client = FakeBusyT3Client(
        lambda _args: {
            "thread": {
                "status": "waiting",
                "activeRunId": None,
                "pendingBackgroundTasks": list(bg_tasks),
            },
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
        code, res = mgr.handle_get_messages({})
        assert code == 200
        assert res["running"] is True
        assert res["busy_kind"] == "waiting_for_children"
        assert res["busy_reason"] == "Waiting on 2 background agents · Stream live mid-turn assistant summaries in PC Control"
        assert len(res["background_tasks"]) == 2
        first_task = dict(res["background_tasks"][0])
        # Live child enrichment (status / latest_step) is additive; the base fields stay stable.
        first_task.pop("status", None)
        first_task.pop("latest_step", None)
        assert first_task == {
            "task_id": "turn-item:delegated-task:1",
            "title": "Stream live mid-turn assistant summaries in PC Control",
            "kind": "subagent",
            "thread_id": "thread:delegated-task:child-1",
            "link": None,
            "model": "gemini-4-neon",
            "started_at": None,
        }

        snap = mgr.snapshot_state()
        assert snap["busy_kind"] == "waiting_for_children"
        assert len(snap["background_tasks"]) == 2

        sub = mgr.subscribe()
        try:
            # First task completes -> running stays True, but SSE state must fire with updated task list.
            bg_tasks.pop(0)
            _, res2 = mgr.handle_get_messages({})
            assert res2["running"] is True
            assert res2["busy_kind"] == "waiting_for_children"
            assert res2["busy_reason"] == "Waiting on Audit Android chat tests"
            assert len(res2["background_tasks"]) == 1
            assert res2["background_tasks"][0]["thread_id"] == "thread:delegated-task:child-2"

            ev_name, ev_payload = sub.get(timeout=2.0)
            assert ev_name == "state"
            assert ev_payload["running"] is True
            assert ev_payload["busy_kind"] == "waiting_for_children"
            assert ev_payload["busy_reason"] == "Waiting on Audit Android chat tests"
            assert len(ev_payload["background_tasks"]) == 1
            assert ev_payload["background_tasks"][0]["title"] == "Audit Android chat tests"
        finally:
            mgr.unsubscribe(sub)
    finally:
        mgr.stop()


def test_active_run_with_pending_bg_tasks_reports_busy_kind_running(tmp_path):
    """When activeRunId is non-null alongside pendingBackgroundTasks, busy_kind is 'running'."""
    tid = "mcp:bg-active-run-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    client = FakeBusyT3Client(
        lambda _args: {
            "thread": {
                "status": "running",
                "activeRunId": "run-parent-9",
                "workState": "waiting_for_children",
                "pendingBackgroundTasks": [
                    {
                        "taskId": "bg-1",
                        "kind": "subagent",
                        "description": "Background worker",
                        "childThreadId": "thread:delegated-task:bg-1",
                    }
                ],
            },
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
        _, res = mgr.handle_get_messages({})
        assert res["running"] is True
        assert res["busy_kind"] == "running"
        assert res["busy_reason"] == "Agent is working…"
        # Background agents stay visible while the main agent is also running its own turn.
        assert len(res["background_tasks"]) >= 1

        # Once that run's reply is delivered, only the background work is left.
        mgr.delivery_store.has_run = lambda t, r: (t, r) == (tid, "run-parent-9")
        _, res = mgr.handle_get_messages({})
        assert res["running"] is True
        assert res["busy_kind"] == "waiting_for_children"
        assert "Agent is working" not in res["busy_reason"]
        assert res["progress"] is None
        assert [t["task_id"] for t in res["background_tasks"]] == ["bg-1"]
    finally:
        mgr.stop()


def test_send_while_waiting_for_children_does_not_inherit_external_waiting_timer(tmp_path):
    """Sending a new message while waiting_for_children starts a fresh turn immediately
    without inheriting the old waiting_for_children busy_since or busy_reason."""
    tid = "mcp:bg-send-fresh-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    bg_started = 1765140000.0
    now_clock = [bg_started + 600.0]  # 10 minutes into waiting on a child
    send_started = threading.Event()
    release_send = threading.Event()

    class FakeWaitingThenRunningClient:
        def call_tool(self, name: str, args=None):
            args = args or {}
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {
                    "thread": {
                        "status": "waiting",
                        "activeRunId": None,
                        "pendingBackgroundTasks": [
                            {
                                "taskId": "bg-1",
                                "kind": "subagent",
                                "description": "Long running child",
                                "childThreadId": "thread:delegated-task:long-1",
                                "startedAt": bg_started,
                            }
                        ],
                    },
                    "items": [],
                }
            if name == "t3_thread_send":
                send_started.set()
                release_send.wait(timeout=3.0)
                return {"runId": "run-fresh-1", "status": "running"}
            if name == "t3_thread_wait":
                return {"status": "completed", "runId": "run-fresh-1"}
            if name == "t3_thread_read":
                return {
                    "items": [
                        {
                            "itemId": "it-fresh-1",
                            "type": "assistant_message",
                            "runId": "run-fresh-1",
                            "text": "Fresh reply",
                            "textTruncated": False,
                        }
                    ],
                    "hasMore": False,
                }
            return {}

    adapter = chat_mod.T3GeminiAdapter(
        client=FakeWaitingThenRunningClient(),
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=50,
        retry_delay=0.0,
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        clock=lambda: now_clock[0],
        t3_busy_cache_ttl=10.0,
    )
    try:
        # 1. Prime cache with waiting_for_children (started 10m ago).
        _, initial = mgr.handle_get_messages({})
        assert initial["running"] is True
        assert initial["busy_kind"] == "waiting_for_children"
        assert abs(initial["busy_since"] - bg_started) < 0.001

        # 2. User sends a message -> starts immediately (queued=False), no waiting timer inherited.
        code, send_res = mgr.handle_send({"text": "quick question"})
        assert code == 202
        assert send_res["user_message"]["queued"] is False
        assert send_started.wait(timeout=3.0)

        # While the fresh turn is in-flight, snapshot_state must report busy_kind='running',
        # keep the still-running background agents visible, and NOT inherit bg_started or the waiting busy_reason.
        snap = mgr.snapshot_state()
        assert snap["running"] is True
        assert snap["busy_kind"] == "running"
        assert snap["busy_reason"] is None
        assert snap["busy_since"] is None
        assert [t["task_id"] for t in snap["background_tasks"]] == ["bg-1"]
        assert snap["progress"] is not None
        assert abs(snap["progress"]["started"] - now_clock[0]) < 0.001

        release_send.set()
        assert mgr.wait_idle(timeout=3.0)
    finally:
        release_send.set()
        mgr.stop()


def test_handle_send_mode_steer_steers_active_local_turn_directly(tmp_path):
    """POST /pc/api/chat/send with mode='steer' steers an active local turn directly without queueing."""
    tid = "mcp:direct-steer-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    turn_started = threading.Event()
    release_turn = threading.Event()
    steer_calls: list[dict] = []

    class FakeDirectSteerClient:
        def call_tool(self, name: str, args=None):
            args = args or {}
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {"thread": {"status": "completed", "activeRunId": None}, "items": []}
            if name == "t3_thread_send":
                if args.get("mode") == "steer":
                    steer_calls.append(dict(args))
                    return {"threadId": tid, "runId": "run-steer-1", "status": "steered"}
                turn_started.set()
                return {"threadId": tid, "runId": "run-main-1", "status": "running"}
            if name == "t3_thread_wait":
                release_turn.wait(timeout=3.0)
                return {"status": "completed", "runId": "run-main-1"}
            if name == "t3_thread_read":
                return {
                    "items": [
                        {
                            "itemId": "it-main-1",
                            "type": "assistant_message",
                            "runId": "run-main-1",
                            "text": "Steered reply",
                            "textTruncated": False,
                        }
                    ],
                    "hasMore": False,
                }
            return {}

    adapter = chat_mod.T3GeminiAdapter(
        client=FakeDirectSteerClient(),
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=50,
        retry_delay=0.0,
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
        # Invalid mode is rejected with 400.
        bad_code, bad_res = mgr.handle_send({"text": "hi", "mode": "invalid"})
        assert bad_code == 400
        assert "mode" in bad_res["error"]

        # Start an active local turn.
        c1, r1 = mgr.handle_send({"text": "start long task", "client_id": "c-main"})
        assert c1 == 202
        assert r1["user_message"]["queued"] is False
        assert turn_started.wait(timeout=3.0)

        # Send a follow-up with mode='steer' -> steers directly without queueing.
        c2, r2 = mgr.handle_send({"text": "actually do B instead", "client_id": "c-steer", "mode": "steer"})
        assert c2 == 202
        assert r2["user_message"]["steered"] is True
        assert r2["user_message"]["queued"] is False
        assert r2["running"] is True
        assert len(steer_calls) == 1
        assert steer_calls[0]["mode"] == "steer"
        assert "actually do B instead" in steer_calls[0]["message"]

        # Send a follow-up with default mode (queue) -> queued behind the active turn.
        c3, r3 = mgr.handle_send({"text": "queued follow-up", "client_id": "c-queue"})
        assert c3 == 202
        assert r3["user_message"]["queued"] is True
        assert r3["user_message"].get("steered", False) is False

        release_turn.set()
        assert mgr.wait_idle(timeout=3.0)
    finally:
        release_turn.set()
        mgr.stop()


def test_handle_send_mode_steer_when_idle_falls_back_to_normal_send(tmp_path):
    """If mode='steer' is sent when the agent is already idle, it falls back cleanly to a normal send."""
    tid = "mcp:direct-steer-idle-1"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)
    send_modes: list[str | None] = []

    class FakeIdleClient:
        def call_tool(self, name: str, args=None):
            args = args or {}
            if name == "t3_thread_read" and args.get("limit") == 1:
                return {"thread": {"status": "completed", "activeRunId": None}, "items": []}
            if name == "t3_thread_send":
                send_modes.append(args.get("mode"))
                return {"threadId": tid, "runId": "run-idle-1", "status": "running"}
            if name == "t3_thread_wait":
                return {"status": "completed", "runId": "run-idle-1"}
            if name == "t3_thread_read":
                return {
                    "items": [
                        {
                            "itemId": "it-idle-1",
                            "type": "assistant_message",
                            "runId": "run-idle-1",
                            "text": "Normal reply",
                            "textTruncated": False,
                        }
                    ],
                    "hasMore": False,
                }
            return {}

    adapter = chat_mod.T3GeminiAdapter(
        client=FakeIdleClient(),
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=50,
        retry_delay=0.0,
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
        code, res = mgr.handle_send({"text": "hello idle", "client_id": "c-idle", "mode": "steer"})
        assert code == 202
        assert res["user_message"]["queued"] is False
        assert res["user_message"].get("steered", False) is False
        assert mgr.wait_idle(timeout=3.0)
        assert send_modes == ["queue"]
    finally:
        mgr.stop()


def test_background_wait_reason_distinguishes_agents_commands_and_timers():
    def info(*tasks):
        return chat_mod._extract_t3_thread_busy_info({"thread": {"pendingBackgroundTasks": list(tasks)}})

    cmd = {"taskId": "c1", "kind": "command", "description": "Ran command"}
    agent = {"taskId": "a1", "kind": "subagent", "childThreadId": "t1"}
    wakeup = {"taskId": "claude-scheduled-wakeup", "kind": "background_task", "description": "Scheduled wakeup"}
    cron = {"taskId": "claude-session-cron:1", "kind": "command", "description": "Scheduled job (0 9 * * *)"}
    agy_timer = {"taskId": "x", "kind": "command", "description": "Run schedule"}

    got = info(cmd)
    assert got["reason"] == "Waiting on background command…"
    assert (got["background_tasks"][0]["kind"], got["background_tasks"][0]["title"]) == ("command", "Background command")
    assert info({**cmd, "description": "pytest -q"})["reason"] == "Waiting on background command · pytest -q"
    assert info(cmd, {**cmd, "taskId": "c2"})["reason"] == "Waiting on 2 background tasks…"
    assert info(agent)["reason"] == "Waiting on background agent…"
    assert info(agent, {**agent, "taskId": "a2"})["reason"] == "Waiting on 2 background agents…"
    assert info(agent, cmd)["reason"] == "Waiting on 2 background tasks…"
    for timer in (wakeup, agy_timer):
        assert info(timer)["reason"] == "Waiting on scheduled timer…"
        assert info(timer)["background_tasks"][0]["kind"] == "timer"
    assert info(cron)["background_tasks"][0]["kind"] == "timer"
    # An agent or command that merely mentions a schedule is not a timer.
    assert info({**agent, "description": "Schedule"})["background_tasks"][0]["kind"] == "subagent"
    assert info({**cmd, "description": "python3 schedule.py"})["background_tasks"][0]["kind"] == "command"


def _orphan_env(tmp_path, *, tasks, runs, active_run=None):
    """Manager on a thread whose latest run is `runs[0]`, with `tasks` still listed as pending."""
    tid = "mcp:orphan-1"
    state = {"tasks": tasks, "runs": runs, "active": active_run}

    def read(args):
        return {
            "thread": {
                "status": "waiting" if state["tasks"] else "completed",
                "activeRunId": state["active"],
                "latestRunId": state["runs"][0]["runId"],
                "pendingBackgroundTasks": list(state["tasks"]),
            },
            "recentRuns": state["runs"][: min(args.get("runLimit", 1), 50)],
            "items": [],
        }

    client = FakeBusyT3Client(read)
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=chat_mod.T3GeminiAdapter(
            client=client,
            thread_file=_write_thread_file(tmp_path / "gemini-thread.json", tid),
            settings_file=str(tmp_path / "none.json"),
        ),
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        t3_busy_cache_ttl=0.0,
    )
    return mgr, client, state, tid


def _run(n, instance):
    return {
        "runId": f"run-{n}",
        "ordinal": n,
        "status": "completed",
        "providerInstanceId": instance,
        "completedAt": "2026-12-29T09:20:05.429Z",
    }


def _command(n):
    return {"taskId": f"call_{n}", "runId": f"run-{n}", "kind": "command", "description": "Ran command"}


def test_command_orphaned_by_provider_handoff_clears_when_turn_completes(tmp_path):
    """29 Dec incident: a run-33 command never closed after the chat moved to another instance at
    run 40, so every later turn ended in `Waiting on background command`."""
    runs = [_run(n, "antigravity-7" if n >= 40 else "antigravity") for n in range(45, 0, -1)]
    mgr, client, state, tid = _orphan_env(tmp_path, tasks=[_command(33)], runs=runs, active_run="run-45")
    try:
        _, live = mgr.handle_get_messages({})
        assert live["running"] is True
        assert live["background_tasks"] == []

        sub = mgr.subscribe()
        try:
            state["active"] = None
            mgr._on_t3_thread_settled("gemini", tid, "run-45", "completed")
            events = []
            while not sub.empty():
                events.append(sub.get_nowait())
            states = [p for name, p in events if name == "state"]
            assert states, events
            assert states[-1]["running"] is False
            assert states[-1]["busy_kind"] is None
            assert states[-1]["background_tasks"] == []
        finally:
            mgr.unsubscribe(sub)

        _, res = mgr.handle_get_messages({})
        assert res["running"] is False
        assert res["busy_kind"] is None
        assert res["background_tasks"] == []
        assert mgr.scan_pending_inputs(force=True)["backgroundTasks"] == []

        # The verdict is remembered: a second probe costs only its own read.
        before = client.read_calls
        mgr._probe_t3_thread_busy("gemini", force=True)
        assert client.read_calls == before + 1
    finally:
        mgr.stop()


def test_command_from_run_beyond_recent_window_is_orphaned(tmp_path):
    runs = [_run(n, "antigravity-7" if n >= 40 else "antigravity") for n in range(98, 0, -1)]
    mgr, _, _, _ = _orphan_env(tmp_path, tasks=[_command(33)], runs=runs)
    try:
        _, res = mgr.handle_get_messages({})
        assert res["running"] is False
        assert res["background_tasks"] == []
    finally:
        mgr.stop()


def test_live_background_work_is_kept_next_to_an_orphan(tmp_path):
    """Same-session commands and delegated agents keep showing, whichever run started them."""
    runs = [_run(n, "antigravity-7" if n >= 3 else "antigravity") for n in range(6, 0, -1)]
    agent = {
        "taskId": "node:delegated-task:1",
        "runId": "run-1",
        "kind": "subagent",
        "description": "Long agent",
        "childThreadId": "thread:delegated-task:1",
    }
    mgr, _, state, _ = _orphan_env(
        tmp_path, tasks=[_command(2), _command(4), _command(6), agent], runs=runs
    )
    try:
        _, res = mgr.handle_get_messages({})
        assert res["busy_kind"] == "waiting_for_children"
        assert [t["task_id"] for t in res["background_tasks"]] == ["call_4", "call_6", "node:delegated-task:1"]

        # The chat then leaves the instance that run 4 and 6 used.
        state["runs"] = [_run(7, "antigravity")] + runs
        _, res = mgr.handle_get_messages({})
        assert [t["task_id"] for t in res["background_tasks"]] == ["node:delegated-task:1"]
    finally:
        mgr.stop()


def test_background_command_is_kept_when_runs_cannot_be_read(tmp_path):
    runs = [_run(2, "antigravity-7"), _run(1, "antigravity")]
    mgr, client, _, _ = _orphan_env(tmp_path, tasks=[_command(1)], runs=runs)
    real = client.call_tool

    def flaky(name, args=None):
        if (args or {}).get("runLimit"):
            raise RuntimeError("t3 unavailable")
        return real(name, args)

    client.call_tool = flaky
    try:
        _, res = mgr.handle_get_messages({})
        assert [t["task_id"] for t in res["background_tasks"]] == ["call_1"]
        client.call_tool = real
        _, res = mgr.handle_get_messages({})
        assert res["background_tasks"] == []
    finally:
        mgr.stop()
