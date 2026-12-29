"""Unit tests for live mid-turn assistant message delivery, external activity tailing,
per-bubble run_settled delivery, and steered/absorbed queued-run cancellation handling."""

from __future__ import annotations

import json
import queue
import sys
import threading
import time
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import pytest  # noqa: E402

import chat as chat_mod  # noqa: E402


class _FakeNotify:
    def __init__(self) -> None:
        self.calls: list[tuple[str, str, str, dict]] = []
        self.event = threading.Event()

    def send(self, category: str, title: str, body: str, **kwargs) -> None:
        self.calls.append((category, title, body, dict(kwargs)))
        self.event.set()


class _FakeStreamT3Client:
    """Mock T3 client supporting tool calls and SEP-3415 events/stream."""

    def __init__(self, tool_handler) -> None:
        self._tool_handler = tool_handler
        self._events: queue.Queue[tuple[str, dict] | None] = queue.Queue()
        self.stream_connected = threading.Event()

    def call_tool(self, name: str, args=None):
        return self._tool_handler(name, args or {})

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
                item = self._events.get(timeout=0.03)
            except queue.Empty:
                continue
            if item is None:
                return
            yield item


def _write_thread_file(path: Path, thread_id: str) -> str:
    path.write_text(json.dumps({"thread_id": thread_id, "project_id": "proj-1"}), encoding="utf-8")
    return str(path)


def _wait_for(pred, timeout: float = 3.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return True
        time.sleep(0.02)
    return False


def _drain_events(sub: queue.Queue) -> list[tuple[str, dict]]:
    out = []
    while True:
        try:
            out.append(sub.get_nowait())
        except queue.Empty:
            break
    return out


def test_midturn_finalized_assistant_message_delivered_live_with_media_and_drained_steps(tmp_path):
    """A finalized mid-turn assistant_message streams live as its own bubble BEFORE run_settled,
    processes SEND_FILE media, drains work-log steps cleanly without duplicating them into the
    later bubble, and produces zero duplicates when the run settles."""
    tid = "mcp:midturn-live-1"
    run_id = f"run:thread:{tid}:ordinal:10"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)

    sample_file = tmp_path / "report.txt"
    sample_file.write_text("midturn attachment payload", encoding="utf-8")

    phase = [1]  # 1: step1 + finalized msg1; 2: step2 + streaming msg2; 3: msg2 completed & settled
    wait_calls = [0]
    release_phase2 = threading.Event()
    release_settle = threading.Event()
    phase1_polled = threading.Event()
    phase2_polled = threading.Event()

    def handler(name, args):
        if name == "t3_thread_read" and args.get("limit") == 1:
            return {"thread": {"status": "idle", "latestRunId": "run:old"}, "items": [{"position": 100}]}
        if name == "t3_thread_send":
            return {"threadId": tid, "runId": run_id, "status": "running"}
        if name == "t3_thread_wait":
            wait_calls[0] += 1
            if wait_calls[0] == 1:
                return {"runId": run_id, "timedOut": True, "status": "running"}
            if wait_calls[0] == 2:
                release_phase2.wait(timeout=3.0)
                return {"runId": run_id, "timedOut": True, "status": "running"}
            release_settle.wait(timeout=3.0)
            return {"runId": run_id, "status": "completed", "run": {"runId": run_id, "status": "completed"}}
        if name == "t3_thread_read" and args.get("view") == "activity":
            after = args.get("afterPosition", -1)
            items = [
                {
                    "position": 101,
                    "itemId": "step-1",
                    "runId": run_id,
                    "type": "command_execution",
                    "status": "completed",
                    "title": "Ran command",
                    "text": "$ echo step1\nstep1",
                },
                {
                    "position": 102,
                    "itemId": "ti-asst-1",
                    "messageId": "msg-asst-1",
                    "runId": run_id,
                    "type": "assistant_message",
                    "status": "completed",
                    "text": f"Mid-turn update: launched job.\nSEND_FILE: {sample_file}",
                },
            ]
            if phase[0] >= 2:
                items.extend(
                    [
                        {
                            "position": 103,
                            "itemId": "step-2",
                            "runId": run_id,
                            "type": "command_execution",
                            "status": "completed",
                            "title": "Ran command",
                            "text": "$ echo step2\nstep2",
                        },
                        {
                            "position": 104,
                            "itemId": "ti-asst-2",
                            "messageId": "msg-asst-2",
                            "runId": run_id,
                            "type": "assistant_message",
                            "status": "running" if phase[0] == 2 else "completed",
                            "text": "Working on final..." if phase[0] == 2 else "All done!",
                        },
                    ]
                )
            if phase[0] == 1:
                phase1_polled.set()
            elif phase[0] == 2:
                phase2_polled.set()
            filtered = [it for it in items if it["position"] > after]
            return {"items": filtered, "hasMore": False, "nextPosition": filtered[-1]["position"] if filtered else after}
        if name == "t3_thread_read" and args.get("view") == "messages":
            after = args.get("afterPosition")
            items = [
                {"position": 100, "itemId": "u-1", "runId": run_id, "type": "user_message", "text": "go"},
                {
                    "position": 102,
                    "itemId": "ti-asst-1",
                    "messageId": "msg-asst-1",
                    "runId": run_id,
                    "type": "assistant_message",
                    "status": "completed",
                    "text": f"Mid-turn update: launched job.\nSEND_FILE: {sample_file}",
                },
                {
                    "position": 104,
                    "itemId": "ti-asst-2",
                    "messageId": "msg-asst-2",
                    "runId": run_id,
                    "type": "assistant_message",
                    "status": "completed",
                    "text": "All done!",
                },
            ]
            filtered = [it for it in items if after is None or it["position"] > after]
            return {
                "thread": {"status": "idle", "latestRunId": run_id},
                "recentRuns": [{"runId": run_id, "ordinal": 10, "status": "completed"}],
                "items": filtered,
                "hasMore": False,
                "nextPosition": 104,
            }
        return {}

    client = _FakeStreamT3Client(handler)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=80,
        activity_poll_interval_s=0.0,
        retry_delay=0.0,
    )
    notify = _FakeNotify()
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        notify=notify,
        uploads_dir=str(tmp_path / "uploads"),
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        progress_min_interval=0.0,
    )
    sub = mgr.subscribe()
    try:
        code, sent = mgr.handle_send({"text": "go", "client_id": "cid-mid-1"})
        assert code == 202
        uid = sent["user_message"]["id"]

        # Wait until phase 1 activity was polled and mid-turn bubble #1 arrived LIVE while still running!
        assert phase1_polled.wait(timeout=3.0)
        assert _wait_for(lambda: any(m["role"] == "assistant" for m in mgr.store.get_messages()[0]))

        _, mid1 = mgr.handle_get_messages({})
        assert mid1["running"] is True
        asst1_list = [m for m in mid1["messages"] if m["role"] == "assistant"]
        assert len(asst1_list) == 1
        assert asst1_list[0]["text"] == "Mid-turn update: launched job."
        assert asst1_list[0]["reply_to"] == uid
        assert len(asst1_list[0].get("attachments") or []) == 1
        assert asst1_list[0]["attachments"][0]["name"] == "report.txt"
        # Step 1 attached to bubble #1!
        assert asst1_list[0]["progress"]["step_count"] == 1
        assert "step1" in asst1_list[0]["progress"]["steps"][0]["text"]
        assert mgr.delivery_store.has_message(tid, "msg-asst-1")

        # Advance to phase 2: msg2 is still streaming ("running") -> MUST NOT be committed as a final bubble!
        phase[0] = 2
        release_phase2.set()
        assert phase2_polled.wait(timeout=3.0)
        assert _wait_for(
            lambda: mgr.snapshot_state().get("streaming") is not None
            and "Working on final" in (mgr.snapshot_state()["streaming"].get("text") or "")
        )
        # Still ONLY 1 finalized assistant message in ChatHistoryStore!
        asst_during_stream = [m for m in mgr.store.get_messages()[0] if m["role"] == "assistant"]
        assert len(asst_during_stream) == 1
        stream_id_2 = mgr.snapshot_state()["streaming"]["id"]
        assert stream_id_2 != asst1_list[0]["id"]

        # Advance to phase 3: settle run -> msg2 finalizes with SAME id as its stream, zero duplicate of msg1!
        phase[0] = 3
        release_settle.set()
        assert mgr.wait_idle(timeout=3.0)

        _, final = mgr.handle_get_messages({})
        assert final["running"] is False
        asst_final = [m for m in final["messages"] if m["role"] == "assistant"]
        assert len(asst_final) == 2
        assert asst_final[0]["text"] == "Mid-turn update: launched job."
        assert asst_final[1]["id"] == stream_id_2
        assert asst_final[1]["text"] == "All done!"
        # Step 2 attached ONLY to bubble #2 (step 1 NOT duplicated)!
        assert asst_final[1]["progress"]["step_count"] == 1
        assert "step2" in asst_final[1]["progress"]["steps"][0]["text"]

        # Verify SSE events: mid-turn bubble #1 arrived with running=True, final bubble #2 with running=False.
        events = _drain_events(sub)
        asst_sse = [p for ev, p in events if ev == "message" and p["message"]["role"] == "assistant"]
        assert len(asst_sse) == 2
        assert asst_sse[0]["running"] is True
        assert asst_sse[0]["message"]["text"] == "Mid-turn update: launched job."
        assert asst_sse[1]["running"] is False
        assert asst_sse[1]["message"]["text"] == "All done!"
    finally:
        release_phase2.set()
        release_settle.set()
        mgr.unsubscribe(sub)
        mgr.stop()


def test_midturn_finalized_by_subsequent_tool_and_all_delivered_before_settle_no_empty_bubble(tmp_path):
    """An assistant_message with no explicit 'completed' status is finalized as soon as a subsequent
    tool call appears after it; if the run later settles with no additional assistant_message,
    pc-api cleanly finishes with running=False and emits NO empty '(no response)' or duplicate bubble."""
    tid = "mcp:midturn-subseq-1"
    run_id = f"run:thread:{tid}:ordinal:11"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)

    phase = [1]
    wait_calls = [0]
    saw_midturn = threading.Event()
    release_settle = threading.Event()

    def handler(name, args):
        if name == "t3_thread_read" and args.get("limit") == 1:
            return {"thread": {"status": "idle", "latestRunId": "run:old"}, "items": [{"position": 10}]}
        if name == "t3_thread_send":
            return {"threadId": tid, "runId": run_id, "status": "running"}
        if name == "t3_thread_wait":
            wait_calls[0] += 1
            if wait_calls[0] == 1:
                return {"runId": run_id, "timedOut": True, "status": "running"}
            release_settle.wait(timeout=3.0)
            return {"runId": run_id, "status": "completed", "run": {"runId": run_id, "status": "completed"}}
        if name == "t3_thread_read" and args.get("view") == "activity":
            after = args.get("afterPosition", -1)
            items = [
                {
                    "position": 11,
                    "itemId": "ti-subseq-1",
                    # No messageId and no explicit status="completed" — finalized because pos 12 follows it!
                    "runId": run_id,
                    "type": "assistant_message",
                    "text": "Starting background cleanup now.",
                },
                {
                    "position": 12,
                    "itemId": "step-after",
                    "runId": run_id,
                    "type": "command_execution",
                    "status": "in_progress" if phase[0] == 1 else "completed",
                    "title": "Ran command",
                    "text": "$ sleep 1",
                },
            ]
            if phase[0] == 1:
                saw_midturn.set()
            filtered = [it for it in items if it["position"] > after]
            return {"items": filtered, "hasMore": False, "nextPosition": filtered[-1]["position"] if filtered else after}
        if name == "t3_thread_read" and args.get("view") == "messages":
            return {
                "thread": {"status": "idle", "latestRunId": run_id},
                "recentRuns": [{"runId": run_id, "ordinal": 11, "status": "completed"}],
                "items": [
                    {"position": 10, "itemId": "u-1", "runId": run_id, "type": "user_message", "text": "clean"},
                    {
                        "position": 11,
                        "itemId": "ti-subseq-1",
                        "messageId": "msg-subseq-1",  # Distinct messageId added in view="messages"
                        "runId": run_id,
                        "type": "assistant_message",
                        "status": "completed",
                        "text": "Starting background cleanup now.",
                    },
                ],
                "hasMore": False,
                "nextPosition": 12,
            }
        return {}

    client = _FakeStreamT3Client(handler)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=80,
        activity_poll_interval_s=0.0,
        retry_delay=0.0,
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
    )
    sub = mgr.subscribe()
    try:
        code, _ = mgr.handle_send({"text": "clean", "client_id": "cid-subseq"})
        assert code == 202
        assert saw_midturn.wait(timeout=3.0)
        assert _wait_for(lambda: any(m["role"] == "assistant" for m in mgr.store.get_messages()[0]))

        # Let the run settle with NO second assistant_message!
        phase[0] = 2
        release_settle.set()
        assert mgr.wait_idle(timeout=3.0)

        _, final = mgr.handle_get_messages({})
        assert final["running"] is False
        asst = [m for m in final["messages"] if m["role"] == "assistant"]
        # Exactly 1 assistant bubble — NO duplicate (despite itemId vs messageId), NO "(no response)"!
        assert len(asst) == 1
        assert asst[0]["text"] == "Starting background cleanup now."

        events = _drain_events(sub)
        assert any(ev == "state" and p.get("running") is False for ev, p in events)
    finally:
        release_settle.set()
        mgr.unsubscribe(sub)
        mgr.stop()


def test_multimessage_run_settled_delivers_separate_bubbles_with_partitioned_steps(tmp_path):
    """When a run settles with multiple distinct assistant_messages (none delivered mid-turn),
    deliver_unsolicited_run delivers each as its own chronological bubble with its own partitioned
    work-log steps — never one concatenated wall of text."""
    tid = "mcp:multi-bubble-1"
    run_id = f"run:thread:{tid}:ordinal:5"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)

    def handler(name, args):
        if name == "t3_thread_read" and args.get("view") == "messages":
            return {
                "thread": {"status": "idle", "latestRunId": run_id},
                "recentRuns": [{"runId": run_id, "ordinal": 5, "status": "completed"}],
                "items": [
                    {
                        "position": 51,
                        "itemId": "ti-m1",
                        "messageId": "m-1",
                        "runId": run_id,
                        "type": "assistant_message",
                        "text": "First update: build started.",
                    },
                    {
                        "position": 53,
                        "itemId": "ti-m2",
                        "messageId": "m-2",
                        "runId": run_id,
                        "type": "assistant_message",
                        "text": "Second update: tests green.",
                    },
                    {
                        "position": 55,
                        "itemId": "ti-m3",
                        "messageId": "m-3",
                        "runId": run_id,
                        "type": "assistant_message",
                        "text": "Third update: deployed!",
                    },
                ],
                "hasMore": False,
                "nextPosition": 55,
            }
        if name == "t3_thread_read" and args.get("view") == "activity":
            return {
                "items": [
                    {"position": 50, "itemId": "s1", "runId": run_id, "type": "command_execution", "status": "completed", "text": "$ build"},
                    {"position": 51, "itemId": "ti-m1", "messageId": "m-1", "runId": run_id, "type": "assistant_message", "status": "completed", "text": "First update: build started."},
                    {"position": 52, "itemId": "s2", "runId": run_id, "type": "command_execution", "status": "completed", "text": "$ pytest"},
                    {"position": 53, "itemId": "ti-m2", "messageId": "m-2", "runId": run_id, "type": "assistant_message", "status": "completed", "text": "Second update: tests green."},
                    {"position": 54, "itemId": "s3", "runId": run_id, "type": "command_execution", "status": "completed", "text": "$ deploy"},
                    {"position": 55, "itemId": "ti-m3", "messageId": "m-3", "runId": run_id, "type": "assistant_message", "status": "completed", "text": "Third update: deployed!"},
                ],
                "hasMore": False,
            }
        return {}

    client = _FakeStreamT3Client(handler)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        retry_delay=0.0,
    )
    notify = _FakeNotify()
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        notify=notify,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
    )
    try:
        assert mgr.deliver_unsolicited_run("gemini", adapter, tid, run_id) is True
        msgs, _ = mgr.store.get_messages()
        assert [m["text"] for m in msgs] == [
            "First update: build started.",
            "Second update: tests green.",
            "Third update: deployed!",
        ]
        # Each bubble gets ONLY its own preceding step!
        assert msgs[0]["progress"]["step_count"] == 1
        assert "build" in msgs[0]["progress"]["steps"][0]["text"]
        assert msgs[1]["progress"]["step_count"] == 1
        assert "pytest" in msgs[1]["progress"]["steps"][0]["text"]
        assert msgs[2]["progress"]["step_count"] == 1
        assert "deploy" in msgs[2]["progress"]["steps"][0]["text"]
        # Single FCM push for the simultaneous batch (final bubble), no notification spam.
        assert len(notify.calls) == 1
        assert "deployed" in notify.calls[0][2]
    finally:
        mgr.stop()


def test_external_wake_run_tails_live_activity_user_msg_and_midturn_messages(tmp_path):
    """When an external/wake run starts on the active thread (not via pc-api handle_send),
    the external tailer streams live progress steps, external user_message, streaming delta,
    and finalized mid-turn assistant_message in real time, with zero duplication on run_settled."""
    tid = "mcp:ext-tail-1"
    run_id = f"run:thread:{tid}:ordinal:30"
    tf = _write_thread_file(tmp_path / "gemini-thread.json", tid)

    phase = [0]  # 0: idle, 1: external run active with user_msg + step1 + midturn msg1 + streaming msg2, 2: settled

    def handler(name, args):
        if name == "t3_thread_read" and args.get("limit") == 1:
            if phase[0] == 1:
                return {
                    "thread": {"status": "running", "activeRunId": run_id, "latestRunId": run_id},
                    "recentRuns": [{"runId": run_id, "ordinal": 30, "status": "running", "startedAt": 1765141000.0}],
                    "items": [{"position": 203}],
                }
            return {
                "thread": {"status": "idle", "activeRunId": None, "latestRunId": run_id if phase[0] >= 2 else "run:prev"},
                "items": [],
            }
        if name == "t3_thread_read" and args.get("view") == "activity":
            after = args.get("afterPosition")
            items = []
            if phase[0] >= 1:
                items = [
                    {
                        "position": 200,
                        "itemId": "ti-ext-u1",
                        "messageId": "msg-ext-u1",
                        "runId": run_id,
                        "type": "user_message",
                        "creationSource": "desktop",
                        "status": "completed",
                        "text": "Check server status from desktop",
                    },
                    {
                        "position": 201,
                        "itemId": "ti-ext-step1",
                        "runId": run_id,
                        "type": "command_execution",
                        "status": "completed",
                        "title": "Ran command",
                        "text": "$ uptime\nup 3 days",
                    },
                    {
                        "position": 202,
                        "itemId": "ti-ext-a1",
                        "messageId": "msg-ext-a1",
                        "runId": run_id,
                        "type": "assistant_message",
                        "status": "completed",
                        "text": "Host is up 3 days; checking disk next.",
                    },
                    {
                        "position": 203,
                        "itemId": "ti-ext-step2",
                        "runId": run_id,
                        "type": "command_execution",
                        "status": "completed",
                        "title": "Ran command",
                        "text": "$ df -h\n50% used",
                    },
                    {
                        "position": 204,
                        "itemId": "ti-ext-a2",
                        "messageId": "msg-ext-a2",
                        "runId": run_id,
                        "type": "assistant_message",
                        "status": "running" if phase[0] == 1 else "completed",
                        "text": "Disk is 50%" if phase[0] == 1 else "Disk is 50% used, all healthy!",
                    },
                ]
            filtered = [it for it in items if after is None or it["position"] > after]
            return {
                "thread": {
                    "status": "running" if phase[0] == 1 else "idle",
                    "activeRunId": run_id if phase[0] == 1 else None,
                    "latestRunId": run_id,
                },
                "items": filtered,
                "hasMore": False,
                "nextPosition": filtered[-1]["position"] if filtered else after,
            }
        if name == "t3_thread_read" and args.get("view") == "messages":
            return {
                "thread": {"status": "idle", "activeRunId": None, "latestRunId": run_id},
                "recentRuns": [{"runId": run_id, "ordinal": 30, "status": "completed"}],
                "items": [
                    {
                        "position": 200,
                        "itemId": "ti-ext-u1",
                        "messageId": "msg-ext-u1",
                        "runId": run_id,
                        "type": "user_message",
                        "text": "Check server status from desktop",
                    },
                    {
                        "position": 202,
                        "itemId": "ti-ext-a1",
                        "messageId": "msg-ext-a1",
                        "runId": run_id,
                        "type": "assistant_message",
                        "status": "completed",
                        "text": "Host is up 3 days; checking disk next.",
                    },
                    {
                        "position": 204,
                        "itemId": "ti-ext-a2",
                        "messageId": "msg-ext-a2",
                        "runId": run_id,
                        "type": "assistant_message",
                        "status": "completed",
                        "text": "Disk is 50% used, all healthy!",
                    },
                ],
                "hasMore": False,
                "nextPosition": 204,
            }
        return {}

    client = _FakeStreamT3Client(handler)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        retry_delay=0.0,
    )
    notify = _FakeNotify()
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        notify=notify,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        watch_t3_events=True,
        t3_busy_cache_ttl=0.0,
        external_activity_poll_interval=0.04,
        external_idle_probe_interval=0.06,
    )
    sub = mgr.subscribe()
    try:
        assert client.stream_connected.wait(timeout=2.0)

        # Start external run while SSE client is watching idle chat.
        phase[0] = 1
        assert _wait_for(
            lambda: len(mgr.store.get_messages()[0]) == 2
            and mgr.snapshot_state().get("streaming") is not None
        )

        # Verify mid-turn live state BEFORE run_settled!
        _, mid = mgr.handle_get_messages({})
        assert mid["running"] is True
        assert [m["role"] for m in mid["messages"]] == ["user", "assistant"]
        assert mid["messages"][0]["text"] == "Check server status from desktop"
        assert mid["messages"][1]["text"] == "Host is up 3 days; checking disk next."
        assert mid["messages"][1]["progress"]["step_count"] == 1
        assert "uptime" in mid["messages"][1]["progress"]["steps"][0]["text"]
        # Live progress & streaming delta for phase 2 are surfaced!
        assert mid["progress"] is not None
        assert any("df -h" in s["text"] for s in mid["progress"]["steps"])
        assert mid["streaming"]["text"] == "Disk is 50%"
        ext_stream_id = mid["streaming"]["id"]

        # Settle external run -> msg-ext-a1 MUST NOT duplicate; msg-ext-a2 delivers once with same id!
        phase[0] = 2
        client.push_settled(tid, run_id, outcome="completed")
        assert _wait_for(lambda: len(mgr.store.get_messages()[0]) == 3 and not mgr.is_running())
        assert mgr.wait_idle(timeout=2.0)

        _, final = mgr.handle_get_messages({})
        assert final["running"] is False
        assert final["progress"] is None
        assert final["streaming"] is None
        assert [(m["role"], m["text"]) for m in final["messages"]] == [
            ("user", "Check server status from desktop"),
            ("assistant", "Host is up 3 days; checking disk next."),
            ("assistant", "Disk is 50% used, all healthy!"),
        ]
        assert final["messages"][2]["id"] == ext_stream_id
    finally:
        mgr.unsubscribe(sub)
        mgr.stop()


def test_steered_and_externally_absorbed_queued_runs_suppress_spurious_cancelled_error(tmp_path):
    """Covers two real-world causes of spurious 'Gemini run cancelled: cancelled' red bubbles:
    (a) T3 cancels a queued run (startedAt=None) and absorbs the prompt into the active run;
    (b) handle_steer / promote_to_steer races with t3_thread_wait immediately returning cancelled
        before the RPC response finishes arriving on pc-api."""
    # --- Case A: External absorption into active run ---
    tid_a = "mcp:absorbed-1"
    tf_a = _write_thread_file(tmp_path / "gemini-a.json", tid_a)
    active_rid = f"run:thread:{tid_a}:ordinal:20"
    queued_rid = f"run:thread:{tid_a}:ordinal:21"
    active_done = threading.Event()
    absorbed = threading.Event()

    def handler_a(name, args):
        if name == "t3_thread_read" and args.get("limit") == 1:
            return {
                "thread": {"status": "running", "activeRunId": active_rid, "latestRunId": active_rid},
                "items": [{"position": 10}],
            }
        if name == "t3_thread_send":
            return {"queuedRunId": queued_rid, "status": "queued", "activeRunId": active_rid}
        if name == "t3_thread_wait":
            rid = args.get("runId")
            if rid == queued_rid:
                absorbed.set()
                return {
                    "status": "cancelled",
                    "run": {"runId": queued_rid, "status": "cancelled", "startedAt": None},
                    "thread": {"status": "running", "activeRunId": active_rid},
                }
            if rid == active_rid:
                active_done.wait(timeout=3.0)
                return {
                    "status": "completed",
                    "run": {"runId": active_rid, "status": "completed"},
                    "thread": {"status": "idle", "latestRunId": active_rid},
                }
        if name == "t3_thread_read" and args.get("view") == "messages":
            items = [
                {
                    "position": 11,
                    "itemId": "u-abs",
                    "messageId": "m-u-abs",
                    "runId": active_rid,
                    "type": "user_message",
                    "text": "also check nginx",
                }
            ]
            if active_done.is_set():
                items.append(
                    {
                        "position": 12,
                        "itemId": "a-abs",
                        "messageId": "m-a-abs",
                        "runId": active_rid,
                        "type": "assistant_message",
                        "status": "completed",
                        "text": "Checked nginx — running cleanly.",
                    }
                )
            return {
                "thread": {"status": "idle" if active_done.is_set() else "running", "latestRunId": active_rid},
                "recentRuns": [
                    {"runId": queued_rid, "ordinal": 21, "status": "cancelled", "startedAt": None},
                    {"runId": active_rid, "ordinal": 20, "status": "completed" if active_done.is_set() else "running"},
                ],
                "items": items,
                "hasMore": False,
                "nextPosition": items[-1]["position"],
            }
        return {}

    adapter_a = chat_mod.T3GeminiAdapter(
        client=_FakeStreamT3Client(handler_a),
        thread_file=tf_a,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=60,
        activity_poll_interval_s=0.0,
        retry_delay=0.0,
    )
    mgr_a = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist-a.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter_a,
        last_channel_file=str(tmp_path / "lc-a.json"),
        delivery_state_file=str(tmp_path / "del-a.json"),
    )
    try:
        code, sent = mgr_a.handle_send({"text": "also check nginx", "client_id": "cid-abs"})
        assert code == 202
        assert absorbed.wait(timeout=3.0)
        # User message should transition to steered=True, queued=False while active run finishes!
        assert _wait_for(lambda: mgr_a.store.get_by_id(sent["user_message"]["id"]).get("steered") is True)
        active_done.set()
        assert mgr_a.wait_idle(timeout=3.0)

        msgs, _ = mgr_a.store.get_messages()
        errors = [m for m in msgs if m.get("status") == "error"]
        assert errors == [], f"Unexpected error bubble: {errors}"
        asst = [m for m in msgs if m["role"] == "assistant"]
        assert len(asst) == 1
        assert asst[0]["text"] == "Checked nginx — running cleanly."
    finally:
        active_done.set()
        mgr_a.stop()

    # --- Case B: promote_to_steer RPC returns SLOWLY after t3_thread_wait ALREADY saw cancelled ---
    tid_b = "mcp:race-steer-1"
    tf_b = _write_thread_file(tmp_path / "gemini-b.json", tid_b)
    act_b = f"run:thread:{tid_b}:ordinal:40"
    q_b = f"run:thread:{tid_b}:ordinal:41"
    wait_started_b = threading.Event()
    unblock_cancelled_b = threading.Event()
    finish_act_b = threading.Event()

    def handler_b(name, args):
        if name == "t3_thread_read" and args.get("limit") == 1:
            return {
                "thread": {"status": "running", "activeRunId": act_b, "latestRunId": act_b},
                "items": [{"position": 1}],
            }
        if name == "t3_thread_send":
            return {"queuedRunId": q_b, "status": "queued", "activeRunId": act_b}
        if name == "t3_queue":
            # Immediately unblock t3_thread_wait with 'cancelled', THEN sleep 120ms before returning!
            unblock_cancelled_b.set()
            time.sleep(0.12)
            return {"ok": True, "targetRunId": act_b}
        if name == "t3_thread_wait":
            rid = args.get("runId")
            if rid == q_b:
                wait_started_b.set()
                unblock_cancelled_b.wait(timeout=3.0)
                return {"status": "cancelled", "runId": q_b}
            if rid == act_b:
                finish_act_b.wait(timeout=3.0)
                return {"status": "completed", "runId": act_b}
        if name == "t3_thread_read" and args.get("view") == "messages":
            return {
                "thread": {"status": "idle", "latestRunId": act_b},
                "recentRuns": [{"runId": act_b, "ordinal": 40, "status": "completed"}],
                "items": [
                    {
                        "position": 2,
                        "itemId": "a-race",
                        "messageId": "m-a-race",
                        "runId": act_b,
                        "type": "assistant_message",
                        "status": "completed",
                        "text": "Promoted race handled cleanly!",
                    }
                ],
                "hasMore": False,
                "nextPosition": 2,
            }
        return {}

    adapter_b = chat_mod.T3GeminiAdapter(
        client=_FakeStreamT3Client(handler_b),
        thread_file=tf_b,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=60,
        activity_poll_interval_s=0.0,
        retry_delay=0.0,
    )
    mgr_b = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist-b.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter_b,
        last_channel_file=str(tmp_path / "lc-b.json"),
        delivery_state_file=str(tmp_path / "del-b.json"),
    )
    try:
        c, _ = mgr_b.handle_send({"text": "steer race test", "client_id": "cid-race"})
        assert c == 202
        assert wait_started_b.wait(timeout=3.0)
        c_act, r_act = mgr_b.handle_queue_action({"action": "promote_to_steer", "queuedRunId": q_b})
        assert c_act == 200 and r_act["ok"] is True
        finish_act_b.set()
        assert mgr_b.wait_idle(timeout=3.0)

        msgs_b, _ = mgr_b.store.get_messages()
        assert [m for m in msgs_b if m.get("status") == "error"] == []
        asst_b = [m for m in msgs_b if m["role"] == "assistant"]
        assert len(asst_b) == 1
        assert asst_b[0]["text"] == "Promoted race handled cleanly!"
    finally:
        unblock_cancelled_b.set()
        finish_act_b.set()
        mgr_b.stop()


def test_queue_action_cancel_suppresses_cancelled_error_and_removes_queued_message(tmp_path):
    """POST /pc/api/chat/queue/action with action='cancel' removes the local queued message
    and suppresses the spurious 'Gemini run cancelled: cancelled' red error bubble."""
    tid = "mcp:queue-cancel-1"
    tf = _write_thread_file(tmp_path / "gemini-c.json", tid)
    act_c = f"run:thread:{tid}:ordinal:50"
    q_c = f"run:thread:{tid}:ordinal:51"
    wait_started = threading.Event()
    unblock_cancel = threading.Event()

    def handler(name, args):
        if name == "t3_thread_read" and args.get("limit") == 1:
            return {"thread": {"status": "running", "activeRunId": act_c}, "items": [{"position": 1}]}
        if name == "t3_thread_send":
            return {"queuedRunId": q_c, "status": "queued", "activeRunId": act_c}
        if name == "t3_queue" and args.get("action") == "cancel":
            unblock_cancel.set()
            time.sleep(0.08)
            return {"ok": True, "cancelled": True}
        if name == "t3_thread_wait":
            wait_started.set()
            unblock_cancel.wait(timeout=3.0)
            return {"status": "cancelled", "runId": q_c}
        return {}

    adapter = chat_mod.T3GeminiAdapter(
        client=_FakeStreamT3Client(handler),
        thread_file=tf,
        settings_file=str(tmp_path / "none.json"),
        poll_wait_ms=60,
        activity_poll_interval_s=0.0,
        retry_delay=0.0,
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist-c.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        last_channel_file=str(tmp_path / "lc-c.json"),
        delivery_state_file=str(tmp_path / "del-c.json"),
    )
    try:
        c, _ = mgr.handle_send({"text": "cancel me", "client_id": "cid-cancel"})
        assert c == 202
        assert wait_started.wait(timeout=3.0)

        c_act, r_act = mgr.handle_queue_action({"action": "cancel", "queuedRunId": q_c})
        assert c_act == 200 and r_act["ok"] is True
        assert mgr.wait_idle(timeout=3.0)

        msgs, _ = mgr.store.get_messages()
        assert msgs == []
    finally:
        unblock_cancel.set()
        mgr.stop()


def _held_turn_items(run_id: str, reply: dict, *, timer_status: str = "running") -> list[dict]:
    return [
        {
            "position": 101,
            "itemId": "timer-1",
            "runId": run_id,
            "type": "dynamic_tool",
            "status": timer_status,
            "title": "Run schedule",
            "text": '{"toolName":"Run schedule","input":{"DurationSeconds":1200}}',
        },
        {
            "position": 102,
            "itemId": "reply-1",
            "messageId": "msg-reply-1",
            "runId": run_id,
            "type": "assistant_message",
            **reply,
        },
    ]


@pytest.mark.parametrize("with_timer", [True, False])
def test_reply_held_open_by_timer_is_delivered_and_revised(tmp_path, monkeypatch, with_timer):
    """T3 keeps the finished reply `running` while a timer holds the turn open: deliver it once quiet
    (one bubble, one push), show the timer instead, and apply later text to the same bubble."""
    monkeypatch.setattr(chat_mod, "ASSISTANT_QUIET_S", 0.3)
    tid = "mcp:held-1"
    run_id = f"run:thread:{tid}:ordinal:3"
    reply = {"status": "running", "text": "Timer set."}
    settle = threading.Event()

    def handler(name, args):
        if name == "t3_thread_read" and args.get("limit") == 1:
            return {"thread": {"status": "idle", "latestRunId": "run:old"}, "items": [{"position": 100}]}
        if name == "t3_thread_send":
            return {"threadId": tid, "runId": run_id, "status": "running"}
        if name == "t3_thread_wait":
            if settle.wait(timeout=0.1):
                return {"runId": run_id, "status": "completed", "run": {"runId": run_id, "status": "completed"}}
            return {"runId": run_id, "timedOut": True, "status": "running"}
        if name == "t3_thread_read":
            items = _held_turn_items(run_id, dict(reply), timer_status="completed" if settle.is_set() else "running")
            if not with_timer:
                items = items[1:]
            after = args.get("afterPosition", -1)
            return {"thread": {"status": "running"}, "items": [i for i in items if i["position"] > after]}
        return {}

    notify = _FakeNotify()
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=chat_mod.T3GeminiAdapter(
            client=_FakeStreamT3Client(handler),
            thread_file=_write_thread_file(tmp_path / "t.json", tid),
            settings_file=str(tmp_path / "none.json"),
            poll_wait_ms=500,
            activity_poll_interval_s=0.05,
            continuation_grace_s=0.0,
        ),
        notify=notify,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
    )

    def replies():
        return [m for m in mgr.store.get_messages(limit=20)[0] if m["role"] == "assistant"]

    try:
        assert mgr.handle_send({"text": "set a timer", "client_id": "c-held"})[0] == 202
        if not with_timer:
            # Nothing holds the turn open: a pause is just a slow model, so keep streaming.
            assert _wait_for(lambda: (mgr.snapshot_state()["streaming"] or {}).get("text") == "Timer set.")
            time.sleep(0.8)
            assert replies() == []
            assert mgr.snapshot_state()["streaming"]["text"] == "Timer set."
        else:
            assert _wait_for(lambda: len(replies()) == 1)
            assert _wait_for(lambda: mgr.snapshot_state()["busy_kind"] == "waiting_for_children")
            snap = mgr.snapshot_state()
            assert snap["running"] is True and snap["streaming"] is None
            assert snap["busy_reason"] == "Waiting on scheduled timer…"
            assert [t["kind"] for t in snap["background_tasks"]] == ["timer"]
            first_id = replies()[0]["id"]
            reply["text"] = "Timer set. One more thing."
            assert _wait_for(lambda: replies()[0]["text"] == "Timer set. One more thing.")
            assert replies()[0]["id"] == first_id
        reply.update(status="completed", text="Timer set. All done.")
        settle.set()
        assert mgr.wait_idle(timeout=5.0)
        assert [(m["text"], m["status"]) for m in replies()] == [("Timer set. All done.", "done")]
        assert len(notify.calls) == 1
        assert mgr.snapshot_state()["streaming"] is None
        assert mgr._held_background == {}
    finally:
        settle.set()
        mgr.stop()


def test_external_reply_held_open_by_timer_is_delivered_and_revised(tmp_path, monkeypatch):
    monkeypatch.setattr(chat_mod, "ASSISTANT_QUIET_S", 0.05)
    tid = "mcp:held-ext"
    run_id = f"run:thread:{tid}:ordinal:4"
    reply = {"status": "running", "text": "Checking later."}

    def handler(name, args):
        return {
            "thread": {"status": "running", "activeRunId": run_id, "latestRunId": run_id},
            "items": _held_turn_items(run_id, dict(reply)) if args.get("limit") != 1 else [],
        }

    client = _FakeStreamT3Client(handler)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=_write_thread_file(tmp_path / "t.json", tid),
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

    def tail():
        assert mgr._tail_external_activity_once("gemini", adapter, client, tid, run_id) is True
        return [m for m in mgr.store.get_messages(limit=20)[0] if m["role"] == "assistant"]

    try:
        assert tail() == []
        assert mgr._snapshot_ext_stream("gemini")["text"] == "Checking later."
        time.sleep(0.08)
        assert [m["text"] for m in tail()] == ["Checking later."]
        snap = mgr.snapshot_state()
        assert snap["streaming"] is None and snap["progress"] is None
        assert snap["busy_reason"] == "Waiting on scheduled timer…"
        # T3 still reports the run as active, but a fresh probe must not claim the agent is working.
        probed = mgr._probe_t3_thread_busy("gemini", force=True)
        assert (probed["busy_kind"], probed["reason"]) == ("waiting_for_children", "Waiting on scheduled timer…")
        assert [t["kind"] for t in probed["background_tasks"]] == ["timer"]
        # Resuming work leaves the wait at once, even while the busy cache is still fresh.
        mgr._t3_busy_cache_ttl = 60.0
        mgr._set_held_background("gemini", [])
        assert mgr.snapshot_state()["busy_kind"] == "running"
        mgr._t3_busy_cache_ttl = 0.0
        reply.update(status="completed", text="Checking later. Bye.")
        assert [m["text"] for m in tail()] == ["Checking later. Bye."]
    finally:
        mgr.stop()
