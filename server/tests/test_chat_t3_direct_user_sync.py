"""Unit tests for mirroring user messages typed directly in T3 Code into PC Control Chat.

Covers both delivery paths: the run_settled unsolicited delivery (thread was idle, so the live
tailer never saw the run) and the live external activity tailer. PC Control Chat sends and
internal wake/system prompts reach T3 over MCP and must never become extra user bubbles.
"""

from __future__ import annotations

import json
import queue
import sys
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import chat as chat_mod  # noqa: E402

TID = "mcp:direct-user-sync"
NOW = 1_800_000_000.0  # fake clock; T3 timestamps below are a few seconds earlier


class _FakeNotify:
    def __init__(self) -> None:
        self.calls: list[tuple] = []

    def send(self, category: str, title: str, body: str, **kwargs) -> None:
        self.calls.append((category, title, body, dict(kwargs)))


class _FakeClient:
    def __init__(self, handler) -> None:
        self._handler = handler

    def call_tool(self, name: str, args=None):
        return self._handler(name, args or {})


def _iso(ts: float) -> str:
    from datetime import datetime, timezone

    return datetime.fromtimestamp(ts, tz=timezone.utc).isoformat().replace("+00:00", "Z")


def _web_user(pos: int, run_id: str, mid: str, text: str, ts: float) -> dict:
    return {
        "position": pos,
        "itemId": f"turn-item:message:{mid}",
        "messageId": mid,
        "runId": run_id,
        "type": "user_message",
        "createdBy": "user",
        "creationSource": "web",
        "status": "completed",
        "text": text,
        "updatedAt": _iso(ts),
    }


def _mcp_user(pos: int, run_id: str, mid: str, text: str) -> dict:
    return {
        "position": pos,
        "itemId": f"turn-item:message:{mid}",
        "messageId": mid,
        "runId": run_id,
        "type": "user_message",
        "createdBy": "agent",
        "creationSource": "mcp",
        "status": "completed",
        "text": text,
    }


def _assistant(pos: int, run_id: str, mid: str, text: str) -> dict:
    return {
        "position": pos,
        "itemId": f"turn-item:message:{mid}",
        "messageId": mid,
        "runId": run_id,
        "type": "assistant_message",
        "status": "completed",
        "text": text,
    }


def _make(tmp_path, items: list[dict], run_id: str):
    def handler(name, args):
        if name == "t3_thread_read":
            after = args.get("afterPosition")
            out = [it for it in items if after is None or it["position"] > after]
            return {
                "thread": {"status": "idle", "activeRunId": None, "latestRunId": run_id},
                "recentRuns": [{"runId": run_id, "status": "completed"}],
                "items": out,
                "hasMore": False,
                "nextPosition": out[-1]["position"] if out else after,
            }
        return {}

    thread_file = tmp_path / "gemini-thread.json"
    thread_file.write_text(json.dumps({"thread_id": TID, "project_id": "proj-1"}), encoding="utf-8")
    client = _FakeClient(handler)
    adapter = chat_mod.T3GeminiAdapter(
        client=client,
        thread_file=str(thread_file),
        settings_file=str(tmp_path / "none.json"),
        retry_delay=0.0,
    )
    mgr = chat_mod.ChatManager(
        store=chat_mod.ChatHistoryStore(str(tmp_path / "hist.jsonl")),
        engine_fn=lambda: "gemini",
        gemini_adapter=adapter,
        notify=_FakeNotify(),
        clock=lambda: NOW,
        last_channel_file=str(tmp_path / "last-channel.json"),
        delivery_state_file=str(tmp_path / "delivery.json"),
        t3_busy_cache_ttl=0.0,
    )
    return mgr, adapter, client


def _drain(sub: queue.Queue) -> list[tuple[str, dict]]:
    out = []
    while True:
        try:
            ev = sub.get_nowait()
        except queue.Empty:
            return out
        if ev is not None:
            out.append(ev)


def _user_message_events(events: list[tuple[str, dict]]) -> list[dict]:
    return [
        p["message"]
        for name, p in events
        if name == "message" and isinstance(p.get("message"), dict) and p["message"].get("role") == "user"
    ]


def test_direct_t3_user_message_appears_in_history_and_live_events(tmp_path):
    """A message typed in T3 Code on an idle thread is delivered on run_settled as a user bubble
    (with T3's timestamp) ahead of the agent's reply, and is pushed over SSE."""
    run_id = f"run:thread:{TID}:ordinal:14"
    items = [
        _web_user(169, run_id, "u-web-1", "she says the download is 46% done", NOW - 5.0),
        _web_user(170, run_id, "u-web-2", "and it is still climbing", NOW - 4.0),
        _assistant(172, run_id, "a-1", "It sped up massively, no need to cancel."),
    ]
    mgr, adapter, _ = _make(tmp_path, items, run_id)
    sub = mgr.subscribe()
    try:
        assert mgr.deliver_unsolicited_run("gemini", adapter, TID, run_id) is True

        msgs, _ = mgr.store.get_messages(limit=20)
        assert [(m["role"], m["text"]) for m in msgs] == [
            ("user", "she says the download is 46% done"),
            ("user", "and it is still climbing"),
            ("assistant", "It sped up massively, no need to cancel."),
        ]
        assert msgs[0]["created_at"] == NOW - 5.0
        assert msgs[1]["created_at"] == NOW - 4.0
        assert msgs[0]["created_at"] < msgs[1]["created_at"] <= msgs[2]["created_at"]
        assert msgs[0]["origin"] == "app" and msgs[0]["status"] == "done"

        live = _user_message_events(_drain(sub))
        assert [m["text"] for m in live] == [
            "she says the download is 46% done",
            "and it is still climbing",
        ]

        # A second settle (event replay) or a later tailer pass never re-adds them.
        assert mgr.deliver_unsolicited_run("gemini", adapter, TID, run_id) is False
        for it in items[:2]:
            with mgr._delivery_lock:
                assert mgr._ingest_direct_t3_user_item("gemini", adapter, TID, it) is None
        assert len(mgr.store.get_messages(limit=20)[0]) == 3
    finally:
        mgr.unsubscribe(sub)
        mgr.stop()


def test_live_tailer_mirrors_direct_user_message_and_skips_mcp_sends(tmp_path):
    """The live external tailer mirrors a direct T3 Code message but not an MCP-sent one."""
    run_id = f"run:thread:{TID}:ordinal:15"
    items = [
        _web_user(173, run_id, "u-web-3", "how did it become fast", NOW - 2.0),
        _mcp_user(174, run_id, "message:mcp:client:thread-send:abc", "lets upload the new video btw"),
    ]
    mgr, adapter, client = _make(tmp_path, items, run_id)
    sub = mgr.subscribe()
    try:
        mgr._tail_external_activity_once("gemini", adapter, client, TID, run_id)
        msgs, _ = mgr.store.get_messages(limit=20)
        assert [(m["role"], m["text"]) for m in msgs] == [("user", "how did it become fast")]
        assert [m["text"] for m in _user_message_events(_drain(sub))] == ["how did it become fast"]
    finally:
        mgr.unsubscribe(sub)
        mgr.stop()


def test_pc_control_chat_send_is_not_duplicated_when_seen_back_from_t3(tmp_path):
    """Messages sent from PC Control Chat come back from T3 as MCP items (or unlabeled items in
    a pc-api-submitted run). Neither the live tailer nor run_settled delivery may add a second
    user bubble."""
    run_id = f"run:thread:{TID}:ordinal:24"
    sent_text = "insta youtube"
    items = [
        _mcp_user(268, run_id, "message:mcp:client:thread-send:sent-1", sent_text),
        # Older/unlabeled T3 builds: no provenance on the pc-api prompt.
        {"position": 269, "itemId": "ti-plain", "messageId": "m-plain", "runId": run_id,
         "type": "user_message", "status": "completed", "text": "follow-up from pc control"},
        _assistant(270, run_id, "a-24", "Uploading to Instagram and YouTube now."),
    ]
    for mode in ("settle_only", "tail_then_settle"):
        case_dir = tmp_path / mode
        case_dir.mkdir()
        mgr, adapter, client = _make(case_dir, items, run_id)
        try:
            u = mgr.store.append(
                {
                    "id": "u-pc-control",
                    "role": "user",
                    "engine": "gemini",
                    "text": sent_text,
                    "created_at": NOW - 10.0,
                    "status": "done",
                    "error": None,
                    "queued": False,
                    "origin": "app",
                    "channel": "app",
                }
            )
            mgr.delivery_store.record_submitted(TID, run_id, user_id=u["id"])

            if mode == "tail_then_settle":
                mgr._tail_external_activity_once("gemini", adapter, client, TID, run_id)
            mgr.deliver_unsolicited_run("gemini", adapter, TID, run_id)

            msgs, _ = mgr.store.get_messages(limit=20)
            assert [(m["role"], m["text"]) for m in msgs] == [
                ("user", sent_text),
                ("assistant", "Uploading to Instagram and YouTube now."),
            ], mode
            if mode == "settle_only":
                assert msgs[1]["reply_to"] == "u-pc-control"
        finally:
            mgr.stop()


def test_wake_and_system_prompts_stay_filtered(tmp_path):
    """Wake turns, agent-to-agent prompts, and system text never become user bubbles,
    even if a T3 build labels one as user-created."""
    run_id = f"run:thread:{TID}:ordinal:18"
    items = [
        _mcp_user(
            195,
            run_id,
            "message:mcp:client:thread-send:wake-1",
            '<wake label="watch-together-quality-fix" event="thread.run_settled">done</wake>',
        ),
        _mcp_user(
            196,
            run_id,
            "message:mcp:client:thread-send:agent-1",
            '[T3 Code: the agent in T3 thread "mcp:x" sent this message, not the user.]\nDo the thing',
        ),
        _web_user(197, run_id, "u-sys", "[System: background task finished]", NOW - 3.0),
        _web_user(198, run_id, "u-wake-web", '<wake label="t3-watch-1">ping</wake>', NOW - 2.0),
        _assistant(199, run_id, "a-18", "Quality fix is merged."),
    ]
    mgr, adapter, client = _make(tmp_path, items, run_id)
    sub = mgr.subscribe()
    try:
        # Live tail first (delivers the reply mid-turn), then the run_settled replay.
        mgr._tail_external_activity_once("gemini", adapter, client, TID, run_id)
        mgr.deliver_unsolicited_run("gemini", adapter, TID, run_id)

        msgs, _ = mgr.store.get_messages(limit=20)
        assert [(m["role"], m["text"]) for m in msgs] == [("assistant", "Quality fix is merged.")]
        assert _user_message_events(_drain(sub)) == []
    finally:
        mgr.unsubscribe(sub)
        mgr.stop()


def test_is_direct_t3_user_item_provenance_rules():
    web = {"type": "user_message", "createdBy": "user", "creationSource": "web"}
    mcp = {"type": "user_message", "createdBy": "agent", "creationSource": "mcp"}
    plain = {"type": "user_message"}
    assert chat_mod._is_direct_t3_user_item(web) is True
    assert chat_mod._is_direct_t3_user_item(web, require_explicit=True) is True
    assert chat_mod._is_direct_t3_user_item(mcp) is False
    assert chat_mod._is_direct_t3_user_item({**web, "creationSource": "mcp"}) is False
    assert chat_mod._is_direct_t3_user_item(plain) is True
    assert chat_mod._is_direct_t3_user_item(plain, require_explicit=True) is False
    assert chat_mod._is_direct_t3_user_item({"type": "assistant_message", "createdBy": "user"}) is False
