"""Chat token auth, engine thread-state JSON cache, wake formatting, and model selection builders."""

from __future__ import annotations

import copy
import json
import os
import secrets
import threading
from pathlib import Path
from typing import Any

from .constants import (
    AGENT_ENGINE_FILE,
    CHAT_THREADS_FILE,
    CHAT_TOKEN_FILE,
    CLAUDE_SETTINGS_FILE,
    CLAUDE_T3_THREAD_FILE,
    CODEX_SETTINGS_FILE,
    DEFAULT_CLAUDE_MODEL,
    DEFAULT_CODEX_MODEL,
    DEFAULT_KIRO_MODE,
    DEFAULT_KIRO_MODEL,
    GEMINI_SETTINGS_FILE,
    KIRO_EFFORT_UNSUPPORTED_MODELS,
    KIRO_SETTINGS_FILE,
    MAX_TEXT_LEN,
    T3_THREAD_FILE,
    VALID_CHANNELS,
    VALID_CLAUDE_EFFORTS,
    VALID_CODEX_EFFORTS,
    VALID_CODEX_SERVICE_TIERS,
    VALID_ENGINES,
    VALID_KIRO_EFFORTS,
    VALID_KIRO_MODES,
)
from .media import _strip_attached_job_blocks

# ---------------------------------------------------------------- chat-only auth

_CHAT_TOKEN_CACHE_LOCK = threading.Lock()
_CHAT_TOKEN_CACHE: dict[str, tuple[tuple[int, int, int], str | None]] = {}


def load_chat_token(token_file: str | None = None) -> str | None:
    """Read optional chat bearer token from ~/.config/pc-control/chat-token. Returns None if absent/empty."""
    raw_path = token_file if token_file is not None else CHAT_TOKEN_FILE
    path = os.path.abspath(os.path.expanduser(str(raw_path)))
    try:
        st = os.stat(path)
    except OSError:
        with _CHAT_TOKEN_CACHE_LOCK:
            _CHAT_TOKEN_CACHE.pop(path, None)
        return None
    sig = (st.st_ino, st.st_mtime_ns, st.st_size)
    with _CHAT_TOKEN_CACHE_LOCK:
        cached = _CHAT_TOKEN_CACHE.get(path)
        if cached is not None and cached[0] == sig:
            return cached[1]
    try:
        with open(path, encoding="utf-8") as f:
            fst = os.fstat(f.fileno())
            sig = (fst.st_ino, fst.st_mtime_ns, fst.st_size)
            tok = f.read().strip() or None
    except OSError:
        with _CHAT_TOKEN_CACHE_LOCK:
            _CHAT_TOKEN_CACHE.pop(path, None)
        return None
    with _CHAT_TOKEN_CACHE_LOCK:
        if len(_CHAT_TOKEN_CACHE) >= 32:
            _CHAT_TOKEN_CACHE.clear()
        _CHAT_TOKEN_CACHE[path] = (sig, tok)
    return tok


def chat_token_authorized(headers: Any, token_file: str | None = None) -> bool:
    """Verify `Authorization: Bearer <token>` against the optional chat-only token file."""
    tok = load_chat_token(token_file)
    if not tok:
        return False
    auth = (headers.get("Authorization") or "").strip() if headers is not None else ""
    if not auth.lower().startswith("bearer "):
        return False
    cand = auth[7:].strip()
    return bool(cand) and secrets.compare_digest(cand, tok)


_ENGINE_FILE_CACHE_LOCK = threading.Lock()
_ENGINE_FILE_CACHE: dict[str, tuple[tuple[int, int, int], str]] = {}


def active_engine(engine_file: str | None = None) -> str:
    """Read active engine from ~/remote-pc/agent-engine (stat-cached, default 'claude')."""
    raw_path = engine_file if engine_file is not None else AGENT_ENGINE_FILE
    path = os.path.abspath(os.path.expanduser(str(raw_path)))
    try:
        st = os.stat(path)
    except OSError:
        with _ENGINE_FILE_CACHE_LOCK:
            _ENGINE_FILE_CACHE.pop(path, None)
        return "claude"
    sig = (st.st_ino, st.st_mtime_ns, st.st_size)
    with _ENGINE_FILE_CACHE_LOCK:
        cached = _ENGINE_FILE_CACHE.get(path)
        if cached is not None and cached[0] == sig:
            return cached[1]
    try:
        with open(path, encoding="utf-8") as f:
            fst = os.fstat(f.fileno())
            sig = (fst.st_ino, fst.st_mtime_ns, fst.st_size)
            val = f.read().strip().lower()
    except OSError:
        with _ENGINE_FILE_CACHE_LOCK:
            _ENGINE_FILE_CACHE.pop(path, None)
        return "claude"
    resolved = val if val in VALID_ENGINES else "claude"
    with _ENGINE_FILE_CACHE_LOCK:
        if len(_ENGINE_FILE_CACHE) >= 32:
            _ENGINE_FILE_CACHE.clear()
        _ENGINE_FILE_CACHE[path] = (sig, resolved)
    return resolved



# ---------------------------------------------------------------- Unified T3 thread state & wake helpers

_THREADS_FILE_LOCK = threading.Lock()
_JSON_DICT_CACHE_LOCK = threading.Lock()
_JSON_DICT_CACHE: dict[str, tuple[tuple[int, int, int], dict[str, Any]]] = {}


def _engine_label(engine: str) -> str:
    if engine == "gemini":
        return "Gemini"
    if engine == "kiro":
        return "Kiro"
    if engine == "codex":
        return "Codex"
    return "Claude"


def _legacy_thread_file_for(engine: str) -> str:
    if engine == "gemini":
        return T3_THREAD_FILE
    if engine == "claude":
        return CLAUDE_T3_THREAD_FILE
    return ""


def _read_json_dict(path: str | Path) -> dict[str, Any]:
    resolved = os.path.abspath(os.path.expanduser(str(path)))
    try:
        st = os.stat(resolved)
    except OSError:
        with _JSON_DICT_CACHE_LOCK:
            _JSON_DICT_CACHE.pop(resolved, None)
        return {}
    sig = (st.st_ino, st.st_mtime_ns, st.st_size)
    with _JSON_DICT_CACHE_LOCK:
        cached = _JSON_DICT_CACHE.get(resolved)
        if cached is not None and cached[0] == sig:
            return copy.deepcopy(cached[1])
    try:
        with open(resolved, encoding="utf-8") as f:
            fst = os.fstat(f.fileno())
            sig = (fst.st_ino, fst.st_mtime_ns, fst.st_size)
            raw = json.load(f)
        out = raw if isinstance(raw, dict) else {}
    except Exception:
        return {}
    with _JSON_DICT_CACHE_LOCK:
        if len(_JSON_DICT_CACHE) >= 64:
            _JSON_DICT_CACHE.clear()
        _JSON_DICT_CACHE[resolved] = (sig, copy.deepcopy(out))
    return out


def _write_json_dict_atomic(path: str | Path, data: dict[str, Any]) -> None:
    target = Path(path).expanduser()
    resolved = os.path.abspath(str(target))
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.parent / f".{target.name}.{os.getpid()}.{threading.get_ident()}.tmp"
    encoded = (json.dumps(data, indent=2) + "\n").encode("utf-8")
    fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        mv = memoryview(encoded)
        written = 0
        while written < len(encoded):
            n = os.write(fd, mv[written:])
            if n <= 0:
                raise OSError("short write")
            written += n
        fst = os.fstat(fd)
        sig = (fst.st_ino, fst.st_mtime_ns, fst.st_size)
    except Exception:
        try:
            os.close(fd)
        except OSError:
            pass
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise
    os.close(fd)
    try:
        os.replace(tmp, target)
    except Exception:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise
    with _JSON_DICT_CACHE_LOCK:
        if len(_JSON_DICT_CACHE) >= 64:
            _JSON_DICT_CACHE.clear()
        _JSON_DICT_CACHE[resolved] = (sig, copy.deepcopy(data))


def _thread_state_key(engine: str) -> str:
    """Key in chat-threads.json: an engine name, or `member:<user_id>` for an isolated member thread."""
    if engine in VALID_ENGINES or (isinstance(engine, str) and engine.startswith("member:")):
        return engine
    return "gemini"


def read_engine_thread_state(
    engine: str,
    *,
    threads_file: str | None = None,
    legacy_thread_file: str | None = None,
) -> dict[str, Any]:
    """Read per-engine T3 thread state from unified chat-threads.json, migrating legacy files seamlessly."""
    eng = _thread_state_key(engine)
    store_path = threads_file if threads_file is not None else CHAT_THREADS_FILE
    # Fast lock-free path when unified store already has the thread_id.
    fast_state = _read_json_dict(store_path)
    fast_entry = fast_state.get(eng)
    if isinstance(fast_entry, dict) and isinstance(fast_entry.get("thread_id"), str) and fast_entry["thread_id"].strip():
        return dict(fast_entry)
    with _THREADS_FILE_LOCK:
        all_state = _read_json_dict(store_path)
        entry = all_state.get(eng)
        if isinstance(entry, dict) and isinstance(entry.get("thread_id"), str) and entry["thread_id"].strip():
            return dict(entry)
        leg_path = legacy_thread_file if legacy_thread_file is not None else _legacy_thread_file_for(eng)
        if leg_path:
            leg = _read_json_dict(leg_path)
            if isinstance(leg.get("thread_id"), str) and leg["thread_id"].strip():
                all_state[eng] = dict(leg)
                try:
                    _write_json_dict_atomic(store_path, all_state)
                except OSError:
                    pass
                return dict(leg)
        return dict(entry) if isinstance(entry, dict) else {}


def write_engine_thread_state(
    engine: str,
    data: dict[str, Any],
    *,
    threads_file: str | None = None,
) -> None:
    """Atomically persist per-engine T3 thread state into unified chat-threads.json."""
    eng = _thread_state_key(engine)
    store_path = threads_file if threads_file is not None else CHAT_THREADS_FILE
    with _THREADS_FILE_LOCK:
        all_state = _read_json_dict(store_path)
        all_state[eng] = dict(data)
        _write_json_dict_atomic(store_path, all_state)


def read_active_thread_id(engine: str, *, threads_file: str | None = None) -> str | None:
    state = read_engine_thread_state(engine, threads_file=threads_file)
    tid = state.get("thread_id")
    return tid.strip() if isinstance(tid, str) and tid.strip() else None


def record_configured_selection(
    engine: str,
    thread_id: str,
    model_selection: dict[str, Any],
    *,
    threads_file: str | None = None,
    thread_file: str | None = None,
) -> None:
    """Remember the modelSelection T3 last accepted for this engine's active thread.

    No-op if the active thread was rotated meanwhile. `thread_file` targets a single-engine state file.
    """
    store_path = thread_file or (threads_file if threads_file is not None else CHAT_THREADS_FILE)
    with _THREADS_FILE_LOCK:
        data = _read_json_dict(store_path)
        entry = data if thread_file else data.get(engine)
        if not isinstance(entry, dict) or str(entry.get("thread_id") or "").strip() != thread_id:
            return
        entry["instance_id"] = model_selection.get("instanceId")
        entry["configured_selection"] = copy.deepcopy(model_selection)
        _write_json_dict_atomic(store_path, data)


def _xml_attr(value: Any) -> str:
    return str(value).replace('"', "&quot;")


def _is_internal_prompt_text(text: Any) -> bool:
    """Return True if a prompt string is an internal wake, watch, or T3 system completion prompt."""
    if not isinstance(text, str):
        return False
    s = text.lstrip()
    if not s:
        return False
    low = s.lower()
    if low.startswith(
        (
            "<wake ",
            "<wake>",
            "[system context:",
            "[system:",
            "[t3 code:",
            "[t3-watch",
            "[t3 watch",
            "t3-watch:",
            "<t3-watch",
            "[delegated ",
            "[child agent",
            "[subagent ",
            "[background task",
            "[scheduled ",
            "[pr watch",
            "<system-reminder>",
            "<system>",
            "<task-notification>",
        )
    ):
        return True
    if "t3-watch-" in low and ("<wake" in low or low.startswith("t3-watch")):
        return True
    return False


_T3_NON_HUMAN_CREATORS = frozenset(("agent", "assistant", "system", "mcp"))


def _is_direct_t3_user_item(item: Any, *, require_explicit: bool = False) -> bool:
    """Return True if a T3 `user_message` item was typed by a human directly in T3 Code.

    Messages pc-api (PC Control Chat), wakes, and other agents send go through MCP
    `t3_thread_send`, so T3 stamps them `creationSource="mcp"` / `createdBy="agent"`.
    Direct T3 Code messages carry `createdBy="user"` and a UI source such as `web`.
    With `require_explicit`, items missing that provenance are rejected (used for runs
    pc-api itself submitted, where an unlabeled user_message is our own prompt).
    """
    if not isinstance(item, dict):
        return False
    if str(item.get("type") or "").strip().lower() != "user_message":
        return False
    source = str(item.get("creationSource") or "").strip().lower()
    created_by = str(item.get("createdBy") or "").strip().lower()
    if source == "mcp" or created_by in _T3_NON_HUMAN_CREATORS:
        return False
    if require_explicit:
        return created_by == "user" or bool(source)
    return True


_INTERNAL_QUEUE_ORIGINS = frozenset(
    (
        "wake",
        "system",
        "internal",
        "watch",
        "t3-watch",
        "pr_watch",
        "pr-watch",
        "delegate",
        "delegated",
        "child",
        "subagent",
        "cron",
        "schedule",
        "scheduled",
        "timer",
        "agent",
        "mcp_wake",
    )
)


def _extract_queued_item_text(item: Any) -> str:
    """Extract prompt text from a T3 queued run dict across known field names."""
    if isinstance(item, str):
        return item
    if not isinstance(item, dict):
        return ""
    for key in ("text", "message", "prompt", "preview", "summary", "content"):
        val = item.get(key)
        if isinstance(val, str) and val.strip():
            return val
    nested = item.get("input")
    if isinstance(nested, dict):
        for key in ("text", "message", "prompt", "content"):
            val = nested.get(key)
            if isinstance(val, str) and val.strip():
                return val
    return ""


def _is_internal_queued_item(item: Any) -> bool:
    """Return True if a T3 queued run represents an internal wake/watch/system prompt."""
    if isinstance(item, dict):
        if item.get("internal") is True or item.get("isInternal") is True or item.get("system") is True:
            return True
        for key in ("origin", "source", "creationSource", "kind", "type"):
            val = str(item.get(key) or "").strip().lower()
            if val in _INTERNAL_QUEUE_ORIGINS:
                return True
        for key in ("label", "wake_label", "wakeLabel"):
            val = str(item.get(key) or "").strip().lower()
            if val == "wake" or val.startswith("t3-watch"):
                return True
    return _is_internal_prompt_text(_extract_queued_item_text(item))


def _sanitize_queued_item_for_display(item: Any) -> Any:
    """Strip injected `<attached_job>` prompt blocks from user-facing T3 queue previews."""
    if not isinstance(item, dict):
        return item
    out = dict(item)
    had_job_block = False
    for key in ("text", "message", "prompt", "preview", "summary"):
        val = out.get(key)
        if isinstance(val, str) and "<attached_job" in val.lower():
            had_job_block = True
            cleaned = _strip_attached_job_blocks(val)
            out[key] = cleaned
    if had_job_block and not str(out.get("text") or out.get("message") or out.get("prompt") or "").strip():
        out["text"] = "Attached job"
    return out


def _filter_user_queued_items(items: Any) -> list[Any]:
    """Filter internal wake/watch/T3-system prompts out of user-facing queued runs."""
    if not isinstance(items, list):
        return []
    return [_sanitize_queued_item_for_display(it) for it in items if not _is_internal_queued_item(it)]


def format_wake_block(event: dict[str, Any], *, channel: str = "app") -> tuple[str, str]:
    """Format a wake payload dict as `(<wake ...>...</wake>, instruction)`."""
    norm_channel = channel if channel in VALID_CHANNELS else "app"
    label = _xml_attr(event.get("label") or "unnamed")
    attrs = [f'label="{label}"']
    is_command_job = "exit_code" in event and event["exit_code"] is not None
    is_thread_watch = bool(event.get("thread_id") or event.get("event"))
    if is_command_job:
        attrs.append(f'exit_code="{_xml_attr(event["exit_code"])}"')
    if "duration_s" in event and event["duration_s"] is not None:
        attrs.append(f'duration_s="{_xml_attr(event["duration_s"])}"')
    if event.get("log"):
        attrs.append(f'log="{_xml_attr(event["log"])}"')
    if event.get("thread_id"):
        attrs.append(f'thread_id="{_xml_attr(event["thread_id"])}"')
    if event.get("event"):
        attrs.append(f'event="{_xml_attr(event["event"])}"')
    if event.get("status"):
        attrs.append(f'status="{_xml_attr(event["status"])}"')
    attrs.append(f'channel="{_xml_attr(norm_channel)}"')

    if is_command_job:
        body = str(event.get("output_tail") or "")
        instruction = (
            "A background job you started finished: tell Ayush the result (or continue the work) now."
        )
    elif is_thread_watch:
        body = str(event.get("note") or event.get("output_tail") or event.get("summary") or "")
        instruction = (
            "A watched T3 Code thread settled (or needs input): inspect its result via t3_thread_read "
            "and tell Ayush (or continue the work) now."
        )
    else:
        body = str(event.get("note") or event.get("output_tail") or "")
        instruction = (
            "A scheduled check-in you set fired: tell Ayush the result (or continue the work) now."
        )
    return f"<wake {' '.join(attrs)}>{body}</wake>", instruction


def _coalesce_wake_jobs(jobs: list[dict[str, Any]]) -> dict[str, Any]:
    """Merge multiple queued wake jobs for the same engine into a single multi-`<wake>` turn (deduped)."""
    if len(jobs) == 1:
        return jobs[0]
    first = dict(jobs[0])
    blocks: list[str] = []
    labels: list[str] = []
    thread_ids: list[str] = []
    seen_dedup_keys: set[tuple[str, str, str]] = set()
    seen_blocks: set[str] = set()
    all_thread_watches = True
    kept_jobs = 0
    for j in jobs:
        tid = str(j.get("wake_thread_id") or "").strip()
        ev = str(j.get("wake_event") or "").strip().lower()
        st = str(j.get("wake_status") or "").strip().lower()
        blk = str(j.get("wake_block") or j.get("text") or "").strip()
        if tid:
            dkey = (tid, ev, st)
            if dkey in seen_dedup_keys:
                continue
            seen_dedup_keys.add(dkey)
        elif blk and blk in seen_blocks:
            continue
        if blk:
            seen_blocks.add(blk)
            blocks.append(blk)
        kept_jobs += 1
        lbl = str(j.get("wake_label") or "").strip()
        if lbl and lbl not in labels:
            labels.append(lbl)
        if tid and tid not in thread_ids:
            thread_ids.append(tid)
        if not j.get("wake_is_thread_watch"):
            all_thread_watches = False
    if kept_jobs <= 1 and len(blocks) <= 1:
        if thread_ids:
            first["wake_thread_ids"] = thread_ids
        return first
    if all_thread_watches:
        instruction = (
            "Multiple watched T3 Code threads settled (or need input): inspect their results via "
            "t3_thread_read and tell Ayush (or continue the work) in one consolidated update now."
        )
    else:
        instruction = (
            "Multiple background wake events arrived while you were busy: inspect any watched threads "
            "via t3_thread_read and tell Ayush the combined results (or continue the work) in one "
            "consolidated update now."
        )
    combined = "\n".join(blocks) + f"\n{instruction}"
    if len(combined) > MAX_TEXT_LEN:
        combined = combined[:MAX_TEXT_LEN]
    first["text"] = combined
    first["wake_label"] = ", ".join(labels)[:120] if labels else (first.get("wake_label") or "wake")
    first["wake_count"] = kept_jobs
    if thread_ids:
        first["wake_thread_ids"] = thread_ids
    return first

def build_gemini_model_selection(settings_file: str = GEMINI_SETTINGS_FILE) -> dict[str, Any]:
    """Build T3 modelSelection dict for Gemini from ~/.config/gemini-agent/settings.json."""
    instance_id = "antigravity"
    model = "gemini-4-neon"
    thought_level = "medium"
    cfg = _read_json_dict(settings_file)
    if cfg:
        if isinstance(cfg.get("instance_id"), str) and cfg["instance_id"].strip():
            instance_id = cfg["instance_id"].strip()
        if isinstance(cfg.get("model"), str) and cfg["model"].strip():
            model = cfg["model"].strip()
        if isinstance(cfg.get("thought_level"), str) and cfg["thought_level"].strip():
            thought_level = cfg["thought_level"].strip()
    return {
        "instanceId": instance_id,
        "model": model,
        "options": {"thought_level": thought_level},
    }


def build_claude_model_selection(settings_file: str = CLAUDE_SETTINGS_FILE) -> dict[str, Any]:
    """Build T3 modelSelection dict for Claude (claudeAgent) from ~/.config/claude-agent/settings.json."""
    model = DEFAULT_CLAUDE_MODEL
    effort: str | None = None
    cfg = _read_json_dict(settings_file)
    if cfg:
        raw_model = cfg.get("model")
        if isinstance(raw_model, str) and raw_model.strip():
            model = raw_model.strip()
        raw_effort = cfg.get("effort")
        if isinstance(raw_effort, str) and raw_effort.strip().lower() in VALID_CLAUDE_EFFORTS:
            effort = raw_effort.strip().lower()
    sel: dict[str, Any] = {
        "instanceId": "claudeAgent",
        "model": model,
    }
    if effort:
        sel["options"] = {"effort": effort}
    return sel


def build_kiro_model_selection(settings_file: str = KIRO_SETTINGS_FILE) -> dict[str, Any]:
    """Build T3 modelSelection dict for Kiro from ~/.config/kiro-agent/settings.json."""
    instance_id = "kiro"
    model = DEFAULT_KIRO_MODEL
    reasoning_effort: str | None = None
    mode = DEFAULT_KIRO_MODE
    cfg = _read_json_dict(settings_file)
    if cfg:
        raw_inst = cfg.get("instance_id")
        if isinstance(raw_inst, str) and raw_inst.strip():
            instance_id = raw_inst.strip()
        raw_model = cfg.get("model")
        if isinstance(raw_model, str) and raw_model.strip():
            model = raw_model.strip()
        raw_effort = cfg.get("reasoning_effort") or cfg.get("effort")
        if isinstance(raw_effort, str) and raw_effort.strip().lower() in VALID_KIRO_EFFORTS:
            reasoning_effort = raw_effort.strip().lower()
        raw_mode = cfg.get("mode")
        if isinstance(raw_mode, str) and raw_mode.strip().lower() in VALID_KIRO_MODES:
            mode = raw_mode.strip().lower()

    sel: dict[str, Any] = {
        "instanceId": instance_id,
        "model": model,
    }
    options: dict[str, str] = {}
    model_low = model.lower()
    if reasoning_effort and model_low not in KIRO_EFFORT_UNSUPPORTED_MODELS:
        if not (model_low.startswith("claude-") and reasoning_effort == "none"):
            options["reasoningEffort"] = reasoning_effort
    if mode:
        options["mode"] = mode
    if options:
        sel["options"] = options
    return sel


def build_codex_model_selection(settings_file: str = CODEX_SETTINGS_FILE) -> dict[str, Any]:
    """Build T3 modelSelection dict for Codex from ~/.config/codex-agent/settings.json."""
    instance_id = "codex"
    model = DEFAULT_CODEX_MODEL
    reasoning_effort: str | None = None
    fast_mode = False
    service_tier: str | None = None
    cfg = _read_json_dict(settings_file)
    if cfg:
        raw_inst = cfg.get("instance_id")
        if isinstance(raw_inst, str) and raw_inst.strip():
            instance_id = raw_inst.strip()
        raw_model = cfg.get("model")
        if isinstance(raw_model, str) and raw_model.strip():
            model = raw_model.strip()
        raw_effort = cfg.get("reasoning_effort") or cfg.get("effort")
        if isinstance(raw_effort, str) and raw_effort.strip().lower() in VALID_CODEX_EFFORTS:
            reasoning_effort = raw_effort.strip().lower()
        raw_fast = cfg.get("fast_mode")
        if isinstance(raw_fast, bool):
            fast_mode = raw_fast
        raw_tier = cfg.get("service_tier")
        if isinstance(raw_tier, str) and raw_tier.strip().lower() in VALID_CODEX_SERVICE_TIERS:
            service_tier = raw_tier.strip().lower()

    sel: dict[str, Any] = {
        "instanceId": instance_id,
        "model": model,
    }
    options: dict[str, str] = {}
    if reasoning_effort:
        options["reasoningEffort"] = reasoning_effort
    if service_tier and service_tier != "default":
        options["serviceTier"] = service_tier
    elif fast_mode:
        options["serviceTier"] = "priority"
    if options:
        sel["options"] = options
    return sel

