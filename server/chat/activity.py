"""T3 activity/reasoning/worklog/HTML-render parsing, tool descriptions, and callback helpers."""

from __future__ import annotations

import functools
import hashlib
import inspect
import json
import os
import re
import stat
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from .constants import (
    _ANSI_ESCAPE_RE,
    _MULTI_NEWLINE_RE,
    _SENTENCE_END_RE,
    _T3_IN_PROGRESS_STATUSES,
    HOME,
    MAX_HTML_RENDER_BYTES,
    MAX_PROGRESS_STEP_LEN,
    MAX_REASONING_TEXT_LEN,
    MAX_STEP_COMMAND_LEN,
    MAX_STEP_OUTPUT_LEN,
)
from .media import _clip


_MD_PREFIX_RE = re.compile(r"^\s*(?:#{1,6}\s+|>\s+|[-*+]\s+|\d+[.)]\s+)+")
_MD_INLINE_RE = re.compile(r"(\*\*|__|~~|`)")
_TITLE_FILE_OP_RE = re.compile(r"^(Read|View|Edit|Write)\s+(.+)$", re.IGNORECASE)


def _format_t3_reasoning(text: str, max_len: int = MAX_PROGRESS_STEP_LEN) -> str:
    """Extract a clean single-line first sentence/line from a T3 reasoning item."""
    for raw_line in (text or "").splitlines():
        line = _MD_PREFIX_RE.sub("", raw_line).strip()
        if not line:
            continue
        cleaned = _MD_INLINE_RE.sub("", line)
        cleaned = " ".join(cleaned.split())
        if not cleaned:
            continue
        # Prefer first complete sentence when it fits comfortably.
        m = _SENTENCE_END_RE.search(cleaned)
        if m and 20 <= m.end() <= max_len:
            return cleaned[: m.end()].strip()
        return _truncate_inline(cleaned, max_len)
    return ""


_UNSET_PARSED: Any = object()


def _parse_json_object_text(text: str) -> dict[str, Any] | None:
    if not text or not text.startswith("{"):
        return None
    try:
        parsed = json.loads(text)
    except ValueError:
        return None
    return parsed if isinstance(parsed, dict) else None


def format_t3_activity_item(
    item: dict[str, Any],
    max_len: int = MAX_PROGRESS_STEP_LEN,
    *,
    _parsed_text: Any = _UNSET_PARSED,
) -> tuple[str, str] | None:
    """Convert one T3 `view='activity'` item into `(kind, step_text)` or None to skip."""
    if not isinstance(item, dict):
        return None
    item_type = str(item.get("type") or "").strip().lower()
    if item_type in ("user_message", "checkpoint", "assistant_message", ""):
        return None

    title = str(item.get("title") or "").strip()
    text = str(item.get("text") or "").strip()

    if item_type == "reasoning":
        summary = _format_t3_reasoning(text, max_len=max_len)
        return ("reasoning", summary) if summary else None

    if item_type == "command_execution":
        first_line = next((ln.strip() for ln in text.splitlines() if ln.strip()), "")
        if title.lower() == "workspace ready" and first_line.lower().startswith("$ preparing workspace"):
            return None
        if first_line.startswith("$ "):
            cmd = first_line[2:].strip()
            if cmd:
                return ("tool", describe_claude_tool("Bash", {"command": cmd}, max_len=max(20, max_len - 12)))
        if title:
            return ("tool", _truncate_inline(title, max_len))
        return ("tool", "running command")

    if item_type == "file_change":
        paths: list[str] = []
        for raw_ln in text.splitlines():
            ln = raw_ln.strip()
            if not ln or ln.startswith(("@@", "+++", "---", "+", "-", "{", "[")):
                continue
            paths.append(ln)
        if paths:
            base = _short_name(paths[0], max(20, max_len - 18))
            if base:
                suffix = f" (+{len(paths) - 1})" if len(paths) > 1 else ""
                return ("tool", _truncate_inline(f"editing {base}{suffix}", max_len))
        if title:
            return ("tool", _truncate_inline(title, max_len))
        return ("tool", "editing files")

    # Tool calls (`dynamic_tool`, `mcp_tool_call`, `tool_call`, `web_search`, `subagent`, etc.)
    if text.startswith("{"):
        parsed = _parse_json_object_text(text) if _parsed_text is _UNSET_PARSED else _parsed_text
        if isinstance(parsed, dict):
            tname = str(parsed.get("toolName") or parsed.get("name") or "").strip()
            if tname:
                tinput = parsed.get("input")
                if not isinstance(tinput, dict):
                    tinput = parsed.get("arguments") if isinstance(parsed.get("arguments"), dict) else {}
                return (
                    "tool",
                    _truncate_inline(describe_claude_tool(tname, tinput, max_len=max(20, max_len - 14)), max_len),
                )

    if title:
        op_match = _TITLE_FILE_OP_RE.match(title)
        if op_match:
            verb = op_match.group(1).lower()
            target = op_match.group(2).strip()
            if "/" in target or "\\" in target:
                short = _short_name(target, max(20, max_len - 12))
                if short:
                    verb_map = {"read": "reading", "view": "reading", "edit": "editing", "write": "writing"}
                    return ("tool", _truncate_inline(f"{verb_map[verb]} {short}", max_len))
        return ("tool", _truncate_inline(title, max_len))

    if item_type == "web_search":
        return ("tool", "web search")
    if item_type == "subagent":
        return ("tool", "running subagent")
    return None


def _clean_reasoning_text(raw: Any, max_len: int = MAX_REASONING_TEXT_LEN) -> str | None:
    """Preserve the full multi-line thinking trace (only capping at a high safety ceiling)."""
    if raw is None:
        return None
    text = str(raw)
    if not text:
        return None
    if "\x1b" in text:
        text = _ANSI_ESCAPE_RE.sub("", text)
    if "\r" in text:
        text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = _MULTI_NEWLINE_RE.sub("\n\n", text).strip()
    if not text:
        return None
    if len(text) > max_len:
        return text[: max_len - 1].rstrip() + "…"
    return text


def _clean_step_output(raw: Any, max_len: int = MAX_STEP_OUTPUT_LEN) -> str | None:
    if raw is None:
        return None
    if isinstance(raw, (dict, list)):
        try:
            text = json.dumps(raw, ensure_ascii=False)
        except Exception:
            text = str(raw)
    else:
        text = str(raw)
    if "\x1b" in text:
        text = _ANSI_ESCAPE_RE.sub("", text)
    if "\r" in text:
        text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = text.strip()
    if not text:
        return None
    if len(text) > max_len:
        return text[: max_len - 1].rstrip() + "…"
    return text


def _extract_epoch_seconds(val: Any) -> float | None:
    if isinstance(val, (int, float)) and not isinstance(val, bool) and val > 0:
        return float(val) / 1000.0 if val > 1e12 else float(val)
    if isinstance(val, str):
        s = val.strip()
        if not s:
            return None
        try:
            if s.endswith("Z"):
                s = s[:-1] + "+00:00"
            dt = datetime.fromisoformat(s)
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone.utc)
            ts = dt.timestamp()
            return ts if ts > 0 else None
        except Exception:
            return None
    return None


def classify_tool_category(tool_name: str = "", item_type: str = "", title: str = "") -> str:
    """Classify a tool/activity item into one of: read, edit, shell, search, web, mcp, other."""
    name = (tool_name or "").strip()
    name_l = name.lower()
    itype = (item_type or "").strip().lower()
    title_l = (title or "").strip().lower()

    if itype == "command_execution" or name_l in ("bash", "run_command", "shell", "exec", "terminal"):
        return "shell"
    if itype == "file_change" or name_l in (
        "edit",
        "multiedit",
        "notebookedit",
        "write",
        "edit_file",
        "write_file",
        "write_to_file",
        "replace_file_content",
        "multi_replace_file_content",
        "apply_patch",
    ):
        return "edit"
    if name_l in ("read", "view_file", "read_file", "view_file_outline", "view_code_item"):
        return "read"
    if name_l in ("grep", "glob", "grep_search", "find_by_name", "list_dir", "ripgrep", "search"):
        return "search"
    if itype == "web_search" or name_l in ("websearch", "webfetch", "search_web", "read_url_content", "web_search", "fetch"):
        return "web"
    if (
        itype == "mcp_tool_call"
        or name_l.startswith("mcp__")
        or name_l.startswith("mcp_")
        or name_l.startswith("t3_")
        or name_l in ("html_render", "html_preview", "call_mcp_tool")
    ):
        return "mcp"
    if title_l.startswith(("read ", "view ")):
        return "read"
    if title_l.startswith(("edit ", "write ", "update ", "patch ")):
        return "edit"
    if title_l.startswith(("run ", "running ", "$ ")):
        return "shell"
    if title_l.startswith(("search", "grep", "find ", "glob")):
        return "search"
    if title_l.startswith(("web ", "fetch ")):
        return "web"
    return "other"


def _is_html_render_tool_name(name: str) -> bool:
    n = (name or "").strip().lower()
    if not n:
        return False
    return (
        n == "html_render"
        or n.endswith("__html_render")
        or n.endswith("_html_render")
        or n.endswith(":html_render")
        or n.endswith("/html_render")
        or n.endswith(".html_render")
    )


_SAFE_HTML_ROOTS = (Path(HOME).resolve(), Path("/tmp").resolve())


def _read_safe_html_file(raw_path: str) -> str | None:
    p_str = (raw_path or "").strip()
    if not p_str:
        return None
    try:
        resolved = Path(p_str).expanduser().resolve()
    except OSError:
        return None
    if resolved.suffix.lower() not in (".html", ".htm"):
        return None
    allowed = False
    for root in _SAFE_HTML_ROOTS:
        try:
            resolved.relative_to(root)
            allowed = True
            break
        except ValueError:
            continue
    if not allowed:
        return None
    try:
        with open(resolved, "rb") as f:
            st = os.fstat(f.fileno())
            if not stat.S_ISREG(st.st_mode) or st.st_size <= 0 or st.st_size > MAX_HTML_RENDER_BYTES:
                return None
            raw = f.read(MAX_HTML_RENDER_BYTES + 1)
            if not raw or len(raw) > MAX_HTML_RENDER_BYTES:
                return None
            return raw.decode("utf-8", errors="replace")
    except OSError:
        return None


def extract_html_render_from_activity_item(
    item: dict[str, Any],
    *,
    _parsed_text: Any = _UNSET_PARSED,
) -> dict[str, Any] | None:
    """Extract an `html_render` payload `{id, title, html, height}` from a T3 activity item, if present."""
    if not isinstance(item, dict):
        return None
    item_type = str(item.get("type") or "").strip().lower()
    if item_type in ("user_message", "checkpoint", "assistant_message", "reasoning", "command_execution", "file_change", "web_search"):
        return None
    title_raw = str(item.get("title") or "").strip()
    text = str(item.get("text") or "").strip()

    payload: dict[str, Any] | None = None
    if item_type == "html_render" and isinstance(item.get("html"), str):
        payload = item
    else:
        direct_name = str(item.get("toolName") or item.get("name") or "").strip()
        if _is_html_render_tool_name(direct_name):
            cand = item.get("input") or item.get("arguments")
            if isinstance(cand, dict):
                payload = cand
        elif direct_name.lower().endswith("tool_call"):
            outer_in = item.get("input") or item.get("arguments")
            if isinstance(outer_in, dict) and _is_html_render_tool_name(str(outer_in.get("name") or "")):
                inner_args = outer_in.get("arguments")
                if isinstance(inner_args, dict):
                    payload = inner_args
        if payload is None and text.startswith("{") and (
            "html" in text or "HTML" in text or "Html" in text or "html_render" in title_raw.lower()
        ):
            parsed = _parse_json_object_text(text) if _parsed_text is _UNSET_PARSED else _parsed_text
            if isinstance(parsed, dict):
                tname = str(parsed.get("toolName") or parsed.get("name") or "").strip()
                if _is_html_render_tool_name(tname):
                    cand = parsed.get("input")
                    if not isinstance(cand, dict):
                        cand = parsed.get("arguments") if isinstance(parsed.get("arguments"), dict) else None
                    if cand is not None:
                        payload = cand
                elif tname.lower().endswith("tool_call"):
                    outer_in = parsed.get("input")
                    if not isinstance(outer_in, dict):
                        outer_in = parsed.get("arguments") if isinstance(parsed.get("arguments"), dict) else None
                    if isinstance(outer_in, dict) and _is_html_render_tool_name(str(outer_in.get("name") or "")):
                        inner_args = outer_in.get("arguments")
                        if isinstance(inner_args, dict):
                            payload = inner_args
                elif isinstance(parsed.get("html"), str) and (
                    "html_render" in title_raw.lower() or item_type in ("html_render", "mcp_tool_call", "dynamic_tool")
                ):
                    if "title" in parsed or "height" in parsed:
                        payload = parsed
        if payload is None and "html_render" in title_raw.lower():
            cand = item.get("input") or item.get("arguments")
            if isinstance(cand, dict):
                payload = cand

    if not isinstance(payload, dict):
        return None

    html = payload.get("html")
    if not isinstance(html, str) or not html.strip():
        path_val = payload.get("path")
        html = _read_safe_html_file(path_val) if isinstance(path_val, str) else None
    if not isinstance(html, str) or not html.strip():
        return None
    if len(html) * 4 > MAX_HTML_RENDER_BYTES:
        encoded = html.encode("utf-8", errors="ignore")
        if len(encoded) > MAX_HTML_RENDER_BYTES:
            html = encoded[:MAX_HTML_RENDER_BYTES].decode("utf-8", errors="ignore")

    render_title = _clip(payload.get("title") or title_raw or "Visual", 120) or "Visual"
    raw_height = payload.get("height")
    try:
        height = int(raw_height) if raw_height is not None else 420
    except (TypeError, ValueError):
        height = 420
    height = max(80, min(2000, height))

    raw_id = item.get("itemId")
    pos = item.get("position")
    if isinstance(raw_id, str) and raw_id.strip():
        render_id = raw_id.strip()
    elif isinstance(pos, int):
        render_id = f"html-pos-{pos}"
    else:
        digest = hashlib.sha1(f"{render_title}:{html[:512]}".encode("utf-8", errors="ignore")).hexdigest()[:12]
        render_id = f"html-{digest}"

    return {
        "id": render_id,
        "title": render_title,
        "html": html,
        "height": height,
    }


def parse_t3_activity_step(
    item: dict[str, Any],
    max_len: int = MAX_PROGRESS_STEP_LEN,
    *,
    _parsed_text: Any = _UNSET_PARSED,
) -> dict[str, Any] | None:
    """Parse one T3 `view='activity'` item into a rich structured step dict or None to skip."""
    if not isinstance(item, dict):
        return None
    item_type = str(item.get("type") or "").strip().lower()
    if item_type in ("user_message", "checkpoint", "assistant_message", ""):
        return None
    text = str(item.get("text") or "").strip()
    if _parsed_text is not _UNSET_PARSED:
        parsed_json = _parsed_text
    else:
        parsed_json = (
            _parse_json_object_text(text)
            if (item_type not in ("reasoning", "command_execution", "file_change", "web_search") and text.startswith("{"))
            else None
        )
    formatted = format_t3_activity_item(item, max_len=max_len, _parsed_text=parsed_json)
    if formatted is None:
        return None
    kind, summary = formatted
    title = str(item.get("title") or "").strip()
    raw_status = str(item.get("status") or "").strip().lower()

    if raw_status in _T3_IN_PROGRESS_STATUSES:
        step_status = "running"
    elif raw_status in ("failed", "error", "cancelled", "interrupted", "rolled_back") or bool(item.get("isError")):
        step_status = "error"
    else:
        step_status = "done"

    tool_name = str(item.get("toolName") or item.get("name") or "").strip()
    command: str | None = None
    output: str | None = None
    full_text: str | None = None

    if item_type == "reasoning":
        tool_name = tool_name or "Reasoning"
        full_text = _clean_reasoning_text(text)
    elif item_type == "command_execution":
        tool_name = tool_name or "Bash"
        lines = text.splitlines()
        first_idx = next((idx for idx, ln in enumerate(lines) if ln.strip()), None)
        if first_idx is not None:
            first_line = lines[first_idx].strip()
            if first_line.startswith("$ "):
                cmd_raw = first_line[2:].strip()
                if cmd_raw:
                    command = cmd_raw[: MAX_STEP_COMMAND_LEN - 1] + "…" if len(cmd_raw) > MAX_STEP_COMMAND_LEN else cmd_raw
                rest = "\n".join(lines[first_idx + 1 :])
                output = _clean_step_output(rest)
            else:
                output = _clean_step_output(text)
    elif item_type == "file_change":
        tool_name = tool_name or "Edit"
    elif item_type == "web_search":
        tool_name = tool_name or "WebSearch"
    elif isinstance(parsed_json, dict):
        parsed = parsed_json
        parsed_name = str(parsed.get("toolName") or parsed.get("name") or "").strip()
        if parsed_name:
            tool_name = parsed_name
        tinput = parsed.get("input")
        if not isinstance(tinput, dict):
            tinput = parsed.get("arguments") if isinstance(parsed.get("arguments"), dict) else {}
        if isinstance(tinput, dict) and tool_name.lower() in ("bash", "run_command", "shell"):
            cmd_raw = _first_str(tinput, ("command", "CommandLine", "cmd"))
            if cmd_raw:
                command = cmd_raw[: MAX_STEP_COMMAND_LEN - 1] + "…" if len(cmd_raw) > MAX_STEP_COMMAND_LEN else cmd_raw
        if parsed.get("output") is not None:
            output = _clean_step_output(parsed.get("output"))
        elif parsed.get("result") is not None and not _is_html_render_tool_name(tool_name):
            output = _clean_step_output(parsed.get("result"))
        if parsed.get("isError") or parsed.get("error"):
            step_status = "error"

    if output is None and item.get("output") is not None:
        output = _clean_step_output(item.get("output"))

    if not tool_name:
        tool_name = title or item_type or ("Reasoning" if kind == "reasoning" else "Tool")

    category = "other" if kind == "reasoning" else classify_tool_category(tool_name, item_type, title)

    started_at: float | None = None
    for k in ("startedAt", "createdAt", "timestamp", "t"):
        ts = _extract_epoch_seconds(item.get(k))
        if ts is not None:
            started_at = ts
            break

    elapsed_ms: int | None = None
    for k in ("elapsedMs", "durationMs"):
        v = item.get(k)
        if isinstance(v, (int, float)) and v >= 0:
            elapsed_ms = int(round(v))
            break
    if elapsed_ms is None and started_at is not None:
        for k in ("completedAt", "finishedAt", "updatedAt"):
            end_ts = _extract_epoch_seconds(item.get(k))
            if end_ts is not None and end_ts >= started_at:
                elapsed_ms = int(round((end_ts - started_at) * 1000.0))
                break

    step: dict[str, Any] = {
        "kind": kind,
        "text": summary,
        "summary": summary,
        "toolName": _truncate_inline(tool_name, 64),
        "category": category,
        "status": step_status,
    }
    if command:
        step["command"] = command
    if output:
        step["output"] = output
    if full_text:
        step["fullText"] = full_text
    if started_at is not None:
        step["startedAt"] = started_at
    if elapsed_ms is not None:
        step["elapsedMs"] = elapsed_ms
    return step


def compute_followup_suggestions(
    reply_text: str,
    progress: dict[str, Any] | None = None,
    *,
    is_error: bool = False,
    html_renders: list[dict[str, Any]] | None = None,
) -> list[str]:
    """Heuristic follow-up suggestion pills are disabled; always return an empty list."""
    del reply_text, progress, is_error, html_renders
    return []


def _is_thread_missing_error(exc: Exception) -> bool:
    msg = str(exc).lower()
    return (
        "not found" in msg
        or "thread_not_found" in msg
        or "does not exist" in msg
        or "unknown thread" in msg
        or "http 404" in msg
    )


def _is_not_running_steer_error(exc: Exception) -> bool:
    """Return True if a T3 steer/promote call failed because the target run is no longer active/queued."""
    msg = str(exc).lower()
    return any(
        phrase in msg
        for phrase in (
            "not running",
            "no active run",
            "no running",
            "thread is idle",
            "is idle",
            "not active",
            "no longer queued",
            "not queued",
            "already completed",
            "already finished",
            "already running",
            "cannot steer",
            "nothing to steer",
        )
    )


def _is_not_running_interrupt_error(exc: Exception) -> bool:
    """Return True if t3_thread_interrupt failed because the thread has no active run or is missing."""
    if _is_thread_missing_error(exc) or _is_not_running_steer_error(exc):
        return True
    msg = str(exc).lower()
    return any(
        phrase in msg
        for phrase in (
            "nothing to interrupt",
            "cannot interrupt",
            "already interrupted",
            "already stopped",
            "already cancelled",
            "already canceled",
            "no run",
            "no active",
        )
    )


_CO_VARARGS = 0x04
_CO_VARKEYWORDS = 0x08


@functools.lru_cache(maxsize=256)
def _inspect_code_sig_cached(code: Any, strip_first: bool = False) -> tuple[frozenset[str], bool, int, bool]:
    """Extract signature info directly from a Python code object without pinning closure frames."""
    n_pos = code.co_argcount
    n_kwonly = code.co_kwonlyargcount
    has_var_pos = bool(code.co_flags & _CO_VARARGS)
    has_var_kw = bool(code.co_flags & _CO_VARKEYWORDS)
    all_params = code.co_varnames[: n_pos + n_kwonly + int(has_var_pos) + int(has_var_kw)]
    if strip_first and n_pos > 0:
        n_pos -= 1
        all_params = all_params[1:]
    return frozenset(all_params), has_var_kw, n_pos, has_var_pos


@functools.lru_cache(maxsize=256)
def _inspect_callable_sig_cached(fn: Any, strip_first: bool = False) -> tuple[frozenset[str], bool, int, bool]:
    """Return `(param_names, has_var_kw, positional_count, has_var_pos)` cached by callable."""
    try:
        params = list(inspect.signature(fn).parameters.values())
    except (TypeError, ValueError):
        return frozenset(), False, 0, False
    if strip_first and params:
        params = params[1:]
    names = frozenset(p.name for p in params)
    has_var_kw = any(p.kind == inspect.Parameter.VAR_KEYWORD for p in params)
    has_var_pos = any(p.kind == inspect.Parameter.VAR_POSITIONAL for p in params)
    pos_count = sum(
        1
        for p in params
        if p.kind in (inspect.Parameter.POSITIONAL_ONLY, inspect.Parameter.POSITIONAL_OR_KEYWORD)
    )
    return names, has_var_kw, pos_count, has_var_pos


def _inspect_callable_sig(cb: Any) -> tuple[frozenset[str], bool, int, bool]:
    if cb is None:
        return frozenset(), False, 0, False
    # For bound methods, inspect the underlying function to avoid holding instance refs in LRU cache,
    # stripping the bound `self`/`cls` parameter so names and counts match `inspect.signature(cb)`.
    underlying = getattr(cb, "__func__", None)
    if underlying is not None:
        code = getattr(underlying, "__code__", None)
        if code is not None and not hasattr(underlying, "__wrapped__"):
            return _inspect_code_sig_cached(code, True)
        try:
            return _inspect_callable_sig_cached(underlying, True)
        except TypeError:
            pass
    code = getattr(cb, "__code__", None)
    if code is not None and not hasattr(cb, "__wrapped__"):
        return _inspect_code_sig_cached(code, False)
    try:
        return _inspect_callable_sig_cached(cb, False)
    except TypeError:
        try:
            params = list(inspect.signature(cb).parameters.values())
        except (TypeError, ValueError):
            return frozenset(), False, 0, False
        return (
            frozenset(p.name for p in params),
            any(p.kind == inspect.Parameter.VAR_KEYWORD for p in params),
            sum(
                1
                for p in params
                if p.kind in (inspect.Parameter.POSITIONAL_ONLY, inspect.Parameter.POSITIONAL_OR_KEYWORD)
            ),
            any(p.kind == inspect.Parameter.VAR_POSITIONAL for p in params),
        )


def _callback_accepts_step_id(cb: Callable[..., None] | None) -> tuple[bool, bool]:
    """Return (accepts_step_id_kwarg, accepts_3rd_positional)."""
    if cb is None:
        return False, False
    names, has_var_kw, n_params, has_var_pos = _inspect_callable_sig(cb)
    has_kw = has_var_kw or ("step_id" in names)
    has_pos3 = n_params >= 3 or has_var_pos
    return has_kw, has_pos3


def _callback_accepts_kwarg(cb: Callable[..., None] | None, kw_name: str) -> bool:
    if cb is None:
        return False
    names, has_var_kw, _, _ = _inspect_callable_sig(cb)
    return has_var_kw or (kw_name in names)




# ---------------------------------------------------------------- Claude CLI progress helpers


def _truncate_inline(text: str, max_len: int = 60) -> str:
    collapsed = " ".join((text or "").split())
    if len(collapsed) <= max_len:
        return collapsed
    return collapsed[: max_len - 1].rstrip() + "…"


def _short_name(path_str: str, max_len: int = 60) -> str:
    s = " ".join((path_str or "").split()).rstrip("/")
    if not s:
        return ""
    base = os.path.basename(s) or s
    return _truncate_inline(base, max_len)


def _first_str(params: dict[str, Any], keys: tuple[str, ...]) -> str:
    for k in keys:
        v = params.get(k)
        if isinstance(v, str) and v.strip():
            return v.strip()
    return ""


def describe_claude_tool(
    tool_name: str,
    tool_input: dict[str, Any] | None = None,
    max_len: int = 60,
) -> str:
    """Safely summarize a Claude Code tool call (kept in sync with claude-progress-hook)."""
    name = (tool_name or "").strip()
    p = tool_input if isinstance(tool_input, dict) else {}

    if name in ("Bash", "run_command"):
        cmd = _first_str(p, ("command", "CommandLine", "cmd"))
        return f"running `{_truncate_inline(cmd, max_len)}`" if cmd else "running command"

    if name in ("Read", "view_file", "read_file"):
        path = _first_str(p, ("file_path", "path", "AbsolutePath", "Path"))
        return f"reading {_short_name(path, max_len)}" if path else "reading file"

    if name in ("Edit", "MultiEdit", "NotebookEdit", "replace_file_content", "edit_file"):
        path = _first_str(p, ("file_path", "notebook_path", "path", "TargetFile", "Path"))
        return f"editing {_short_name(path, max_len)}" if path else "editing file"

    if name in ("Write", "write_to_file", "write_file"):
        path = _first_str(p, ("file_path", "path", "TargetFile", "Path"))
        return f"writing {_short_name(path, max_len)}" if path else "writing file"

    if name in ("Glob", "find_by_name"):
        pat = _first_str(p, ("pattern", "Pattern", "path"))
        return f"finding `{_truncate_inline(pat, max_len)}`" if pat else "finding files"

    if name in ("Grep", "grep_search"):
        pat = _first_str(p, ("pattern", "Query", "query"))
        return f"searching `{_truncate_inline(pat, max_len)}`" if pat else "searching files"

    if name in ("WebSearch", "search_web"):
        return "web search"

    if name in ("WebFetch", "read_url_content"):
        return "fetching web page"

    if name in ("Agent", "Task"):
        return "running subagent"

    if name in ("TodoWrite", "TaskCreate", "TaskUpdate"):
        return "updating tasks"

    if name.startswith("mcp__"):
        parts = [part for part in name.split("__") if part]
        short = parts[-1] if len(parts) >= 2 else name
        return f"calling {_truncate_inline(short, max_len)}"

    return _truncate_inline(name, max_len) if name else "running tool"


