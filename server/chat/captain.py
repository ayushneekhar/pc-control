"""Native T3 Captains. MCP carries activity, native orchestration owns roles and cards."""

from __future__ import annotations

import json
import re
import secrets
import threading
from typing import Any

from .pending import _pending_secret_items, _question_input, _secret_input_from_item
from .state import _read_json_dict, _write_json_dict_atomic


class CaptainError(RuntimeError):
    pass


def dispatch(native, thread_id: str, command: str, **fields) -> None:
    native.call_rpc("orchestration.dispatchCommand", {
        "type": command, "commandId": f"pc-control:{secrets.token_hex(16)}",
        "threadId": thread_id, **fields,
    })


def _result(value: Any, depth: int = 0) -> dict:
    """Read T3's compact output or the original provider/MCP result envelope."""
    if depth > 10:
        return {}
    if isinstance(value, str):
        try:
            return _result(json.loads(value), depth + 1)
        except ValueError:
            return {}
    if isinstance(value, list):
        first = {}
        for block in value:
            if not isinstance(block, dict):
                continue
            if block.get("type") == "content":
                block = block.get("content")
            text = block.get("text") if isinstance(block, dict) else None
            nested = _result(text.get("text", text) if isinstance(text, dict) else text, depth + 1)
            if nested.get("isError"):
                return nested
            first = first or nested
        return first
    if not isinstance(value, dict):
        return {}
    if (value.get("isError") or value.get("is_error") or value.get("error") is not None
            or value.get("_tag") == "OrchestratorMcpFailure"):
        return {"isError": True}
    content = value.get("structuredContent") or value.get("content")
    if content is not None:
        return _result(content, depth + 1)
    terminal = value.get("output")
    if isinstance(terminal, str) and "\nCommand output:\n" in terminal:
        return _result(terminal.partition("\nCommand output:\n")[2], depth + 1)
    return value


_MESSAGE_USER = re.compile(
    r"(?:(?:mcp[_-]{1,2})?t3[-_ ]?code(?:[-_]direct)?(?:__|[-_.:/ ]|\s*·\s*)|t3-code-.+_)?message_user",
    re.IGNORECASE,
)


def visible_item(item: dict, read_text=None) -> dict | None:
    """Keep position/run/item ids for the ordinary live and settled dedup paths.

    A question lives in a separate user_input_request. Never echo tool arguments:
    message_user can fail if another user message arrived during the call.
    """
    if item.get("type") == "user_message" and item.get("createdBy") == "user":
        return item
    if item.get("type") != "dynamic_tool" or item.get("status", "completed") != "completed":
        return None
    tool = item
    if "toolName" not in item:
        try:
            tool = json.loads(read_text() if read_text else item.get("text"))
        except (TypeError, ValueError):
            return None
    if not isinstance(tool, dict):
        return None
    name = str(tool.get("toolName") or "").strip()
    if name.endswith("tool_call") and isinstance(tool.get("input"), dict):
        name = str(tool["input"].get("name") or "")
    if name != "execute" and not _MESSAGE_USER.fullmatch(name):
        return None
    message = _result(tool.get("output")).get("sentMessage")
    if not isinstance(message, str) or not message.strip():
        return None
    return {**item, "type": "assistant_message", "status": "completed",
            "text": message, "textTruncated": False, "nextTextOffset": None}


class CaptainMode:
    """Track the threads PC Control promoted, including engines switched away from."""

    def __init__(self, path, native_factory):
        self.path = path
        self.native_factory = native_factory
        self.lock = threading.Lock()
        saved = _read_json_dict(path)
        threads = saved.get("threads")
        self.threads = {}
        if saved.get("t3_captains_enabled") is True and isinstance(threads, dict):
            self.threads = {k: v for k, v in threads.items() if isinstance(v, str) and v}
        self.status = {}

    @property
    def enabled(self):
        return bool(self.threads)

    def active(self, tid):
        return tid in self.threads.values()

    def state(self, engine):
        tid = self.threads.get(engine)
        return {"t3_captains_enabled": bool(tid), "user_status_update": self.status.get(tid)}

    def set_status(self, tid, status):
        # The native sidebar accepts up to 80 but asks the model for 35.
        line = " ".join(status.split())[:35] if isinstance(status, str) else ""
        with self.lock:
            if not self.active(tid) or self.status.get(tid) == (line or None):
                return False
            self.status[tid] = line or None
            return True

    def _save(self, threads):
        _write_json_dict_atomic(self.path, {"t3_captains_enabled": bool(threads), "threads": threads})
        self.threads = threads
        self.status = {k: v for k, v in self.status.items() if k in threads.values()}

    def configure(self, engine, adapter, enabled, *, ensure=False):
        with self.lock:
            if ensure and not self.enabled:
                return
            if not enabled and not self.enabled:
                return
            changed = []
            try:
                tid = adapter.active_thread_id() if enabled else None
                if enabled and tid and self.threads.get(engine) == tid:
                    return
                native = self.native_factory()
                if enabled:
                    settings = native.call_rpc("server.getSettings", {})
                    if not isinstance(settings, dict) or "captainsEnabled" not in settings:
                        raise CaptainError("Restart T3 Code on a Captains-capable v0.1.19 nightly or newer, then try again.")
                    if not settings["captainsEnabled"]:
                        native.enable_captains()
                    if not tid:
                        tid = adapter.rotate_thread(archive_old=False)["thread_id"]
                    threads = {**self.threads, engine: tid}
                    targets = [tid]
                else:
                    threads = {}
                    targets = list(dict.fromkeys(self.threads.values()))
                for target in targets:
                    thread = native.get_thread_projection(target)["thread"]
                    if thread.get("archivedAt") or thread.get("deletedAt"):
                        if enabled:
                            raise CaptainError("Start a new chat before enabling T3 Captains.")
                        continue
                    if (thread.get("captain") is not None) != enabled:
                        dispatch(native, target, "thread.captain.set", captain=enabled)
                        changed.append(target)
                self._save(threads)
            except Exception as exc:
                for target in reversed(changed):
                    try:
                        dispatch(native, target, "thread.captain.set", captain=not enabled)
                    except Exception:
                        raise CaptainError("Check the thread role in T3 Code. PC Control could not restore it.") from exc
                if isinstance(exc, CaptainError):
                    raise
                raise CaptainError("Could not switch T3 Captains. Check T3 Code, let the turn finish and retry.") from exc

    def send_user(self, tid, text, attachments, *, fresh=False, steer=False):
        # MCP sends are createdBy=agent. Only native user messages trigger the
        # captain's reply guarantee and dismiss its previous question.
        native = self.native_factory()
        mid = f"pc-control:{secrets.token_hex(16)}"
        dispatch(native, tid, "message.dispatch", messageId=mid, text=text,
                 createdBy="user", creationSource="mobile", attachments=attachments,
                 dispatchMode={"type": "start_immediately" if steer else "queue_after_active"},
                 **({"deliveryIntent": "steer"} if steer else {}),
                 **({"freshContext": True} if fresh else {}))
        # dispatchCommand acknowledges only the sequence. Resolve by message,
        # never by latest run (a worker wake can have raced this dispatch).
        result = {"messageId": mid, "threadId": tid}
        if not steer:
            try:
                projection = native.call_rpc("orchestration.getThreadProjection",
                                             {"threadId": tid, "fields": ["runs"]})
                for run in reversed(projection["runs"]):
                    if run.get("userMessageId") == mid:
                        result.update(runId=run["id"], status=run["status"])
                        break
            except Exception:
                # The send succeeded. The existing adapter wait path also
                # handles a missing run id, so don't send a second time.
                pass
        return result


def family_workers(tid, rows):
    owned = {tid}
    # A family may include forks and their descendants. Follow only subagent links.
    while True:
        children = {row["id"] for row in rows if (row.get("lineage") or {}).get("parentThreadId") in owned
                    and row["lineage"].get("relationshipToParent") == "subagent"}
        if children <= owned:
            break
        owned.update(children)

    return [r for r in rows if r["id"] != tid and r["id"] in owned]


def family_inputs(native, tid, rows):
    """Fetch detail only for the Captain and its own workers with pending cards."""
    owned = {tid, *(r["id"] for r in family_workers(tid, rows))}
    inputs = []
    for row in rows:
        target = row["id"]
        if target not in owned or not row.get("pendingRuntimeRequest"):
            continue
        kwargs = {"thread_title": row.get("title"), "is_child": target != tid}
        projection = native.get_thread_projection(target)
        for item in _pending_secret_items(projection):
            secret = _secret_input_from_item(item, target, **kwargs)
            if secret:
                inputs.append(secret)
        pending = {r["id"] for r in projection.get("runtimeRequests", []) if r.get("status") == "pending"}
        for item in projection.get("turnItems", []):
            rid = item.get("requestId")
            if rid not in pending or item.get("status") != "waiting":
                continue
            if item.get("type") == "approval_request":
                # Reuse the single-choice card. Never offer persistent permission
                # or accept free-form text as an approval.
                prompt = "\n".join(filter(None, (item.get("prompt") or item.get("requestKind"), item.get("reason"))))
                detail = {"questions": [{
                    "id": "decision", "header": f"Approval · {row['title']}" if row.get("title") else "Approval",
                    "question": prompt or "Allow this action?",
                    "allowCustomAnswer": False,
                    "options": [{"label": "Approve once", "value": "accept"},
                                {"label": "Deny", "value": "decline"}],
                }]}
            elif item.get("type") == "user_input_request":
                detail = item
            else:
                continue
            question = _question_input(detail, target, rid, **kwargs)
            if question:
                question["nativeRequest"] = item["type"]
                inputs.append(question)
    return inputs
