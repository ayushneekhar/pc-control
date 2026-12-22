"""Agent Chat backend for pc-api (/pc/api/chat/*).

Provides:
- Persistent atomic-append JSONL message log (~/.local/share/pc-control/chat-history.jsonl)
  with bounded compaction/rotation and crash-safe startup recovery.
- Optional chat-only bearer token auth (~/.config/pc-control/chat-token) strictly scoped to
  /pc/api/chat/* routes (for Cloudflare Tunnel + Access without exposing any other endpoint).
- Asynchronous background dispatch to the active engine (Gemini and Claude via persistent
  T3 Code threads, streaming live T3 activity progress into the chat shimmer bubble).
- FCM push notification hook on completed assistant replies with pccontrol://chat deep link.
"""

from __future__ import annotations

import base64
import collections
import dataclasses
import fcntl
import functools
import hashlib
import inspect
import json
import mimetypes
import os
import queue
import re
import secrets
import socket
import stat
import sys
import threading
import time
import urllib.parse
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Iterable

from t3client import (
    T3_CREDENTIALS_FILE,
    T3_MCP_URL,
    T3_PROTOCOL_VERSION,
    T3Client,
    get_shared_client,
)
from t3rpc import T3RpcError, get_shared_native_client
import chat_video as _chat_video

try:
    import auth_users as _auth_users_mod
except ImportError:  # pragma: no cover
    _auth_users_mod = None  # type: ignore[assignment]

try:
    import jobs as _jobs_mod
except ImportError:  # pragma: no cover
    _jobs_mod = None  # type: ignore[assignment]

HOME = os.path.expanduser("~")
CONF_DIR = os.path.join(HOME, ".config", "pc-control")
DATA_DIR = os.environ.get("PCAPI_DATA", os.path.join(HOME, ".local", "share", "pc-control"))
CHAT_TOKEN_FILE = os.environ.get("PCAPI_CHAT_TOKEN", os.path.join(CONF_DIR, "chat-token"))
CHAT_HISTORY_FILE = os.environ.get("PCAPI_CHAT_HISTORY", os.path.join(DATA_DIR, "chat-history.jsonl"))
CHAT_DELIVERY_STATE_FILE = os.environ.get(
    "PCAPI_CHAT_DELIVERY_STATE",
    os.path.join(DATA_DIR, "chat-t3-delivery.json"),
)
CHAT_THREADS_FILE = os.environ.get(
    "PCAPI_CHAT_THREADS_FILE",
    os.path.join(DATA_DIR, "chat-threads.json"),
)
CHAT_UPLOADS_DIR = os.environ.get("PCAPI_CHAT_UPLOADS", os.path.join(DATA_DIR, "chat-uploads"))
AGENT_ENGINE_FILE = os.environ.get("PCAPI_AGENT_ENGINE_FILE", os.path.join(HOME, "remote-pc", "agent-engine"))

# Legacy single-engine thread state paths (migrated automatically into CHAT_THREADS_FILE).
T3_THREAD_FILE = os.environ.get(
    "PCAPI_T3_THREAD_FILE",
    os.path.join(HOME, ".local", "state", "gemini-agent", "t3-thread.json"),
)
CLAUDE_T3_THREAD_FILE = os.environ.get(
    "PCAPI_CLAUDE_T3_THREAD_FILE",
    os.path.join(HOME, ".local", "state", "pc-control", "claude-t3-thread.json"),
)
LAST_CHANNEL_FILE = os.environ.get(
    "PCAPI_LAST_CHANNEL_FILE",
    os.path.join(HOME, ".local", "state", "gemini-agent", "last-channel.json"),
)
WAKE_PENDING_FILE = os.environ.get(
    "PCAPI_WAKE_PENDING_FILE",
    os.path.join(HOME, ".local", "state", "gemini-agent", "wake-pending.jsonl"),
)
GEMINI_SETTINGS_FILE = os.environ.get(
    "GEMINI_AGENT_SETTINGS_FILE",
    os.path.join(HOME, ".config", "gemini-agent", "settings.json"),
)
CLAUDE_SETTINGS_FILE = os.environ.get(
    "CLAUDE_AGENT_SETTINGS_FILE",
    os.path.join(HOME, ".config", "claude-agent", "settings.json"),
)
KIRO_SETTINGS_FILE = os.environ.get(
    "KIRO_AGENT_SETTINGS_FILE",
    os.path.join(HOME, ".config", "kiro-agent", "settings.json"),
)
CODEX_SETTINGS_FILE = os.environ.get(
    "CODEX_AGENT_SETTINGS_FILE",
    os.path.join(HOME, ".config", "codex-agent", "settings.json"),
)
AGENT_WORKDIR = os.environ.get("PCAPI_AGENT_WORKDIR", os.path.join(HOME, "agent"))

VALID_ENGINES = ("claude", "gemini", "kiro", "codex")
VALID_ORIGINS = ("app", "wake")
VALID_CHANNELS = ("app",)
MAX_TEXT_LEN = 32000
MAX_CLIENT_ID_LEN = 128
MAX_REPLY_SNIPPET_LEN = 240
MAX_REPLY_PROMPT_LEN = 1200
MAX_ATTACHMENT_BYTES = 15 * 1024 * 1024
MAX_ATTACHMENTS_PER_MSG = 4
MAX_JOB_ATTACHMENTS_PER_MSG = 4
MAX_ASSISTANT_ATTACHMENTS = 16
DEFAULT_LIMIT = 50
MAX_LIMIT = 200
DEFAULT_MAX_LINES = 1000
DEFAULT_MAX_BYTES = 2 * 1024 * 1024
DEFAULT_KEEP_MESSAGES = 500
DISPATCH_TIMEOUT = 900.0
MAX_REPLY_TIMEOUT_S = 3600.0  # 60 min generous outer safety cap for active multi-step turns
DEFAULT_T3_POLL_WAIT_MS = 2000
DEFAULT_ACTIVITY_POLL_INTERVAL_S = 0.25
DEFAULT_EXTERNAL_ACTIVITY_POLL_INTERVAL_S = 0.40
DEFAULT_EXTERNAL_IDLE_PROBE_INTERVAL_S = 1.50
T3_EVENTS_PROTOCOL_VERSION = T3_PROTOCOL_VERSION
DEFAULT_CONTINUATION_GRACE_S = 0.0
_MAX_CONTINUATION_RUNS = 10
_DELIVERED_MSG_ID_LIMIT = 500
_DELIVERED_RUN_ID_LIMIT = 200
PROGRESS_MIN_INTERVAL = 0.15
DELTA_MIN_INTERVAL = 0.04
SSE_EVENT_RING_SIZE = 128
PREWARM_COOLDOWN_S = 30.0
COMPACT_FULL_STEPS_TAIL = 10
MAX_PROGRESS_STEPS = 40
MAX_PROGRESS_STEP_LEN = 110
MAX_REASONING_TEXT_LEN = 12000
MAX_HTML_RENDER_BYTES = 512 * 1024
MAX_HTML_RENDERS_PER_MSG = 8
MAX_STEP_COMMAND_LEN = 500
MAX_STEP_OUTPUT_LEN = 1200
_ANSI_ESCAPE_RE = re.compile(r"\x1b\[[0-9;?]*[a-zA-Z]")
DEFAULT_CLAUDE_MODEL = "claude-opus-5-5"
VALID_CLAUDE_EFFORTS = frozenset(("low", "medium", "high", "xhigh", "max", "ultrathink"))
DEFAULT_KIRO_MODEL = "default"
DEFAULT_KIRO_MODE = "vibe"
VALID_KIRO_EFFORTS = frozenset(("none", "low", "medium", "high", "xhigh", "max"))
VALID_KIRO_MODES = frozenset(
    ("vibe", "spec", "quick-spec", "bug-fix", "plan", "autonomous", "semantic_reviewer")
)
KIRO_EFFORT_UNSUPPORTED_MODELS = frozenset(
    ("default", "auto", "amazon-ergo", "claude-haiku-5.5", "claude-haiku-4.5")
)
DEFAULT_CODEX_MODEL = "gpt-6.3-astra"
VALID_CODEX_EFFORTS = frozenset(("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent"))
VALID_CODEX_SERVICE_TIERS = frozenset(("default", "priority", "fast", "flex"))
CLAUDE_T3_BOOTSTRAP = (
    "[System context: You are Ayush's PC Agent (workspace ~/agent). "
    "Read ~/agent/CLAUDE.md and ~/agent/NOTES.md for your rules and notes. "
    "Keep replies concise and clean Markdown. Your final reply is automatically "
    "routed to PC Control Chat.]"
)
KIRO_T3_BOOTSTRAP = CLAUDE_T3_BOOTSTRAP
CODEX_T3_BOOTSTRAP = CLAUDE_T3_BOOTSTRAP

_T3_TERMINAL_STATUSES = {"completed", "failed", "cancelled", "interrupted", "rolled_back"}
_T3_IN_PROGRESS_STATUSES = {"in_progress", "running", "pending", "queued", "starting", "preparing"}
_ATT_ID_RE = re.compile(r"^[0-9a-f]{16}$")
_MIME_RE = re.compile(r"^[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+_-]*$", re.IGNORECASE)
_IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".webp", ".gif"}
_UNSAFE_SERVE_MIMES = {
    "text/html",
    "application/xhtml+xml",
    "image/svg+xml",
    "application/javascript",
    "text/javascript",
    "application/x-javascript",
}
_SEND_FILE_LINE_RE = re.compile(r"^[ \t]*SEND_FILE:[ \t]*(.+?)[ \t]*$")
_STREAM_SEND_FILE_LINE_RE = re.compile(r"^[ \t]*SEND_FILE:(?:[ \t].*)?$")
_MD_FENCE_OPEN_RE = re.compile(r"^[ \t]{0,3}(`{3,}|~{3,})")
_SERVER_ROUTE_PREFIXES = ("/pc/api/", "/api/", "/rec/")
_SNIFFED_MIME_EXTS = {
    "image/png": ".png",
    "image/jpeg": ".jpg",
    "image/gif": ".gif",
    "image/webp": ".webp",
}


def _sniff_image_mime(data: bytes) -> str:
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    return ""


def _parse_local_file_path(raw: str) -> str | None:
    """Return an absolute POSIX filesystem path from `/abs/path` or `file:///abs/path`, else None."""
    if not isinstance(raw, str):
        return None
    s = raw.strip()
    if len(s) >= 2 and s[0] == "<" and s[-1] == ">":
        s = s[1:-1].strip()
    if not s or "\x00" in s or "\n" in s or "\r" in s:
        return None
    if s.lower().startswith("file://"):
        parsed = urllib.parse.urlparse(s)
        if parsed.netloc not in ("", "localhost"):
            return None
        path = urllib.parse.unquote(parsed.path)
        if not path.startswith("/") or path.startswith("//") or "\x00" in path:
            return None
        return path
    if not s.startswith("/") or s.startswith("//"):
        return None
    if s == "/pc/api" or s.startswith(_SERVER_ROUTE_PREFIXES):
        return None
    return s


def _parse_md_image_span(line: str, bang_idx: int) -> tuple[str, str, str, int] | None:
    """Parse `![alt](dest[ title])` starting at `bang_idx`.

    Returns `(alt_raw, dest_raw, tail_inside_paren, end_idx)` or None.
    """
    n = len(line)
    if bang_idx + 1 >= n or line[bang_idx] != "!" or line[bang_idx + 1] != "[":
        return None
    i = bang_idx + 2
    depth = 0
    while i < n:
        ch = line[i]
        if ch == "\\" and i + 1 < n:
            i += 2
            continue
        if ch == "[":
            depth += 1
        elif ch == "]":
            if depth == 0:
                break
            depth -= 1
        i += 1
    if i + 1 >= n or line[i] != "]" or line[i + 1] != "(":
        return None
    alt_raw = line[bang_idx + 2 : i]
    j = i + 2
    while j < n and line[j] in (" ", "\t"):
        j += 1
    if j >= n:
        return None
    if line[j] == "<":
        dest_start = j
        j += 1
        while j < n and line[j] != ">":
            j += 2 if (line[j] == "\\" and j + 1 < n) else 1
        if j >= n or line[j] != ">":
            return None
        j += 1
        dest_raw = line[dest_start:j]
    else:
        dest_start = j
        pdepth = 0
        while j < n:
            ch = line[j]
            if ch == "\\" and j + 1 < n:
                j += 2
                continue
            if ch == "(":
                pdepth += 1
            elif ch == ")":
                if pdepth == 0:
                    break
                pdepth -= 1
            elif ch in (" ", "\t"):
                break
            j += 1
        dest_raw = line[dest_start:j]
    if not dest_raw:
        return None
    tail_start = j
    while j < n and line[j] in (" ", "\t"):
        j += 1
    if j < n and line[j] in ('"', "'", "("):
        close_ch = ")" if line[j] == "(" else line[j]
        j += 1
        while j < n and line[j] != close_ch:
            j += 2 if (line[j] == "\\" and j + 1 < n) else 1
        if j >= n or line[j] != close_ch:
            return None
        j += 1
        while j < n and line[j] in (" ", "\t"):
            j += 1
    if j >= n or line[j] != ")":
        return None
    tail_inside_paren = line[tail_start:j]
    return alt_raw, dest_raw, tail_inside_paren, j + 1


def _rewrite_inline_local_images(
    line: str,
    register_file: Callable[[str], dict[str, Any] | None],
    inline_att_ids: set[str],
) -> str:
    """Rewrite local-path `![alt](/abs/path)` images on a single non-code line to `/pc/api/chat/file/<id>`."""
    if "![" not in line:
        return line
    out: list[str] = []
    n = len(line)
    i = 0
    while i < n:
        ch = line[i]
        if ch == "\\" and i + 1 < n:
            out.append(line[i : i + 2])
            i += 2
            continue
        if ch == "`":
            tick_end = i
            while tick_end < n and line[tick_end] == "`":
                tick_end += 1
            tick_len = tick_end - i
            k = tick_end
            close_end = -1
            while k < n:
                if line[k] == "`":
                    run_end = k
                    while run_end < n and line[run_end] == "`":
                        run_end += 1
                    if run_end - k == tick_len:
                        close_end = run_end
                        break
                    k = run_end
                else:
                    k += 1
            if close_end != -1:
                out.append(line[i:close_end])
                i = close_end
            else:
                out.append(line[i:tick_end])
                i = tick_end
            continue
        if ch == "!" and i + 1 < n and line[i + 1] == "[":
            parsed = _parse_md_image_span(line, i)
            if parsed is not None:
                alt_raw, dest_raw, tail_inside_paren, end_idx = parsed
                local_path = _parse_local_file_path(dest_raw)
                if local_path is not None:
                    info = register_file(local_path)
                    if info is not None and info.get("url"):
                        inline_att_ids.add(str(info["id"]))
                        out.append(f"![{alt_raw}]({info['url']}{tail_inside_paren})")
                        i = end_idx
                        continue
                out.append(line[i:end_idx])
                i = end_idx
                continue
        out.append(ch)
        i += 1
    return "".join(out)


def _process_assistant_media_text(
    text: str,
    register_file: Callable[[str], dict[str, Any] | None],
    *,
    streaming: bool = False,
) -> tuple[str, list[dict[str, Any]]]:
    """Rewrite local-path Markdown images to `/pc/api/chat/file/<id>` and convert `SEND_FILE:` lines.

    Respects fenced code blocks and inline code spans. Deduplicates files referenced by both
    inline Markdown images and `SEND_FILE:` lines so inline images are not duplicated in
    `attachments`.
    """
    if not text:
        return "", []
    lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    kept_lines: list[str] = []
    inline_att_ids: set[str] = set()
    send_file_infos: list[dict[str, Any]] = []
    stripped_send_file = False
    prev_stripped = False
    fence_char = ""
    fence_len = 0

    for line in lines:
        if fence_char:
            prev_stripped = False
            kept_lines.append(line)
            stripped = line.lstrip(" \t")
            if len(line) - len(stripped) <= 3 and stripped.startswith(fence_char * fence_len):
                rest = stripped.lstrip(fence_char)
                if not rest.strip():
                    fence_char = ""
                    fence_len = 0
            continue

        fm = _MD_FENCE_OPEN_RE.match(line)
        if fm:
            marker = fm.group(1)
            # Backtick info strings cannot contain backticks in CommonMark.
            after_marker = line[fm.end() :]
            if marker[0] != "`" or "`" not in after_marker:
                prev_stripped = False
                fence_char = marker[0]
                fence_len = len(marker)
                kept_lines.append(line)
                continue

        if streaming and _STREAM_SEND_FILE_LINE_RE.match(line):
            stripped_send_file = True
            prev_stripped = True
            continue

        sfm = _SEND_FILE_LINE_RE.match(line)
        if sfm:
            raw_target = sfm.group(1)
            local_path = _parse_local_file_path(raw_target)
            if local_path is not None:
                stripped_send_file = True
                prev_stripped = True
                if not streaming:
                    info = register_file(local_path)
                    if info is not None:
                        send_file_infos.append(info)
                continue

        if prev_stripped and not line.strip() and (not kept_lines or not kept_lines[-1].strip()):
            continue
        prev_stripped = False
        kept_lines.append(_rewrite_inline_local_images(line, register_file, inline_att_ids))

    if stripped_send_file or not streaming:
        while kept_lines and not kept_lines[-1].strip():
            kept_lines.pop()
        while kept_lines and not kept_lines[0].strip():
            kept_lines.pop(0)
    result_text = "\n".join(kept_lines)
    if not streaming:
        result_text = result_text.strip()

    attachments: list[dict[str, Any]] = []
    if not streaming:
        seen_att_ids = set(inline_att_ids)
        for info in send_file_infos:
            att_id = str(info.get("id") or "")
            if not att_id or att_id in seen_att_ids:
                continue
            seen_att_ids.add(att_id)
            attachments.append(info)

    return result_text, attachments


def _clip(text: Any, limit: int = 240) -> str:
    s = " ".join(str(text or "").split())
    return s if len(s) <= limit else s[: limit - 1] + "…"


def _sanitize_filename(raw: Any, mime_type: str = "") -> str:
    base = os.path.basename(str(raw or "").replace("\\", "/").strip())
    cleaned = re.sub(r"[^A-Za-z0-9._-]", "_", base)
    cleaned = re.sub(r"_+", "_", cleaned).lstrip("._")
    if not cleaned:
        ext = mimetypes.guess_extension(mime_type.split(";", 1)[0].strip().lower()) if mime_type else None
        cleaned = f"attachment{ext or ''}"
    if len(cleaned) > 120:
        stem, ext = os.path.splitext(cleaned)
        ext = ext[:16]
        cleaned = (stem[: 120 - len(ext)] or "attachment") + ext
    return cleaned


def _sanitize_mime(raw: Any, filename: str) -> str:
    cand = str(raw or "").split(";", 1)[0].strip().lower()
    if cand and _MIME_RE.match(cand):
        return cand
    video_mime = _chat_video.VIDEO_MIME_BY_EXT.get(os.path.splitext(filename)[1].lower())
    if video_mime:
        return video_mime
    guessed = mimetypes.guess_type(filename)[0]
    if guessed and _MIME_RE.match(guessed):
        return guessed.lower()
    return "application/octet-stream"


def _attachment_kind(mime_type: str, filename: str) -> str:
    mt = mime_type.lower()
    if mt.startswith("image/") and mt != "image/svg+xml":
        return "image"
    ext = os.path.splitext(filename)[1].lower()
    if ext in _IMAGE_EXTS:
        return "image"
    if mt.startswith("video/") or ext in _chat_video.VIDEO_EXTS:
        return "video"
    return "file"


def _safe_serve_mime(mime_type: str) -> str:
    mt = mime_type.split(";", 1)[0].strip().lower()
    if mt in _UNSAFE_SERVE_MIMES or not _MIME_RE.match(mt):
        return "application/octet-stream"
    return mt


def _append_attachment_paths(text: str, paths: list[str]) -> str:
    lines = [f"[attachment: {p}]" for p in paths if isinstance(p, str) and p.strip()]
    if not lines:
        return text
    block = "\n".join(lines)
    return f"{text}\n\n{block}" if text else block


def _attachment_summary(attachments: Any) -> str:
    if not isinstance(attachments, list) or not attachments:
        return ""
    valid = [a for a in attachments if isinstance(a, dict)]
    if not valid:
        return ""
    if len(valid) == 1:
        a = valid[0]
        if a.get("kind") == "image":
            return "[image]"
        if a.get("kind") == "video":
            return "[video]"
        name = str(a.get("name") or "").strip()
        return f"[file: {name}]" if name else "[file]"
    if all(a.get("kind") == "image" for a in valid):
        return f"[{len(valid)} images]"
    return f"[{len(valid)} attachments]"


def _job_attachment_summary(job_attachments: Any) -> str:
    if not isinstance(job_attachments, list) or not job_attachments:
        return ""
    valid = [j for j in job_attachments if isinstance(j, dict)]
    if not valid:
        return ""
    if len(valid) == 1:
        j = valid[0]
        comp = str(j.get("company") or "").strip()
        title = str(j.get("title") or "").strip()
        label = " — ".join(p for p in (comp, title) if p)
        return f"[job: {label}]" if label else "[job]"
    return f"[{len(valid)} jobs]"


_ATTACHED_JOB_BLOCK_RE = re.compile(r"<attached_job\b[^>]*>.*?</attached_job>\s*", re.IGNORECASE | re.DOTALL)
_REPLY_TO_BLOCK_RE = re.compile(r"<reply_to\b[^>]*>.*?</reply_to>\s*", re.IGNORECASE | re.DOTALL)
_JOB_PROFILE_RE = re.compile(r"^[a-z][a-z0-9_-]{0,31}$")


def _strip_attached_job_blocks(text: str) -> str:
    if not isinstance(text, str) or "<attached_job" not in text.lower():
        return text if isinstance(text, str) else ""
    return _ATTACHED_JOB_BLOCK_RE.sub("", text).strip()


def _prepend_job_context(job_blocks: list[str], user_text: str) -> str:
    blocks = [b for b in job_blocks if isinstance(b, str) and b.strip()]
    if not blocks:
        return user_text
    joined = "\n\n".join(blocks)
    return f"{joined}\n\n{user_text}" if user_text else joined


def _reply_snippet(target: dict[str, Any], limit: int = MAX_REPLY_SNIPPET_LEN) -> str:
    txt = _clip(target.get("text"), limit)
    if txt:
        return txt
    if target.get("status") == "error":
        err = _clip(target.get("error"), limit)
        if err:
            return err
    return _attachment_summary(target.get("attachments")) or _job_attachment_summary(target.get("job_attachments"))


def _reply_prompt_quote(target: dict[str, Any], limit: int = MAX_REPLY_PROMPT_LEN) -> str:
    raw = str(target.get("text") or "").strip()
    if raw:
        return raw if len(raw) <= limit else raw[: limit - 1] + "…"
    if target.get("status") == "error":
        err = _clip(target.get("error"), limit)
        if err:
            return err
    return _attachment_summary(target.get("attachments")) or _job_attachment_summary(target.get("job_attachments"))


def _build_reply_to(target: dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {
        "id": str(target["id"]),
        "role": str(target.get("role") or "user"),
        "text": _reply_snippet(target, MAX_REPLY_SNIPPET_LEN),
    }
    eng = target.get("engine")
    if isinstance(eng, str) and eng:
        out["engine"] = eng
    return out


def _prepend_reply_context(target: dict[str, Any], user_text: str) -> str:
    role = str(target.get("role") or "user").replace('"', "")
    tid = str(target.get("id") or "").replace('"', "")
    quoted = _reply_prompt_quote(target, MAX_REPLY_PROMPT_LEN)
    tag = f'<reply_to role="{role}" id="{tid}">{quoted}</reply_to>'
    return f"{tag}\n{user_text}" if user_text else tag


def _public_message(msg: dict[str, Any], *, strip_progress_steps: bool = False) -> dict[str, Any]:
    out = dict(msg)
    atts = out.get("attachments")
    if isinstance(atts, list):
        out["attachments"] = [
            {k: v for k, v in a.items() if k != "path"}
            for a in atts
            if isinstance(a, dict)
        ]
    job_atts = out.get("job_attachments")
    if isinstance(job_atts, list):
        out["job_attachments"] = [dict(j) for j in job_atts if isinstance(j, dict)]
    if strip_progress_steps:
        prog = out.get("progress")
        if isinstance(prog, dict) and "steps" in prog:
            out["progress"] = {k: v for k, v in prog.items() if k != "steps"}
    return out


# ---------------------------------------------------------------- chat-only auth

_CHAT_TOKEN_CACHE_LOCK = threading.Lock()
_CHAT_TOKEN_CACHE: dict[str, tuple[tuple[int, int], str | None]] = {}


def load_chat_token(token_file: str | None = None) -> str | None:
    """Read optional chat bearer token from ~/.config/pc-control/chat-token. Returns None if absent/empty."""
    path = token_file if token_file is not None else CHAT_TOKEN_FILE
    try:
        st = os.stat(path)
    except OSError:
        with _CHAT_TOKEN_CACHE_LOCK:
            _CHAT_TOKEN_CACHE.pop(path, None)
        return None
    sig = (st.st_mtime_ns, st.st_size)
    with _CHAT_TOKEN_CACHE_LOCK:
        cached = _CHAT_TOKEN_CACHE.get(path)
        if cached is not None and cached[0] == sig:
            return cached[1]
    try:
        with open(path, encoding="utf-8") as f:
            tok = f.read().strip() or None
    except OSError:
        return None
    with _CHAT_TOKEN_CACHE_LOCK:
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


def active_engine(engine_file: str | None = None) -> str:
    """Read active engine from ~/remote-pc/agent-engine ('claude' or 'gemini', default 'claude')."""
    path = engine_file if engine_file is not None else AGENT_ENGINE_FILE
    try:
        val = Path(path).read_text(encoding="utf-8").strip().lower()
        if val in VALID_ENGINES:
            return val
    except OSError:
        pass
    return "claude"


# ---------------------------------------------------------------- persistent JSONL store


class ChatHistoryStore:
    """Thread-safe persistent JSONL message log with atomic append, compaction, and crash recovery."""

    def __init__(
        self,
        path: str | None = None,
        *,
        max_lines: int = DEFAULT_MAX_LINES,
        max_bytes: int = DEFAULT_MAX_BYTES,
        keep_messages: int = DEFAULT_KEEP_MESSAGES,
    ) -> None:
        self.path = os.path.abspath(os.path.expanduser(path or CHAT_HISTORY_FILE))
        self.max_lines = max(10, int(max_lines))
        self.max_bytes = max(4096, int(max_bytes))
        self.keep_messages = max(10, int(keep_messages))
        self._lock = threading.Lock()
        self._messages: list[dict[str, Any]] = []
        self._by_id: dict[str, dict[str, Any]] = {}
        self._index_by_id: dict[str, int] = {}
        self._by_client_id: dict[str, str] = {}
        self._pending_ids: set[str] = set()
        self._max_ts: float = 0.0
        self._search_cache: dict[str, tuple[tuple[str, str], ...]] = {}
        self._line_count = 0
        self._file_size = 0
        self._parent_ensured = False
        self._load()

    def _rebuild_indexes_locked(self) -> None:
        by_id: dict[str, dict[str, Any]] = {}
        index_by_id: dict[str, int] = {}
        by_client_id: dict[str, str] = {}
        pending_ids: set[str] = set()
        max_ts = 0.0
        for idx, m in enumerate(self._messages):
            mid = m["id"]
            by_id[mid] = m
            index_by_id[mid] = idx
            cid = m.get("client_id")
            if isinstance(cid, str) and cid and m.get("role") == "user":
                by_client_id[cid] = mid
            if m.get("status") == "pending":
                pending_ids.add(mid)
            raw_ts = m.get("created_at")
            if isinstance(raw_ts, (int, float)):
                f_ts = float(raw_ts)
                if f_ts > max_ts:
                    max_ts = f_ts
        self._by_id = by_id
        self._index_by_id = index_by_id
        self._by_client_id = by_client_id
        self._pending_ids = pending_ids
        self._max_ts = max_ts
        self._search_cache.clear()

    def _recompute_max_ts_locked(self) -> None:
        max_ts = 0.0
        for m in self._messages:
            raw_ts = m.get("created_at")
            if isinstance(raw_ts, (int, float)):
                f_ts = float(raw_ts)
                if f_ts > max_ts:
                    max_ts = f_ts
        self._max_ts = max_ts

    def _load(self) -> None:
        if not os.path.exists(self.path):
            return
        ordered_ids: list[str] = []
        by_id: dict[str, dict[str, Any]] = {}
        line_count = 0
        try:
            with open(self.path, encoding="utf-8", errors="replace") as f:
                for raw in f:
                    line = raw.strip()
                    if not line:
                        continue
                    line_count += 1
                    try:
                        rec = json.loads(line)
                    except ValueError:
                        continue
                    if not isinstance(rec, dict):
                        continue
                    mid = rec.get("id")
                    if not isinstance(mid, str) or not mid:
                        continue
                    if rec.get("_deleted"):
                        if mid in by_id:
                            del by_id[mid]
                            ordered_ids = [oid for oid in ordered_ids if oid != mid]
                        continue
                    repositioned = bool(rec.pop("_repositioned", False))
                    if mid not in by_id:
                        ordered_ids.append(mid)
                        by_id[mid] = rec
                    else:
                        merged = dict(by_id[mid])
                        merged.update(rec)
                        by_id[mid] = merged
                        if repositioned:
                            ordered_ids = [oid for oid in ordered_ids if oid != mid]
                            ordered_ids.append(mid)
        except OSError:
            return

        self._messages = [by_id[mid] for mid in ordered_ids]
        self._line_count = line_count
        try:
            self._file_size = os.path.getsize(self.path)
        except OSError:
            self._file_size = 0
        self._parent_ensured = True

        # Recover any leftover pending assistant messages or queued user messages from an earlier crash/restart.
        recovered: list[dict[str, Any]] = []
        for m in self._messages:
            if m.get("role") == "assistant" and m.get("status") == "pending":
                m["status"] = "error"
                m["error"] = "Interrupted by server restart"
                recovered.append(dict(m))
            elif m.get("role") == "user" and m.get("queued"):
                m["queued"] = False
                recovered.append(dict(m))
        self._rebuild_indexes_locked()
        if recovered:
            for rec in recovered:
                self._append_raw_locked(rec)

    def _append_raw_locked(self, record: dict[str, Any]) -> None:
        if not self._parent_ensured:
            parent = os.path.dirname(self.path)
            if parent:
                os.makedirs(parent, mode=0o700, exist_ok=True)
            self._parent_ensured = True
        line = (json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
        fd = os.open(self.path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
        try:
            os.write(fd, line)
        finally:
            os.close(fd)
        self._line_count += 1
        self._file_size += len(line)
        self._maybe_compact_locked()

    def _maybe_compact_locked(self) -> None:
        if self._line_count <= self.max_lines and self._file_size <= self.max_bytes:
            return
        try:
            size = os.path.getsize(self.path)
        except OSError:
            size = self._file_size
        self._file_size = size
        if self._line_count <= self.max_lines and size <= self.max_bytes:
            return
        kept = self._messages[-self.keep_messages :]
        self._messages = kept
        self._rebuild_indexes_locked()
        tmp = f"{self.path}.{os.getpid()}.{threading.get_ident()}.tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        written_bytes = 0
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                for m in kept:
                    s = json.dumps(m, ensure_ascii=False, separators=(",", ":")) + "\n"
                    f.write(s)
                    written_bytes += len(s.encode("utf-8"))
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, self.path)
        except Exception:
            try:
                os.remove(tmp)
            except OSError:
                pass
            raise
        self._line_count = len(kept)
        self._file_size = written_bytes

    def append_memory(self, message: dict[str, Any]) -> dict[str, Any]:
        """Append message to in-memory state immediately without blocking on disk I/O."""
        rec = dict(message)
        with self._lock:
            mid = rec["id"]
            self._index_by_id[mid] = len(self._messages)
            self._messages.append(rec)
            self._by_id[mid] = rec
            cid = rec.get("client_id")
            if isinstance(cid, str) and cid and rec.get("role") == "user":
                self._by_client_id[cid] = mid
            if rec.get("status") == "pending":
                self._pending_ids.add(mid)
            raw_ts = rec.get("created_at")
            if isinstance(raw_ts, (int, float)) and float(raw_ts) > self._max_ts:
                self._max_ts = float(raw_ts)
            self._search_cache.pop(mid, None)
            return dict(rec)

    def persist_record(self, record: dict[str, Any]) -> None:
        """Persist a previously appended record to JSONL on disk."""
        with self._lock:
            self._append_raw_locked(dict(record))

    def append(self, message: dict[str, Any]) -> dict[str, Any]:
        rec = dict(message)
        with self._lock:
            mid = rec["id"]
            self._index_by_id[mid] = len(self._messages)
            self._messages.append(rec)
            self._by_id[mid] = rec
            cid = rec.get("client_id")
            if isinstance(cid, str) and cid and rec.get("role") == "user":
                self._by_client_id[cid] = mid
            if rec.get("status") == "pending":
                self._pending_ids.add(mid)
            raw_ts = rec.get("created_at")
            if isinstance(raw_ts, (int, float)) and float(raw_ts) > self._max_ts:
                self._max_ts = float(raw_ts)
            self._search_cache.pop(mid, None)
            self._append_raw_locked(rec)
            return dict(rec)

    def update(self, msg_id: str, **fields: Any) -> dict[str, Any] | None:
        with self._lock:
            existing = self._by_id.get(msg_id)
            if existing is None:
                return None
            prev_ts = existing.get("created_at")
            existing.update(fields)
            if existing.get("status") == "pending":
                self._pending_ids.add(msg_id)
            else:
                self._pending_ids.discard(msg_id)
            if "created_at" in fields:
                new_ts = existing.get("created_at")
                if isinstance(new_ts, (int, float)) and float(new_ts) >= self._max_ts:
                    self._max_ts = float(new_ts)
                elif isinstance(prev_ts, (int, float)) and float(prev_ts) >= self._max_ts:
                    self._recompute_max_ts_locked()
            self._search_cache.pop(msg_id, None)
            snap = dict(existing)
            self._append_raw_locked(snap)
            return snap

    def latest_timestamp(self) -> float:
        with self._lock:
            return self._max_ts

    def reposition_to_end(
        self,
        msg_id: str,
        *,
        created_at: float | None = None,
        **fields: Any,
    ) -> dict[str, Any] | None:
        """Update fields and move an existing message to the end of the timeline with a monotonic timestamp."""
        if not msg_id:
            return None
        with self._lock:
            idx = self._index_by_id.get(msg_id)
            if idx is None or idx >= len(self._messages) or self._messages[idx].get("id") != msg_id:
                idx = next((i for i, m in enumerate(self._messages) if m.get("id") == msg_id), None)
            if idx is None:
                return None
            existing = self._messages.pop(idx)
            raw_cur_ts = existing.get("created_at")
            cur_ts = float(raw_cur_ts) if isinstance(raw_cur_ts, (int, float)) else 0.0
            if not self._messages:
                last_ts = 0.0
            elif cur_ts < self._max_ts:
                last_ts = self._max_ts
            else:
                self._recompute_max_ts_locked()
                last_ts = self._max_ts
            base_ts = float(created_at) if created_at is not None else cur_ts
            new_ts = max(base_ts, last_ts + 0.001) if self._messages else base_ts
            existing.update(fields)
            existing["created_at"] = new_ts
            self._messages.append(existing)
            for i in range(idx, len(self._messages)):
                self._index_by_id[self._messages[i]["id"]] = i
            if existing.get("status") == "pending":
                self._pending_ids.add(msg_id)
            else:
                self._pending_ids.discard(msg_id)
            if new_ts > self._max_ts or not self._messages:
                self._max_ts = new_ts
            else:
                self._max_ts = max(last_ts, new_ts)
            self._search_cache.pop(msg_id, None)
            snap = dict(existing)
            disk_rec = dict(snap)
            disk_rec["_repositioned"] = True
            self._append_raw_locked(disk_rec)
            return snap

    def get_by_id(self, msg_id: str) -> dict[str, Any] | None:
        if not msg_id:
            return None
        with self._lock:
            found = self._by_id.get(msg_id)
            return dict(found) if found is not None else None

    def find_by_client_id(self, client_id: str) -> tuple[dict[str, Any], dict[str, Any] | None] | None:
        if not client_id:
            return None
        with self._lock:
            uid = self._by_client_id.get(client_id)
            if not uid:
                return None
            user_msg = self._by_id.get(uid)
            if not user_msg:
                return None
            asst_msg = None
            for m in reversed(self._messages):
                if m.get("role") == "assistant" and m.get("reply_to") == uid:
                    asst_msg = dict(m)
                    break
            return dict(user_msg), asst_msg

    def get_messages(
        self,
        *,
        before: str | None = None,
        limit: int = DEFAULT_LIMIT,
        include_id: str | None = None,
    ) -> tuple[list[dict[str, Any]], bool]:
        lim = max(1, min(MAX_LIMIT, int(limit)))
        with self._lock:
            n_total = len(self._messages)
            if before:
                idx = self._index_by_id.get(before)
                if idx is None:
                    return [], False
                win_len = idx
            else:
                win_len = n_total
            if include_id:
                target_idx = self._index_by_id.get(include_id)
                if target_idx is not None and target_idx < win_len:
                    start = max(0, min(win_len - lim, target_idx - 10))
                    chunk = self._messages[start:win_len]
                    return [dict(m) for m in chunk], start > 0
            has_more = win_len > lim
            start = max(0, win_len - lim)
            chunk = self._messages[start:win_len]
            return [dict(m) for m in chunk], has_more

    def get_messages_after(
        self,
        after_id: str,
        *,
        limit: int = DEFAULT_LIMIT,
    ) -> tuple[list[dict[str, Any]], bool, bool]:
        """Return (messages, has_more, after_found) for delta sync after `after_id`."""
        lim = max(1, min(MAX_LIMIT, int(limit)))
        with self._lock:
            idx = self._index_by_id.get(after_id)
            if idx is None:
                has_more = len(self._messages) > lim
                return [dict(m) for m in self._messages[-lim:]], has_more, False
            tail_start = idx + 1
            tail_len = len(self._messages) - tail_start
            if tail_len == 0:
                return [], idx > 0, True
            if tail_len > lim:
                return [dict(m) for m in self._messages[-lim:]], True, True
            return [dict(m) for m in self._messages[tail_start:]], idx > 0, True

    def search(
        self,
        query: str,
        *,
        limit: int = 50,
    ) -> tuple[list[dict[str, Any]], int]:
        """Case-insensitive substring search over persisted non-system messages (chronological order)."""
        q = (query or "").strip()
        if not q:
            return [], 0
        q_low = q.lower()
        q_len = len(q)
        lim = max(1, min(MAX_LIMIT, int(limit)))
        all_matches: list[dict[str, Any]] = []
        with self._lock:
            entries: list[tuple[str, str, str, float, tuple[tuple[str, str], ...]]] = []
            cache = self._search_cache
            for m in self._messages:
                role = m.get("role")
                if role == "system" or m.get("status") == "pending":
                    continue
                mid = str(m["id"])
                cached_h = cache.get(mid)
                if cached_h is None:
                    h_list: list[tuple[str, str]] = []
                    text = m.get("text")
                    if text:
                        ts = str(text)
                        h_list.append((ts, ts.lower()))
                    err = m.get("error")
                    if err:
                        es = str(err)
                        h_list.append((es, es.lower()))
                    atts = m.get("attachments")
                    if atts:
                        att_names = [
                            str(a["name"])
                            for a in atts
                            if isinstance(a, dict) and a.get("name")
                        ]
                        if att_names:
                            joined_att = " ".join(att_names)
                            h_list.append((joined_att, joined_att.lower()))
                    job_atts = m.get("job_attachments")
                    if job_atts:
                        job_parts: list[str] = []
                        for j in job_atts:
                            if not isinstance(j, dict):
                                continue
                            for jk in ("company", "title", "location"):
                                jv = str(j.get(jk) or "").strip()
                                if jv:
                                    job_parts.append(jv)
                        if job_parts:
                            joined_jobs = " ".join(job_parts)
                            h_list.append((joined_jobs, joined_jobs.lower()))
                    cached_h = tuple(h_list)
                    cache[mid] = cached_h
                if cached_h:
                    entries.append(
                        (
                            mid,
                            str(role or "assistant"),
                            str(m.get("engine") or "claude"),
                            float(m.get("created_at") or 0.0),
                            cached_h,
                        )
                    )
        for mid, role, eng, created_at, haystacks in entries:
            combined_count = 0
            snippet = ""
            for h, h_low in haystacks:
                if q_low not in h_low:
                    continue
                c = h_low.count(q_low)
                if c > 0:
                    combined_count += c
                    if not snippet:
                        pos = h_low.find(q_low)
                        start = max(0, pos - 48)
                        end = min(len(h), pos + q_len + 72)
                        raw_snip = " ".join(h[start:end].split())
                        if start > 0:
                            raw_snip = "…" + raw_snip
                        if end < len(h):
                            raw_snip = raw_snip + "…"
                        snippet = raw_snip
            if combined_count > 0:
                all_matches.append(
                    {
                        "id": mid,
                        "role": role,
                        "engine": eng,
                        "created_at": created_at,
                        "snippet": snippet,
                        "match_count": combined_count,
                    }
                )
        total = len(all_matches)
        return all_matches[-lim:], total

    def has_pending(self) -> bool:
        with self._lock:
            return bool(self._pending_ids)

    def remove_pending_assistant_for(self, user_id: str) -> str | None:
        """Remove a paired pending assistant placeholder for a steered user message, if any."""
        if not user_id:
            return None
        with self._lock:
            if not self._pending_ids:
                return None
            idx = next(
                (
                    i
                    for i in range(len(self._messages) - 1, -1, -1)
                    if self._messages[i].get("role") == "assistant"
                    and self._messages[i].get("status") == "pending"
                    and self._messages[i].get("reply_to") == user_id
                ),
                None,
            )
            if idx is None:
                return None
            removed = self._messages.pop(idx)
            aid = str(removed["id"])
            self._by_id.pop(aid, None)
            self._index_by_id.pop(aid, None)
            self._pending_ids.discard(aid)
            self._search_cache.pop(aid, None)
            for i in range(idx, len(self._messages)):
                self._index_by_id[self._messages[i]["id"]] = i
            raw_ts = removed.get("created_at")
            if isinstance(raw_ts, (int, float)) and float(raw_ts) >= self._max_ts:
                self._recompute_max_ts_locked()
            self._append_raw_locked({"id": aid, "_deleted": True})
            return aid

    def delete_message(self, msg_id: str) -> dict[str, Any] | None:
        """Delete a message by id from memory and persist a tombstone record."""
        if not msg_id:
            return None
        with self._lock:
            idx = self._index_by_id.get(msg_id)
            if idx is None or idx >= len(self._messages) or self._messages[idx].get("id") != msg_id:
                idx = next((i for i, m in enumerate(self._messages) if m.get("id") == msg_id), None)
            if idx is None:
                return None
            removed = self._messages.pop(idx)
            self._by_id.pop(msg_id, None)
            self._index_by_id.pop(msg_id, None)
            self._pending_ids.discard(msg_id)
            self._search_cache.pop(msg_id, None)
            for i in range(idx, len(self._messages)):
                self._index_by_id[self._messages[i]["id"]] = i
            cid = removed.get("client_id")
            if isinstance(cid, str) and cid and self._by_client_id.get(cid) == msg_id:
                self._by_client_id.pop(cid, None)
            raw_ts = removed.get("created_at")
            if isinstance(raw_ts, (int, float)) and float(raw_ts) >= self._max_ts:
                self._recompute_max_ts_locked()
            self._append_raw_locked({"id": msg_id, "_deleted": True})
            return dict(removed)


# ---------------------------------------------------------------- T3 delivery dedup & run coordination


def _t3_item_message_id(item: dict[str, Any]) -> str | None:
    """Return the stable T3 message identifier for an assistant_message item."""
    for key in ("messageId", "itemId"):
        val = item.get(key)
        if isinstance(val, str) and val.strip():
            return val.strip()
    pos = item.get("position")
    run_id = item.get("runId")
    if isinstance(pos, int):
        return f"pos:{run_id or ''}:{pos}"
    return None


def _t3_item_all_message_ids(item: dict[str, Any]) -> list[str]:
    """Return all stable T3 identifiers (messageId & itemId, or pos fallback) for dedup."""
    out: list[str] = []
    for key in ("messageId", "itemId"):
        val = item.get(key)
        if isinstance(val, str) and val.strip():
            s = val.strip()
            if s not in out:
                out.append(s)
    if not out:
        pos = item.get("position")
        run_id = item.get("runId")
        if isinstance(pos, int):
            out.append(f"pos:{run_id or ''}:{pos}")
    return out


def _is_t3_assistant_message_finalized(
    item: dict[str, Any],
    *,
    has_subsequent_item: bool = False,
) -> bool:
    """Return True when a T3 `assistant_message` item is finalized and safe to commit as its own bubble."""
    if not isinstance(item, dict):
        return False
    status = str(item.get("status") or "").strip().lower()
    streaming = item.get("streaming")
    if status in ("completed", "done") and streaming is not True:
        return True
    if has_subsequent_item:
        return True
    if streaming is True or status in _T3_IN_PROGRESS_STATUSES:
        return False
    if streaming is False:
        return True
    return False


def _bounded_append_unique(items: list[str], seen: set[str], value: str, limit: int) -> bool:
    if not value or value in seen:
        return False
    items.append(value)
    seen.add(value)
    while len(items) > limit:
        dropped = items.pop(0)
        seen.discard(dropped)
    return True


class T3DeliveryStateStore:
    """Thread-safe persistent dedup state for delivered T3 messageIds, runIds, and positions."""

    def __init__(
        self,
        path: str | None = None,
        *,
        max_message_ids: int = _DELIVERED_MSG_ID_LIMIT,
        max_run_ids: int = _DELIVERED_RUN_ID_LIMIT,
        cursor_save_interval_s: float = 2.0,
    ) -> None:
        self.path = os.path.abspath(os.path.expanduser(path or CHAT_DELIVERY_STATE_FILE))
        self.max_message_ids = max(16, int(max_message_ids))
        self.max_run_ids = max(16, int(max_run_ids))
        self._cursor_save_interval_s = max(0.0, float(cursor_save_interval_s))
        self._lock = threading.Lock()
        self._threads: dict[str, dict[str, Any]] = {}
        self._external_watches: dict[str, dict[str, Any]] = {}
        self._stream_cursor: str | None = None
        self._stream_thread_ids: list[str] = []
        self._cursor_dirty = False
        self._last_cursor_save_mono = 0.0
        self._parent_ensured = False
        self._load()

    def _empty_entry(self) -> dict[str, Any]:
        return {
            "last_position": None,
            "delivered_message_ids": [],
            "_msg_set": set(),
            "delivered_run_ids": [],
            "_run_set": set(),
            "submitted_runs": {},
        }

    def _entry_locked(self, thread_id: str) -> dict[str, Any]:
        entry = self._threads.get(thread_id)
        if entry is None:
            entry = self._empty_entry()
            self._threads[thread_id] = entry
        return entry

    def _load(self) -> None:
        if not os.path.exists(self.path):
            return
        try:
            raw = json.loads(Path(self.path).read_text(encoding="utf-8"))
        except Exception:
            return
        if not isinstance(raw, dict):
            return
        cur = raw.get("stream_cursor")
        if isinstance(cur, str) and cur.strip():
            self._stream_cursor = cur.strip()
        raw_tids = raw.get("stream_thread_ids")
        if isinstance(raw_tids, list):
            self._stream_thread_ids = sorted(
                str(t).strip() for t in raw_tids if isinstance(t, str) and t.strip()
            )
        raw_ext = raw.get("external_watches")
        if isinstance(raw_ext, dict):
            for tid, meta in raw_ext.items():
                if isinstance(tid, str) and tid.strip() and isinstance(meta, dict):
                    self._external_watches[tid.strip()] = dict(meta)
        threads = raw.get("threads")
        if not isinstance(threads, dict):
            return
        for tid, info in threads.items():
            if not isinstance(tid, str) or not tid.strip() or not isinstance(info, dict):
                continue
            entry = self._empty_entry()
            lp = info.get("last_position")
            if isinstance(lp, int) and not isinstance(lp, bool):
                entry["last_position"] = lp
            for mid in info.get("delivered_message_ids") or []:
                if isinstance(mid, str) and mid.strip():
                    _bounded_append_unique(
                        entry["delivered_message_ids"],
                        entry["_msg_set"],
                        mid.strip(),
                        self.max_message_ids,
                    )
            for rid in info.get("delivered_run_ids") or []:
                if isinstance(rid, str) and rid.strip():
                    _bounded_append_unique(
                        entry["delivered_run_ids"],
                        entry["_run_set"],
                        rid.strip(),
                        self.max_run_ids,
                    )
            raw_sub = info.get("submitted_runs")
            if isinstance(raw_sub, dict):
                for rid, uid in raw_sub.items():
                    if isinstance(rid, str) and rid.strip():
                        rid_s = rid.strip()
                        if rid_s not in entry["_run_set"]:
                            entry["submitted_runs"][rid_s] = (
                                uid.strip() if isinstance(uid, str) and uid.strip() else ""
                            )
                while len(entry["submitted_runs"]) > self.max_run_ids:
                    oldest = next(iter(entry["submitted_runs"]))
                    entry["submitted_runs"].pop(oldest, None)
            self._threads[tid.strip()] = entry

    def _save_locked(self) -> None:
        if not self._parent_ensured:
            parent = os.path.dirname(self.path)
            if parent:
                os.makedirs(parent, mode=0o700, exist_ok=True)
            self._parent_ensured = True
        payload = {
            "stream_cursor": self._stream_cursor,
            "stream_thread_ids": list(self._stream_thread_ids),
            "external_watches": {tid: dict(meta) for tid, meta in self._external_watches.items()},
            "threads": {
                tid: {
                    "last_position": entry["last_position"],
                    "delivered_message_ids": list(entry["delivered_message_ids"]),
                    "delivered_run_ids": list(entry["delivered_run_ids"]),
                    "submitted_runs": dict(entry["submitted_runs"]),
                }
                for tid, entry in self._threads.items()
            },
        }
        raw = (json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
        tmp = f"{self.path}.{os.getpid()}.{threading.get_ident()}.tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            try:
                view = memoryview(raw)
                written = 0
                total = len(raw)
                while written < total:
                    written += os.write(fd, view[written:])
            finally:
                os.close(fd)
            os.replace(tmp, self.path)
        except Exception:
            try:
                os.remove(tmp)
            except OSError:
                pass
            raise
        self._cursor_dirty = False
        self._last_cursor_save_mono = time.monotonic()

    def get_external_watches(self) -> dict[str, dict[str, Any]]:
        with self._lock:
            return {tid: dict(meta) for tid, meta in self._external_watches.items()}

    def set_external_watch(self, thread_id: str, meta: dict[str, Any]) -> None:
        tid = (thread_id or "").strip()
        if not tid or not isinstance(meta, dict):
            return
        with self._lock:
            self._external_watches[tid] = dict(meta)
            try:
                self._save_locked()
            except OSError:
                pass

    def pop_external_watch(self, thread_id: str) -> dict[str, Any] | None:
        tid = (thread_id or "").strip()
        if not tid:
            return None
        with self._lock:
            meta = self._external_watches.pop(tid, None)
            if meta is not None:
                try:
                    self._save_locked()
                except OSError:
                    pass
            return dict(meta) if meta is not None else None

    def has_message(self, thread_id: str, message_id: str) -> bool:
        if not thread_id or not message_id:
            return False
        with self._lock:
            entry = self._threads.get(thread_id)
            return bool(entry and message_id in entry["_msg_set"])

    def has_any_message(self, thread_id: str, message_ids: Iterable[str]) -> bool:
        if not thread_id:
            return False
        cleaned = [m.strip() for m in message_ids if isinstance(m, str) and m.strip()]
        if not cleaned:
            return False
        with self._lock:
            entry = self._threads.get(thread_id)
            if not entry:
                return False
            msg_set = entry["_msg_set"]
            return any(m in msg_set for m in cleaned)

    def claim_message(
        self,
        thread_id: str,
        message_ids: Iterable[str],
        *,
        max_position: int | None = None,
    ) -> bool:
        """Atomically check and persist delivery of a single finalized T3 message (without closing its run).

        Returns True if newly claimed (caller should deliver), False if any ID was already delivered.
        """
        if not thread_id:
            return False
        cleaned: list[str] = []
        for mid in message_ids:
            if isinstance(mid, str) and mid.strip():
                s = mid.strip()
                if s not in cleaned:
                    cleaned.append(s)
        if not cleaned:
            return False
        with self._lock:
            entry = self._entry_locked(thread_id)
            msg_set = entry["_msg_set"]
            if any(m in msg_set for m in cleaned):
                return False
            for m in cleaned:
                _bounded_append_unique(
                    entry["delivered_message_ids"],
                    msg_set,
                    m,
                    self.max_message_ids,
                )
            if isinstance(max_position, int):
                prev = entry["last_position"]
                if prev is None or max_position > prev:
                    entry["last_position"] = max_position
            try:
                self._save_locked()
            except OSError:
                pass
            return True

    def has_run(self, thread_id: str, run_id: str) -> bool:
        if not thread_id or not run_id:
            return False
        with self._lock:
            entry = self._threads.get(thread_id)
            return bool(entry and run_id in entry["_run_set"])

    def last_position(self, thread_id: str) -> int | None:
        if not thread_id:
            return None
        with self._lock:
            entry = self._threads.get(thread_id)
            if not entry:
                return None
            lp = entry["last_position"]
            return int(lp) if isinstance(lp, int) else None

    def claim_unsolicited(
        self,
        thread_id: str,
        *,
        run_id: str | None = None,
        message_id: str | None = None,
        all_message_ids: Iterable[str] = (),
        max_position: int | None = None,
    ) -> bool:
        """Atomically check and persist delivery for an unsolicited T3 message.

        Returns True if newly claimed (caller should deliver), False if already delivered.
        """
        if not thread_id:
            return False
        with self._lock:
            entry = self._entry_locked(thread_id)
            mid_clean = message_id.strip() if isinstance(message_id, str) and message_id.strip() else None
            rid_clean = run_id.strip() if isinstance(run_id, str) and run_id.strip() else None
            if mid_clean is not None:
                if mid_clean in entry["_msg_set"]:
                    return False
            elif rid_clean is not None and rid_clean in entry["_run_set"]:
                return False

            if mid_clean is not None:
                _bounded_append_unique(
                    entry["delivered_message_ids"],
                    entry["_msg_set"],
                    mid_clean,
                    self.max_message_ids,
                )
            for extra in all_message_ids:
                if isinstance(extra, str) and extra.strip():
                    _bounded_append_unique(
                        entry["delivered_message_ids"],
                        entry["_msg_set"],
                        extra.strip(),
                        self.max_message_ids,
                    )
            if rid_clean is not None:
                _bounded_append_unique(
                    entry["delivered_run_ids"],
                    entry["_run_set"],
                    rid_clean,
                    self.max_run_ids,
                )
                entry["submitted_runs"].pop(rid_clean, None)
            if isinstance(max_position, int):
                prev = entry["last_position"]
                if prev is None or max_position > prev:
                    entry["last_position"] = max_position
            try:
                self._save_locked()
            except OSError:
                pass
            return True

    def record_submitted(
        self,
        thread_id: str,
        run_id: str,
        *,
        user_id: str | None = None,
    ) -> None:
        """Persist that pc-api originated `run_id` on `thread_id` (optionally paired with `user_id`)."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        uid = (user_id or "").strip()
        if not tid or not rid:
            return
        with self._lock:
            entry = self._entry_locked(tid)
            if rid in entry["_run_set"]:
                return
            existing = entry["submitted_runs"].get(rid)
            if rid in entry["submitted_runs"] and (existing == uid or (not uid and existing)):
                return
            entry["submitted_runs"][rid] = uid
            while len(entry["submitted_runs"]) > self.max_run_ids:
                oldest = next(iter(entry["submitted_runs"]))
                entry["submitted_runs"].pop(oldest, None)
            try:
                self._save_locked()
            except OSError:
                pass

    def clear_submitted(self, thread_id: str, run_id: str) -> None:
        """Remove a run from pending submitted runs (e.g. after cancellation/interrupt/reassignment)."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return
        with self._lock:
            entry = self._threads.get(tid)
            if not entry or rid not in entry["submitted_runs"]:
                return
            entry["submitted_runs"].pop(rid, None)
            try:
                self._save_locked()
            except OSError:
                pass

    def get_submitted_user_id(self, thread_id: str, run_id: str) -> tuple[bool, str | None]:
        """Return (is_submitted_by_pcapi, user_id_or_none) for (thread_id, run_id)."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return False, None
        with self._lock:
            entry = self._threads.get(tid)
            if not entry or rid not in entry["submitted_runs"]:
                return False, None
            uid = entry["submitted_runs"].get(rid) or ""
            return True, (uid if uid else None)

    def is_submitted_for_other_user(
        self,
        thread_id: str,
        run_id: str,
        user_id: str | None,
    ) -> bool:
        """Return True if `run_id` was submitted by pc-api for a different user message."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        cur_uid = (user_id or "").strip()
        if not tid or not rid:
            return False
        with self._lock:
            entry = self._threads.get(tid)
            if not entry or rid not in entry["submitted_runs"]:
                return False
            stored_uid = entry["submitted_runs"].get(rid) or ""
            return bool(stored_uid and cur_uid and stored_uid != cur_uid)

    def list_pending_submitted_runs(self, thread_id: str) -> list[str]:
        """Return pc-api-submitted runIds on `thread_id` that have not been marked delivered yet."""
        tid = (thread_id or "").strip()
        if not tid:
            return []
        with self._lock:
            entry = self._threads.get(tid)
            if not entry:
                return []
            return [rid for rid in entry["submitted_runs"] if rid not in entry["_run_set"]]

    def record_consumed(
        self,
        thread_id: str,
        *,
        run_ids: Iterable[str] = (),
        message_ids: Iterable[str] = (),
        max_position: int | None = None,
    ) -> None:
        """Persist runs and messageIds already handled by pc-api (or intentionally skipped)."""
        if not thread_id:
            return
        with self._lock:
            entry = self._entry_locked(thread_id)
            changed = False
            for rid in run_ids:
                if isinstance(rid, str) and rid.strip():
                    rid_s = rid.strip()
                    if _bounded_append_unique(
                        entry["delivered_run_ids"],
                        entry["_run_set"],
                        rid_s,
                        self.max_run_ids,
                    ):
                        changed = True
                    if entry["submitted_runs"].pop(rid_s, None) is not None:
                        changed = True
            for mid in message_ids:
                if isinstance(mid, str) and mid.strip():
                    if _bounded_append_unique(
                        entry["delivered_message_ids"],
                        entry["_msg_set"],
                        mid.strip(),
                        self.max_message_ids,
                    ):
                        changed = True
            if isinstance(max_position, int):
                prev = entry["last_position"]
                if prev is None or max_position > prev:
                    entry["last_position"] = max_position
                    changed = True
            if changed:
                try:
                    self._save_locked()
                except OSError:
                    pass

    def claim_messages_and_consume(
        self,
        thread_id: str,
        message_id_groups: list[list[str]],
        *,
        run_ids: Iterable[str] = (),
        all_message_ids: Iterable[str] = (),
        max_position: int | None = None,
    ) -> list[int]:
        """Atomically claim multiple message-ID groups and record run consumption in a single disk save.

        Returns the list of indices into `message_id_groups` that were newly claimed.
        """
        if not thread_id:
            return []
        claimed_indices: list[int] = []
        with self._lock:
            entry = self._entry_locked(thread_id)
            msg_set = entry["_msg_set"]
            changed = False
            for idx, mids in enumerate(message_id_groups):
                cleaned: list[str] = []
                for mid in mids:
                    if isinstance(mid, str) and mid.strip():
                        s = mid.strip()
                        if s not in cleaned:
                            cleaned.append(s)
                if not cleaned:
                    claimed_indices.append(idx)
                    continue
                if any(m in msg_set for m in cleaned):
                    continue
                for m in cleaned:
                    if _bounded_append_unique(
                        entry["delivered_message_ids"],
                        msg_set,
                        m,
                        self.max_message_ids,
                    ):
                        changed = True
                claimed_indices.append(idx)
            for rid in run_ids:
                if isinstance(rid, str) and rid.strip():
                    rid_s = rid.strip()
                    if _bounded_append_unique(
                        entry["delivered_run_ids"],
                        entry["_run_set"],
                        rid_s,
                        self.max_run_ids,
                    ):
                        changed = True
                    if entry["submitted_runs"].pop(rid_s, None) is not None:
                        changed = True
            for mid in all_message_ids:
                if isinstance(mid, str) and mid.strip():
                    if _bounded_append_unique(
                        entry["delivered_message_ids"],
                        msg_set,
                        mid.strip(),
                        self.max_message_ids,
                    ):
                        changed = True
            if isinstance(max_position, int):
                prev = entry["last_position"]
                if prev is None or max_position > prev:
                    entry["last_position"] = max_position
                    changed = True
            if changed or self._cursor_dirty:
                try:
                    self._save_locked()
                except OSError:
                    pass
        return claimed_indices

    def get_stream_cursor(self, thread_ids: list[str]) -> str | None:
        norm = sorted(t.strip() for t in thread_ids if isinstance(t, str) and t.strip())
        with self._lock:
            if self._stream_cursor and self._stream_thread_ids == norm:
                return self._stream_cursor
            return None

    def set_stream_cursor(
        self,
        thread_ids: list[str],
        cursor: str | None,
        *,
        immediate: bool = False,
    ) -> None:
        norm = sorted(t.strip() for t in thread_ids if isinstance(t, str) and t.strip())
        cur_clean = cursor.strip() if isinstance(cursor, str) and cursor.strip() else None
        with self._lock:
            if self._stream_cursor == cur_clean and self._stream_thread_ids == norm:
                return
            self._stream_cursor = cur_clean
            self._stream_thread_ids = norm
            now_mono = time.monotonic()
            should_save = (
                immediate
                or cur_clean is None
                or self._cursor_save_interval_s <= 0.0
                or self._last_cursor_save_mono <= 0.0
                or (now_mono - self._last_cursor_save_mono) >= self._cursor_save_interval_s
            )
            if should_save:
                try:
                    self._save_locked()
                except OSError:
                    self._cursor_dirty = True
            else:
                self._cursor_dirty = True

    def flush(self) -> None:
        """Persist any coalesced stream cursor updates to disk immediately."""
        with self._lock:
            if not self._cursor_dirty:
                return
            try:
                self._save_locked()
            except OSError:
                pass


@dataclasses.dataclass
class _ActiveSendSession:
    thread_id: str
    phase: str = "submitting"  # "submitting" | "waiting_primary" | "checking_continuation"
    primary_run_id: str | None = None
    owned_run_ids: set[str] = dataclasses.field(default_factory=set)
    deferred_settled: list[dict[str, Any]] = dataclasses.field(default_factory=list)
    wake_event: threading.Event = dataclasses.field(default_factory=threading.Event)


class T3RunCoordinator:
    """Coordinates active pc-api user sends with incoming T3 thread.run_settled events."""

    def __init__(self, delivery_store: T3DeliveryStateStore) -> None:
        self.delivery_store = delivery_store
        self._lock = threading.Lock()
        self._active_by_thread: dict[str, _ActiveSendSession] = {}

    def begin_send(self, thread_id: str) -> _ActiveSendSession:
        session = _ActiveSendSession(thread_id=thread_id)
        with self._lock:
            prev = self._active_by_thread.get(thread_id)
            if prev is not None and prev.deferred_settled:
                # Preserve any deferred settled runs from an overlapping/interrupted session.
                session.deferred_settled.extend(dict(ev) for ev in prev.deferred_settled)
                prev.deferred_settled.clear()
            self._active_by_thread[thread_id] = session
        return session

    def register_run(
        self,
        session: _ActiveSendSession,
        run_id: str,
        *,
        is_primary: bool = False,
    ) -> list[dict[str, Any]]:
        """Mark run_id as owned by session. Returns any deferred pre-primary runs != run_id."""
        rid = run_id.strip()
        if not rid:
            return []
        released: list[dict[str, Any]] = []
        with self._lock:
            session.owned_run_ids.add(rid)
            if is_primary:
                session.primary_run_id = rid
                if session.phase == "submitting":
                    session.phase = "waiting_primary"
                remaining: list[dict[str, Any]] = []
                for ev in session.deferred_settled:
                    if ev.get("run_id") == rid:
                        continue
                    released.append(ev)
                session.deferred_settled = remaining
            else:
                session.deferred_settled = [
                    ev for ev in session.deferred_settled if ev.get("run_id") != rid
                ]
        return released

    def release_run(self, session: _ActiveSendSession, run_id: str) -> None:
        rid = run_id.strip()
        if not rid:
            return
        with self._lock:
            session.owned_run_ids.discard(rid)
            if session.primary_run_id == rid:
                session.primary_run_id = None

    def set_checking_continuation(self, session: _ActiveSendSession) -> None:
        with self._lock:
            session.phase = "checking_continuation"
            if not session.deferred_settled:
                session.wake_event.clear()

    def wake_thread(self, thread_id: str) -> None:
        with self._lock:
            session = self._active_by_thread.get(thread_id)
            if session is not None:
                session.wake_event.set()

    def wake_all(self) -> None:
        with self._lock:
            for session in self._active_by_thread.values():
                session.wake_event.set()

    def peek_deferred_runs(self, session: _ActiveSendSession) -> list[dict[str, Any]]:
        with self._lock:
            return [dict(ev) for ev in session.deferred_settled]

    def consume_deferred_run(self, session: _ActiveSendSession, run_id: str) -> None:
        rid = run_id.strip()
        if not rid:
            return
        with self._lock:
            session.owned_run_ids.add(rid)
            session.deferred_settled = [
                ev for ev in session.deferred_settled if ev.get("run_id") != rid
            ]

    def end_send(
        self,
        session: _ActiveSendSession,
        *,
        consumed_run_ids: Iterable[str] = (),
        consumed_message_ids: Iterable[str] = (),
        max_position: int | None = None,
        release_unsolicited_runs: Iterable[str] = (),
    ) -> list[dict[str, Any]]:
        consumed_set = {
            r.strip() for r in consumed_run_ids if isinstance(r, str) and r.strip()
        }
        self.delivery_store.record_consumed(
            session.thread_id,
            run_ids=consumed_set,
            message_ids=consumed_message_ids,
            max_position=max_position,
        )
        leftover: list[dict[str, Any]] = []
        seen_leftover: set[str] = set()
        with self._lock:
            if self._active_by_thread.get(session.thread_id) is session:
                del self._active_by_thread[session.thread_id]
            for ev in session.deferred_settled:
                rid = str(ev.get("run_id") or "").strip()
                if rid and rid not in consumed_set and rid not in seen_leftover:
                    seen_leftover.add(rid)
                    leftover.append(dict(ev))
            for raw_rid in release_unsolicited_runs:
                rid = raw_rid.strip() if isinstance(raw_rid, str) else ""
                if rid and rid not in consumed_set and rid not in seen_leftover:
                    seen_leftover.add(rid)
                    leftover.append(
                        {"thread_id": session.thread_id, "run_id": rid, "outcome": "completed"}
                    )
        return leftover

    def on_run_settled(self, thread_id: str, run_id: str, outcome: str) -> bool:
        """Process an incoming thread.run_settled event.

        Returns True if the watcher should immediately deliver run_id as unsolicited;
        False if owned by or deferred to an active pc-api send, or already delivered.
        """
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return False
        with self._lock:
            session = self._active_by_thread.get(tid)
            if session is not None:
                if rid in session.owned_run_ids:
                    if rid == session.primary_run_id and session.phase == "waiting_primary":
                        session.phase = "checking_continuation"
                    session.wake_event.set()
                    return False
                if (
                    session.phase == "waiting_primary"
                    and session.primary_run_id
                    and rid != session.primary_run_id
                ):
                    # A different run (e.g., an already-running background task) settled
                    # while our queued primary run has not settled yet: deliver immediately.
                    return not self.delivery_store.has_run(tid, rid)
                # Phase is submitting or checking_continuation (or primary run not yet resolved):
                # defer until the active send inspects it as a potential continuation or releases it.
                if not any(ev.get("run_id") == rid for ev in session.deferred_settled):
                    session.deferred_settled.append(
                        {"thread_id": tid, "run_id": rid, "outcome": outcome}
                    )
                session.wake_event.set()
                return False
        if self.delivery_store.has_run(tid, rid):
            return False
        return True

    def is_run_owned(self, thread_id: str, run_id: str) -> bool:
        """Return True if an active pc-api send session currently owns `run_id` on `thread_id`."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return False
        with self._lock:
            session = self._active_by_thread.get(tid)
            if session is None:
                return False
            if session.phase == "submitting":
                return True
            return rid in session.owned_run_ids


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
            return dict(cached[1])
    try:
        raw = json.loads(Path(resolved).read_text(encoding="utf-8"))
        out = raw if isinstance(raw, dict) else {}
    except Exception:
        return {}
    with _JSON_DICT_CACHE_LOCK:
        if len(_JSON_DICT_CACHE) > 64:
            _JSON_DICT_CACHE.clear()
        _JSON_DICT_CACHE[resolved] = (sig, out)
    return dict(out)


def _write_json_dict_atomic(path: str | Path, data: dict[str, Any]) -> None:
    target = Path(path).expanduser()
    resolved = os.path.abspath(str(target))
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.parent / f".{target.name}.{os.getpid()}.{threading.get_ident()}.tmp"
    tmp.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, target)
    try:
        st = os.stat(resolved)
        sig = (st.st_ino, st.st_mtime_ns, st.st_size)
        with _JSON_DICT_CACHE_LOCK:
            _JSON_DICT_CACHE[resolved] = (sig, dict(data))
    except OSError:
        with _JSON_DICT_CACHE_LOCK:
            _JSON_DICT_CACHE.pop(resolved, None)


def read_engine_thread_state(
    engine: str,
    *,
    threads_file: str | None = None,
    legacy_thread_file: str | None = None,
) -> dict[str, Any]:
    """Read per-engine T3 thread state from unified chat-threads.json, migrating legacy files seamlessly."""
    eng = engine if engine in VALID_ENGINES else "gemini"
    store_path = threads_file if threads_file is not None else CHAT_THREADS_FILE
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
    eng = engine if engine in VALID_ENGINES else "gemini"
    store_path = threads_file if threads_file is not None else CHAT_THREADS_FILE
    with _THREADS_FILE_LOCK:
        all_state = _read_json_dict(store_path)
        all_state[eng] = dict(data)
        _write_json_dict_atomic(store_path, all_state)


def read_active_thread_id(engine: str, *, threads_file: str | None = None) -> str | None:
    state = read_engine_thread_state(engine, threads_file=threads_file)
    tid = state.get("thread_id")
    return tid.strip() if isinstance(tid, str) and tid.strip() else None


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


def format_wake_event(event: dict[str, Any], *, channel: str = "app") -> str:
    """Format a wake payload dict as a structured `<wake ...>` prompt for Gemini or Claude."""
    block, instruction = format_wake_block(event, channel=channel)
    return f"{block}\n{instruction}"


def _coalesce_wake_jobs(jobs: list[dict[str, Any]]) -> dict[str, Any]:
    """Merge multiple queued wake jobs for the same engine into a single multi-`<wake>` turn."""
    if len(jobs) == 1:
        return jobs[0]
    first = dict(jobs[0])
    blocks: list[str] = []
    labels: list[str] = []
    thread_ids: list[str] = []
    all_thread_watches = True
    for j in jobs:
        blk = str(j.get("wake_block") or j.get("text") or "").strip()
        if blk:
            blocks.append(blk)
        lbl = str(j.get("wake_label") or "").strip()
        if lbl and lbl not in labels:
            labels.append(lbl)
        tid = str(j.get("wake_thread_id") or "").strip()
        if tid and tid not in thread_ids:
            thread_ids.append(tid)
        if not j.get("wake_is_thread_watch"):
            all_thread_watches = False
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
    first["wake_count"] = len(jobs)
    if thread_ids:
        first["wake_thread_ids"] = thread_ids
    return first

def build_gemini_model_selection(settings_file: str = GEMINI_SETTINGS_FILE) -> dict[str, Any]:
    """Build T3 modelSelection dict for Gemini from ~/.config/gemini-agent/settings.json."""
    instance_id = "antigravity"
    model = "gemini-4-neon"
    thought_level = "medium"
    try:
        cfg = json.loads(Path(settings_file).read_text(encoding="utf-8"))
        if isinstance(cfg, dict):
            if isinstance(cfg.get("instance_id"), str) and cfg["instance_id"].strip():
                instance_id = cfg["instance_id"].strip()
            if isinstance(cfg.get("model"), str) and cfg["model"].strip():
                model = cfg["model"].strip()
            if isinstance(cfg.get("thought_level"), str) and cfg["thought_level"].strip():
                thought_level = cfg["thought_level"].strip()
    except Exception:
        pass
    return {
        "instanceId": instance_id,
        "model": model,
        "options": [{"id": "thought_level", "value": thought_level}],
    }


def build_claude_model_selection(settings_file: str = CLAUDE_SETTINGS_FILE) -> dict[str, Any]:
    """Build T3 modelSelection dict for Claude (claudeAgent) from ~/.config/claude-agent/settings.json."""
    model = DEFAULT_CLAUDE_MODEL
    effort: str | None = None
    try:
        cfg = json.loads(Path(settings_file).read_text(encoding="utf-8"))
        if isinstance(cfg, dict):
            raw_model = cfg.get("model")
            if isinstance(raw_model, str) and raw_model.strip():
                model = raw_model.strip()
            raw_effort = cfg.get("effort")
            if isinstance(raw_effort, str) and raw_effort.strip().lower() in VALID_CLAUDE_EFFORTS:
                effort = raw_effort.strip().lower()
    except Exception:
        pass
    sel: dict[str, Any] = {
        "instanceId": "claudeAgent",
        "model": model,
    }
    if effort:
        sel["options"] = [{"id": "effort", "value": effort}]
    return sel


def build_kiro_model_selection(settings_file: str = KIRO_SETTINGS_FILE) -> dict[str, Any]:
    """Build T3 modelSelection dict for Kiro from ~/.config/kiro-agent/settings.json."""
    instance_id = "kiro"
    model = DEFAULT_KIRO_MODEL
    reasoning_effort: str | None = None
    mode = DEFAULT_KIRO_MODE
    try:
        cfg = json.loads(Path(settings_file).read_text(encoding="utf-8"))
        if isinstance(cfg, dict):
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
    except Exception:
        pass

    sel: dict[str, Any] = {
        "instanceId": instance_id,
        "model": model,
    }
    options: list[dict[str, str]] = []
    model_low = model.lower()
    if reasoning_effort and model_low not in KIRO_EFFORT_UNSUPPORTED_MODELS:
        if not (model_low.startswith("claude-") and reasoning_effort == "none"):
            options.append({"id": "reasoningEffort", "value": reasoning_effort})
    if mode:
        options.append({"id": "mode", "value": mode})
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
    try:
        cfg = json.loads(Path(settings_file).read_text(encoding="utf-8"))
        if isinstance(cfg, dict):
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
    except Exception:
        pass

    sel: dict[str, Any] = {
        "instanceId": instance_id,
        "model": model,
    }
    options: list[dict[str, str]] = []
    if reasoning_effort:
        options.append({"id": "reasoningEffort", "value": reasoning_effort})
    if service_tier and service_tier != "default":
        options.append({"id": "serviceTier", "value": service_tier})
    elif fast_mode:
        options.append({"id": "serviceTier", "value": "priority"})
    if options:
        sel["options"] = options
    return sel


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
        m = re.search(r"[.!?](?:\s|$)", cleaned)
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
    text = _ANSI_ESCAPE_RE.sub("", text).replace("\r\n", "\n").replace("\r", "\n")
    text = re.sub(r"\n{3,}", "\n\n", text).strip()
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
    text = _ANSI_ESCAPE_RE.sub("", text).replace("\r\n", "\n").replace("\r", "\n").strip()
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
    )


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
    home_dir = Path(HOME).resolve()
    tmp_dir = Path("/tmp").resolve()
    allowed = False
    for root in (home_dir, tmp_dir):
        try:
            resolved.relative_to(root)
            allowed = True
            break
        except ValueError:
            continue
    if not allowed or not resolved.is_file():
        return None
    try:
        st = resolved.stat()
        if st.st_size <= 0 or st.st_size > MAX_HTML_RENDER_BYTES:
            return None
        return resolved.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None


def extract_html_render_from_activity_item(item: dict[str, Any]) -> dict[str, Any] | None:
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
        if payload is None and text.startswith("{") and (
            "html" in text or "HTML" in text or "Html" in text or "html_render" in title_raw.lower()
        ):
            parsed = _parse_json_object_text(text)
            if isinstance(parsed, dict):
                tname = str(parsed.get("toolName") or parsed.get("name") or "").strip()
                if _is_html_render_tool_name(tname):
                    cand = parsed.get("input")
                    if not isinstance(cand, dict):
                        cand = parsed.get("arguments") if isinstance(parsed.get("arguments"), dict) else None
                    if cand is not None:
                        payload = cand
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
    if len(html.encode("utf-8", errors="ignore")) > MAX_HTML_RENDER_BYTES:
        html = html[:MAX_HTML_RENDER_BYTES]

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
) -> dict[str, Any] | None:
    """Parse one T3 `view='activity'` item into a rich structured step dict or None to skip."""
    if not isinstance(item, dict):
        return None
    item_type = str(item.get("type") or "").strip().lower()
    if item_type in ("user_message", "checkpoint", "assistant_message", ""):
        return None
    text = str(item.get("text") or "").strip()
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
    return names, has_var_kw, len(params), has_var_pos


def _inspect_callable_sig(cb: Any) -> tuple[frozenset[str], bool, int, bool]:
    if cb is None:
        return frozenset(), False, 0, False
    # For bound methods, inspect the underlying function to avoid holding instance refs in LRU cache,
    # stripping the bound `self`/`cls` parameter so names and counts match `inspect.signature(cb)`.
    underlying = getattr(cb, "__func__", None)
    if underlying is not None:
        try:
            return _inspect_callable_sig_cached(underlying, True)
        except TypeError:
            pass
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
            len(params),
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


@dataclasses.dataclass
class _T3RunMessages:
    assistant_items: list[dict[str, Any]]
    has_user_message: bool
    max_position: int | None
    thread: dict[str, Any]
    recent_runs: list[dict[str, Any]]
    all_items: list[dict[str, Any]]

    def joined_text(self) -> str:
        return "\n\n".join(it["text"] for it in self.assistant_items if it.get("text"))

    def message_ids(self) -> list[str]:
        out: list[str] = []
        seen: set[str] = set()
        for it in self.assistant_items:
            raw_all = it.get("all_message_ids")
            cands = raw_all if isinstance(raw_all, list) and raw_all else ([it["message_id"]] if it.get("message_id") else [])
            for mid in cands:
                if isinstance(mid, str) and mid.strip() and mid.strip() not in seen:
                    seen.add(mid.strip())
                    out.append(mid.strip())
        return out


class T3ThreadAdapter:
    """Shared persistent T3 Code thread adapter with incremental `view='activity'` progress polling."""

    _WAIT_RETRY_DELAY = 0.4
    _EMPTY_REPLY_RETRIES = 3
    engine_key: str = "gemini"
    engine_label: str = "Agent"
    thread_title: str = "PC Agent (App)"
    bootstrap_prompt: str = ""

    def __init__(
        self,
        *,
        client: T3Client | None = None,
        thread_file: str | None = None,
        threads_file: str | None = None,
        settings_file: str = GEMINI_SETTINGS_FILE,
        workdir: str = AGENT_WORKDIR,
        timeout: float = DISPATCH_TIMEOUT,
        max_timeout: float | None = None,
        poll_wait_ms: int = DEFAULT_T3_POLL_WAIT_MS,
        activity_poll_interval_s: float = DEFAULT_ACTIVITY_POLL_INTERVAL_S,
        retry_delay: float | None = None,
        continuation_grace_s: float | None = None,
        thread_title: str | None = None,
        engine_label: str | None = None,
        bootstrap_prompt: str | None = None,
    ) -> None:
        self.client = client or get_shared_client()
        self.thread_file = thread_file
        self.threads_file = threads_file
        self.settings_file = settings_file
        self.workdir = workdir
        self.timeout = float(timeout)
        self.max_timeout = (
            max(self.timeout, float(max_timeout))
            if max_timeout is not None
            else max(self.timeout, MAX_REPLY_TIMEOUT_S)
        )
        self.poll_wait_ms = max(50, int(poll_wait_ms))
        self.activity_poll_interval_s = max(0.0, float(activity_poll_interval_s))
        self.retry_delay = self._WAIT_RETRY_DELAY if retry_delay is None else float(retry_delay)
        if continuation_grace_s is not None:
            self.continuation_grace_s = max(0.0, float(continuation_grace_s))
        elif retry_delay is not None and float(retry_delay) == 0.0:
            self.continuation_grace_s = 0.0
        else:
            self.continuation_grace_s = DEFAULT_CONTINUATION_GRACE_S
        if thread_title is not None:
            self.thread_title = thread_title
        if engine_label is not None:
            self.engine_label = engine_label
        if bootstrap_prompt is not None:
            self.bootstrap_prompt = bootstrap_prompt
        self._last_known_run_id: dict[str, str] = {}

    def _read_thread_state(self) -> dict[str, Any]:
        if self.thread_file is not None:
            return _read_json_dict(self.thread_file)
        return read_engine_thread_state(self.engine_key, threads_file=self.threads_file)

    def active_thread_id(self) -> str | None:
        state = self._read_thread_state()
        raw_tid = state.get("thread_id")
        if isinstance(raw_tid, str) and raw_tid.strip():
            return raw_tid.strip()
        return None

    def _write_thread_state(self, data: dict[str, Any]) -> None:
        if self.thread_file is not None:
            _write_json_dict_atomic(self.thread_file, data)
            return
        write_engine_thread_state(self.engine_key, data, threads_file=self.threads_file)

    def _model_selection(self) -> dict[str, Any]:
        raise NotImplementedError

    def _apply_bootstrap(self, text: str) -> str:
        if not self.bootstrap_prompt:
            return text
        return f"{self.bootstrap_prompt}\n\n{text}" if text else self.bootstrap_prompt

    def configure_active_thread(self) -> bool:
        """Best-effort: apply current modelSelection to the active thread if one exists."""
        state = self._read_thread_state()
        thread_id = state.get("thread_id")
        if not isinstance(thread_id, str) or not thread_id.strip():
            return False
        try:
            self.client.call_tool(
                "t3_thread_configure",
                {"threadId": thread_id.strip(), "modelSelection": self._model_selection()},
            )
            return True
        except Exception:
            return False

    def rotate_thread(self, *, archive_old: bool = True) -> dict[str, Any]:
        """Create a fresh idle T3 thread on /chat/new and best-effort archive the previous one."""
        state = self._read_thread_state()
        old_tid = state.get("thread_id")
        old_tid_str = old_tid.strip() if isinstance(old_tid, str) and old_tid.strip() else None
        project_id = (
            state.get("project_id")
            if isinstance(state.get("project_id"), str) and state.get("project_id")
            else self._find_or_create_project()
        )
        model_sel = self._model_selection()
        launched = self.client.call_tool(
            "t3_thread_launch",
            {
                "projectId": project_id,
                "title": self.thread_title,
                "modelSelection": model_sel,
                "runtimeMode": "full-access",
                "interactionMode": "default",
            },
        )
        thread_obj = launched.get("thread") if isinstance(launched.get("thread"), dict) else {}
        new_tid = launched.get("threadId") or thread_obj.get("threadId")
        if not isinstance(new_tid, str) or not new_tid.strip():
            raise RuntimeError("t3_thread_launch returned no threadId")
        new_tid_str = new_tid.strip()
        new_state = dict(state)
        new_state.update(
            {
                "thread_id": new_tid_str,
                "project_id": project_id,
                "title": self.thread_title,
                "instance_id": model_sel.get("instanceId"),
                "needs_bootstrap": bool(self.bootstrap_prompt),
            }
        )
        self._write_thread_state(new_state)
        self._last_known_run_id.pop(new_tid_str, None)
        if old_tid_str and old_tid_str != new_tid_str:
            self._last_known_run_id.pop(old_tid_str, None)
            if archive_old:
                def _archive() -> None:
                    try:
                        self.client.call_tool(
                            "t3_thread_organize",
                            {"threadId": old_tid_str, "action": "archive"},
                        )
                    except Exception:
                        pass

                t = threading.Thread(target=_archive, name="pcapi-t3-archive", daemon=True)
                t.start()
        return {"thread_id": new_tid_str, "previous_thread_id": old_tid_str, "project_id": project_id}

    def prewarm(self, delivery_store: T3DeliveryStateStore | None = None) -> dict[str, Any]:
        """Pre-warm T3 HTTP keep-alive session and cache thread position without any LLM turn."""
        warmed_client = bool(getattr(self.client, "prewarm", lambda: False)())
        tid = self.active_thread_id()
        primed_pos = False
        if tid and delivery_store is not None and delivery_store.last_position(tid) is None:
            try:
                head = self.client.call_tool(
                    "t3_thread_read",
                    {"threadId": tid, "view": "activity", "limit": 1},
                )
                head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
                prev_rid = head_thread.get("latestRunId")
                if isinstance(prev_rid, str) and prev_rid.strip():
                    self._last_known_run_id[tid] = prev_rid.strip()
                items = head.get("items") if isinstance(head.get("items"), list) else []
                pos: int | None = None
                if items and isinstance(items[0], dict) and isinstance(items[0].get("position"), int):
                    pos = int(items[0]["position"])
                elif isinstance(head.get("nextPosition"), int):
                    pos = max(-1, int(head["nextPosition"]))
                elif isinstance(head_thread.get("itemCount"), int):
                    pos = int(head_thread["itemCount"]) - 1
                if pos is not None:
                    delivery_store.record_consumed(tid, max_position=pos)
                    primed_pos = True
            except Exception:
                pass
        return {"warmed_client": warmed_client, "thread_id": tid, "primed_pos": primed_pos}

    def _find_or_create_project(self) -> str:
        target_real = os.path.realpath(os.path.expanduser(self.workdir))
        listing = self.client.call_tool("t3_project_list", {"limit": 100})
        for proj in listing.get("projects") or []:
            if not isinstance(proj, dict) or proj.get("deletedAt"):
                continue
            ws = proj.get("workspaceRoot")
            if isinstance(ws, str) and ws and os.path.realpath(ws) == target_real:
                pid = proj.get("id")
                if pid:
                    return str(pid)
        created = self.client.call_tool(
            "t3_project_create",
            {"title": "PC Agent", "workspaceRoot": target_real, "createWorkspaceRootIfMissing": True},
        )
        pid = created.get("id") or (
            created.get("project", {}).get("id") if isinstance(created.get("project"), dict) else None
        )
        if not pid:
            raise RuntimeError("Could not resolve or create T3 project for PC Agent")
        return str(pid)

    def _read_full_item_text(self, thread_id: str, item: dict[str, Any]) -> str:
        text = str(item.get("text") or "")
        item_id = item.get("itemId")
        truncated = bool(item.get("textTruncated"))
        next_offset = item.get("nextTextOffset")
        chunks = 0
        while truncated and isinstance(next_offset, int) and item_id and chunks < 50:
            chunks += 1
            more = self.client.call_tool(
                "t3_thread_read",
                {
                    "threadId": thread_id,
                    "view": "messages",
                    "itemId": str(item_id),
                    "textOffset": next_offset,
                    "maxCharsPerItem": 20000,
                },
            )
            more_items = more.get("items") if isinstance(more.get("items"), list) else []
            matched = next(
                (m for m in more_items if isinstance(m, dict) and m.get("itemId") == item_id),
                more_items[0] if more_items and isinstance(more_items[0], dict) else None,
            )
            if not matched:
                break
            chunk_text = str(matched.get("text") or "")
            if not chunk_text:
                break
            text += chunk_text
            truncated = bool(matched.get("textTruncated"))
            new_offset = matched.get("nextTextOffset")
            if not isinstance(new_offset, int) or new_offset <= next_offset:
                break
            next_offset = new_offset
        return text

    def _fetch_run_messages_once(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None,
        *,
        page_limit: int = 100,
        strict_run_id: bool = False,
    ) -> _T3RunMessages:
        assistant_items: list[dict[str, Any]] = []
        all_items: list[dict[str, Any]] = []
        has_user_message = False
        max_position: int | None = None
        last_thread: dict[str, Any] = {}
        last_recent_runs: list[dict[str, Any]] = []
        cur_after = after_pos
        for _ in range(20):
            args: dict[str, Any] = {
                "threadId": thread_id,
                "view": "messages",
                "limit": page_limit,
                "maxCharsPerItem": 20000,
            }
            if cur_after is not None:
                args["afterPosition"] = cur_after
            res = self.client.call_tool("t3_thread_read", args)
            if isinstance(res.get("thread"), dict):
                last_thread = res["thread"]
            if isinstance(res.get("recentRuns"), list):
                last_recent_runs = [r for r in res["recentRuns"] if isinstance(r, dict)]
            items = res.get("items") if isinstance(res.get("items"), list) else []
            for item in items:
                if not isinstance(item, dict):
                    continue
                all_items.append(item)
                pos = item.get("position")
                if isinstance(pos, int) and (max_position is None or pos > max_position):
                    max_position = pos
                item_type = item.get("type")
                item_run_id = item.get("runId")
                if strict_run_id and run_id:
                    run_matches = item_run_id == run_id
                else:
                    run_matches = not run_id or not item_run_id or item_run_id == run_id
                if item_type == "user_message" and run_matches:
                    has_user_message = True
                    continue
                if item_type != "assistant_message" or not run_matches:
                    continue
                text = self._read_full_item_text(thread_id, item).strip()
                if text:
                    raw_item_id = item.get("itemId")
                    assistant_items.append(
                        {
                            "message_id": _t3_item_message_id(item),
                            "all_message_ids": _t3_item_all_message_ids(item),
                            "item_id": str(raw_item_id).strip()
                            if isinstance(raw_item_id, str) and raw_item_id.strip()
                            else None,
                            "text": text,
                            "position": pos if isinstance(pos, int) else None,
                            "run_id": str(item_run_id).strip()
                            if isinstance(item_run_id, str) and item_run_id.strip()
                            else run_id,
                        }
                    )

            has_more = bool(res.get("hasMore"))
            next_pos = res.get("nextPosition")
            if isinstance(next_pos, int) and (max_position is None or next_pos > max_position):
                max_position = next_pos
            if cur_after is None:
                # Without afterPosition, t3_thread_read returns newest-first; page 1 has the latest items.
                break
            if not has_more or not isinstance(next_pos, int):
                break
            if next_pos <= cur_after:
                break
            cur_after = next_pos
        if len(assistant_items) > 1 and all(isinstance(it.get("position"), int) for it in assistant_items):
            assistant_items.sort(key=lambda it: int(it["position"]))
        return _T3RunMessages(
            assistant_items=assistant_items,
            has_user_message=has_user_message,
            max_position=max_position,
            thread=last_thread,
            recent_runs=last_recent_runs,
            all_items=all_items,
        )

    def _fetch_run_messages(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None,
        *,
        allow_fallback_latest: bool = False,
    ) -> _T3RunMessages:
        res = self._fetch_run_messages_once(thread_id, run_id, after_pos)
        if after_pos is not None and not res.assistant_items:
            if allow_fallback_latest and not res.has_user_message:
                res = self._fetch_run_messages_once(thread_id, run_id, None, page_limit=50)
            elif run_id:
                fb = self._fetch_run_messages_once(
                    thread_id, run_id, None, page_limit=50, strict_run_id=True
                )
                if fb.assistant_items or fb.has_user_message:
                    res = fb
        return res

    def _fetch_run_messages_with_retries(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None,
        *,
        allow_fallback_latest: bool = False,
    ) -> _T3RunMessages:
        res = self._fetch_run_messages(
            thread_id, run_id, after_pos, allow_fallback_latest=allow_fallback_latest
        )
        for _ in range(self._EMPTY_REPLY_RETRIES):
            if res.assistant_items:
                break
            if self.retry_delay > 0:
                time.sleep(self.retry_delay)
            res = self._fetch_run_messages(
                thread_id, run_id, after_pos, allow_fallback_latest=allow_fallback_latest
            )
        return res

    def _fetch_reply(self, thread_id: str, run_id: str | None, after_pos: int | None) -> str:
        return self._fetch_run_messages(thread_id, run_id, after_pos).joined_text()

    def _fetch_reply_with_retries(self, thread_id: str, run_id: str | None, after_pos: int | None) -> str:
        return self._fetch_run_messages_with_retries(thread_id, run_id, after_pos).joined_text()

    @staticmethod
    def _run_ordinal(run_id: str | None) -> int | None:
        if not isinstance(run_id, str) or not run_id:
            return None
        m = re.search(r":ordinal:(\d+)$", run_id.strip())
        return int(m.group(1)) if m else None

    @classmethod
    def _find_next_run(
        cls,
        current_run_id: str | None,
        seen_run_ids: set[str],
        *,
        thread_obj: dict[str, Any] | None = None,
        recent_runs: list[dict[str, Any]] | None = None,
        items: list[dict[str, Any]] | None = None,
        deferred_runs: list[dict[str, Any]] | None = None,
        min_position: int | None = None,
    ) -> tuple[str | None, str]:
        """Find the next unseen run chronologically after `current_run_id`."""
        cur_ord = cls._run_ordinal(current_run_id)
        skipped_run_ids: set[str] = set()
        runs = [r for r in (recent_runs or []) if isinstance(r, dict)]
        if runs:
            cur_idx: int | None = None
            if current_run_id:
                for i, r in enumerate(runs):
                    if r.get("runId") == current_run_id:
                        cur_idx = i
                        break
            # recentRuns is ordered newest-first; walk from oldest unseen newer run forward.
            candidates = reversed(runs[:cur_idx]) if cur_idx is not None else reversed(runs)
            for r in candidates:
                rid = r.get("runId")
                if not isinstance(rid, str) or not rid.strip():
                    continue
                rid_s = rid.strip()
                if rid_s in seen_run_ids:
                    continue
                r_ord = r.get("ordinal") if isinstance(r.get("ordinal"), int) else cls._run_ordinal(rid_s)
                if cur_ord is not None and isinstance(r_ord, int) and r_ord <= cur_ord:
                    continue
                r_status = str(r.get("status") or "").strip().lower()
                if r_status in ("cancelled", "queued", "pending"):
                    # Queued/pending runs belong to separate queued user prompts, never continuations.
                    skipped_run_ids.add(rid_s)
                    continue
                return rid_s, r_status

        for ev in deferred_runs or []:
            if not isinstance(ev, dict):
                continue
            rid = ev.get("run_id")
            if not isinstance(rid, str) or not rid.strip():
                continue
            rid_s = rid.strip()
            if rid_s in seen_run_ids or rid_s in skipped_run_ids:
                continue
            r_ord = cls._run_ordinal(rid_s)
            if cur_ord is not None and isinstance(r_ord, int) and r_ord <= cur_ord:
                continue
            outcome = str(ev.get("outcome") or "").strip().lower()
            if outcome == "cancelled":
                continue
            return rid_s, outcome or "completed"

        th = thread_obj if isinstance(thread_obj, dict) else {}
        for key, fallback_status in (
            ("activeRunId", "running"),
            ("latestRunId", str(th.get("status") or "").strip().lower()),
        ):
            cand = th.get(key)
            if (
                isinstance(cand, str)
                and cand.strip()
                and cand.strip() not in seen_run_ids
                and cand.strip() not in skipped_run_ids
            ):
                cand_s = cand.strip()
                c_ord = cls._run_ordinal(cand_s)
                if cur_ord is not None and isinstance(c_ord, int) and c_ord <= cur_ord:
                    continue
                return cand_s, fallback_status

        past_current = current_run_id is None
        for item in items or []:
            if not isinstance(item, dict):
                continue
            irid = item.get("runId")
            pos = item.get("position")
            if current_run_id and irid == current_run_id:
                past_current = True
                continue
            if not past_current and (min_position is None or not isinstance(pos, int) or pos <= min_position):
                continue
            if min_position is not None and isinstance(pos, int) and pos <= min_position:
                continue
            if (
                isinstance(irid, str)
                and irid.strip()
                and irid.strip() not in seen_run_ids
                and irid.strip() not in skipped_run_ids
            ):
                irid_s = irid.strip()
                i_ord = cls._run_ordinal(irid_s)
                if cur_ord is not None and isinstance(i_ord, int) and i_ord <= cur_ord:
                    continue
                return irid_s, ""

        return None, ""

    def _poll_activity(
        self,
        thread_id: str,
        *,
        after_pos: int,
        run_id: str | None,
        prev_latest_run_id: str | None,
        seen_items: dict[str, str],
        on_step: Callable[..., None] | None,
        accepts_kw: bool,
        accepts_pos3: bool,
        on_delta: Callable[..., None] | None = None,
        stream_state: dict[str, Any] | None = None,
        on_html_render: Callable[[dict[str, Any]], None] | None = None,
        seen_html_renders: dict[str, int] | None = None,
        accepts_meta: bool = False,
        on_assistant_message: Callable[[dict[str, Any]], Any] | None = None,
        seen_finalized_messages: set[str] | None = None,
        allow_finalize_assistant: bool = True,
        accepts_delta_key: bool = False,
        seen_done_items: set[str] | None = None,
    ) -> int:
        """Fetch incremental T3 activity items and forward steps, html_renders, deltas & finalized mid-turn messages.

        Returns the updated `after_pos` cursor (advancing only past completed/finalized items so
        `in_progress` items are re-checked on the next poll and updated in place).
        """
        cur_after = after_pos
        for _ in range(5):
            try:
                res = self.client.call_tool(
                    "t3_thread_read",
                    {
                        "threadId": thread_id,
                        "view": "activity",
                        "afterPosition": cur_after,
                        "limit": 50,
                        "maxCharsPerItem": 20000,
                    },
                )
            except Exception:
                return cur_after

            items = res.get("items") if isinstance(res.get("items"), list) else []
            if not items:
                break

            has_more = bool(res.get("hasMore"))
            int_positions = [
                int(it["position"])
                for it in items
                if isinstance(it, dict) and isinstance(it.get("position"), int)
            ]
            max_item_pos = max(int_positions) if int_positions else -1

            hit_in_progress = False
            page_max_pos = cur_after
            for idx, item in enumerate(items):
                if not isinstance(item, dict):
                    continue
                pos = item.get("position")
                status = str(item.get("status") or "").strip().lower()
                item_type = str(item.get("type") or "").strip().lower()
                is_in_progress = status in _T3_IN_PROGRESS_STATUSES
                has_subsequent = has_more or (
                    (isinstance(pos, int) and max_item_pos > pos)
                    or (pos is None and idx < len(items) - 1)
                )
                if item_type == "assistant_message":
                    is_finalized_asst = _is_t3_assistant_message_finalized(
                        item, has_subsequent_item=has_subsequent
                    )
                    if not is_finalized_asst:
                        is_in_progress = True
                else:
                    is_finalized_asst = False

                if is_in_progress:
                    hit_in_progress = True
                elif not hit_in_progress and isinstance(pos, int) and pos > cur_after:
                    cur_after = pos
                if isinstance(pos, int) and pos > page_max_pos:
                    page_max_pos = pos

                item_run_id = item.get("runId")
                if run_id:
                    if isinstance(item_run_id, str) and item_run_id and item_run_id != run_id:
                        continue
                elif prev_latest_run_id and item_run_id == prev_latest_run_id:
                    continue

                if item_type == "assistant_message":
                    all_mids = _t3_item_all_message_ids(item)
                    primary_mid = _t3_item_message_id(item)
                    raw_id = item.get("itemId")
                    aid = (
                        str(raw_id).strip()
                        if isinstance(raw_id, str) and raw_id.strip()
                        else (primary_mid or (f"pos:{pos}" if isinstance(pos, int) else "assistant:0"))
                    )
                    if is_finalized_asst and on_assistant_message is not None and allow_finalize_assistant:
                        already_sent = seen_finalized_messages is not None and any(
                            m in seen_finalized_messages for m in all_mids
                        )
                        if already_sent:
                            if stream_state is not None and isinstance(stream_state.get("texts"), dict):
                                stream_state["texts"].pop(aid, None)
                            continue
                        full_text = self._read_full_item_text(thread_id, item).strip()
                        if full_text:
                            if seen_finalized_messages is not None:
                                seen_finalized_messages.update(all_mids)
                            if stream_state is not None:
                                texts_map_f = stream_state.get("texts")
                                if isinstance(texts_map_f, dict):
                                    texts_map_f.pop(aid, None)
                                if stream_state.get("active_key") == aid:
                                    stream_state["active_key"] = None
                                    stream_state["last_emitted"] = ""
                            try:
                                on_assistant_message(
                                    {
                                        "thread_id": thread_id,
                                        "run_id": str(item_run_id).strip()
                                        if isinstance(item_run_id, str) and item_run_id.strip()
                                        else run_id,
                                        "message_id": primary_mid,
                                        "all_message_ids": all_mids,
                                        "item_id": str(raw_id).strip()
                                        if isinstance(raw_id, str) and raw_id.strip()
                                        else None,
                                        "position": pos if isinstance(pos, int) else None,
                                        "text": full_text,
                                        "push_fcm": True,
                                    }
                                )
                            except Exception:
                                pass
                        continue

                    # Non-finalized (or no mid-turn delivery callback): emit live streaming delta for this item.
                    if on_delta is not None and stream_state is not None:
                        if seen_finalized_messages is not None and any(
                            m in seen_finalized_messages for m in all_mids
                        ):
                            continue
                        raw_text = str(item.get("text") or "")
                        if raw_text:
                            if on_assistant_message is not None:
                                # Per-bubble streaming: emit only this active assistant_message's text.
                                if stream_state.get("active_key") != aid or stream_state.get("last_emitted") != raw_text:
                                    stream_state["active_key"] = aid
                                    stream_state["last_emitted"] = raw_text
                                    try:
                                        if accepts_delta_key:
                                            on_delta(raw_text, item_key=aid)
                                        else:
                                            on_delta(raw_text)
                                    except Exception:
                                        pass
                            else:
                                texts_map: dict[str, str] = stream_state.setdefault("texts", {})
                                if texts_map.get(aid) != raw_text:
                                    texts_map[aid] = raw_text
                                    combined = "\n\n".join(v for v in texts_map.values() if v)
                                    if combined and combined != stream_state.get("last_emitted"):
                                        stream_state["last_emitted"] = combined
                                        try:
                                            on_delta(combined)
                                        except Exception:
                                            pass
                    continue

                raw_id = item.get("itemId")
                item_id = str(raw_id) if isinstance(raw_id, str) and raw_id else (
                    f"pos:{pos}" if isinstance(pos, int) else None
                )
                if not is_in_progress and seen_done_items is not None and item_id is not None and item_id in seen_done_items:
                    continue

                if on_html_render is not None:
                    render = extract_html_render_from_activity_item(item)
                    if render is not None:
                        rid = render["id"]
                        sig = len(render["html"])
                        if seen_html_renders is None or seen_html_renders.get(rid) != sig:
                            if seen_html_renders is not None:
                                seen_html_renders[rid] = sig
                            try:
                                on_html_render(render)
                            except Exception:
                                pass

                if on_step is None:
                    if not is_in_progress and seen_done_items is not None and item_id is not None:
                        seen_done_items.add(item_id)
                    continue
                parsed_step = parse_t3_activity_step(item)
                if parsed_step is None:
                    if not is_in_progress and seen_done_items is not None and item_id is not None:
                        seen_done_items.add(item_id)
                    continue
                kind = str(parsed_step["kind"])
                step_text = str(parsed_step["text"])
                dedupe_val = (
                    f"{step_text}|{parsed_step.get('status')}|"
                    f"{len(str(parsed_step.get('output') or ''))}|"
                    f"{len(str(parsed_step.get('fullText') or ''))}"
                )
                if item_id is not None:
                    if seen_items.get(item_id) == dedupe_val:
                        if not is_in_progress and seen_done_items is not None:
                            seen_done_items.add(item_id)
                        continue
                    seen_items[item_id] = dedupe_val

                try:
                    if accepts_meta and accepts_kw:
                        on_step(step_text, kind, step_id=item_id, meta=parsed_step)
                    elif accepts_kw:
                        on_step(step_text, kind, step_id=item_id)
                    elif accepts_pos3:
                        on_step(step_text, kind, item_id)
                    else:
                        on_step(step_text, kind)
                except Exception:
                    pass
                if not is_in_progress and seen_done_items is not None and item_id is not None:
                    seen_done_items.add(item_id)

            if hit_in_progress:
                break
            next_pos = res.get("nextPosition")
            if not has_more or not isinstance(next_pos, int) or next_pos <= cur_after:
                break
            cur_after = max(cur_after, page_max_pos)
        return cur_after

    @staticmethod
    def _build_activity_trace_from_steps(steps: list[dict[str, Any]]) -> dict[str, Any] | None:
        if not steps:
            return None
        tool_count = sum(1 for s in steps if s.get("kind") == "tool")
        reasoning_count = sum(1 for s in steps if s.get("kind") == "reasoning")
        ts_list = [s["t"] for s in steps if s["t"] > 0.0]
        started = min(ts_list) if ts_list else 0.0
        duration_s: int | None = None
        if len(ts_list) >= 2 and max(ts_list) > min(ts_list):
            duration_s = max(1, int(round(max(ts_list) - min(ts_list))))
        out: dict[str, Any] = {
            "started": started,
            "step_count": len(steps),
            "tool_count": tool_count,
            "reasoning_count": reasoning_count,
            "steps": steps[-MAX_PROGRESS_STEPS:],
        }
        if duration_s is not None:
            out["duration_s"] = duration_s
        return out

    @staticmethod
    def _build_step_entry(parsed_step: dict[str, Any]) -> dict[str, Any]:
        ts_val = parsed_step.get("startedAt") or 0.0
        step_entry: dict[str, Any] = {
            "t": float(ts_val),
            "text": parsed_step["text"],
            "kind": parsed_step["kind"],
            "toolName": parsed_step["toolName"],
            "category": parsed_step["category"],
            "summary": parsed_step["summary"],
            "status": "done" if parsed_step.get("status") == "running" else parsed_step.get("status", "done"),
        }
        if parsed_step.get("command"):
            step_entry["command"] = parsed_step["command"]
        if parsed_step.get("output"):
            step_entry["output"] = parsed_step["output"]
        if parsed_step.get("fullText"):
            step_entry["fullText"] = parsed_step["fullText"]
        if ts_val > 0.0:
            step_entry["startedAt"] = float(ts_val)
        if parsed_step.get("elapsedMs") is not None:
            step_entry["elapsedMs"] = int(parsed_step["elapsedMs"])
        return step_entry

    def fetch_run_activity_segments(
        self,
        thread_id: str,
        run_id: str | None,
        message_positions: list[int | None],
        after_pos: int | None = None,
    ) -> list[tuple[dict[str, Any] | None, list[dict[str, Any]]]]:
        """Partition a run's activity steps & html_renders across distinct assistant_message positions."""
        bucket_count = max(1, len(message_positions))
        empty_res: list[tuple[dict[str, Any] | None, list[dict[str, Any]]]] = [
            (None, []) for _ in range(bucket_count)
        ]
        if not thread_id or not run_id:
            return empty_res
        try:
            args: dict[str, Any] = {
                "threadId": thread_id,
                "view": "activity",
                "limit": 100,
                "maxCharsPerItem": 20000,
            }
            if after_pos is not None:
                args["afterPosition"] = after_pos
            res = self.client.call_tool("t3_thread_read", args)
        except Exception:
            return empty_res
        items = res.get("items") if isinstance(res.get("items"), list) else []
        if not items:
            return empty_res
        if len(items) > 1 and all(isinstance(it, dict) and isinstance(it.get("position"), int) for it in items):
            items = sorted(items, key=lambda it: int(it["position"]))

        step_buckets: list[list[dict[str, Any]]] = [[] for _ in range(bucket_count)]
        render_buckets: list[list[dict[str, Any]]] = [[] for _ in range(bucket_count)]
        seen_ids: set[str] = set()
        seen_render_ids: set[str] = set()

        def _bucket_for(pos: Any) -> int:
            if bucket_count == 1 or not isinstance(pos, int):
                return bucket_count - 1
            for idx, mpos in enumerate(message_positions):
                if isinstance(mpos, int) and pos <= mpos:
                    return idx
            return bucket_count - 1

        for item in items:
            if not isinstance(item, dict):
                continue
            item_run_id = item.get("runId")
            if isinstance(item_run_id, str) and item_run_id and item_run_id != run_id:
                continue
            pos = item.get("position")
            bidx = _bucket_for(pos)
            render = extract_html_render_from_activity_item(item)
            if (
                render is not None
                and render["id"] not in seen_render_ids
                and len(render_buckets[bidx]) < MAX_HTML_RENDERS_PER_MSG
            ):
                seen_render_ids.add(render["id"])
                render_buckets[bidx].append(render)
            parsed_step = parse_t3_activity_step(item)
            if parsed_step is None:
                continue
            raw_id = item.get("itemId")
            item_id = str(raw_id) if isinstance(raw_id, str) and raw_id else (
                f"pos:{pos}" if isinstance(pos, int) else None
            )
            if item_id is not None:
                if item_id in seen_ids:
                    continue
                seen_ids.add(item_id)
            step_buckets[bidx].append(self._build_step_entry(parsed_step))

        return [
            (self._build_activity_trace_from_steps(step_buckets[i]), render_buckets[i])
            for i in range(bucket_count)
        ]

    def fetch_run_activity_bundle(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None = None,
    ) -> tuple[dict[str, Any] | None, list[dict[str, Any]]]:
        """Best-effort: build `(progress_trace, html_renders)` for a completed T3 run."""
        segments = self.fetch_run_activity_segments(thread_id, run_id, [None], after_pos=after_pos)
        return segments[0]

    def fetch_run_activity_trace(
        self,
        thread_id: str,
        run_id: str | None,
        after_pos: int | None = None,
    ) -> dict[str, Any] | None:
        """Best-effort: build a persisted progress trace dict for a completed T3 run."""
        trace, _ = self.fetch_run_activity_bundle(thread_id, run_id, after_pos)
        return trace

    @staticmethod
    def _extract_wait_state(
        waited: dict[str, Any],
        target_run_id: str | None,
        prev_latest_run_id: str | None,
    ) -> tuple[str | None, str, bool, str, bool]:
        """Return (resolved_run_id, status, timed_out, error_detail, is_stale)."""
        run_obj = waited.get("run") if isinstance(waited.get("run"), dict) else {}
        thread_obj = waited.get("thread") if isinstance(waited.get("thread"), dict) else {}

        resolved_run_id = target_run_id
        reported_run_id: str | None = None
        for cand in (
            waited.get("runId"),
            run_obj.get("runId"),
            thread_obj.get("activeRunId"),
            thread_obj.get("latestRunId"),
        ):
            if isinstance(cand, str) and cand.strip():
                cand_s = cand.strip()
                if reported_run_id is None:
                    reported_run_id = cand_s
                if not resolved_run_id and cand_s != prev_latest_run_id:
                    resolved_run_id = cand_s

        err_detail = ""
        for err_val in (
            waited.get("error"),
            waited.get("errorMessage"),
            run_obj.get("error"),
            run_obj.get("errorMessage"),
        ):
            if isinstance(err_val, str) and err_val.strip():
                err_detail = err_val.strip()
                break
            if isinstance(err_val, dict):
                msg = err_val.get("message")
                if isinstance(msg, str) and msg.strip():
                    err_detail = msg.strip()
                    break

        timed_out = bool(waited.get("timedOut") or waited.get("timed_out"))
        raw_status = str(
            run_obj.get("status")
            or waited.get("status")
            or thread_obj.get("status")
            or ""
        ).strip().lower()
        if timed_out or raw_status in ("timeout", "timed_out"):
            return resolved_run_id, "running", True, err_detail, False

        if not resolved_run_id:
            if prev_latest_run_id and reported_run_id == prev_latest_run_id:
                return None, "running", False, "", True
            if raw_status == "idle":
                return None, "running", False, "", True

        if (
            resolved_run_id
            and prev_latest_run_id
            and reported_run_id == prev_latest_run_id
            and resolved_run_id != prev_latest_run_id
        ):
            return resolved_run_id, "running", False, "", True

        recent_runs = waited.get("recentRuns") if isinstance(waited.get("recentRuns"), list) else []
        if resolved_run_id:
            for run in recent_runs:
                if isinstance(run, dict) and run.get("runId") == resolved_run_id:
                    r_status = str(run.get("status") or "").strip().lower()
                    if r_status:
                        return resolved_run_id, r_status, False, err_detail, False

        return resolved_run_id, raw_status, False, err_detail, False

    def _upload_t3_attachments(
        self, attachments: list[dict[str, Any]] | None
    ) -> tuple[list[dict[str, Any]], list[str]]:
        t3_atts: list[dict[str, Any]] = []
        fallback_paths: list[str] = []
        for att in attachments or []:
            if not isinstance(att, dict):
                continue
            path = att.get("path")
            if not isinstance(path, str) or not path:
                continue
            try:
                uploaded = self.client.upload_attachment(
                    path,
                    name=att.get("name") if isinstance(att.get("name"), str) else None,
                    mime_type=att.get("mime_type") if isinstance(att.get("mime_type"), str) else None,
                    kind=att.get("kind") if isinstance(att.get("kind"), str) else None,
                )
                t3_atts.append(uploaded)
            except Exception:
                fallback_paths.append(path)
        return t3_atts, fallback_paths

    def steer(
        self,
        text: str,
        *,
        attachments: list[dict[str, Any]] | None = None,
        thread_id: str | None = None,
    ) -> dict[str, Any]:
        """Deliver a mid-turn steering update to the active persistent T3 thread."""
        tid = (thread_id or "").strip()
        if not tid:
            state = self._read_thread_state()
            raw_tid = state.get("thread_id")
            tid = raw_tid.strip() if isinstance(raw_tid, str) else ""
        if not tid:
            raise RuntimeError(f"No active {self.engine_label} thread to steer")

        all_paths = [
            str(a["path"])
            for a in (attachments or [])
            if isinstance(a, dict) and isinstance(a.get("path"), str) and a["path"]
        ]
        steer_text = _append_attachment_paths(text, all_paths)
        if not steer_text.strip():
            raise RuntimeError("Cannot steer with empty message")

        res = self.client.call_tool(
            "t3_thread_send",
            {
                "threadId": tid,
                "message": steer_text,
                "mode": "steer",
            },
        )
        return res if isinstance(res, dict) else {}

    def interrupt(
        self,
        *,
        thread_id: str | None = None,
        reason: str = "Stopped by user from PC Control Chat",
    ) -> dict[str, Any]:
        """Interrupt the active run on the persistent T3 thread."""
        tid = (thread_id or "").strip() or (self.active_thread_id() or "")
        if not tid:
            return {"interrupted": False, "threadId": None}
        args: dict[str, Any] = {"threadId": tid}
        if reason:
            args["reason"] = reason
        res = self.client.call_tool("t3_thread_interrupt", args)
        return res if isinstance(res, dict) else {}

    def promote_queued_run(
        self,
        *,
        thread_id: str,
        queued_run_id: str,
        target_run_id: str | None = None,
    ) -> dict[str, Any]:
        """Promote an already-submitted T3 queued run to steer the currently active run."""
        tid = thread_id.strip()
        qrid = queued_run_id.strip()
        trid = (target_run_id or "").strip()
        if not tid or not qrid:
            raise RuntimeError("thread_id and queued_run_id are required")
        if not trid:
            try:
                head = self.client.call_tool(
                    "t3_thread_read",
                    {"threadId": tid, "view": "activity", "limit": 1},
                )
                head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
                cand = head_thread.get("activeRunId") or head_thread.get("latestRunId")
                if isinstance(cand, str) and cand.strip() and cand.strip() != qrid:
                    trid = cand.strip()
            except Exception:
                pass
        args: dict[str, Any] = {
            "action": "promote_to_steer",
            "threadId": tid,
            "queuedRunId": qrid,
        }
        if trid:
            args["targetRunId"] = trid
        res = self.client.call_tool("t3_queue", args)
        return res if isinstance(res, dict) else {}

    def cancel_queued_run(
        self,
        *,
        thread_id: str,
        queued_run_id: str,
    ) -> dict[str, Any]:
        """Cancel an already-submitted T3 queued run before it starts running."""
        tid = thread_id.strip()
        qrid = queued_run_id.strip()
        if not tid or not qrid:
            raise RuntimeError("thread_id and queued_run_id are required")
        res = self.client.call_tool(
            "t3_queue",
            {
                "action": "cancel",
                "threadId": tid,
                "queuedRunId": qrid,
            },
        )
        return res if isinstance(res, dict) else {}

    def _find_absorbing_run(
        self,
        thread_id: str,
        *,
        cancelled_run_id: str | None,
        candidate_run_id: str | None,
        expected_texts: tuple[str, ...],
        after_pos: int | None,
    ) -> str | None:
        """Detect when a cancelled T3 queued run was steered/absorbed into another active run."""
        norm_targets = {t.strip() for t in expected_texts if isinstance(t, str) and t.strip()}
        if not thread_id or not norm_targets:
            return None
        for cur_after in ((after_pos, None) if after_pos is not None else (None,)):
            try:
                args: dict[str, Any] = {
                    "threadId": thread_id,
                    "view": "messages",
                    "limit": 50,
                    "maxCharsPerItem": 20000,
                }
                if cur_after is not None:
                    args["afterPosition"] = cur_after
                res = self.client.call_tool("t3_thread_read", args)
            except Exception:
                return None
            items = res.get("items") if isinstance(res.get("items"), list) else []
            if not items:
                continue
            matched_other: str | None = None
            for item in reversed(items):
                if not isinstance(item, dict):
                    continue
                if str(item.get("type") or "").strip().lower() != "user_message":
                    continue
                irid = str(item.get("runId") or "").strip()
                if not irid or irid == cancelled_run_id:
                    continue
                itext = str(item.get("text") or "").strip()
                if not itext:
                    continue
                if itext in norm_targets or any(t in itext or itext in t for t in norm_targets if len(t) >= 4):
                    if candidate_run_id and irid == candidate_run_id:
                        return irid
                    if matched_other is None:
                        matched_other = irid
            if matched_other:
                return matched_other
        return None

    def _wait_for_run_settle(
        self,
        thread_id: str,
        *,
        run_id: str | None,
        prev_latest_run_id: str | None,
        queued_run_id: str | None,
        active_run_id: str | None,
        is_t3_queued: bool,
        activity_pos: int,
        seen_activity_items: dict[str, str],
        deadline: float,
        on_step: Callable[..., None] | None,
        accepts_kw: bool,
        accepts_pos3: bool,
        notify_t3_state: Callable[..., None],
        get_promoted_run_id: Callable[[], str | None] | None,
        is_stopped: Callable[[], bool] | None,
        coordinator: T3RunCoordinator | None,
        session: _ActiveSendSession | None,
        on_unsolicited_runs: Callable[[str, list[dict[str, Any]]], None] | None,
        is_primary: bool,
        on_delta: Callable[..., None] | None = None,
        stream_state: dict[str, Any] | None = None,
        record_submitted: Callable[[str | None], None] | None = None,
        on_html_render: Callable[[dict[str, Any]], None] | None = None,
        seen_html_renders: dict[str, int] | None = None,
        accepts_meta: bool = False,
        on_assistant_message: Callable[[dict[str, Any]], Any] | None = None,
        seen_finalized_messages: set[str] | None = None,
        accepts_delta_key: bool = False,
        wait_pending_queue_op: Callable[[], None] | None = None,
        expected_user_texts: tuple[str, ...] = (),
        start_pos: int | None = None,
        hard_deadline: float | None = None,
        has_pending_input: Callable[[], bool] | None = None,
    ) -> tuple[str | None, str, dict[str, Any], int]:
        """Block via `t3_thread_wait` with decoupled 100-250ms activity/delta/mid-turn polling until `run_id` settles."""
        last_waited: dict[str, Any] = {}
        poll_lock = threading.RLock()
        eff_hard_deadline = (
            float(hard_deadline)
            if hard_deadline is not None
            else max(float(deadline), time.monotonic() + self.max_timeout)
        )
        prev_t3_active_run_id: str | None = (
            active_run_id if (is_t3_queued and active_run_id and active_run_id != run_id) else None
        )

        def _redirect_to_run(new_rid: str, *, steered: bool = False, old_rid: str | None = None) -> None:
            nonlocal run_id, queued_run_id, active_run_id, prev_t3_active_run_id, is_t3_queued, prev_latest_run_id
            if old_rid and old_rid != new_rid and coordinator is not None:
                coordinator.delivery_store.clear_submitted(thread_id, old_rid)
            run_id = new_rid
            queued_run_id = None
            active_run_id = new_rid
            prev_t3_active_run_id = None
            is_t3_queued = False
            if prev_latest_run_id == run_id:
                prev_latest_run_id = None
            with poll_lock:
                shared_state["run_id"] = run_id
                shared_state["prev_latest_run_id"] = prev_latest_run_id
            if record_submitted is not None:
                record_submitted(run_id)
            if coordinator is not None and session is not None:
                pre = coordinator.register_run(session, run_id, is_primary=is_primary)
                if pre and on_unsolicited_runs is not None:
                    on_unsolicited_runs(thread_id, pre)
            notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued, steered=steered)

        def _recover_prev_active_before_unqueue(waited_payload: dict[str, Any]) -> None:
            nonlocal prev_t3_active_run_id
            prev_rid = prev_t3_active_run_id
            prev_t3_active_run_id = None
            if not prev_rid or prev_rid == run_id or coordinator is None or on_unsolicited_runs is None:
                return
            is_sub, _ = coordinator.delivery_store.get_submitted_user_id(thread_id, prev_rid)
            if not is_sub or coordinator.delivery_store.has_run(thread_id, prev_rid):
                return
            w_runs = waited_payload.get("recentRuns") if isinstance(waited_payload.get("recentRuns"), list) else []
            for r in w_runs:
                if isinstance(r, dict) and r.get("runId") == prev_rid:
                    st = str(r.get("status") or "").strip().lower()
                    if st in ("failed", "cancelled", "interrupted", "rolled_back"):
                        coordinator.delivery_store.clear_submitted(thread_id, prev_rid)
                        return
                    if st in _T3_IN_PROGRESS_STATUSES:
                        return
                    break
            on_unsolicited_runs(
                thread_id,
                [{"thread_id": thread_id, "run_id": prev_rid, "outcome": "completed", "sync": True}],
            )

        shared_state: dict[str, Any] = {
            "activity_pos": activity_pos,
            "run_id": run_id,
            "prev_latest_run_id": prev_latest_run_id,
            "allow_poll": True,
            "deadline": min(eff_hard_deadline, float(deadline)),
        }

        def _extend_deadline_locked(now_mono: float | None = None) -> float:
            now_m = time.monotonic() if now_mono is None else now_mono
            nxt = min(eff_hard_deadline, max(float(shared_state["deadline"]), now_m + self.timeout))
            shared_state["deadline"] = nxt
            return nxt

        def _snapshot_activity_progress() -> tuple[int, dict[str, str], str]:
            last_emitted = ""
            if isinstance(stream_state, dict):
                val = stream_state.get("last_emitted")
                if isinstance(val, str):
                    last_emitted = val
            return len(seen_activity_items), dict(seen_activity_items), last_emitted

        def _activity_advanced(
            prev_pos: int,
            new_pos: int,
            prev_snap: tuple[int, dict[str, str], str],
        ) -> bool:
            if new_pos > prev_pos:
                return True
            cur_snap = _snapshot_activity_progress()
            return cur_snap != prev_snap

        def _is_waiting_for_user_input(waited_payload: dict[str, Any] | None = None) -> bool:
            if has_pending_input is not None:
                try:
                    if has_pending_input():
                        return True
                except Exception:
                    pass
            if isinstance(waited_payload, dict) and waited_payload:
                if waited_payload.get("needsInput") or waited_payload.get("pendingInput") or waited_payload.get("pendingInputs"):
                    return True
                w_thread = waited_payload.get("thread")
                if isinstance(w_thread, dict) and (
                    w_thread.get("pendingInputs") or w_thread.get("needsInput") or w_thread.get("pendingInput")
                ):
                    return True
                w_run = waited_payload.get("run")
                if isinstance(w_run, dict):
                    rst = str(w_run.get("status") or "").strip().lower()
                    if rst in ("waiting_for_input", "needs_input", "paused_for_input", "awaiting_input"):
                        return True
            return False

        seen_done_activity_items: set[str] = set()
        stop_poller = threading.Event()
        poller_thread: threading.Thread | None = None

        has_activity_consumers = (
            on_step is not None
            or on_delta is not None
            or on_html_render is not None
            or on_assistant_message is not None
        )
        use_bg_poller = (
            has_activity_consumers
            and self.activity_poll_interval_s > 0.0
            and self.poll_wait_ms >= 500
        )

        if use_bg_poller:
            def _bg_poll_loop() -> None:
                # Short initial wait lets fast mock/already-settled calls finish without an extra RPC.
                base_delay = self.activity_poll_interval_s
                cur_delay = base_delay
                max_delay = max(base_delay, 1.0)
                first_delay = min(0.18, base_delay)
                if stop_poller.wait(first_delay):
                    return
                while not stop_poller.is_set():
                    if is_stopped is not None and is_stopped():
                        return
                    with poll_lock:
                        cur_deadline = float(shared_state["deadline"])
                        allow = bool(shared_state["allow_poll"])
                        cur_pos = int(shared_state["activity_pos"])
                        cur_rid = shared_state["run_id"]
                        cur_prev = shared_state["prev_latest_run_id"]
                    if time.monotonic() >= cur_deadline and not _is_waiting_for_user_input():
                        return
                    if allow:
                        prev_snap = _snapshot_activity_progress()
                        new_pos = self._poll_activity(
                            thread_id,
                            after_pos=cur_pos,
                            run_id=cur_rid,
                            prev_latest_run_id=cur_prev,
                            seen_items=seen_activity_items,
                            on_step=on_step,
                            accepts_kw=accepts_kw,
                            accepts_pos3=accepts_pos3,
                            on_delta=on_delta,
                            stream_state=stream_state,
                            on_html_render=on_html_render,
                            seen_html_renders=seen_html_renders,
                            accepts_meta=accepts_meta,
                            on_assistant_message=on_assistant_message,
                            seen_finalized_messages=seen_finalized_messages,
                            allow_finalize_assistant=True,
                            accepts_delta_key=accepts_delta_key,
                            seen_done_items=seen_done_activity_items,
                        )
                        with poll_lock:
                            advanced = _activity_advanced(shared_state["activity_pos"], new_pos, prev_snap)
                            if new_pos > shared_state["activity_pos"]:
                                shared_state["activity_pos"] = new_pos
                            if advanced:
                                _extend_deadline_locked()
                                cur_delay = base_delay
                            else:
                                cur_delay = min(max_delay, cur_delay * 1.5)
                    if stop_poller.wait(cur_delay):
                        return

            poller_thread = threading.Thread(
                target=_bg_poll_loop,
                name="pcapi-t3-act-poll",
                daemon=True,
            )
            poller_thread.start()

        try:
            while True:
                if is_stopped is not None and is_stopped():
                    with poll_lock:
                        activity_pos = int(shared_state["activity_pos"])
                    return run_id, "interrupted", last_waited, activity_pos

                promoted_id = get_promoted_run_id() if (is_primary and get_promoted_run_id is not None) else None
                if promoted_id and promoted_id != run_id:
                    _redirect_to_run(promoted_id, old_rid=run_id)

                waiting_input = _is_waiting_for_user_input(last_waited)
                with poll_lock:
                    if waiting_input:
                        _extend_deadline_locked()
                    cur_deadline = float(shared_state["deadline"])
                remaining_ms = int((cur_deadline - time.monotonic()) * 1000)
                if remaining_ms <= 0:
                    raise RuntimeError(f"Timed out waiting for {self.engine_label} reply")
                effective_wait_ms = max(self.poll_wait_ms, 5000) if use_bg_poller else self.poll_wait_ms
                wait_args: dict[str, Any] = {
                    "threadId": thread_id,
                    "timeoutMs": min(effective_wait_ms, remaining_ms),
                }
                if run_id:
                    wait_args["runId"] = run_id
                waited = self.client.call_tool("t3_thread_wait", wait_args)
                last_waited = waited if isinstance(waited, dict) else {}

                if is_stopped is not None and is_stopped():
                    with poll_lock:
                        activity_pos = int(shared_state["activity_pos"])
                    return run_id, "interrupted", last_waited, activity_pos

                # Check again in case promote_to_steer redirected us while t3_thread_wait was blocking.
                promoted_after = get_promoted_run_id() if (is_primary and get_promoted_run_id is not None) else None
                if promoted_after and promoted_after != run_id:
                    _redirect_to_run(promoted_after, old_rid=run_id)
                    continue

                waited_thread = last_waited.get("thread") if isinstance(last_waited.get("thread"), dict) else {}
                waited_run = last_waited.get("run") if isinstance(last_waited.get("run"), dict) else {}
                was_t3_queued_before = is_t3_queued
                prev_active_before = prev_t3_active_run_id or (
                    active_run_id if (active_run_id and active_run_id != run_id) else None
                )
                waited_active_rid = waited_thread.get("activeRunId")
                if isinstance(waited_active_rid, str) and waited_active_rid.strip():
                    waited_active_str = waited_active_rid.strip()
                    if waited_active_str != run_id:
                        active_run_id = waited_active_str
                        prev_active_before = waited_active_str
                        if is_t3_queued:
                            prev_t3_active_run_id = waited_active_str
                    elif is_t3_queued:
                        _recover_prev_active_before_unqueue(last_waited)
                        is_t3_queued = False
                        queued_run_id = None
                        active_run_id = run_id
                        notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)

                prev_run_id = run_id
                run_id, status, timed_out, err_detail, is_stale = self._extract_wait_state(
                    last_waited, run_id, prev_latest_run_id
                )
                with poll_lock:
                    shared_state["run_id"] = run_id
                    shared_state["allow_poll"] = not is_stale
                if run_id and run_id != prev_run_id:
                    if is_primary and record_submitted is not None:
                        record_submitted(run_id)
                    if coordinator is not None and session is not None:
                        pre = coordinator.register_run(session, run_id, is_primary=is_primary)
                        if pre and on_unsolicited_runs is not None:
                            on_unsolicited_runs(thread_id, pre)
                waited_run_status = str(waited_run.get("status") or last_waited.get("status") or "").strip().lower()
                if waited_run_status == "queued" and run_id:
                    if not is_t3_queued or queued_run_id != run_id:
                        is_t3_queued = True
                        queued_run_id = run_id
                        if active_run_id and active_run_id != run_id:
                            prev_t3_active_run_id = active_run_id
                        notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)
                elif is_t3_queued and status != "cancelled" and (
                    waited_run_status in ("running", "starting", "in_progress")
                    or status in _T3_TERMINAL_STATUSES
                    or status == "idle"
                ):
                    _recover_prev_active_before_unqueue(last_waited)
                    is_t3_queued = False
                    queued_run_id = None
                    active_run_id = run_id
                    notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)

                # If a queued run was cancelled, check for an in-flight steer/cancel op OR
                # external steer/absorption into an active run before treating it as an error.
                if status == "cancelled" and not timed_out and not is_stale and is_primary:
                    if wait_pending_queue_op is not None:
                        try:
                            wait_pending_queue_op()
                        except Exception:
                            pass
                    if is_stopped is not None and is_stopped():
                        with poll_lock:
                            activity_pos = int(shared_state["activity_pos"])
                        return run_id, "interrupted", last_waited, activity_pos
                    promoted_now = get_promoted_run_id() if get_promoted_run_id is not None else None
                    if promoted_now and promoted_now != run_id:
                        _redirect_to_run(promoted_now, old_rid=run_id)
                        continue
                    explicit_target: str | None = None
                    for raw_target in (
                        last_waited.get("promotedToRunId"),
                        last_waited.get("steeredToRunId"),
                        last_waited.get("absorbedIntoRunId"),
                        last_waited.get("targetRunId"),
                        waited_run.get("promotedToRunId"),
                        waited_run.get("steeredToRunId"),
                        waited_run.get("absorbedIntoRunId"),
                        waited_run.get("targetRunId"),
                    ):
                        if isinstance(raw_target, str) and raw_target.strip() and raw_target.strip() != run_id:
                            explicit_target = raw_target.strip()
                            break
                    if explicit_target:
                        _redirect_to_run(explicit_target, steered=True, old_rid=run_id)
                        continue
                    never_started = waited_run.get("startedAt") is None
                    if was_t3_queued_before or never_started:
                        absorbing = self._find_absorbing_run(
                            thread_id,
                            cancelled_run_id=run_id,
                            candidate_run_id=prev_active_before,
                            expected_texts=expected_user_texts,
                            after_pos=start_pos,
                        )
                        if absorbing and absorbing != run_id:
                            already_delivered = (
                                coordinator is not None
                                and coordinator.delivery_store.has_run(thread_id, absorbing)
                            )
                            _redirect_to_run(absorbing, steered=True, old_rid=run_id)
                            if already_delivered:
                                with poll_lock:
                                    activity_pos = int(shared_state["activity_pos"])
                                return absorbing, "absorbed_delivered", last_waited, activity_pos
                            continue

                run_settled_now = (
                    (not timed_out)
                    and (not is_stale)
                    and (not status or status in _T3_TERMINAL_STATUSES or status == "idle")
                )
                if has_activity_consumers and not is_stale:
                    with poll_lock:
                        cur_pos = int(shared_state["activity_pos"])
                        prev_snap = _snapshot_activity_progress()
                        polled_pos = self._poll_activity(
                            thread_id,
                            after_pos=cur_pos,
                            run_id=run_id,
                            prev_latest_run_id=prev_latest_run_id,
                            seen_items=seen_activity_items,
                            on_step=on_step,
                            accepts_kw=accepts_kw,
                            accepts_pos3=accepts_pos3,
                            on_delta=on_delta,
                            stream_state=stream_state,
                            on_html_render=on_html_render,
                            seen_html_renders=seen_html_renders,
                            accepts_meta=accepts_meta,
                            on_assistant_message=on_assistant_message,
                            seen_finalized_messages=seen_finalized_messages,
                            allow_finalize_assistant=(not run_settled_now),
                            accepts_delta_key=accepts_delta_key,
                            seen_done_items=seen_done_activity_items,
                        )
                        if _activity_advanced(cur_pos, polled_pos, prev_snap):
                            _extend_deadline_locked()
                        shared_state["activity_pos"] = polled_pos
                        activity_pos = polled_pos
                if _is_waiting_for_user_input(last_waited):
                    with poll_lock:
                        _extend_deadline_locked()
                if timed_out:
                    continue
                if is_stale:
                    if self.retry_delay > 0:
                        with poll_lock:
                            cur_dl = float(shared_state["deadline"])
                        time.sleep(min(self.retry_delay, max(0.0, cur_dl - time.monotonic())))
                    continue
                if status in ("failed", "cancelled", "interrupted", "rolled_back"):
                    raise RuntimeError(f"{self.engine_label} run {status}: {err_detail or status}")
                if not status or status in _T3_TERMINAL_STATUSES or status == "idle":
                    with poll_lock:
                        activity_pos = int(shared_state["activity_pos"])
                    return run_id, status, last_waited, activity_pos
        finally:
            stop_poller.set()
            if poller_thread is not None and poller_thread.is_alive():
                poller_thread.join(timeout=1.0)

    def _probe_next_run(
        self,
        thread_id: str,
        *,
        current_run_id: str | None,
        seen_run_ids: set[str],
        cur_msgs: _T3RunMessages,
        last_waited: dict[str, Any],
        deadline: float,
        coordinator: T3RunCoordinator | None,
        session: _ActiveSendSession | None,
        is_stopped: Callable[[], bool] | None,
    ) -> tuple[str | None, str]:
        """Check whether a follow-up run started after `current_run_id` settled."""
        deferred = coordinator.peek_deferred_runs(session) if (coordinator is not None and session is not None) else []
        waited_thread = last_waited.get("thread") if isinstance(last_waited.get("thread"), dict) else {}
        waited_runs = last_waited.get("recentRuns") if isinstance(last_waited.get("recentRuns"), list) else []

        cur_min_pos = cur_msgs.max_position
        cand, status = self._find_next_run(
            current_run_id,
            seen_run_ids,
            thread_obj=cur_msgs.thread or waited_thread,
            recent_runs=cur_msgs.recent_runs or waited_runs,
            items=cur_msgs.all_items,
            deferred_runs=deferred,
            min_position=cur_min_pos,
        )
        if cand:
            return cand, status

        if self.continuation_grace_s <= 0.0:
            return None, ""
        if is_stopped is not None and is_stopped():
            return None, ""

        grace = min(self.continuation_grace_s, max(0.0, deadline - time.monotonic()))
        if grace > 0.0:
            if session is not None:
                session.wake_event.wait(timeout=grace)
            else:
                time.sleep(grace)
        if is_stopped is not None and is_stopped():
            return None, ""

        deferred = coordinator.peek_deferred_runs(session) if (coordinator is not None and session is not None) else []
        cand, status = self._find_next_run(
            current_run_id,
            seen_run_ids,
            deferred_runs=deferred,
            min_position=cur_min_pos,
        )
        if cand:
            return cand, status

        try:
            head = self.client.call_tool(
                "t3_thread_read",
                {"threadId": thread_id, "view": "activity", "limit": 1},
            )
        except Exception:
            return None, ""
        head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
        head_runs = head.get("recentRuns") if isinstance(head.get("recentRuns"), list) else []
        head_items = head.get("items") if isinstance(head.get("items"), list) else []
        return self._find_next_run(
            current_run_id,
            seen_run_ids,
            thread_obj=head_thread,
            recent_runs=head_runs,
            items=head_items,
            deferred_runs=deferred,
            min_position=cur_min_pos,
        )

    def send(
        self,
        text: str,
        *,
        fresh: bool = False,
        attachments: list[dict[str, Any]] | None = None,
        on_step: Callable[..., None] | None = None,
        on_delta: Callable[..., None] | None = None,
        on_t3_state: Callable[[dict[str, Any]], None] | None = None,
        get_promoted_run_id: Callable[[], str | None] | None = None,
        coordinator: T3RunCoordinator | None = None,
        is_stopped: Callable[[], bool] | None = None,
        on_unsolicited_runs: Callable[[str, list[dict[str, Any]]], None] | None = None,
        user_id: str | None = None,
        on_html_render: Callable[[dict[str, Any]], None] | None = None,
        on_assistant_message: Callable[[dict[str, Any]], Any] | None = None,
        on_final_item: Callable[[dict[str, Any]], None] | None = None,
        wait_pending_queue_op: Callable[[], None] | None = None,
        has_pending_input: Callable[[], bool] | None = None,
    ) -> str:
        state = self._read_thread_state()
        thread_id = state.get("thread_id") if isinstance(state.get("thread_id"), str) else None
        needs_bootstrap = bool(state.get("needs_bootstrap"))
        start_pos: int | None = None
        prev_latest_run_id: str | None = None
        run_id: str | None = None
        send_returned_run_id: str | None = None
        queued_run_id: str | None = None
        active_run_id: str | None = None
        is_t3_queued = False
        session: _ActiveSendSession | None = None

        def _record_submitted(rid: str | None) -> None:
            if coordinator is not None and thread_id and rid:
                coordinator.delivery_store.record_submitted(thread_id, rid, user_id=user_id)

        def _notify_t3_state(
            rid: str | None = None,
            qrid: str | None = None,
            arid: str | None = None,
            queued: bool = False,
            *,
            steered: bool = False,
        ) -> None:
            if on_t3_state is None or not thread_id:
                return
            try:
                on_t3_state(
                    {
                        "thread_id": thread_id,
                        "run_id": rid,
                        "queued_run_id": qrid if queued else None,
                        "active_run_id": arid or (rid if not queued else None),
                        "queued": queued,
                        "steered": steered,
                    }
                )
            except Exception:
                pass

        all_paths = [
            str(a["path"])
            for a in (attachments or [])
            if isinstance(a, dict) and isinstance(a.get("path"), str) and a["path"]
        ]
        t3_attachments, fallback_paths = self._upload_t3_attachments(attachments)
        effective_text = _append_attachment_paths(text, fallback_paths)
        expected_user_texts = tuple(dict.fromkeys(t for t in (text.strip(), effective_text.strip()) if t))

        consumed_run_ids: list[str] = []
        consumed_message_ids: list[str] = []
        released_unsolicited_runs: list[str] = []
        observed_recent_runs: list[dict[str, Any]] = []
        chain_max_pos: int | None = None

        def _merge_recent_runs(runs: Any) -> None:
            if not isinstance(runs, list):
                return
            by_id: dict[str, dict[str, Any]] = {
                str(r.get("runId")).strip(): r
                for r in observed_recent_runs
                if isinstance(r, dict) and isinstance(r.get("runId"), str) and r.get("runId").strip()
            }
            for r in runs:
                if isinstance(r, dict) and isinstance(r.get("runId"), str) and r.get("runId").strip():
                    by_id[str(r["runId"]).strip()] = r
            observed_recent_runs[:] = list(by_id.values())

        try:
            if thread_id:
                if coordinator is not None:
                    session = coordinator.begin_send(thread_id)
                try:
                    cached_pos = (
                        coordinator.delivery_store.last_position(thread_id)
                        if coordinator is not None
                        else None
                    )
                    head_active_run_id: str | None = None
                    head_status = ""
                    if cached_pos is not None and not fresh:
                        # Fast path: reuse cached thread position and last known runId to skip a blocking pre-send read.
                        start_pos = int(cached_pos)
                        prev_latest_run_id = self._last_known_run_id.get(thread_id)
                    else:
                        head = self.client.call_tool(
                            "t3_thread_read",
                            {"threadId": thread_id, "view": "activity", "limit": 1},
                        )
                        head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
                        prev_rid = head_thread.get("latestRunId")
                        prev_latest_run_id = (
                            str(prev_rid).strip() if isinstance(prev_rid, str) and prev_rid.strip() else None
                        )
                        head_active = head_thread.get("activeRunId")
                        head_active_run_id = (
                            str(head_active).strip() if isinstance(head_active, str) and head_active.strip() else None
                        )
                        head_status = str(head_thread.get("status") or "").strip().lower()
                        items = head.get("items") if isinstance(head.get("items"), list) else []
                        if items and isinstance(items[0], dict) and isinstance(items[0].get("position"), int):
                            start_pos = int(items[0]["position"])
                        elif isinstance(head.get("nextPosition"), int):
                            start_pos = max(-1, int(head["nextPosition"]))
                        elif isinstance(head_thread.get("itemCount"), int):
                            start_pos = int(head_thread["itemCount"]) - 1

                    apply_boot = fresh or needs_bootstrap
                    if t3_attachments and not apply_boot:
                        att_args: dict[str, Any] = {
                            "threadId": thread_id,
                            "attachments": t3_attachments,
                        }
                        if effective_text:
                            att_args["message"] = effective_text
                        try:
                            sent = self.client.call_tool("t3_thread_send_attachments", att_args)
                        except RuntimeError as att_exc:
                            if _is_thread_missing_error(att_exc):
                                raise
                            # Fall back cleanly to plain message with [attachment: /abs/path].
                            fallback_msg = _append_attachment_paths(text, all_paths)
                            sent = self.client.call_tool(
                                "t3_thread_send",
                                {"threadId": thread_id, "message": fallback_msg, "mode": "queue"},
                            )
                    else:
                        msg_text = (
                            _append_attachment_paths(text, all_paths)
                            if (t3_attachments and apply_boot)
                            else effective_text
                        )
                        if apply_boot:
                            msg_text = self._apply_bootstrap(msg_text)
                        send_args: dict[str, Any] = {
                            "threadId": thread_id,
                            "message": msg_text,
                            "mode": "queue",
                        }
                        if fresh:
                            send_args["freshContext"] = True
                        sent = self.client.call_tool("t3_thread_send", send_args)
                        if needs_bootstrap:
                            state.pop("needs_bootstrap", None)
                            try:
                                self._write_thread_state(state)
                            except OSError:
                                pass

                    run_obj = sent.get("run") if isinstance(sent.get("run"), dict) else {}
                    raw_qrid = sent.get("queuedRunId") or run_obj.get("queuedRunId")
                    sent_queued_run_id = (
                        str(raw_qrid).strip() if isinstance(raw_qrid, str) and raw_qrid.strip() else None
                    )
                    raw_rid = sent.get("runId") or run_obj.get("runId")
                    sent_run_id = str(raw_rid).strip() if isinstance(raw_rid, str) and raw_rid.strip() else None
                    run_id = sent_run_id or sent_queued_run_id
                    send_returned_run_id = run_id
                    sent_status = str(sent.get("status") or run_obj.get("status") or "").strip().lower()
                    cand_active = sent.get("activeRunId") or sent.get("targetRunId") or head_active_run_id
                    active_run_id = (
                        str(cand_active).strip() if isinstance(cand_active, str) and cand_active.strip() else None
                    )
                    if (
                        not active_run_id
                        and head_status in _T3_IN_PROGRESS_STATUSES
                        and prev_latest_run_id
                        and prev_latest_run_id != run_id
                    ):
                        active_run_id = prev_latest_run_id
                    effective_qrid = sent_queued_run_id or (
                        sent_run_id if (sent_status == "queued" or bool(sent.get("queued"))) else None
                    )
                    if effective_qrid and (
                        sent_status == "queued"
                        or bool(sent.get("queued"))
                        or (
                            sent_queued_run_id is not None
                            and sent_status not in ("running", "in_progress", "completed", "done")
                        )
                        or (active_run_id is not None and active_run_id != effective_qrid)
                    ):
                        queued_run_id = effective_qrid
                        is_t3_queued = True
                    if coordinator is not None and session is not None and run_id:
                        _record_submitted(run_id)
                        pre = coordinator.register_run(session, run_id, is_primary=True)
                        if pre and on_unsolicited_runs is not None:
                            on_unsolicited_runs(thread_id, pre)
                    _notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)
                except RuntimeError as exc:
                    if _is_thread_missing_error(exc):
                        if coordinator is not None and session is not None:
                            coordinator.end_send(session)
                            session = None
                        thread_id = None
                        start_pos = None
                        prev_latest_run_id = None
                        run_id = None
                        send_returned_run_id = None
                        queued_run_id = None
                        active_run_id = None
                        is_t3_queued = False
                    else:
                        raise

            if not thread_id:
                project_id = (
                    state.get("project_id")
                    if isinstance(state.get("project_id"), str) and state.get("project_id")
                    else self._find_or_create_project()
                )
                model_sel = self._model_selection()
                launch_msg = self._apply_bootstrap(effective_text or "See attached file(s).")
                launch_args: dict[str, Any] = {
                    "projectId": project_id,
                    "title": self.thread_title,
                    "message": launch_msg,
                    "modelSelection": model_sel,
                    "runtimeMode": "full-access",
                    "interactionMode": "default",
                }
                if t3_attachments:
                    launch_args["attachments"] = t3_attachments
                launched = self.client.call_tool("t3_thread_launch", launch_args)
                thread_obj = launched.get("thread") if isinstance(launched.get("thread"), dict) else {}
                tid = launched.get("threadId") or thread_obj.get("threadId")
                if not tid:
                    raise RuntimeError("t3_thread_launch returned no threadId")
                thread_id = str(tid)
                run_obj = launched.get("run") if isinstance(launched.get("run"), dict) else {}
                rid = (
                    launched.get("runId")
                    or launched.get("queuedRunId")
                    or run_obj.get("runId")
                    or thread_obj.get("latestRunId")
                )
                run_id = str(rid) if rid else None
                send_returned_run_id = run_id
                active_run_id = run_id
                start_pos = -1
                prev_latest_run_id = None
                state.update(
                    {
                        "thread_id": thread_id,
                        "project_id": project_id,
                        "title": self.thread_title,
                        "instance_id": model_sel.get("instanceId"),
                    }
                )
                try:
                    self._write_thread_state(state)
                except OSError:
                    pass
                if coordinator is not None:
                    session = coordinator.begin_send(thread_id)
                    if run_id:
                        _record_submitted(run_id)
                        coordinator.register_run(session, run_id, is_primary=True)
                _notify_t3_state(run_id, queued_run_id, active_run_id, is_t3_queued)

            accepts_kw, accepts_pos3 = _callback_accepts_step_id(on_step)
            accepts_meta = _callback_accepts_kwarg(on_step, "meta")
            accepts_delta_key = _callback_accepts_kwarg(on_delta, "item_key") if on_delta is not None else False
            activity_pos = start_pos if start_pos is not None else -1
            seen_activity_items: dict[str, str] = {}
            seen_html_renders: dict[str, int] = {}
            seen_finalized_messages: set[str] = set()
            stream_state: dict[str, Any] = {"texts": {}, "last_emitted": "", "active_key": None}
            start_mono = time.monotonic()
            hard_deadline = start_mono + self.max_timeout
            deadline = min(hard_deadline, start_mono + self.timeout)
            delivered_midturn_any = [False]

            def _item_all_mids(it: dict[str, Any]) -> list[str]:
                raw_all = it.get("all_message_ids")
                if isinstance(raw_all, list) and raw_all:
                    return [str(m).strip() for m in raw_all if isinstance(m, str) and m.strip()]
                mid = it.get("message_id")
                return [str(mid).strip()] if isinstance(mid, str) and mid.strip() else []

            def _is_item_already_delivered(it: dict[str, Any]) -> bool:
                mids = _item_all_mids(it)
                if not mids:
                    return False
                if any(m in seen_finalized_messages for m in mids):
                    return True
                if coordinator is not None and thread_id and coordinator.delivery_store.has_any_message(thread_id, mids):
                    return True
                return False

            def _emit_midturn_callback(info: dict[str, Any]) -> None:
                if on_assistant_message is None:
                    return
                delivered = on_assistant_message(info)
                if delivered is not False:
                    delivered_midturn_any[0] = True

            def _flush_items_midturn(items_to_flush: list[dict[str, Any]], *, push_fcm: bool = True) -> None:
                if on_assistant_message is None or not thread_id:
                    return
                for it in items_to_flush:
                    if _is_item_already_delivered(it):
                        continue
                    it_text = str(it.get("text") or "").strip()
                    if not it_text:
                        continue
                    mids = _item_all_mids(it)
                    seen_finalized_messages.update(mids)
                    _emit_midturn_callback(
                        {
                            "thread_id": thread_id,
                            "run_id": it.get("run_id"),
                            "message_id": it.get("message_id"),
                            "all_message_ids": mids,
                            "item_id": it.get("item_id"),
                            "position": it.get("position"),
                            "text": it_text,
                            "push_fcm": push_fcm,
                        }
                    )

            run_id, wait_status, last_waited, activity_pos = self._wait_for_run_settle(
                thread_id,
                run_id=run_id,
                prev_latest_run_id=prev_latest_run_id,
                queued_run_id=queued_run_id,
                active_run_id=active_run_id,
                is_t3_queued=is_t3_queued,
                activity_pos=activity_pos,
                seen_activity_items=seen_activity_items,
                deadline=deadline,
                on_step=on_step,
                accepts_kw=accepts_kw,
                accepts_pos3=accepts_pos3,
                notify_t3_state=_notify_t3_state,
                get_promoted_run_id=get_promoted_run_id,
                is_stopped=is_stopped,
                coordinator=coordinator,
                session=session,
                on_unsolicited_runs=on_unsolicited_runs,
                is_primary=True,
                on_delta=on_delta,
                stream_state=stream_state,
                record_submitted=_record_submitted,
                on_html_render=on_html_render,
                seen_html_renders=seen_html_renders,
                accepts_meta=accepts_meta,
                on_assistant_message=_emit_midturn_callback if on_assistant_message is not None else None,
                seen_finalized_messages=seen_finalized_messages,
                accepts_delta_key=accepts_delta_key,
                wait_pending_queue_op=wait_pending_queue_op,
                expected_user_texts=expected_user_texts,
                start_pos=start_pos,
                hard_deadline=hard_deadline,
                has_pending_input=has_pending_input,
            )
            deadline = min(hard_deadline, max(deadline, time.monotonic() + self.timeout))
            _merge_recent_runs(last_waited.get("recentRuns"))
            if is_stopped is not None and is_stopped():
                return "(no response)"
            if wait_status == "absorbed_delivered":
                return ""

            if coordinator is not None and session is not None:
                coordinator.set_checking_continuation(session)

            cur_msgs = self._fetch_run_messages_with_retries(thread_id, run_id, start_pos)
            _merge_recent_runs(cur_msgs.recent_runs)
            seen_run_ids: set[str] = set()
            if prev_latest_run_id:
                seen_run_ids.add(prev_latest_run_id)
            if run_id:
                seen_run_ids.add(run_id)
                consumed_run_ids.append(run_id)
            consumed_message_ids.extend(cur_msgs.message_ids())
            chain_texts: list[str] = []
            primary_text = cur_msgs.joined_text()
            if primary_text:
                chain_texts.append(primary_text)
            pending_bubble_items: list[dict[str, Any]] = [
                it for it in cur_msgs.assistant_items if not _is_item_already_delivered(it)
            ]
            chain_max_pos = cur_msgs.max_position

            cur_run_id = run_id
            can_detect_unsolicited_race = (
                send_returned_run_id is None
                and bool(cur_run_id)
                and not cur_msgs.has_user_message
            )

            for _ in range(_MAX_CONTINUATION_RUNS):
                if is_stopped is not None and is_stopped():
                    break
                if coordinator is not None and session is not None:
                    coordinator.set_checking_continuation(session)

                next_run_id, next_status = self._probe_next_run(
                    thread_id,
                    current_run_id=cur_run_id,
                    seen_run_ids=seen_run_ids,
                    cur_msgs=cur_msgs,
                    last_waited=last_waited,
                    deadline=deadline,
                    coordinator=coordinator,
                    session=session,
                    is_stopped=is_stopped,
                )
                if not next_run_id:
                    break

                if coordinator is not None and coordinator.delivery_store.is_submitted_for_other_user(
                    thread_id, next_run_id, user_id
                ):
                    break

                probe_after = chain_max_pos if chain_max_pos is not None else start_pos
                next_msgs = self._fetch_run_messages(
                    thread_id, next_run_id, probe_after, allow_fallback_latest=False
                )
                _merge_recent_runs(next_msgs.recent_runs)

                if next_msgs.has_user_message:
                    if can_detect_unsolicited_race and cur_run_id:
                        # Our send returned no runId and the first run we observed had no
                        # user_message, while the immediately following run has one: the first
                        # run was a racing unsolicited run and next_run_id is our real user turn.
                        can_detect_unsolicited_race = False
                        racing_rid = cur_run_id
                        consumed_run_ids = [r for r in consumed_run_ids if r != racing_rid]
                        consumed_message_ids.clear()
                        chain_texts.clear()
                        pending_bubble_items.clear()
                        released_unsolicited_runs.append(racing_rid)
                        if coordinator is not None and session is not None:
                            coordinator.delivery_store.clear_submitted(thread_id, racing_rid)
                            coordinator.release_run(session, racing_rid)
                        if on_unsolicited_runs is not None:
                            on_unsolicited_runs(
                                thread_id,
                                [{"thread_id": thread_id, "run_id": racing_rid, "outcome": "completed"}],
                            )
                        seen_run_ids.add(next_run_id)
                        consumed_run_ids.append(next_run_id)
                        _record_submitted(next_run_id)
                        if coordinator is not None and session is not None:
                            coordinator.register_run(session, next_run_id, is_primary=True)
                        _notify_t3_state(next_run_id, None, next_run_id, False)
                        if next_status not in _T3_TERMINAL_STATUSES:
                            next_run_id, next_status, last_waited, activity_pos = self._wait_for_run_settle(
                                thread_id,
                                run_id=next_run_id,
                                prev_latest_run_id=racing_rid,
                                queued_run_id=None,
                                active_run_id=next_run_id,
                                is_t3_queued=False,
                                activity_pos=activity_pos,
                                seen_activity_items=seen_activity_items,
                                deadline=deadline,
                                on_step=on_step,
                                accepts_kw=accepts_kw,
                                accepts_pos3=accepts_pos3,
                                notify_t3_state=_notify_t3_state,
                                get_promoted_run_id=None,
                                is_stopped=is_stopped,
                                coordinator=coordinator,
                                session=session,
                                on_unsolicited_runs=on_unsolicited_runs,
                                is_primary=True,
                                on_delta=on_delta,
                                stream_state=stream_state,
                                record_submitted=_record_submitted,
                                on_html_render=on_html_render,
                                seen_html_renders=seen_html_renders,
                                accepts_meta=accepts_meta,
                                on_assistant_message=_emit_midturn_callback if on_assistant_message is not None else None,
                                seen_finalized_messages=seen_finalized_messages,
                                accepts_delta_key=accepts_delta_key,
                                hard_deadline=hard_deadline,
                                has_pending_input=has_pending_input,
                            )
                            deadline = min(hard_deadline, max(deadline, time.monotonic() + self.timeout))
                            _merge_recent_runs(last_waited.get("recentRuns"))
                            if is_stopped is not None and is_stopped():
                                break
                            next_msgs = self._fetch_run_messages_with_retries(
                                thread_id, next_run_id, probe_after
                            )
                            _merge_recent_runs(next_msgs.recent_runs)
                        else:
                            last_waited = {}
                            if not next_msgs.assistant_items:
                                next_msgs = self._fetch_run_messages_with_retries(
                                    thread_id, next_run_id, probe_after
                                )
                                _merge_recent_runs(next_msgs.recent_runs)
                        next_text = next_msgs.joined_text()
                        if next_text:
                            chain_texts.append(next_text)
                        pending_bubble_items.extend(
                            it for it in next_msgs.assistant_items if not _is_item_already_delivered(it)
                        )
                        consumed_message_ids.extend(next_msgs.message_ids())
                        if next_msgs.max_position is not None and (
                            chain_max_pos is None or next_msgs.max_position > chain_max_pos
                        ):
                            chain_max_pos = next_msgs.max_position
                        cur_run_id = next_run_id
                        cur_msgs = next_msgs
                        continue
                    # Next run belongs to a separate user message, not a continuation of ours.
                    break

                # Candidate continuation run (no user_message seen yet): deliver any finalized
                # bubbles from the completed run immediately so Ayush sees them live while the
                # continuation run works, then wait for the continuation to settle.
                if on_assistant_message is not None and pending_bubble_items:
                    _flush_items_midturn(pending_bubble_items, push_fcm=True)
                    pending_bubble_items.clear()

                can_detect_unsolicited_race = False
                seen_run_ids.add(next_run_id)
                if coordinator is not None and session is not None:
                    coordinator.consume_deferred_run(session, next_run_id)
                _notify_t3_state(next_run_id, None, next_run_id, False)

                if next_status in ("failed", "cancelled", "interrupted", "rolled_back"):
                    consumed_run_ids.append(next_run_id)
                    if not chain_texts and not delivered_midturn_any[0]:
                        raise RuntimeError(f"{self.engine_label} run {next_status}: {next_status}")
                    break
                if next_status not in _T3_TERMINAL_STATUSES:
                    next_run_id, next_status, last_waited, activity_pos = self._wait_for_run_settle(
                        thread_id,
                        run_id=next_run_id,
                        prev_latest_run_id=cur_run_id,
                        queued_run_id=None,
                        active_run_id=next_run_id,
                        is_t3_queued=False,
                        activity_pos=activity_pos,
                        seen_activity_items=seen_activity_items,
                        deadline=deadline,
                        on_step=on_step,
                        accepts_kw=accepts_kw,
                        accepts_pos3=accepts_pos3,
                        notify_t3_state=_notify_t3_state,
                        get_promoted_run_id=None,
                        is_stopped=is_stopped,
                        coordinator=coordinator,
                        session=session,
                        on_unsolicited_runs=on_unsolicited_runs,
                        is_primary=False,
                        on_delta=on_delta,
                        stream_state=stream_state,
                        on_html_render=on_html_render,
                        seen_html_renders=seen_html_renders,
                        accepts_meta=accepts_meta,
                        hard_deadline=hard_deadline,
                        has_pending_input=has_pending_input,
                        on_assistant_message=_emit_midturn_callback if on_assistant_message is not None else None,
                        seen_finalized_messages=seen_finalized_messages,
                        accepts_delta_key=accepts_delta_key,
                    )
                    _merge_recent_runs(last_waited.get("recentRuns"))
                    if is_stopped is not None and is_stopped():
                        break
                    next_msgs = self._fetch_run_messages_with_retries(
                        thread_id, next_run_id, probe_after
                    )
                    _merge_recent_runs(next_msgs.recent_runs)
                else:
                    last_waited = {}
                    if not next_msgs.assistant_items:
                        next_msgs = self._fetch_run_messages_with_retries(
                            thread_id, next_run_id, probe_after
                        )
                        _merge_recent_runs(next_msgs.recent_runs)

                if next_msgs.has_user_message:
                    # A separate queued user turn materialized its user_message right after we probed:
                    # do NOT swallow it into this reply; release it for its own delivery.
                    if next_run_id:
                        if coordinator is not None and session is not None:
                            coordinator.release_run(session, next_run_id)
                        released_unsolicited_runs.append(next_run_id)
                    break

                if next_run_id:
                    consumed_run_ids.append(next_run_id)
                next_text = next_msgs.joined_text()
                if next_text:
                    chain_texts.append(next_text)
                pending_bubble_items.extend(
                    it for it in next_msgs.assistant_items if not _is_item_already_delivered(it)
                )
                consumed_message_ids.extend(next_msgs.message_ids())
                if next_msgs.max_position is not None and (
                    chain_max_pos is None or next_msgs.max_position > chain_max_pos
                ):
                    chain_max_pos = next_msgs.max_position
                cur_run_id = next_run_id
                cur_msgs = next_msgs

            if cur_run_id and thread_id:
                self._last_known_run_id[thread_id] = cur_run_id

            if on_assistant_message is not None:
                undelivered = [it for it in pending_bubble_items if not _is_item_already_delivered(it)]
                if not undelivered:
                    return "" if delivered_midturn_any[0] else "(no response)"
                if len(undelivered) > 1:
                    _flush_items_midturn(undelivered[:-1], push_fcm=False)
                final_it = undelivered[-1]
                if on_final_item is not None:
                    try:
                        on_final_item(final_it)
                    except Exception:
                        pass
                return str(final_it.get("text") or "").strip() or ("" if delivered_midturn_any[0] else "(no response)")

            return "\n\n".join(chain_texts) or "(no response)"
        finally:
            if coordinator is not None and session is not None and thread_id:
                consumed_set_final = {
                    r.strip() for r in consumed_run_ids if isinstance(r, str) and r.strip()
                }
                pending_sub = coordinator.delivery_store.list_pending_submitted_runs(thread_id)
                if pending_sub and observed_recent_runs:
                    recent_by_id = {
                        str(r.get("runId")).strip(): str(r.get("status") or "").strip().lower()
                        for r in observed_recent_runs
                        if isinstance(r, dict) and isinstance(r.get("runId"), str) and r.get("runId").strip()
                    }
                    for sub_rid in pending_sub:
                        if sub_rid in consumed_set_final:
                            continue
                        st = recent_by_id.get(sub_rid)
                        if st == "completed":
                            if sub_rid not in released_unsolicited_runs:
                                released_unsolicited_runs.append(sub_rid)
                        elif st in ("failed", "cancelled", "interrupted", "rolled_back"):
                            coordinator.delivery_store.clear_submitted(thread_id, sub_rid)
                leftover = coordinator.end_send(
                    session,
                    consumed_run_ids=consumed_run_ids,
                    consumed_message_ids=consumed_message_ids,
                    max_position=chain_max_pos,
                    release_unsolicited_runs=released_unsolicited_runs,
                )
                if leftover and on_unsolicited_runs is not None:
                    on_unsolicited_runs(thread_id, leftover)


class T3GeminiAdapter(T3ThreadAdapter):
    """Dispatches chat turns to the active persistent Gemini T3 Code thread."""

    engine_key = "gemini"
    engine_label = "Gemini"
    thread_title = "PC Agent (App)"
    bootstrap_prompt = ""

    def __init__(
        self,
        *,
        client: T3Client | None = None,
        thread_file: str | None = None,
        threads_file: str | None = None,
        settings_file: str = GEMINI_SETTINGS_FILE,
        workdir: str = AGENT_WORKDIR,
        timeout: float = DISPATCH_TIMEOUT,
        max_timeout: float | None = None,
        poll_wait_ms: int = DEFAULT_T3_POLL_WAIT_MS,
        activity_poll_interval_s: float = DEFAULT_ACTIVITY_POLL_INTERVAL_S,
        retry_delay: float | None = None,
        continuation_grace_s: float | None = None,
    ) -> None:
        super().__init__(
            client=client,
            thread_file=thread_file,
            threads_file=threads_file,
            settings_file=settings_file,
            workdir=workdir,
            timeout=timeout,
            max_timeout=max_timeout,
            poll_wait_ms=poll_wait_ms,
            activity_poll_interval_s=activity_poll_interval_s,
            retry_delay=retry_delay,
            continuation_grace_s=continuation_grace_s,
        )

    def _model_selection(self) -> dict[str, Any]:
        return build_gemini_model_selection(self.settings_file)


class T3ClaudeAdapter(T3ThreadAdapter):
    """Dispatches chat turns to a persistent Claude T3 Code thread (claudeAgent)."""

    engine_key = "claude"
    engine_label = "Claude"
    thread_title = "PC Agent (Claude Chat)"
    bootstrap_prompt = CLAUDE_T3_BOOTSTRAP

    def __init__(
        self,
        *,
        client: T3Client | None = None,
        thread_file: str | None = None,
        threads_file: str | None = None,
        settings_file: str = CLAUDE_SETTINGS_FILE,
        workdir: str = AGENT_WORKDIR,
        timeout: float = DISPATCH_TIMEOUT,
        max_timeout: float | None = None,
        poll_wait_ms: int = DEFAULT_T3_POLL_WAIT_MS,
        activity_poll_interval_s: float = DEFAULT_ACTIVITY_POLL_INTERVAL_S,
        retry_delay: float | None = None,
        continuation_grace_s: float | None = None,
    ) -> None:
        super().__init__(
            client=client,
            thread_file=thread_file,
            threads_file=threads_file,
            settings_file=settings_file,
            workdir=workdir,
            timeout=timeout,
            max_timeout=max_timeout,
            poll_wait_ms=poll_wait_ms,
            activity_poll_interval_s=activity_poll_interval_s,
            retry_delay=retry_delay,
            continuation_grace_s=continuation_grace_s,
        )

    def _model_selection(self) -> dict[str, Any]:
        return build_claude_model_selection(self.settings_file)


class T3KiroAdapter(T3ThreadAdapter):
    """Dispatches chat turns to a persistent Kiro T3 Code thread (kiro / kiro-*)."""

    engine_key = "kiro"
    engine_label = "Kiro"
    thread_title = "PC Agent (Kiro Chat)"
    bootstrap_prompt = KIRO_T3_BOOTSTRAP

    def __init__(
        self,
        *,
        client: T3Client | None = None,
        thread_file: str | None = None,
        threads_file: str | None = None,
        settings_file: str = KIRO_SETTINGS_FILE,
        workdir: str = AGENT_WORKDIR,
        timeout: float = DISPATCH_TIMEOUT,
        max_timeout: float | None = None,
        poll_wait_ms: int = DEFAULT_T3_POLL_WAIT_MS,
        activity_poll_interval_s: float = DEFAULT_ACTIVITY_POLL_INTERVAL_S,
        retry_delay: float | None = None,
        continuation_grace_s: float | None = None,
    ) -> None:
        super().__init__(
            client=client,
            thread_file=thread_file,
            threads_file=threads_file,
            settings_file=settings_file,
            workdir=workdir,
            timeout=timeout,
            max_timeout=max_timeout,
            poll_wait_ms=poll_wait_ms,
            activity_poll_interval_s=activity_poll_interval_s,
            retry_delay=retry_delay,
            continuation_grace_s=continuation_grace_s,
        )

    def _model_selection(self) -> dict[str, Any]:
        return build_kiro_model_selection(self.settings_file)


class T3CodexAdapter(T3ThreadAdapter):
    """Dispatches chat turns to a persistent Codex T3 Code thread (codex / codex-*)."""

    engine_key = "codex"
    engine_label = "Codex"
    thread_title = "PC Agent (Codex Chat)"
    bootstrap_prompt = CODEX_T3_BOOTSTRAP

    def __init__(
        self,
        *,
        client: T3Client | None = None,
        thread_file: str | None = None,
        threads_file: str | None = None,
        settings_file: str = CODEX_SETTINGS_FILE,
        workdir: str = AGENT_WORKDIR,
        timeout: float = DISPATCH_TIMEOUT,
        max_timeout: float | None = None,
        poll_wait_ms: int = DEFAULT_T3_POLL_WAIT_MS,
        activity_poll_interval_s: float = DEFAULT_ACTIVITY_POLL_INTERVAL_S,
        retry_delay: float | None = None,
        continuation_grace_s: float | None = None,
    ) -> None:
        super().__init__(
            client=client,
            thread_file=thread_file,
            threads_file=threads_file,
            settings_file=settings_file,
            workdir=workdir,
            timeout=timeout,
            max_timeout=max_timeout,
            poll_wait_ms=poll_wait_ms,
            activity_poll_interval_s=activity_poll_interval_s,
            retry_delay=retry_delay,
            continuation_grace_s=continuation_grace_s,
        )

    def _model_selection(self) -> dict[str, Any]:
        return build_codex_model_selection(self.settings_file)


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


# ---------------------------------------------------------------- T3 Run Event Watcher


def _extract_pending_background_tasks(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []
    for item in items:
        if not isinstance(item, dict):
            continue
        task_id = str(item.get("taskId") or item.get("id") or "").strip() or None
        raw_title = (
            item.get("description")
            or item.get("title")
            or item.get("label")
            or item.get("name")
            or item.get("command")
            or ""
        )
        title = _clip(str(raw_title).strip(), 120) if raw_title else ""
        kind = str(item.get("kind") or item.get("type") or "").strip().lower() or None
        thread_id = str(
            item.get("childThreadId") or item.get("threadId") or item.get("thread_id") or ""
        ).strip() or None
        link = str(item.get("link") or item.get("url") or "").strip() or None
        model = str(item.get("model") or "").strip() or None
        started_at = None
        for k in ("startedAt", "createdAt", "requestedAt", "t"):
            ts = _extract_epoch_seconds(item.get(k))
            if ts is not None:
                started_at = ts
                break
        if not title and not task_id and not thread_id:
            continue
        out.append(
            {
                "task_id": task_id,
                "title": title or ("Background agent" if kind == "subagent" else "Background task"),
                "kind": kind,
                "thread_id": thread_id,
                "link": link,
                "model": model,
                "started_at": started_at,
            }
        )
    return out


# ---------------------------------------------------------------- Pending input (questions & secrets)

_TERMINAL_RUN_STATUSES = {"completed", "failed", "cancelled", "interrupted", "rolled_back", "superseded"}
_SECRET_ITEM_PREFIX = "turn-item:secret-request:"
_MAX_SECRET_VALUE_LEN = 16 * 1024


def _first_line(text: Any, limit: int = 140) -> str:
    if not isinstance(text, str):
        return ""
    for line in text.splitlines():
        s = line.strip()
        if s:
            return _clip(s, limit)
    return ""


def _latest_activity_step(items: Any) -> str | None:
    """1-line summary of a thread's newest activity item (for background agent rows)."""
    if not isinstance(items, list):
        return None
    cands = [it for it in items if isinstance(it, dict)]
    if not cands:
        return None
    cands.sort(key=lambda it: it.get("position") if isinstance(it.get("position"), int) else -1)
    it = cands[-1]
    itype = str(it.get("type") or "").strip().lower()
    title = str(it.get("title") or "").strip()
    text = it.get("text") if isinstance(it.get("text"), str) else ""
    if itype == "secret_request":
        return _clip(f"Waiting for secret: {title or 'value'}", 140)
    if itype == "user_input_request":
        return "Waiting for your answer"
    if itype == "command_execution":
        cmd = _first_line(it.get("input") if isinstance(it.get("input"), str) else text, 140)
        if cmd.startswith("$ "):
            cmd = cmd[2:].strip()
        return _clip(f"$ {cmd}", 140) if cmd else (title or "Running command")
    if itype in ("assistant_message", "reasoning"):
        line = _first_line(text, 140)
        return line or ("Thinking…" if itype == "reasoning" else None)
    line = _first_line(text, 140)
    if title and line and line.lower() != title.lower():
        return _clip(f"{title}: {line}", 140)
    return title or line or None


def _question_input(detail: dict[str, Any], thread_id: str, request_id: str, *, thread_title: str | None,
                    is_child: bool) -> dict[str, Any] | None:
    raw_qs = detail.get("questions") if isinstance(detail.get("questions"), list) else []
    questions: list[dict[str, Any]] = []
    for idx, q in enumerate(raw_qs):
        if not isinstance(q, dict):
            continue
        text = str(q.get("question") or q.get("prompt") or "").strip()
        if not text:
            continue
        opts: list[dict[str, Any]] = []
        for o in q.get("options") if isinstance(q.get("options"), list) else []:
            if isinstance(o, dict) and str(o.get("label") or "").strip():
                label = str(o["label"]).strip()
                opt: dict[str, Any] = {"label": label}
                if str(o.get("description") or "").strip():
                    opt["description"] = str(o["description"]).strip()
                if isinstance(o.get("value"), str) and o["value"].strip():
                    opt["value"] = o["value"].strip()
                opts.append(opt)
            elif isinstance(o, str) and o.strip():
                opts.append({"label": o.strip()})
        entry: dict[str, Any] = {
            "id": str(q.get("id") or idx),
            "header": str(q.get("header") or "").strip() or None,
            "question": text,
            "options": opts,
            "multiSelect": bool(q.get("multiSelect")),
            "allowCustomAnswer": q.get("allowCustomAnswer") is not False,
            "required": q.get("required") is not False,
        }
        if isinstance(q.get("minSelections"), int):
            entry["minSelections"] = q["minSelections"]
        questions.append(entry)
    if not questions:
        return None
    return {
        "id": f"question:{thread_id}:{request_id}",
        "kind": "question",
        "threadId": thread_id,
        "requestId": request_id,
        "threadTitle": thread_title,
        "isChild": is_child,
        "questions": questions,
    }


def _secret_input_from_item(item: dict[str, Any], thread_id: str, *, thread_title: str | None,
                            is_child: bool) -> dict[str, Any] | None:
    tid = str(item.get("id") or item.get("itemId") or "").strip()
    if not tid:
        return None
    fields_out: list[dict[str, Any]] = []
    for f in item.get("fields") if isinstance(item.get("fields"), list) else []:
        if not isinstance(f, dict) or not str(f.get("name") or "").strip():
            continue
        fields_out.append(
            {
                "name": str(f["name"]).strip(),
                "label": str(f.get("label") or f["name"]).strip(),
                "placeholder": str(f.get("placeholder") or "").strip() or None,
                "secret": f.get("secret") is not False,
                "optional": f.get("optional") is True,
            }
        )
    url = str(item.get("url") or "").strip()
    if url and not re.match(r"^https?://\S+$", url):
        url = ""
    label = str(item.get("label") or item.get("title") or "").strip() or "Secret"
    reason = item.get("reason")
    if not isinstance(reason, str):
        txt = str(item.get("text") or "")
        reason = "" if txt.startswith("Asked the user for") else txt
    return {
        "id": f"secret:{thread_id}:{tid}",
        "kind": "secret",
        "threadId": thread_id,
        "requestId": tid,
        "threadTitle": thread_title,
        "isChild": is_child,
        "label": _clip(label, 200),
        "reason": _clip(reason.strip(), 2000) if reason else "",
        "url": url or None,
        "placeholder": str(item.get("placeholder") or "").strip() or None,
        "fields": fields_out,
        "createdAt": _extract_epoch_seconds(item.get("startedAt") or item.get("updatedAt")),
    }


def _pending_secret_items(projection: dict[str, Any]) -> list[dict[str, Any]]:
    """Secret cards still waiting on the user: pending + waiting + owning run not terminal."""
    runs = projection.get("runs") if isinstance(projection.get("runs"), list) else []
    run_status = {str(r.get("id")): str(r.get("status") or "") for r in runs if isinstance(r, dict)}
    out: list[dict[str, Any]] = []
    for it in projection.get("turnItems") if isinstance(projection.get("turnItems"), list) else []:
        if not isinstance(it, dict) or it.get("type") != "secret_request":
            continue
        if it.get("secretStatus") != "pending" or it.get("status") != "waiting":
            continue
        rid = str(it.get("runId") or "")
        if not rid or run_status.get(rid, "running") in _TERMINAL_RUN_STATUSES:
            continue
        out.append(it)
    return out


def _build_secret_answer(entry: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
    """Validate a phone secret answer against the card and build T3's `SecretRequestAnswerInput.answer`.

    Raises ValueError with a message that never includes the submitted values.
    """
    action = str(body.get("action") or body.get("type") or "save").strip().lower()
    if action == "decline":
        return {"type": "decline"}
    if action != "save":
        raise ValueError("action must be save or decline")
    fields = entry.get("fields") if isinstance(entry.get("fields"), list) else []
    if not fields:
        secret = body.get("secret")
        if not isinstance(secret, str) or not secret:
            raise ValueError("secret is required")
        if len(secret) > _MAX_SECRET_VALUE_LEN:
            raise ValueError("secret is too long")
        return {"type": "save", "secret": secret}
    raw_values = body.get("values")
    if not isinstance(raw_values, dict):
        raise ValueError("values must be an object")
    known = {str(f.get("name")): f for f in fields if isinstance(f, dict)}
    for k in raw_values:
        if k not in known:
            raise ValueError("values has an unknown field")
    values: dict[str, str] = {}
    for name, f in known.items():
        v = raw_values.get(name)
        if v is None or v == "":
            if not f.get("optional"):
                raise ValueError(f"{f.get('label') or name} is required")
            continue
        if not isinstance(v, str):
            raise ValueError(f"{f.get('label') or name} must be text")
        if len(v) > _MAX_SECRET_VALUE_LEN:
            raise ValueError(f"{f.get('label') or name} is too long")
        values[name] = v
    if not values:
        raise ValueError("at least one value is required")
    return {"type": "save", "values": values}


def _pending_inputs_sig(inputs: list[dict[str, Any]]) -> tuple[str, ...]:
    return tuple(sorted(str(i.get("id")) for i in inputs if isinstance(i, dict)))


def _busy_emit_sig(info: dict[str, Any] | None) -> tuple[Any, ...]:
    if not isinstance(info, dict) or not info.get("busy"):
        return (False, None, None, ())
    tasks = info.get("background_tasks") if isinstance(info.get("background_tasks"), list) else []
    task_sig = tuple(
        (t.get("task_id"), t.get("title"), t.get("thread_id"))
        for t in tasks
        if isinstance(t, dict)
    )
    return (True, info.get("busy_kind"), info.get("reason"), task_sig)


def _extract_t3_thread_busy_info(res: Any) -> dict[str, Any]:
    """Parse a `t3_thread_read` payload into external T3 busy state, reason, and start epoch."""
    if not isinstance(res, dict):
        return {
            "busy": False,
            "busy_kind": None,
            "reason": None,
            "active_run_id": None,
            "latest_run_id": None,
            "pending_bg_tasks": 0,
            "background_tasks": [],
            "busy_since": None,
        }
    thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
    raw_status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
    raw_work_state = str(thread_obj.get("workState") or res.get("workState") or "").strip().lower()
    active_run_id = str(thread_obj.get("activeRunId") or res.get("activeRunId") or "").strip() or None
    latest_run_id = str(thread_obj.get("latestRunId") or res.get("latestRunId") or "").strip() or None

    pending_bg_count = 0
    pending_bg_items: list[dict[str, Any]] = []
    for cand in (
        thread_obj.get("pendingBackgroundTasks"),
        res.get("pendingBackgroundTasks"),
        thread_obj.get("pendingBackgroundTaskCount"),
        res.get("pendingBackgroundTaskCount"),
    ):
        if isinstance(cand, list):
            pending_bg_count = max(pending_bg_count, len(cand))
            if not pending_bg_items:
                pending_bg_items = [x for x in cand if isinstance(x, dict)]
        elif isinstance(cand, int) and not isinstance(cand, bool) and cand > 0:
            pending_bg_count = max(pending_bg_count, cand)

    busy = (
        bool(active_run_id)
        or raw_status in _T3_IN_PROGRESS_STATUSES
        or raw_work_state in ("working", "waiting_for_children")
        or pending_bg_count > 0
    )
    if not busy:
        return {
            "busy": False,
            "busy_kind": None,
            "reason": None,
            "active_run_id": None,
            "latest_run_id": latest_run_id,
            "pending_bg_tasks": 0,
            "background_tasks": [],
            "busy_since": None,
        }

    bg_tasks = _extract_pending_background_tasks(pending_bg_items)

    recent_runs_raw = res.get("recentRuns")
    if not isinstance(recent_runs_raw, list):
        recent_runs_raw = thread_obj.get("recentRuns")
    recent_runs = [r for r in recent_runs_raw if isinstance(r, dict)] if isinstance(recent_runs_raw, list) else []

    def _find_run(target_id: str | None) -> dict[str, Any] | None:
        if target_id:
            for r in recent_runs:
                if str(r.get("runId") or r.get("id") or "").strip() == target_id:
                    return r
        return recent_runs[0] if recent_runs else None

    def _first_ts(obj: dict[str, Any] | None, keys: tuple[str, ...]) -> float | None:
        if not isinstance(obj, dict):
            return None
        for k in keys:
            ts = _extract_epoch_seconds(obj.get(k))
            if ts is not None:
                return ts
        return None

    busy_since: float | None = None
    busy_kind: str
    bg_tasks_out: list[dict[str, Any]]
    if active_run_id:
        busy_kind = "running"
        reason = "Agent is working…"
        # Keep background agents visible while the main agent is also streaming its own turn.
        bg_tasks_out = bg_tasks
        active_run = _find_run(active_run_id)
        busy_since = (
            _first_ts(active_run, ("startedAt", "requestedAt", "createdAt"))
            or _first_ts(thread_obj, ("updatedAt",))
            or _first_ts(res, ("updatedAt",))
        )
    elif pending_bg_count > 0 or raw_work_state == "waiting_for_children":
        busy_kind = "waiting_for_children"
        bg_tasks_out = bg_tasks
        named_titles = [
            t["title"]
            for t in bg_tasks
            if t.get("title") and t["title"] not in ("Background agent", "Background task")
        ]
        if len(named_titles) == 1 and pending_bg_count <= 1:
            reason = f"Waiting on {named_titles[0]}"
        elif len(named_titles) >= 1 and pending_bg_count > 1:
            reason = f"Waiting on {pending_bg_count} background agents · {named_titles[0]}"
        else:
            reason = (
                "Waiting on background task…"
                if pending_bg_count <= 1
                else f"Waiting on {pending_bg_count} background tasks…"
            )
        task_starts = [
            ts
            for item in pending_bg_items
            for ts in (_first_ts(item, ("startedAt", "createdAt", "requestedAt", "t")),)
            if ts is not None
        ]
        if task_starts:
            busy_since = min(task_starts)
        else:
            latest_run = _find_run(latest_run_id)
            busy_since = (
                _first_ts(latest_run, ("completedAt", "finishedAt", "updatedAt", "startedAt", "requestedAt"))
                or _first_ts(thread_obj, ("updatedAt",))
                or _first_ts(res, ("updatedAt",))
            )
    elif raw_status == "waiting":
        busy_kind = "waiting_for_input"
        reason = "Waiting for input…"
        bg_tasks_out = []
        latest_run = _find_run(latest_run_id)
        busy_since = (
            _first_ts(latest_run, ("completedAt", "finishedAt", "updatedAt", "startedAt", "requestedAt"))
            or _first_ts(thread_obj, ("updatedAt",))
            or _first_ts(res, ("updatedAt",))
        )
    else:
        busy_kind = "running"
        reason = "Agent is working…"
        bg_tasks_out = []
        active_run = _find_run(active_run_id)
        busy_since = (
            _first_ts(active_run, ("startedAt", "requestedAt", "createdAt"))
            or _first_ts(thread_obj, ("updatedAt",))
            or _first_ts(res, ("updatedAt",))
        )

    return {
        "busy": True,
        "busy_kind": busy_kind,
        "reason": reason,
        "active_run_id": active_run_id,
        "latest_run_id": latest_run_id,
        "pending_bg_tasks": pending_bg_count,
        "background_tasks": bg_tasks_out,
        "work_state": raw_work_state,
        "busy_since": busy_since,
    }


def _is_watched_t3_thread_active(res: Any) -> bool:
    """Return True if a watched T3 thread is still running, preparing, waiting, or has pending background tasks."""
    if not isinstance(res, dict):
        return False
    thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
    status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
    active_run_id = str(thread_obj.get("activeRunId") or res.get("activeRunId") or "").strip()
    busy_info = _extract_t3_thread_busy_info(res)
    return (
        bool(busy_info["busy"])
        or bool(active_run_id)
        or (status in _T3_IN_PROGRESS_STATUSES)
        or (status == "waiting")
    )


class T3RunEventWatcher:
    """Event-driven MCP `events/stream` subscriber for active T3 chat threads and external watched threads."""

    def __init__(
        self,
        *,
        get_watched_threads: Callable[[], dict[str, tuple[str, Any]]],
        coordinator: T3RunCoordinator,
        delivery_store: T3DeliveryStateStore,
        on_unsolicited_run: Callable[[str, Any, str, str], None],
        on_external_event: Callable[[str, str, dict[str, Any], dict[str, Any]], None] | None = None,
        on_thread_settled: Callable[[str, str, str, str], None] | None = None,
        on_needs_input: Callable[[str, str, dict[str, Any]], None] | None = None,
        get_default_client: Callable[[], Any] | None = None,
        reconnect_base_s: float = 1.0,
        reconnect_max_s: float = 15.0,
        stream_timeout_s: float = 90.0,
    ) -> None:
        self.get_watched_threads = get_watched_threads
        self.coordinator = coordinator
        self.delivery_store = delivery_store
        self.on_unsolicited_run = on_unsolicited_run
        self.on_external_event = on_external_event
        self.on_thread_settled = on_thread_settled
        self.on_needs_input = on_needs_input
        self.get_default_client = get_default_client
        self.reconnect_base_s = max(0.05, float(reconnect_base_s))
        self.reconnect_max_s = max(self.reconnect_base_s, float(reconnect_max_s))
        self.stream_timeout_s = max(1.0, float(stream_timeout_s))

        self._lock = threading.Lock()
        self._stop_event = threading.Event()
        self._refresh_event = threading.Event()
        self._active_resps: set[Any] = set()
        self._watched_keys: tuple[str, ...] = ()
        self._external_watches: dict[str, dict[str, Any]] = (
            delivery_store.get_external_watches() if hasattr(delivery_store, "get_external_watches") else {}
        )
        self._external_keys: tuple[str, ...] = ()
        self._external_ready_waiters: list[tuple[set[str], threading.Event]] = []
        self._open_settled_tids: set[str] = set()
        self._open_needs_input_tids: set[str] = set()
        self._delivery_queue: queue.Queue[tuple[Any, ...] | None] = queue.Queue()
        self._pending_deliveries = 0
        self._supervisor_thread: threading.Thread | None = None
        self._delivery_thread: threading.Thread | None = None
        self._started = False

    def start(self) -> None:
        with self._lock:
            if self._started:
                return
            self._started = True
            self._stop_event.clear()
            self._delivery_thread = threading.Thread(
                target=self._delivery_loop,
                name="pcapi-t3-deliver",
                daemon=True,
            )
            self._supervisor_thread = threading.Thread(
                target=self._supervisor_loop,
                name="pcapi-t3-events",
                daemon=True,
            )
            self._delivery_thread.start()
            self._supervisor_thread.start()

    def stop(self, timeout: float = 3.0) -> None:
        self._stop_event.set()
        self._refresh_event.set()
        with self._lock:
            for _, evt in self._external_ready_waiters:
                evt.set()
            self._external_ready_waiters.clear()
        self._close_active_responses()
        try:
            self._delivery_queue.put_nowait(None)
        except Exception:
            pass
        sup = self._supervisor_thread
        dlv = self._delivery_thread
        if sup is not None and sup.is_alive() and sup is not threading.current_thread():
            sup.join(timeout=timeout)
        if dlv is not None and dlv.is_alive() and dlv is not threading.current_thread():
            dlv.join(timeout=timeout)

    @staticmethod
    def _force_close_resp(resp: Any) -> None:
        try:
            fp = getattr(resp, "fp", None)
            raw = getattr(fp, "raw", None) if fp is not None else None
            sock = getattr(raw, "_sock", None) if raw is not None else None
            if sock is not None:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
        except Exception:
            pass
        try:
            resp.close()
        except Exception:
            pass

    def _close_active_responses(self) -> None:
        with self._lock:
            resps = list(self._active_resps)
            self._active_resps.clear()
            self._open_settled_tids.clear()
            self._open_needs_input_tids.clear()
        for resp in resps:
            self._force_close_resp(resp)

    def _register_resp(self, resp: Any) -> None:
        if self._stop_event.is_set():
            try:
                resp.close()
            except Exception:
                pass
            return
        with self._lock:
            self._active_resps.add(resp)

    def _unregister_resp(self, resp: Any) -> None:
        with self._lock:
            self._active_resps.discard(resp)

    def _mark_stream_open(self, event_name: str, tids: list[str]) -> None:
        with self._lock:
            if event_name == "thread.run_settled":
                self._open_settled_tids.update(tids)
            elif event_name == "thread.needs_input":
                self._open_needs_input_tids.update(tids)
            remaining: list[tuple[set[str], threading.Event]] = []
            for req_tids, evt in self._external_ready_waiters:
                if req_tids.issubset(self._open_settled_tids) and req_tids.issubset(self._open_needs_input_tids):
                    evt.set()
                else:
                    remaining.append((req_tids, evt))
            self._external_ready_waiters = remaining

    def register_external_watch(
        self,
        thread_id: str,
        meta: dict[str, Any],
        *,
        ready_timeout: float = 5.0,
    ) -> bool:
        """Register an external T3 thread and wait until both SSE streams cover it (zero TOCTOU)."""
        tid = (thread_id or "").strip()
        if not tid:
            return False
        stored_meta = dict(meta)
        if not stored_meta.get("_watch_id"):
            stored_meta["_watch_id"] = secrets.token_hex(8)
        ready_evt = threading.Event()
        need_refresh = False
        with self._lock:
            already_open = (
                tid in self._external_watches
                and tid in self._open_settled_tids
                and tid in self._open_needs_input_tids
            )
            self._external_watches[tid] = stored_meta
            if hasattr(self.delivery_store, "set_external_watch"):
                self.delivery_store.set_external_watch(tid, stored_meta)
            if already_open:
                ready_evt.set()
            else:
                self._external_ready_waiters.append(({tid}, ready_evt))
                need_refresh = True
        if need_refresh:
            self._refresh_event.set()
            self._close_active_responses()
        return ready_evt.wait(timeout=max(0.1, float(ready_timeout)))

    def get_external_watch(self, thread_id: str) -> dict[str, Any] | None:
        """Peek at a watched external thread without removing it."""
        tid = (thread_id or "").strip()
        if not tid:
            return None
        with self._lock:
            meta = self._external_watches.get(tid)
            return dict(meta) if meta is not None else None

    def consume_external_watch(
        self,
        thread_id: str,
        *,
        expected_watch_id: str | None = None,
    ) -> dict[str, Any] | None:
        """Atomically pop a watched external thread (guarantees exactly-once wake)."""
        tid = (thread_id or "").strip()
        if not tid:
            return None
        with self._lock:
            cur = self._external_watches.get(tid)
            if cur is None:
                return None
            if expected_watch_id and cur.get("_watch_id") and cur.get("_watch_id") != expected_watch_id:
                return None
            meta = self._external_watches.pop(tid, None)
        if hasattr(self.delivery_store, "pop_external_watch"):
            self.delivery_store.pop_external_watch(tid)
        if meta is not None:
            self._refresh_event.set()
            self._close_active_responses()
        return meta

    def unregister_external_watch(self, thread_id: str) -> bool:
        return self.consume_external_watch(thread_id) is not None

    def list_external_watches(self) -> dict[str, dict[str, Any]]:
        with self._lock:
            return {
                k: {mk: mv for mk, mv in v.items() if not mk.startswith("_")}
                for k, v in self._external_watches.items()
            }

    def enqueue_delivery(self, engine: str, adapter: Any, thread_id: str, run_id: str) -> None:
        if self._stop_event.is_set():
            return
        with self._lock:
            self._pending_deliveries += 1
        self._delivery_queue.put(("unsolicited", engine, adapter, thread_id, run_id))

    def _enqueue_external_event(
        self,
        thread_id: str,
        event_name: str,
        data: dict[str, Any],
        meta: dict[str, Any],
    ) -> None:
        if self._stop_event.is_set() or self.on_external_event is None:
            return
        with self._lock:
            self._pending_deliveries += 1
        self._delivery_queue.put(("external", thread_id, event_name, data, meta))

    def has_pending_deliveries(self) -> bool:
        with self._lock:
            return self._pending_deliveries > 0

    def refresh_threads(self) -> None:
        """Re-check active T3 thread IDs; only reconnect streams if the watched set changed."""
        try:
            current = tuple(sorted(self.get_watched_threads().keys()))
        except Exception:
            return
        with self._lock:
            ext_keys = tuple(sorted(self._external_watches.keys()))
            if not self._started or (current == self._watched_keys and ext_keys == self._external_keys):
                return
        self._refresh_event.set()
        self._close_active_responses()

    def _enqueue_thread_settled(
        self,
        engine: str,
        thread_id: str,
        run_id: str,
        outcome: str,
    ) -> None:
        if self._stop_event.is_set() or self.on_thread_settled is None:
            return
        with self._lock:
            self._pending_deliveries += 1
        self._delivery_queue.put(("settled", engine, thread_id, run_id, outcome))

    def _enqueue_needs_input(
        self,
        thread_id: str,
        event_name: str,
        data: dict[str, Any],
    ) -> None:
        if self._stop_event.is_set() or self.on_needs_input is None:
            return
        with self._lock:
            self._pending_deliveries += 1
        self._delivery_queue.put(("needs_input", thread_id, event_name, data))

    def _delivery_loop(self) -> None:
        while True:
            item = self._delivery_queue.get()
            if item is None:
                return
            try:
                if not self._stop_event.is_set():
                    if item[0] == "unsolicited":
                        _, engine, adapter, thread_id, run_id = item
                        self.on_unsolicited_run(engine, adapter, thread_id, run_id)
                    elif item[0] == "external" and self.on_external_event is not None:
                        _, thread_id, event_name, data, meta = item
                        self.on_external_event(thread_id, event_name, data, meta)
                    elif item[0] == "settled" and self.on_thread_settled is not None:
                        _, engine, thread_id, run_id, outcome = item
                        self.on_thread_settled(engine, thread_id, run_id, outcome)
                    elif item[0] == "needs_input" and self.on_needs_input is not None:
                        _, thread_id, event_name, data = item
                        self.on_needs_input(thread_id, event_name, data)
            except Exception as exc:
                print(
                    f"chat event delivery error ({item[1:]}): {type(exc).__name__}: {exc}",
                    file=sys.stderr,
                    flush=True,
                )
            finally:
                with self._lock:
                    self._pending_deliveries = max(0, self._pending_deliveries - 1)

    def _stream_group(
        self,
        client: Any,
        event_name: str,
        thread_ids: list[str],
        chat_thread_map: dict[str, tuple[str, Any]],
        local_stop: threading.Event,
    ) -> None:
        sorted_tids = sorted(set(thread_ids))
        use_cursor = event_name == "thread.run_settled" and bool(chat_thread_map)
        backoff = self.reconnect_base_s
        while not self._stop_event.is_set() and not local_stop.is_set():
            cursor = self.delivery_store.get_stream_cursor(sorted_tids) if use_cursor else None
            saw_active = False
            saw_terminated = False
            current_resp: list[Any] = []

            def _on_open(resp: Any) -> None:
                current_resp.append(resp)
                self._register_resp(resp)
                self._mark_stream_open(event_name, sorted_tids)

            try:
                stream_kwargs: dict[str, Any] = {
                    "cursor": cursor,
                    "stop_event": local_stop,
                    "timeout": self.stream_timeout_s,
                }
                if ChatManager._callable_accepts_param(client.stream_events, "on_open"):
                    stream_kwargs["on_open"] = _on_open
                for method, params in client.stream_events(
                    event_name,
                    {"threadIds": sorted_tids},
                    **stream_kwargs,
                ):
                    if self._stop_event.is_set() or local_stop.is_set():
                        break
                    cur = params.get("cursor") if isinstance(params, dict) else None
                    if use_cursor and isinstance(cur, str) and cur.strip():
                        self.delivery_store.set_stream_cursor(sorted_tids, cur.strip())
                    if method == "notifications/events/active":
                        saw_active = True
                        backoff = self.reconnect_base_s
                        self._mark_stream_open(event_name, sorted_tids)
                    elif method == "notifications/events/event":
                        saw_active = True
                        backoff = self.reconnect_base_s
                        data = (
                            params.get("data")
                            if isinstance(params, dict) and isinstance(params.get("data"), dict)
                            else {}
                        )
                        tid = str(data.get("threadId") or "").strip()
                        rid = str(data.get("runId") or "").strip()
                        outcome = str(data.get("outcome") or data.get("status") or "").strip().lower()
                        if tid and event_name in ("thread.run_settled", "thread.needs_input"):
                            ext_meta = self.get_external_watch(tid)
                            if ext_meta is not None:
                                self._enqueue_external_event(tid, event_name, data, ext_meta)
                        if event_name == "thread.run_settled" and tid and rid and tid in chat_thread_map:
                            engine, adapter = chat_thread_map[tid]
                            should_deliver = self.coordinator.on_run_settled(tid, rid, outcome)
                            if should_deliver:
                                if outcome == "completed":
                                    self.enqueue_delivery(engine, adapter, tid, rid)
                                elif outcome in ("failed", "cancelled", "interrupted", "rolled_back"):
                                    self.delivery_store.clear_submitted(tid, rid)
                            self._enqueue_thread_settled(engine, tid, rid, outcome)
                        elif event_name in ("thread.needs_input", "thread.input_resolved") and tid and tid in chat_thread_map:
                            self._enqueue_needs_input(tid, event_name, data)
                    elif method == "notifications/events/terminated":
                        saw_terminated = True
                        break
            except Exception as exc:
                if self._stop_event.is_set() or local_stop.is_set():
                    return
                if use_cursor and cursor and not saw_active:
                    self.delivery_store.set_stream_cursor(sorted_tids, None)
                print(
                    f"chat t3 events stream ({event_name}) reconnecting after error: {exc}",
                    file=sys.stderr,
                    flush=True,
                )
                local_stop.wait(backoff)
                backoff = min(backoff * 2.0, self.reconnect_max_s)
                continue
            finally:
                for resp in current_resp:
                    self._unregister_resp(resp)

            if self._stop_event.is_set() or local_stop.is_set():
                return
            if saw_terminated:
                backoff = self.reconnect_base_s
                continue
            local_stop.wait(backoff)
            backoff = min(backoff * 2.0, self.reconnect_max_s)

    def _supervisor_loop(self) -> None:
        while not self._stop_event.is_set():
            self._refresh_event.clear()
            try:
                thread_map = self.get_watched_threads()
            except Exception:
                thread_map = {}

            keys = tuple(sorted(thread_map.keys()))
            with self._lock:
                self._watched_keys = keys
                ext_tids = sorted(self._external_watches.keys())
                self._external_keys = tuple(ext_tids)

            if not thread_map and not ext_tids:
                self._refresh_event.wait()
                continue

            # Group chat threads by distinct client instance.
            groups: dict[int, tuple[Any, dict[str, tuple[str, Any]], list[str]]] = {}
            default_client: Any = None
            for tid, (eng, adapter) in thread_map.items():
                client = getattr(adapter, "client", None)
                if client is None or not hasattr(client, "stream_events"):
                    continue
                if default_client is None:
                    default_client = client
                cid = id(client)
                if cid not in groups:
                    groups[cid] = (client, {}, [])
                groups[cid][1][tid] = (eng, adapter)
                groups[cid][2].append(tid)

            if ext_tids:
                if default_client is None and self.get_default_client is not None:
                    try:
                        cand = self.get_default_client()
                        if cand is not None and hasattr(cand, "stream_events"):
                            default_client = cand
                    except Exception:
                        default_client = None
                if default_client is not None:
                    cid = id(default_client)
                    if cid not in groups:
                        groups[cid] = (default_client, {}, [])
                    groups[cid][2].extend(ext_tids)

            if not groups:
                self._refresh_event.wait()
                continue

            local_stop = threading.Event()
            workers: list[threading.Thread] = []
            needs_input_covered_clients: set[int] = set()

            def _spawn_worker(
                c: Any,
                ev_name: str,
                tids: list[str],
                smap: dict[str, tuple[str, Any]],
                wname: str,
            ) -> None:
                def _run() -> None:
                    try:
                        self._stream_group(c, ev_name, tids, smap, local_stop)
                    finally:
                        if not local_stop.is_set() and not self._stop_event.is_set():
                            self._refresh_event.set()

                wt = threading.Thread(target=_run, name=wname, daemon=True)
                wt.start()
                workers.append(wt)

            for idx, (client, sub_map, sub_tids) in enumerate(groups.values()):
                _spawn_worker(client, "thread.run_settled", sub_tids, sub_map, f"pcapi-t3-settled-{idx}")
                if getattr(client, "supports_multi_event_streams", False):
                    needs_input_covered_clients.add(id(client))
                    _spawn_worker(client, "thread.needs_input", sub_tids, sub_map, f"pcapi-t3-needs-input-{idx}")
                    _spawn_worker(client, "thread.input_resolved", sub_tids, sub_map, f"pcapi-t3-input-res-{idx}")

            if ext_tids and default_client is not None and id(default_client) not in needs_input_covered_clients:
                _spawn_worker(default_client, "thread.needs_input", ext_tids, {}, "pcapi-t3-needs-input")

            # Block indefinitely until refresh, stop, or any worker exits unexpectedly (0 idle wakeups/day!).
            while not self._stop_event.is_set() and not self._refresh_event.is_set():
                if not any(w.is_alive() for w in workers):
                    break
                self._refresh_event.wait()

            local_stop.set()
            self._close_active_responses()
            for wt in workers:
                wt.join(timeout=2.0)


# ---------------------------------------------------------------- ChatManager


class ChatManager:
    """Orchestrates chat history, async engine dispatch, wake/watch routing, and FCM notifications."""

    def __init__(
        self,
        *,
        store: ChatHistoryStore | None = None,
        engine_fn: Callable[[], str] | None = None,
        gemini_adapter: Any | None = None,
        claude_adapter: Any | None = None,
        kiro_adapter: Any | None = None,
        codex_adapter: Any | None = None,
        notify: Any | None = None,
        clock: Callable[[], float] | None = None,
        uploads_dir: str | None = None,
        last_channel_file: str | None = None,
        delivery_state_file: str | None = None,
        wake_pending_file: str | None = None,
        progress_min_interval: float = PROGRESS_MIN_INTERVAL,
        watch_t3_events: bool = False,
        t3_busy_cache_ttl: float = 2.0,
        external_activity_poll_interval: float = DEFAULT_EXTERNAL_ACTIVITY_POLL_INTERVAL_S,
        external_idle_probe_interval: float = DEFAULT_EXTERNAL_IDLE_PROBE_INTERVAL_S,
        native_client_factory: Callable[[], Any] | None = None,
        jobs_fn: Callable[[], Any] | None = None,
        browser_handoffs_fn: Callable[[], list[dict[str, Any]]] | None = None,
    ) -> None:
        self.store = store or ChatHistoryStore()
        self.jobs_fn = jobs_fn
        self.browser_handoffs_fn = browser_handoffs_fn
        self.engine_fn = engine_fn or active_engine
        shared_client = (
            get_shared_client()
            if (gemini_adapter is None or claude_adapter is None or kiro_adapter is None or codex_adapter is None)
            else None
        )
        self.gemini_adapter = gemini_adapter or T3GeminiAdapter(client=shared_client)
        self.claude_adapter = claude_adapter or T3ClaudeAdapter(client=shared_client)
        self.kiro_adapter = kiro_adapter or T3KiroAdapter(client=shared_client)
        self.codex_adapter = codex_adapter or T3CodexAdapter(client=shared_client)
        self.notify = notify
        self.clock = clock or time.time
        self.uploads_dir = os.path.abspath(os.path.expanduser(uploads_dir or CHAT_UPLOADS_DIR))
        self.last_channel_file = last_channel_file
        self.wake_pending_file = wake_pending_file
        if delivery_state_file is not None:
            resolved_delivery_path = delivery_state_file
        elif store is not None:
            resolved_delivery_path = os.path.join(os.path.dirname(self.store.path), "chat-t3-delivery.json")
        else:
            resolved_delivery_path = CHAT_DELIVERY_STATE_FILE
        self.delivery_store = T3DeliveryStateStore(resolved_delivery_path)
        self.run_coordinator = T3RunCoordinator(self.delivery_store)
        self.progress_min_interval = max(0.0, float(progress_min_interval))
        self._lock = threading.Lock()
        self._delivery_lock = threading.Lock()
        self._cond = threading.Condition(self._lock)
        self._fresh_next: dict[str, bool] = {"claude": False, "gemini": False, "kiro": False, "codex": False}
        self._in_flight = 0
        self._active_job: dict[str, Any] | None = None
        self._steering_ids: set[str] = set()
        self._active_progress: dict[str, Any] | None = None
        self._active_stream: dict[str, Any] | None = None
        self._queue: collections.deque[dict[str, Any]] = collections.deque()
        self._stop = False
        self._subscribers: set[queue.Queue[tuple[str, dict[str, Any]] | None]] = set()
        self._seq_subscribers: set[queue.Queue[tuple[int, str, dict[str, Any]] | None]] = set()
        self._event_seq: int = 0
        self._event_ring: collections.deque[tuple[int, str, dict[str, Any]]] = collections.deque(
            maxlen=SSE_EVENT_RING_SIZE
        )
        self._frame_cache: collections.OrderedDict[int, bytes] = collections.OrderedDict()
        self._frame_cache_max = SSE_EVENT_RING_SIZE * 2
        self._last_prewarm: dict[str, float] = {}
        self._t3_busy_cache_ttl = max(0.0, float(t3_busy_cache_ttl))
        self._t3_busy_cache: dict[str, dict[str, Any]] = {}
        self._t3_busy_inflight: dict[tuple[str, str], threading.Event] = {}
        self._upload_index_lock = threading.Lock()
        self._upload_index: dict[str, tuple[str, str]] = {}
        self._ext_activity_poll_interval = max(0.02, float(external_activity_poll_interval))
        self._ext_idle_probe_interval = max(0.05, float(external_idle_probe_interval))
        self._ext_progress: dict[str, dict[str, Any]] = {}
        self._ext_stream: dict[str, dict[str, Any]] = {}
        self._ext_tail_state: dict[str, dict[str, Any]] = {}
        self._ext_tail_stop = threading.Event()
        self._ext_tail_wake = threading.Event()
        self._ext_tail_thread: threading.Thread | None = None
        self._event_watcher: T3RunEventWatcher | None = None
        # Pending T3 input cards (questions / secret requests) for the active thread + child agents.
        self.native_client_factory: Callable[[], Any] = native_client_factory or get_shared_native_client
        self._pending_lock = threading.Lock()
        self._pending_inputs: list[dict[str, Any]] = []
        self._pending_inputs_tid: str | None = None
        self._pending_bg_tasks: list[dict[str, Any]] = []
        self._last_queue_items: list[dict[str, Any]] = []
        self._pending_checked_at = 0.0
        self._pending_scan_ttl = 1.5
        self._pending_notified: collections.OrderedDict[str, float] = collections.OrderedDict()
        self._question_cache: dict[tuple[str, str], dict[str, Any] | None] = {}
        self._projection_cache: dict[str, tuple[float, list[dict[str, Any]]]] = {}
        self._child_cache: dict[str, tuple[float, dict[str, Any]]] = {}
        self._pending_poll_wake = threading.Event()
        self._pending_poll_stop = threading.Event()
        self._pending_poll_thread: threading.Thread | None = None
        self._worker = threading.Thread(target=self._worker_loop, name="pcapi-chat-worker", daemon=True)
        self._worker.start()
        if watch_t3_events:
            self.start_event_watcher()
            self.drain_pending_wakes()

    def _adapter_for(self, engine: str) -> Any:
        if engine == "gemini":
            return self.gemini_adapter
        if engine == "kiro":
            return self.kiro_adapter
        if engine == "codex":
            return self.codex_adapter
        return self.claude_adapter

    def _watched_t3_threads(self) -> dict[str, tuple[str, Any]]:
        out: dict[str, tuple[str, Any]] = {}
        for eng, adapter in (
            ("claude", self.claude_adapter),
            ("gemini", self.gemini_adapter),
            ("kiro", self.kiro_adapter),
            ("codex", self.codex_adapter),
        ):
            if adapter is None or not hasattr(adapter, "active_thread_id"):
                continue
            client = getattr(adapter, "client", None)
            if client is None or not hasattr(client, "stream_events"):
                continue
            try:
                tid = adapter.active_thread_id()
            except Exception:
                tid = None
            if isinstance(tid, str) and tid.strip():
                out[tid.strip()] = (eng, adapter)
        return out

    def _default_t3_client(self) -> Any:
        for adapter in (self.gemini_adapter, self.claude_adapter, self.kiro_adapter, self.codex_adapter):
            client = getattr(adapter, "client", None)
            if client is not None and hasattr(client, "stream_events"):
                return client
        return get_shared_client()

    def active_thread_id(self, engine: str | None = None) -> str | None:
        eng = engine if engine in VALID_ENGINES else self._current_engine()
        adapter = self._adapter_for(eng)
        if adapter is not None and hasattr(adapter, "active_thread_id"):
            try:
                return adapter.active_thread_id()
            except Exception:
                return None
        return read_active_thread_id(eng)

    def start_event_watcher(
        self,
        *,
        reconnect_base_s: float = 1.0,
        reconnect_max_s: float = 15.0,
        stream_timeout_s: float = 90.0,
    ) -> T3RunEventWatcher:
        if self._event_watcher is None:
            self._event_watcher = T3RunEventWatcher(
                get_watched_threads=self._watched_t3_threads,
                coordinator=self.run_coordinator,
                delivery_store=self.delivery_store,
                on_unsolicited_run=self.deliver_unsolicited_run,
                on_external_event=self._on_watched_thread_event,
                on_thread_settled=self._on_t3_thread_settled,
                on_needs_input=self._on_t3_needs_input,
                get_default_client=self._default_t3_client,
                reconnect_base_s=reconnect_base_s,
                reconnect_max_s=reconnect_max_s,
                stream_timeout_s=stream_timeout_s,
            )
        self._event_watcher.start()
        self._start_external_tailer()
        self._start_pending_input_poller()
        if self._event_watcher.list_external_watches():
            threading.Thread(
                target=self._reconcile_persisted_external_watches,
                args=(self._event_watcher,),
                name="pcapi-t3-watch-reconcile",
                daemon=True,
            ).start()
        return self._event_watcher

    def _reconcile_persisted_external_watches(self, watcher: T3RunEventWatcher) -> None:
        """Re-check persisted t3-watch entries after pc-api restarts so no settled thread is ever missed."""
        # Wait briefly so SSE streams attach first (zero TOCTOU).
        time.sleep(0.6)
        watches = watcher.list_external_watches()
        for tid in list(watches.keys()):
            if self._stop:
                return
            try:
                client, _, _ = self._resolve_t3_context(thread_id=tid)
                if not hasattr(client, "call_tool"):
                    continue
                res = client.call_tool("t3_thread_read", {"threadId": tid, "limit": 1})
            except Exception as exc:
                if _is_thread_missing_error(exc):
                    watcher.unregister_external_watch(tid)
                continue
            res = res if isinstance(res, dict) else {}
            thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
            status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
            pending_count = int(thread_obj.get("pendingRequestCount") or 0)
            if pending_count > 0:
                claimed = watcher.consume_external_watch(tid)
                if claimed is not None:
                    self._on_watched_thread_event(
                        tid,
                        "thread.needs_input",
                        {"threadId": tid, "status": status or "waiting", "pendingRequestCount": pending_count},
                        claimed,
                        _already_consumed=True,
                    )
                continue
            if not _is_watched_t3_thread_active(res) and status:
                claimed = watcher.consume_external_watch(tid)
                if claimed is not None:
                    self._on_watched_thread_event(
                        tid,
                        "thread.run_settled",
                        {"threadId": tid, "status": status},
                        claimed,
                        _already_consumed=True,
                    )

    def _start_external_tailer(self) -> None:
        with self._lock:
            if self._stop:
                return
            if self._ext_tail_thread is not None and self._ext_tail_thread.is_alive():
                return
            self._ext_tail_stop.clear()
            self._ext_tail_thread = threading.Thread(
                target=self._external_tail_loop,
                name="pcapi-t3-ext-tail",
                daemon=True,
            )
            self._ext_tail_thread.start()

    def _wake_external_tailer(self) -> None:
        self._ext_tail_wake.set()

    def _snapshot_ext_progress(self, engine: str) -> dict[str, Any] | None:
        with self._lock:
            p = self._ext_progress.get(engine)
            if p is None:
                return None
            return {
                "engine": p["engine"],
                "started": p["started"],
                "steps": [dict(s) for s in p["steps"]],
            }

    def _snapshot_ext_stream(self, engine: str) -> dict[str, Any] | None:
        with self._lock:
            s = self._ext_stream.get(engine)
            return dict(s) if s is not None else None

    def _is_recent_duplicate_user_text(self, text: str, *, window_s: float = 120.0) -> bool:
        clean = (text or "").strip()
        if not clean:
            return True
        stripped = _REPLY_TO_BLOCK_RE.sub("", _strip_attached_job_blocks(clean)).strip()
        has_injected_job = "<attached_job" in clean.lower()
        now = float(self.clock())
        recent, _ = self.store.get_messages(limit=12)
        for m in reversed(recent):
            if m.get("role") != "user":
                continue
            stored_txt = str(m.get("text") or "").strip()
            matched = (
                stored_txt == clean
                or (stripped and stored_txt == stripped)
                or (has_injected_job and not stripped and not stored_txt and bool(m.get("job_attachments")))
            )
            if matched:
                created = float(m.get("created_at") or 0.0)
                if created <= 0.0 or abs(now - created) <= window_s:
                    return True
        return False

    def _ingest_direct_t3_user_item(
        self,
        engine: str,
        adapter: Any,
        thread_id: str,
        item: dict[str, Any],
        *,
        require_explicit: bool = False,
        running: bool = True,
    ) -> dict[str, Any] | None:
        """Mirror one user_message typed directly in T3 Code into ChatStore + SSE.

        Caller must hold `self._delivery_lock`. Skips MCP-sent prompts (PC Control Chat sends,
        wakes, other agents), internal wake/system text, already-claimed T3 message ids, and
        recent identical user bubbles. Returns the stored record, or None when skipped.
        """
        if not _is_direct_t3_user_item(item, require_explicit=require_explicit):
            return None
        all_mids = _t3_item_all_message_ids(item)
        if all_mids and self.delivery_store.has_any_message(thread_id, all_mids):
            return None
        full_u = (
            adapter._read_full_item_text(thread_id, item).strip()
            if hasattr(adapter, "_read_full_item_text")
            else str(item.get("text") or "").strip()
        )
        if (
            not full_u
            or _is_internal_prompt_text(full_u)
            or self._is_recent_duplicate_user_text(full_u)
        ):
            if all_mids:
                self.delivery_store.claim_message(thread_id, all_mids)
            return None
        if all_mids and not self.delivery_store.claim_message(thread_id, all_mids):
            return None
        # Use T3's own timestamp when it is sane, but never sort before existing bubbles.
        now = float(self.clock())
        latest = self.store.latest_timestamp()
        t3_ts = _extract_epoch_seconds(item.get("createdAt") or item.get("updatedAt"))
        created = t3_ts if t3_ts is not None and t3_ts <= now else now
        if latest > 0.0:
            created = max(created, latest + 0.001)
        u_rec = self.store.append(
            {
                "id": self._new_id(),
                "role": "user",
                "engine": engine,
                "text": full_u,
                "created_at": created,
                "status": "done",
                "error": None,
                "queued": False,
                "origin": "app",
                "channel": self._read_last_channel(),
            }
        )
        self._emit(
            "message",
            {
                "message": _public_message(u_rec),
                "running": running,
                "engine": engine,
                "ts": int(created),
            },
        )
        return u_rec

    def _tail_external_activity_once(
        self,
        engine: str,
        adapter: Any,
        client: Any,
        thread_id: str,
        active_run_id: str,
        *,
        busy_since: float | None = None,
    ) -> bool:
        """Poll `view='activity'` incrementally for an externally active T3 run.

        Streams live progress steps, streaming deltas, external user messages, and finalized
        mid-turn assistant messages into ChatStore + SSE. Returns True while the run remains active.
        """
        st = self._ext_tail_state.get(engine)
        if st is None or st.get("thread_id") != thread_id or st.get("run_id") != active_run_id:
            init_after = self.delivery_store.last_position(thread_id)
            start_ts = (
                float(busy_since)
                if isinstance(busy_since, (int, float)) and float(busy_since) > 0.0
                else float(self.clock())
            )
            st = {
                "thread_id": thread_id,
                "run_id": active_run_id,
                "after_pos": init_after,
                "phase_started_ts": start_ts,
                "raw_steps": [],
                "step_index_by_id": {},
                "seen_items": {},
                "seen_done_items": set(),
                "html_renders": [],
                "html_render_index_by_id": {},
                "seen_html_renders": {},
                "seen_finalized_messages": set(),
                "stream_id_by_key": {},
                "active_stream_key": None,
                "last_delta_text": "",
                "media_cache": {},
            }
            self._ext_tail_state[engine] = st

        args: dict[str, Any] = {
            "threadId": thread_id,
            "view": "activity",
            "limit": 50,
            "maxCharsPerItem": 20000,
        }
        if st["after_pos"] is not None:
            args["afterPosition"] = int(st["after_pos"])
        try:
            res = client.call_tool("t3_thread_read", args)
        except Exception:
            return True
        if not isinstance(res, dict):
            return True

        items = res.get("items") if isinstance(res.get("items"), list) else []
        if st["after_pos"] is None and len(items) > 1 and all(
            isinstance(it, dict) and isinstance(it.get("position"), int) for it in items
        ):
            items = sorted(items, key=lambda it: int(it["position"]))

        has_more = bool(res.get("hasMore"))
        int_positions = [
            int(it["position"])
            for it in items
            if isinstance(it, dict) and isinstance(it.get("position"), int)
        ]
        max_item_pos = max(int_positions) if int_positions else -1

        hit_in_progress = False
        cur_after = st["after_pos"]
        steps_changed = False
        is_pcapi_submitted_run, _ = self.delivery_store.get_submitted_user_id(thread_id, active_run_id)

        for idx, item in enumerate(items):
            if not isinstance(item, dict):
                continue
            pos = item.get("position")
            status = str(item.get("status") or "").strip().lower()
            item_type = str(item.get("type") or "").strip().lower()
            is_in_progress = status in _T3_IN_PROGRESS_STATUSES
            has_subsequent = has_more or (
                (isinstance(pos, int) and max_item_pos > pos)
                or (pos is None and idx < len(items) - 1)
            )
            if item_type == "assistant_message":
                is_finalized_asst = _is_t3_assistant_message_finalized(
                    item, has_subsequent_item=has_subsequent
                )
                if not is_finalized_asst:
                    is_in_progress = True
            else:
                is_finalized_asst = False

            if is_in_progress:
                hit_in_progress = True
            elif not hit_in_progress and isinstance(pos, int) and (cur_after is None or pos > cur_after):
                cur_after = pos

            item_run_id = item.get("runId")
            if isinstance(item_run_id, str) and item_run_id and item_run_id != active_run_id:
                continue

            if self.run_coordinator.is_run_owned(thread_id, active_run_id):
                return False

            if item_type == "user_message":
                with self._delivery_lock:
                    self._ingest_direct_t3_user_item(
                        engine,
                        adapter,
                        thread_id,
                        item,
                        require_explicit=is_pcapi_submitted_run,
                        running=True,
                    )
                continue

            if item_type == "assistant_message":
                all_mids = _t3_item_all_message_ids(item)
                primary_mid = _t3_item_message_id(item)
                raw_id = item.get("itemId")
                aid = (
                    str(raw_id).strip()
                    if isinstance(raw_id, str) and raw_id.strip()
                    else (primary_mid or (f"pos:{pos}" if isinstance(pos, int) else "assistant:0"))
                )
                if is_finalized_asst:
                    if any(m in st["seen_finalized_messages"] for m in all_mids):
                        continue
                    full_text = (
                        adapter._read_full_item_text(thread_id, item).strip()
                        if hasattr(adapter, "_read_full_item_text")
                        else str(item.get("text") or "").strip()
                    )
                    if not full_text:
                        continue
                    with self._delivery_lock:
                        if all_mids and not self.delivery_store.claim_message(thread_id, all_mids):
                            st["seen_finalized_messages"].update(all_mids)
                            continue
                        st["seen_finalized_messages"].update(all_mids)
                        reuse_id: str | None = None
                        reuse_ts: float | None = None
                        for k in (aid, primary_mid, *all_mids):
                            if isinstance(k, str) and k in st["stream_id_by_key"]:
                                reuse_id, reuse_ts = st["stream_id_by_key"][k]
                                break
                        drained_steps = list(st["raw_steps"])
                        drained_renders = [dict(r) for r in st["html_renders"]]
                        prev_phase = float(st["phase_started_ts"])
                        st["raw_steps"].clear()
                        st["step_index_by_id"].clear()
                        st["html_renders"].clear()
                        st["html_render_index_by_id"].clear()
                        next_phase = max(float(self.clock()), prev_phase + 0.001)
                        st["phase_started_ts"] = next_phase
                        if st.get("active_stream_key") == aid:
                            st["active_stream_key"] = None
                            st["last_delta_text"] = ""
                        steps_changed = False

                        bubble_progress = T3ThreadAdapter._build_activity_trace_from_steps(
                            [
                                {
                                    **s,
                                    "status": "done" if s.get("status") == "running" else s.get("status", "done"),
                                }
                                for s in drained_steps
                            ]
                        )
                        if bubble_progress is not None:
                            bubble_progress["started"] = prev_phase
                            bubble_progress["duration_s"] = max(
                                1, int(round(max(0.0, float(self.clock()) - prev_phase)))
                            )
                        fresh_prog = {
                            "engine": engine,
                            "started": next_phase,
                            "steps": [],
                        }
                        with self._lock:
                            cur_s = self._ext_stream.get(engine)
                            if cur_s is not None and (reuse_id is None or cur_s.get("id") == reuse_id):
                                self._ext_stream.pop(engine, None)
                            self._ext_progress[engine] = dict(fresh_prog)

                        self._append_and_push_standalone(
                            engine=engine,
                            text=full_text,
                            progress=bubble_progress,
                            html_renders=drained_renders or None,
                            origin="unsolicited",
                            channel=self._read_last_channel(),
                            push=True,
                            msg_id=reuse_id,
                            created_at=reuse_ts,
                            running_override=True,
                            sse_progress=fresh_prog,
                            include_sse_progress=True,
                        )
                    continue

                # Non-finalized external assistant_message: stream delta without prematurely committing!
                raw_text = str(item.get("text") or "")
                if raw_text and not any(m in st["seen_finalized_messages"] for m in all_mids):
                    if st.get("active_stream_key") != aid or st.get("last_delta_text") != raw_text:
                        pair = st["stream_id_by_key"].get(aid)
                        if pair is None:
                            sid = self._new_id()
                            s_ts = self._monotonic_now()
                            st["stream_id_by_key"][aid] = (sid, s_ts)
                        else:
                            sid, s_ts = pair
                        display_text, _ = self._prepare_assistant_media(
                            raw_text, cache=st["media_cache"], streaming=True
                        )
                        prev_d = st["last_delta_text"] if st.get("active_stream_key") == aid else ""
                        delta_suffix = (
                            display_text[len(prev_d):]
                            if prev_d and display_text.startswith(prev_d)
                            else None
                        )
                        st["active_stream_key"] = aid
                        st["last_delta_text"] = display_text
                        renders_snap = [dict(r) for r in st["html_renders"]]
                        stream_snap: dict[str, Any] = {
                            "id": sid,
                            "role": "assistant",
                            "engine": engine,
                            "text": display_text,
                            "created_at": s_ts,
                            "status": "streaming",
                        }
                        if renders_snap:
                            stream_snap["htmlRenders"] = renders_snap
                        with self._lock:
                            self._ext_stream[engine] = stream_snap
                        payload_d: dict[str, Any] = {
                            "id": sid,
                            "engine": engine,
                            "text": display_text,
                            "delta": delta_suffix,
                            "created_at": s_ts,
                            "running": True,
                            "ts": int(self.clock()),
                        }
                        if renders_snap:
                            payload_d["htmlRenders"] = renders_snap
                        self._emit("delta", payload_d)
                continue

            raw_id = item.get("itemId")
            step_id = str(raw_id) if isinstance(raw_id, str) and raw_id else (
                f"pos:{pos}" if isinstance(pos, int) else None
            )
            seen_done = st.setdefault("seen_done_items", set())
            if not is_in_progress and step_id is not None and step_id in seen_done:
                continue

            render = extract_html_render_from_activity_item(item)
            if render is not None:
                rrid = render["id"]
                sig = len(render["html"])
                if st["seen_html_renders"].get(rrid) != sig:
                    st["seen_html_renders"][rrid] = sig
                    if rrid in st["html_render_index_by_id"]:
                        st["html_renders"][st["html_render_index_by_id"][rrid]] = render
                    elif len(st["html_renders"]) < MAX_HTML_RENDERS_PER_MSG:
                        st["html_render_index_by_id"][rrid] = len(st["html_renders"])
                        st["html_renders"].append(render)

            parsed_step = parse_t3_activity_step(item)
            if parsed_step is None:
                if not is_in_progress and step_id is not None:
                    seen_done.add(step_id)
                continue
            dedupe_val = f"{parsed_step['text']}|{parsed_step.get('status')}|{len(str(parsed_step.get('output') or ''))}"
            if step_id is not None:
                if st["seen_items"].get(step_id) == dedupe_val:
                    if not is_in_progress:
                        seen_done.add(step_id)
                    continue
                st["seen_items"][step_id] = dedupe_val
            now_epoch = float(self.clock())
            step_entry: dict[str, Any] = {
                "t": float(parsed_step.get("startedAt") or now_epoch),
                "text": parsed_step["text"],
                "summary": parsed_step["summary"],
                "kind": parsed_step["kind"],
                "toolName": parsed_step["toolName"],
                "category": parsed_step["category"],
                "startedAt": float(parsed_step.get("startedAt") or now_epoch),
                "status": parsed_step.get("status") or "done",
            }
            if parsed_step.get("command"):
                step_entry["command"] = parsed_step["command"]
            if parsed_step.get("output"):
                step_entry["output"] = parsed_step["output"]
            if parsed_step.get("elapsedMs") is not None:
                step_entry["elapsedMs"] = int(parsed_step["elapsedMs"])
            if step_id and step_id in st["step_index_by_id"]:
                st["raw_steps"][st["step_index_by_id"][step_id]] = step_entry
            else:
                st["raw_steps"].append(step_entry)
                if step_id:
                    st["step_index_by_id"][step_id] = len(st["raw_steps"]) - 1
            if not is_in_progress and step_id is not None:
                seen_done.add(step_id)
            steps_changed = True

        st["after_pos"] = cur_after

        if steps_changed:
            snap_prog = {
                "engine": engine,
                "started": float(st["phase_started_ts"]),
                "steps": [dict(s) for s in st["raw_steps"][-MAX_PROGRESS_STEPS:]],
            }
            with self._lock:
                self._ext_progress[engine] = snap_prog
                should_emit_prog = (
                    not self._local_running_locked()
                    or bool(self._active_job and self._active_job.get("t3_queued_run_id"))
                )
            if should_emit_prog:
                self._emit(
                    "progress",
                    {
                        "running": True,
                        "progress": {
                            "engine": snap_prog["engine"],
                            "started": snap_prog["started"],
                            "steps": snap_prog["steps"],
                        },
                        "ts": int(self.clock()),
                    },
                )

        # Inspect thread state from the same t3_thread_read response (zero extra RPC).
        info = _extract_t3_thread_busy_info(res)
        still_running_this = (
            bool(info.get("busy"))
            and info.get("active_run_id") == active_run_id
            and not self.delivery_store.has_run(thread_id, active_run_id)
        )
        if not still_running_this:
            should_emit_state = False
            queued_ids: list[str] = []
            with self._lock:
                self._ext_progress.pop(engine, None)
                self._ext_stream.pop(engine, None)
                old_c = self._t3_busy_cache.get(engine)
                next_busy = bool(info.get("busy")) and not (
                    isinstance(info.get("active_run_id"), str)
                    and info.get("active_run_id")
                    and int(info.get("pending_bg_tasks") or 0) == 0
                    and info.get("work_state") != "waiting_for_children"
                    and self.delivery_store.has_run(thread_id, str(info["active_run_id"]))
                )
                next_since = info.get("busy_since") if next_busy else None
                next_entry = {
                    **info,
                    "busy": next_busy,
                    "busy_kind": info.get("busy_kind") if next_busy else None,
                    "background_tasks": list(info.get("background_tasks") or []) if next_busy else [],
                    "busy_since": next_since,
                    "thread_id": thread_id,
                    "checked_at": time.monotonic(),
                }
                self._t3_busy_cache[engine] = next_entry
                if _busy_emit_sig(old_c) != _busy_emit_sig(next_entry) and not self._local_running_locked():
                    should_emit_state = True
                    queued_ids = self._queued_message_ids_locked()
            if should_emit_state:
                self._emit(
                    "state",
                    {
                        "running": next_busy,
                        "busy_kind": next_entry.get("busy_kind"),
                        "busy_reason": info.get("reason") if next_busy else None,
                        "busy_since": next_since,
                        "background_tasks": list(next_entry.get("background_tasks") or []),
                        "engine": engine,
                        "queued_ids": queued_ids,
                        "ts": int(self.clock()),
                    },
                )
            return False
        return True

    def _external_tail_loop(self) -> None:
        while not self._ext_tail_stop.is_set():
            self._ext_tail_wake.clear()
            eng = self._current_engine()
            adapter = self._adapter_for(eng)
            client = getattr(adapter, "client", None) if adapter is not None else None
            tid: str | None = None
            if adapter is not None and hasattr(adapter, "active_thread_id"):
                try:
                    raw_tid = adapter.active_thread_id()
                    if isinstance(raw_tid, str) and raw_tid.strip():
                        tid = raw_tid.strip()
                except Exception:
                    tid = None

            with self._lock:
                has_subs = bool(self._subscribers or self._seq_subscribers)
                cached_busy = dict(self._t3_busy_cache.get(eng) or {})
                local_running = self._local_running_locked()
                active_job_ext_rid = (
                    str(self._active_job.get("t3_active_run_id") or "").strip()
                    if (
                        self._active_job is not None
                        and self._active_job.get("t3_queued_run_id")
                        and self._active_job.get("t3_active_run_id") != self._active_job.get("t3_queued_run_id")
                    )
                    else ""
                )

            if not tid or client is None or not hasattr(client, "call_tool"):
                if has_subs:
                    self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval)
                else:
                    self._ext_tail_wake.wait()
                continue

            cached_is_busy = bool(cached_busy.get("busy"))
            cached_active_rid = (
                str(cached_busy.get("active_run_id") or "").strip()
                or active_job_ext_rid
                or None
            )
            cached_pending_bg = int(cached_busy.get("pending_bg_tasks") or 0)
            cached_work_state = str(cached_busy.get("work_state") or "")

            if cached_active_rid and not self.run_coordinator.is_run_owned(tid, cached_active_rid):
                try:
                    still_active = self._tail_external_activity_once(
                        eng,
                        adapter,
                        client,
                        tid,
                        cached_active_rid,
                        busy_since=cached_busy.get("busy_since"),
                    )
                except Exception:
                    still_active = False
                if still_active:
                    self._ext_tail_wake.wait(timeout=self._ext_activity_poll_interval)
                    continue
                self._ext_tail_wake.wait(
                    timeout=self._ext_idle_probe_interval if (has_subs or cached_pending_bg > 0) else 0.25
                )
                continue

            if local_running and not active_job_ext_rid:
                self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval)
                continue

            if cached_is_busy or cached_pending_bg > 0 or cached_work_state == "waiting_for_children":
                if self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval):
                    continue
                if self._ext_tail_stop.is_set():
                    return
                try:
                    probed = self._probe_t3_thread_busy(eng, force=True, emit_on_change=True)
                except Exception:
                    probed = {"busy": False}
                if (
                    probed.get("busy")
                    and probed.get("active_run_id")
                    and not self.run_coordinator.is_run_owned(tid, str(probed["active_run_id"]))
                ):
                    continue
                continue

            if has_subs and self._ext_idle_probe_interval < 1.0:
                # Preserve fast-probe unit tests that explicitly configure a sub-second probe interval.
                if self._ext_tail_wake.wait(timeout=self._ext_idle_probe_interval):
                    continue
                if self._ext_tail_stop.is_set():
                    return
                try:
                    self._probe_t3_thread_busy(eng, force=True, emit_on_change=True)
                except Exception:
                    pass
                continue

            # Idle (with or without SSE subscribers): zero idle RPC polling!
            # Woken immediately by thread.run_settled, thread.needs_input, local sends, or reconnects.
            self._ext_tail_wake.wait()

    def stop(self) -> None:
        """Stop background worker, external activity tailer, and T3 event watcher threads cleanly."""
        self._ext_tail_stop.set()
        self._ext_tail_wake.set()
        self._pending_poll_stop.set()
        self._pending_poll_wake.set()
        with self._lock:
            self._stop = True
            self._cond.notify_all()
        self.run_coordinator.wake_all()
        if self._event_watcher is not None:
            self._event_watcher.stop()
        ext_t = self._ext_tail_thread
        if ext_t is not None and ext_t.is_alive() and ext_t is not threading.current_thread():
            ext_t.join(timeout=2.0)
        self.delivery_store.flush()

    def _read_last_channel(self) -> str:
        path = self.last_channel_file or os.environ.get("PCAPI_LAST_CHANNEL_FILE") or LAST_CHANNEL_FILE
        if not path:
            return "app"
        raw = _read_json_dict(path)
        ch = raw.get("channel")
        if isinstance(ch, str) and ch in VALID_CHANNELS:
            return ch
        return "app"

    def _monotonic_now(self) -> float:
        now = float(self.clock())
        latest = self.store.latest_timestamp()
        return max(now, latest + 0.001) if latest > 0.0 else now

    def _append_and_push_standalone(
        self,
        *,
        engine: str,
        text: str,
        progress: dict[str, Any] | None = None,
        reply_to: str | None = None,
        html_renders: list[dict[str, Any]] | None = None,
        suggestions: list[str] | None = None,
        origin: str | None = None,
        channel: str | None = None,
        push: bool = True,
        msg_id: str | None = None,
        created_at: float | None = None,
        running_override: bool | None = None,
        sse_progress: dict[str, Any] | None = None,
        include_sse_progress: bool = False,
    ) -> tuple[dict[str, Any], bool]:
        now = float(created_at) if (isinstance(created_at, (int, float)) and created_at > 0.0) else self._monotonic_now()
        eff_channel = channel if channel in VALID_CHANNELS else "app"
        clean_text, media_attachments = self._prepare_assistant_media(text, streaming=False)
        rec: dict[str, Any] = {
            "id": msg_id or self._new_id(),
            "role": "assistant",
            "engine": engine,
            "text": clean_text,
            "created_at": now,
            "status": "done",
            "error": None,
            "channel": eff_channel,
        }
        if media_attachments:
            rec["attachments"] = media_attachments
        if origin:
            rec["origin"] = origin
        if reply_to:
            rec["reply_to"] = reply_to
        if progress is not None:
            rec["progress"] = progress
        if html_renders:
            rec["htmlRenders"] = list(html_renders[:MAX_HTML_RENDERS_PER_MSG])
        msg = self.store.append(rec)
        pub = _public_message(msg)
        running_val = bool(running_override) if running_override is not None else self.is_running()
        sse_payload: dict[str, Any] = {
            "message": pub,
            "running": running_val,
            "engine": engine,
            "ts": int(now),
        }
        if include_sse_progress:
            sse_payload["progress"] = sse_progress
        self._emit("message", sse_payload)
        label = _engine_label(engine)
        push_preview = clean_text or _attachment_summary(media_attachments)
        pushed = (
            self._push_reply(
                label,
                push_preview,
                is_error=False,
                message=pub,
                running=running_val,
            )
            if push
            else False
        )
        return pub, pushed

    def deliver_unsolicited_run(
        self,
        engine: str,
        adapter: Any,
        thread_id: str,
        run_id: str,
    ) -> bool:
        """Fetch and deliver undelivered assistant messages of an unsolicited or orphaned T3 run as separate bubbles."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return False
        if not hasattr(adapter, "_fetch_run_messages_with_retries"):
            return False
        with self._delivery_lock:
            if self.delivery_store.has_run(tid, rid):
                return False
            is_pcapi_submitted, submitted_user_id = self.delivery_store.get_submitted_user_id(tid, rid)
            last_pos = self.delivery_store.last_position(tid)
            try:
                run_msgs = adapter._fetch_run_messages_with_retries(
                    tid,
                    rid,
                    last_pos,
                    allow_fallback_latest=True,
                )
            except Exception as exc:
                print(f"chat unsolicited fetch failed ({tid} {rid}): {exc}", file=sys.stderr, flush=True)
                return False

            # Respect T3 run status if recentRuns reports a non-completed outcome or still running.
            for r in run_msgs.recent_runs:
                if isinstance(r, dict) and r.get("runId") == rid:
                    r_status = str(r.get("status") or "").strip().lower()
                    if r_status in ("failed", "cancelled", "interrupted", "rolled_back"):
                        self.delivery_store.clear_submitted(tid, rid)
                        return False
                    if r_status in _T3_IN_PROGRESS_STATUSES:
                        return False
                    break

            # Mirror user messages typed directly in T3 Code for this run before its replies, so
            # runs the live tailer never observed (idle thread, quick turns) still show the prompt.
            direct_user_items = [
                it
                for it in run_msgs.all_items
                if isinstance(it, dict)
                and it.get("runId") == rid
                and str(it.get("type") or "").strip().lower() == "user_message"
            ]
            if len(direct_user_items) > 1 and all(isinstance(it.get("position"), int) for it in direct_user_items):
                direct_user_items.sort(key=lambda it: int(it["position"]))
            if direct_user_items:
                running_now = self.is_running(include_t3=False)
                for it in direct_user_items:
                    self._ingest_direct_t3_user_item(
                        engine,
                        adapter,
                        tid,
                        it,
                        require_explicit=is_pcapi_submitted,
                        running=running_now,
                    )

            if not run_msgs.assistant_items:
                self.delivery_store.record_consumed(
                    tid,
                    run_ids=[rid],
                    max_position=run_msgs.max_position,
                )
                return False

            # Filter to assistant_messages that have NOT already been delivered (e.g. live mid-turn).
            undelivered_indexed: list[tuple[int, dict[str, Any], list[str], str]] = []
            for idx, item in enumerate(run_msgs.assistant_items):
                it_text = str(item.get("text") or "").strip()
                if not it_text:
                    continue
                raw_all = item.get("all_message_ids")
                all_mids = (
                    [str(m).strip() for m in raw_all if isinstance(m, str) and m.strip()]
                    if isinstance(raw_all, list) and raw_all
                    else ([str(item["message_id"]).strip()] if item.get("message_id") else [])
                )
                if all_mids and self.delivery_store.has_any_message(tid, all_mids):
                    continue
                undelivered_indexed.append((idx, item, all_mids, it_text))

            if not undelivered_indexed:
                self.delivery_store.record_consumed(
                    tid,
                    run_ids=[rid],
                    message_ids=run_msgs.message_ids(),
                    max_position=run_msgs.max_position,
                )
                return False

            # Atomically claim each undelivered message and mark the run consumed in a single disk save.
            claimed_indices = self.delivery_store.claim_messages_and_consume(
                tid,
                [all_mids for _, _, all_mids, _ in undelivered_indexed],
                run_ids=[rid],
                all_message_ids=run_msgs.message_ids(),
                max_position=run_msgs.max_position,
            )
            claimed_entries: list[tuple[int, dict[str, Any], str]] = [
                (undelivered_indexed[i][0], undelivered_indexed[i][1], undelivered_indexed[i][3])
                for i in claimed_indices
            ]
            if not claimed_entries:
                return False

            # Keep adapter's last known runId fresh so fast-path sends don't compare against a stale run.
            last_known_map = getattr(adapter, "_last_known_run_id", None)
            if isinstance(last_known_map, dict):
                prev_known = last_known_map.get(tid)
                prev_ord = T3ThreadAdapter._run_ordinal(prev_known)
                cur_ord = T3ThreadAdapter._run_ordinal(rid)
                if not prev_known or (
                    cur_ord is not None and (prev_ord is None or cur_ord > prev_ord)
                ):
                    last_known_map[tid] = rid

            all_positions = [
                int(it["position"]) if isinstance(it.get("position"), int) else None
                for it in run_msgs.assistant_items
            ]
            segments: list[tuple[dict[str, Any] | None, list[dict[str, Any]]]] | None = None
            if hasattr(adapter, "fetch_run_activity_segments"):
                try:
                    segments = adapter.fetch_run_activity_segments(tid, rid, all_positions, after_pos=last_pos)
                except Exception:
                    segments = None
            if segments is None:
                progress_trace: dict[str, Any] | None = None
                unsolicited_html_renders: list[dict[str, Any]] = []
                if hasattr(adapter, "fetch_run_activity_bundle"):
                    try:
                        progress_trace, unsolicited_html_renders = adapter.fetch_run_activity_bundle(tid, rid, last_pos)
                    except Exception:
                        progress_trace = None
                        unsolicited_html_renders = []
                elif hasattr(adapter, "fetch_run_activity_trace"):
                    try:
                        progress_trace = adapter.fetch_run_activity_trace(tid, rid, last_pos)
                    except Exception:
                        progress_trace = None
                segments = [(None, []) for _ in range(len(run_msgs.assistant_items))]
                if segments:
                    segments[-1] = (progress_trace, unsolicited_html_renders)

            # Reuse any live external streaming bubble ID/timestamp if the tailer was streaming this item.
            ext_stream_reuse: dict[str, tuple[str, float]] = {}
            ext_tail_state = getattr(self, "_ext_tail_state", None)
            if isinstance(ext_tail_state, dict):
                st = ext_tail_state.get(engine)
                if isinstance(st, dict) and st.get("thread_id") == tid:
                    reuse_map = st.get("stream_id_by_key")
                    if isinstance(reuse_map, dict):
                        ext_stream_reuse = dict(reuse_map)
                    if st.get("run_id") == rid:
                        with self._lock:
                            self._ext_stream.pop(engine, None)
                            self._ext_progress.pop(engine, None)

            reply_to_id: str | None = None
            target_channel = self._read_last_channel()
            target_origin = "unsolicited"
            if is_pcapi_submitted and submitted_user_id:
                orig_user = self.store.get_by_id(submitted_user_id)
                if orig_user is not None:
                    reply_to_id = submitted_user_id
                    if orig_user.get("channel") in VALID_CHANNELS:
                        target_channel = str(orig_user["channel"])
                    if orig_user.get("origin") in VALID_ORIGINS:
                        target_origin = str(orig_user["origin"])
                    if orig_user.get("queued"):
                        cleared_u = self.store.update(submitted_user_id, queued=False)
                        if cleared_u is not None:
                            self._emit(
                                "message",
                                {
                                    "message": _public_message(cleared_u),
                                    "running": self.is_running(),
                                    "engine": engine,
                                    "ts": int(self.clock()),
                                },
                            )

            last_claimed_pos = len(claimed_entries) - 1
            for emit_idx, (orig_idx, item, it_text) in enumerate(claimed_entries):
                seg_progress, seg_renders = (
                    segments[orig_idx] if orig_idx < len(segments) else (None, [])
                )
                reuse_id: str | None = None
                reuse_ts: float | None = None
                for key in (item.get("item_id"), item.get("message_id")):
                    if isinstance(key, str) and key in ext_stream_reuse:
                        reuse_id, reuse_ts = ext_stream_reuse[key]
                        break
                is_last_bubble = emit_idx == last_claimed_pos
                self._append_and_push_standalone(
                    engine=engine,
                    text=it_text,
                    progress=seg_progress,
                    reply_to=reply_to_id,
                    html_renders=seg_renders or None,
                    origin=target_origin,
                    channel=target_channel,
                    push=is_last_bubble,
                    msg_id=reuse_id,
                    created_at=reuse_ts,
                )
            return True

    def _dispatch_unsolicited_runs(
        self,
        engine: str,
        adapter: Any,
        thread_id: str,
        events: list[dict[str, Any]],
    ) -> None:
        for ev in events:
            if not isinstance(ev, dict):
                continue
            rid = str(ev.get("run_id") or "").strip()
            outcome = str(ev.get("outcome") or "completed").strip().lower()
            if not rid or outcome != "completed":
                continue
            if ev.get("sync") or self._event_watcher is None:
                self.deliver_unsolicited_run(engine, adapter, thread_id, rid)
            else:
                self._event_watcher.enqueue_delivery(engine, adapter, thread_id, rid)

    # ---- SSE pub/sub

    def subscribe(self) -> queue.Queue[tuple[str, dict[str, Any]] | None]:
        q: queue.Queue[tuple[str, dict[str, Any]] | None] = queue.Queue(maxsize=128)
        with self._lock:
            self._subscribers.add(q)
        self._wake_external_tailer()
        return q

    def subscribe_with_replay(
        self,
        last_event_id: int | None = None,
    ) -> tuple[
        queue.Queue[tuple[int, str, dict[str, Any]] | None],
        list[tuple[int, str, dict[str, Any]]],
        bool,
        int,
    ]:
        """Subscribe to sequenced SSE events and compute missed events since `last_event_id`."""
        q: queue.Queue[tuple[int, str, dict[str, Any]] | None] = queue.Queue(maxsize=256)
        replay: list[tuple[int, str, dict[str, Any]]] = []
        replay_gap = False
        with self._lock:
            current_seq = self._event_seq
            if last_event_id is not None and last_event_id >= 0:
                if last_event_id > current_seq:
                    # Server restarted with a lower sequence counter.
                    replay_gap = True
                elif last_event_id < current_seq:
                    if not self._event_ring:
                        replay_gap = True
                    else:
                        oldest_seq = self._event_ring[0][0]
                        if last_event_id + 1 < oldest_seq:
                            replay_gap = True
                        else:
                            replay = [item for item in self._event_ring if item[0] > last_event_id]
            self._seq_subscribers.add(q)
        self._wake_external_tailer()
        return q, replay, replay_gap, current_seq

    def unsubscribe(self, q: Any) -> None:
        with self._lock:
            self._subscribers.discard(q)
            self._seq_subscribers.discard(q)

    def encode_sse_frame(self, event_id: int, event: str, payload: dict[str, Any]) -> bytes:
        """Return pre-encoded UTF-8 SSE frame bytes for `event_id` (shared across subscribers/replays)."""
        with self._lock:
            cached = self._frame_cache.get(event_id)
        if cached is not None:
            return cached
        frame = (
            f"id: {event_id}\nevent: {event}\n"
            f"data: {json.dumps(payload, ensure_ascii=False, separators=(',', ':'))}\n\n"
        ).encode("utf-8")
        if event != "delta":
            with self._lock:
                self._frame_cache[event_id] = frame
                while len(self._frame_cache) > self._frame_cache_max:
                    self._frame_cache.popitem(last=False)
        return frame

    def _emit(self, event: str, payload: dict[str, Any]) -> None:
        with self._lock:
            self._event_seq += 1
            seq = self._event_seq
            if event != "delta":
                self._event_ring.append((seq, event, payload))
            subs = list(self._subscribers)
            seq_subs = list(self._seq_subscribers)
        if not subs and not seq_subs:
            return
        if seq_subs:
            frame = (
                f"id: {seq}\nevent: {event}\n"
                f"data: {json.dumps(payload, ensure_ascii=False, separators=(',', ':'))}\n\n"
            ).encode("utf-8")
            with self._lock:
                self._frame_cache[seq] = frame
                while len(self._frame_cache) > self._frame_cache_max:
                    self._frame_cache.popitem(last=False)
        if subs:
            item = (event, payload)
            for q in subs:
                try:
                    q.put_nowait(item)
                except queue.Full:
                    try:
                        q.get_nowait()
                        q.put_nowait(item)
                    except Exception:
                        pass
        if seq_subs:
            seq_item = (seq, event, payload)
            for q in seq_subs:
                try:
                    q.put_nowait(seq_item)
                except queue.Full:
                    try:
                        q.get_nowait()
                        q.put_nowait(seq_item)
                    except Exception:
                        pass

    def _snapshot_active_stream_locked(self) -> dict[str, Any] | None:
        s = self._active_stream
        if s is None:
            return None
        return dict(s)

    def _queued_message_ids_locked(self) -> list[str]:
        ids = [
            str(j["user_id"])
            for j in self._queue
            if isinstance(j.get("user_id"), str)
            and j.get("origin") != "wake"
            and not _is_internal_prompt_text(j.get("text"))
        ]
        if (
            self._active_job is not None
            and self._active_job.get("t3_queued_run_id")
            and self._active_job.get("origin") != "wake"
            and not _is_internal_prompt_text(self._active_job.get("text"))
            and isinstance(self._active_job.get("user_id"), str)
        ):
            aid = str(self._active_job["user_id"])
            if aid not in ids:
                ids.insert(0, aid)
        return ids

    def _active_browser_handoffs(self) -> list[dict[str, Any]]:
        fn = self.browser_handoffs_fn
        if fn is None:
            return []
        try:
            items = fn()
            return [dict(x) for x in items] if isinstance(items, list) else []
        except Exception:
            return []

    def emit_browser_handoff(self, payload: dict[str, Any]) -> None:
        """Broadcast a live browser_handoff SSE event to all connected chat streams."""
        if isinstance(payload, dict):
            self._emit("browser_handoff", payload)

    def _has_pending_inputs_for_active_turn(self) -> bool:
        with self._pending_lock:
            if self._pending_inputs:
                return True
        return bool(self._active_browser_handoffs())

    def _local_running_locked(self) -> bool:
        return self._in_flight > 0 or bool(self._queue) or self.store.has_pending()

    def _probe_t3_thread_busy(
        self,
        engine: str | None = None,
        *,
        force: bool = False,
        emit_on_change: bool = False,
    ) -> dict[str, Any]:
        """Lightweight cached check of whether the active T3 thread is busy externally."""
        eng = engine if engine in VALID_ENGINES else self._current_engine()
        adapter = self._adapter_for(eng)
        empty = {
            "busy": False,
            "busy_kind": None,
            "reason": None,
            "active_run_id": None,
            "pending_bg_tasks": 0,
            "background_tasks": [],
            "busy_since": None,
            "thread_id": None,
        }
        if adapter is None or not hasattr(adapter, "active_thread_id"):
            return empty
        client = getattr(adapter, "client", None)
        if client is None or not hasattr(client, "call_tool"):
            return empty
        try:
            tid = adapter.active_thread_id()
        except Exception:
            tid = None
        if not isinstance(tid, str) or not tid.strip():
            return empty
        tid = tid.strip()

        now_mono = time.monotonic()
        prev_busy: bool | None = None
        inflight_key = (eng, tid)
        leader_ev: threading.Event | None = None
        wait_ev: threading.Event | None = None
        with self._lock:
            cached = self._t3_busy_cache.get(eng)
            if cached is not None:
                prev_busy = bool(cached.get("busy"))
                if (
                    not force
                    and cached.get("thread_id") == tid
                    and (now_mono - float(cached.get("checked_at") or 0.0)) < self._t3_busy_cache_ttl
                ):
                    return {
                        "busy": bool(cached.get("busy")),
                        "busy_kind": cached.get("busy_kind"),
                        "reason": cached.get("reason"),
                        "active_run_id": cached.get("active_run_id"),
                        "pending_bg_tasks": int(cached.get("pending_bg_tasks") or 0),
                        "background_tasks": list(cached.get("background_tasks") or []),
                        "busy_since": cached.get("busy_since"),
                        "thread_id": tid,
                    }
            if not force:
                existing_ev = self._t3_busy_inflight.get(inflight_key)
                if existing_ev is not None:
                    wait_ev = existing_ev
                else:
                    leader_ev = threading.Event()
                    self._t3_busy_inflight[inflight_key] = leader_ev

        if wait_ev is not None:
            wait_ev.wait(timeout=5.0)
            with self._lock:
                cached_after = self._t3_busy_cache.get(eng)
                if cached_after is not None and cached_after.get("thread_id") == tid:
                    return {
                        "busy": bool(cached_after.get("busy")),
                        "busy_kind": cached_after.get("busy_kind"),
                        "reason": cached_after.get("reason"),
                        "active_run_id": cached_after.get("active_run_id"),
                        "pending_bg_tasks": int(cached_after.get("pending_bg_tasks") or 0),
                        "background_tasks": list(cached_after.get("background_tasks") or []),
                        "busy_since": cached_after.get("busy_since"),
                        "thread_id": tid,
                    }

        try:
            try:
                res = client.call_tool(
                    "t3_thread_read",
                    {"threadId": tid, "view": "activity", "limit": 1},
                )
                info = _extract_t3_thread_busy_info(res)
                active_rid = info.get("active_run_id")
                if (
                    info.get("busy")
                    and isinstance(active_rid, str)
                    and active_rid
                    and int(info.get("pending_bg_tasks") or 0) == 0
                    and info.get("work_state") != "waiting_for_children"
                    and self.delivery_store.has_run(tid, active_rid)
                ):
                    info = {
                        "busy": False,
                        "busy_kind": None,
                        "reason": None,
                        "active_run_id": None,
                        "latest_run_id": None,
                        "pending_bg_tasks": 0,
                        "background_tasks": [],
                        "work_state": "",
                        "busy_since": None,
                    }
                elif info.get("background_tasks"):
                    info = {**info, "background_tasks": self._enrich_background_tasks(client, info["background_tasks"])}
            except Exception:
                info = {
                    "busy": False,
                    "busy_kind": None,
                    "reason": None,
                    "active_run_id": None,
                    "latest_run_id": None,
                    "pending_bg_tasks": 0,
                    "background_tasks": [],
                    "work_state": "",
                    "busy_since": None,
                }

            should_emit = False
            queued_ids: list[str] = []
            busy_since: float | None = None
            with self._lock:
                old = self._t3_busy_cache.get(eng)
                if old is not None:
                    prev_busy = bool(old.get("busy"))
                if info["busy"]:
                    parsed_since = info.get("busy_since")
                    if (
                        old is not None
                        and bool(old.get("busy"))
                        and old.get("thread_id") == tid
                        and isinstance(old.get("busy_since"), (int, float))
                        and float(old["busy_since"]) > 0.0
                    ):
                        new_active = info.get("active_run_id")
                        old_active = old.get("active_run_id")
                        new_latest = info.get("latest_run_id")
                        old_latest = old.get("latest_run_id")
                        if new_active:
                            episode_changed = old_active is not None and new_active != old_active
                        else:
                            episode_changed = (
                                bool(new_latest)
                                and old_latest is not None
                                and new_latest != old_latest
                            )
                        if episode_changed and isinstance(parsed_since, (int, float)) and float(parsed_since) > 0.0:
                            busy_since = float(parsed_since)
                        else:
                            busy_since = float(old["busy_since"])
                    elif isinstance(parsed_since, (int, float)) and float(parsed_since) > 0.0:
                        busy_since = float(parsed_since)
                    else:
                        busy_since = float(self.clock())
                entry = {
                    **info,
                    "busy_since": busy_since,
                    "thread_id": tid,
                    "checked_at": time.monotonic(),
                }
                self._t3_busy_cache[eng] = entry
                if emit_on_change and old is not None and _busy_emit_sig(old) != _busy_emit_sig(entry):
                    if not self._local_running_locked():
                        should_emit = True
                        queued_ids = self._queued_message_ids_locked()
        finally:
            if leader_ev is not None:
                with self._lock:
                    if self._t3_busy_inflight.get(inflight_key) is leader_ev:
                        self._t3_busy_inflight.pop(inflight_key, None)
                leader_ev.set()

        if should_emit:
            self._emit(
                "state",
                {
                    "running": bool(info["busy"]),
                    "busy_kind": info.get("busy_kind"),
                    "busy_reason": info["reason"],
                    "busy_since": busy_since,
                    "background_tasks": list(info.get("background_tasks") or []),
                    "engine": eng,
                    "queued_ids": queued_ids,
                    "ts": int(self.clock()),
                },
            )
        if info["busy"] and self._ext_tail_thread is not None:
            self._wake_external_tailer()

        return {
            "busy": bool(info["busy"]),
            "busy_kind": info.get("busy_kind"),
            "reason": info["reason"],
            "active_run_id": info["active_run_id"],
            "pending_bg_tasks": int(info["pending_bg_tasks"] or 0),
            "background_tasks": list(info.get("background_tasks") or []),
            "busy_since": busy_since,
            "thread_id": tid,
        }

    def _on_t3_thread_settled(
        self,
        engine: str,
        thread_id: str,
        run_id: str,
        outcome: str,
    ) -> None:
        """Refresh T3 busy state on `thread.run_settled` and broadcast idle transition over SSE."""
        eng = engine if engine in VALID_ENGINES else self._current_engine()
        with self._lock:
            local_running = self._local_running_locked()
            prev_cached = self._t3_busy_cache.get(eng)
            self._ext_progress.pop(eng, None)
            self._ext_stream.pop(eng, None)
            if local_running:
                self._t3_busy_cache.pop(eng, None)
                return
        probed = self._probe_t3_thread_busy(eng, force=True, emit_on_change=False)
        with self._lock:
            local_running = self._local_running_locked()
            queued_ids = self._queued_message_ids_locked()
        if local_running:
            return
        now_busy = bool(probed["busy"])
        if now_busy:
            self._wake_external_tailer()
        self._pending_poll_wake.set()
        if _busy_emit_sig(prev_cached) != _busy_emit_sig(probed):
            self._emit(
                "state",
                {
                    "running": now_busy,
                    "busy_kind": probed.get("busy_kind") if now_busy else None,
                    "busy_reason": probed["reason"] if now_busy else None,
                    "busy_since": probed.get("busy_since") if now_busy else None,
                    "background_tasks": list(probed.get("background_tasks") or []) if now_busy else [],
                    "engine": eng,
                    "queued_ids": queued_ids,
                    "ts": int(self.clock()),
                },
            )
        self._emit_queue_snapshot(engine=eng)

    def _active_t3_queued_external_busy_locked(
        self,
        engine: str,
        prog: dict[str, Any] | None,
    ) -> tuple[bool, float | None, str | None]:
        """When the active local job is waiting in T3's queue behind an external run,
        return `(True, busy_since, busy_reason)` so callers preserve the external timer
        instead of resetting elapsed time to when the follow-up was queued."""
        active = self._active_job
        if active is None or active.get("engine") != engine:
            return False, None, None
        has_steps = bool(prog and prog.get("steps"))
        if has_steps:
            return False, None, None
        is_t3_queued = bool(active.get("t3_queued_run_id"))
        is_awaiting_ext = (
            bool(active.get("awaiting_t3_dispatch"))
            and isinstance(active.get("t3_external_busy_since"), (int, float))
            and float(active["t3_external_busy_since"]) > 0.0
        )
        if not is_t3_queued and not is_awaiting_ext:
            return False, None, None
        ext_since = active.get("t3_external_busy_since")
        ext_reason = active.get("t3_external_busy_reason")
        if not (isinstance(ext_since, (int, float)) and float(ext_since) > 0.0):
            cached = self._t3_busy_cache.get(engine)
            if isinstance(cached, dict) and cached.get("busy"):
                cand = cached.get("busy_since")
                if isinstance(cand, (int, float)) and float(cand) > 0.0:
                    ext_since = float(cand)
                    active["t3_external_busy_since"] = ext_since
                if not ext_reason and isinstance(cached.get("reason"), str):
                    ext_reason = cached["reason"]
                    active["t3_external_busy_reason"] = ext_reason
        since_val = float(ext_since) if isinstance(ext_since, (int, float)) and float(ext_since) > 0.0 else None
        reason_val = ext_reason if isinstance(ext_reason, str) and ext_reason.strip() else "Agent is working…"
        return True, since_val, reason_val

    def snapshot_state(self) -> dict[str, Any]:
        cur_engine = self._current_engine()
        with self._lock:
            local_running = self._local_running_locked()
            queued_ids = self._queued_message_ids_locked()
            p = self._active_progress
            prog = (
                {
                    "engine": p["engine"],
                    "started": p["started"],
                    "steps": [dict(s) for s in p["steps"]],
                }
                if p is not None
                else None
            )
            streaming = self._snapshot_active_stream_locked()
            ext_override, ext_since, ext_reason = self._active_t3_queued_external_busy_locked(cur_engine, prog)
        busy_kind: str | None = "running" if local_running else None
        busy_reason: str | None = None
        busy_since: float | None = None
        background_tasks: list[dict[str, Any]] = []
        running = local_running
        if not local_running:
            probed = self._probe_t3_thread_busy(cur_engine, emit_on_change=False)
            if probed["busy"]:
                running = True
                busy_kind = probed.get("busy_kind")
                busy_reason = probed["reason"]
                busy_since = probed.get("busy_since")
                background_tasks = list(probed.get("background_tasks") or [])
                if prog is None:
                    prog = self._snapshot_ext_progress(cur_engine)
                if streaming is None:
                    streaming = self._snapshot_ext_stream(cur_engine)
        elif ext_override:
            ext_p = self._snapshot_ext_progress(cur_engine)
            prog = ext_p if (ext_p and ext_p.get("steps")) else None
            busy_reason = ext_reason
            busy_since = ext_since
            if busy_since is None:
                probed = self._probe_t3_thread_busy(cur_engine, emit_on_change=False)
                if probed["busy"]:
                    busy_since = probed.get("busy_since")
                    if probed.get("reason"):
                        busy_reason = probed["reason"]
        if local_running and not background_tasks:
            # Background agents stay visible while the main agent streams its own turn.
            probed_bg = self._probe_t3_thread_busy(cur_engine, emit_on_change=False)
            background_tasks = list(probed_bg.get("background_tasks") or [])
        with self._pending_lock:
            pending_inputs = [dict(x) for x in self._pending_inputs]
            queued_runs = _filter_user_queued_items(list(self._last_queue_items))
        return {
            "engine": cur_engine,
            "running": running,
            "busy_kind": busy_kind,
            "busy_reason": busy_reason,
            "busy_since": busy_since,
            "background_tasks": background_tasks,
            "pendingInputs": pending_inputs,
            "browser_handoffs": self._active_browser_handoffs(),
            "progress": prog,
            "streaming": streaming,
            "queued_ids": queued_ids,
            "queuedRuns": queued_runs,
            "ts": int(self.clock()),
        }

    def _record_last_channel(self, ts: float, *, channel: str = "app") -> None:
        ch = channel if channel in VALID_CHANNELS else "app"
        path = self.last_channel_file or os.environ.get("PCAPI_LAST_CHANNEL_FILE") or LAST_CHANNEL_FILE
        if not path:
            return
        try:
            target = os.path.abspath(os.path.expanduser(path))
            parent = os.path.dirname(target)
            if parent:
                os.makedirs(parent, mode=0o700, exist_ok=True)
            tmp = f"{target}.{os.getpid()}.{threading.get_ident()}.tmp"
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            try:
                with os.fdopen(fd, "w", encoding="utf-8") as f:
                    json.dump({"channel": ch, "ts": float(ts)}, f, separators=(",", ":"))
                    f.write("\n")
                    f.flush()
                os.replace(tmp, target)
            except Exception:
                try:
                    os.remove(tmp)
                except OSError:
                    pass
                raise
        except Exception:
            # Best-effort: never break chat send.
            pass

    def _current_engine(self) -> str:
        eng = self.engine_fn()
        return eng if eng in VALID_ENGINES else "claude"

    def is_running(self, *, include_t3: bool = True) -> bool:
        with self._lock:
            if self._local_running_locked():
                return True
        if not include_t3:
            return False
        return bool(self._probe_t3_thread_busy(self._current_engine(), emit_on_change=False)["busy"])

    def _new_id(self) -> str:
        return secrets.token_hex(8)

    def _worker_loop(self) -> None:
        while True:
            with self._lock:
                while not self._queue and not self._stop:
                    self._cond.wait()
                if self._stop:
                    return
                job = self._queue.popleft()
                if job.get("origin") == "wake" and self._queue:
                    coalesced = [job]
                    remaining_q: collections.deque[dict[str, Any]] = collections.deque()
                    target_engine = job["engine"]
                    while self._queue:
                        nxt = self._queue.popleft()
                        if nxt.get("origin") == "wake" and nxt.get("engine") == target_engine:
                            coalesced.append(nxt)
                        else:
                            remaining_q.append(nxt)
                    self._queue = remaining_q
                    if len(coalesced) > 1:
                        self._in_flight = max(1, self._in_flight - (len(coalesced) - 1))
                        job = _coalesce_wake_jobs(coalesced)
                self._active_job = job
                was_queued = bool(job.get("queued"))
                job["queued"] = False

            if was_queued and job.get("user_id"):
                updated = self.store.reposition_to_end(
                    job["user_id"],
                    created_at=float(self.clock()),
                    queued=False,
                )
                if updated is not None:
                    self._emit(
                        "message",
                        {
                            "message": _public_message(updated),
                            "running": True,
                            "engine": job["engine"],
                            "ts": int(self.clock()),
                        },
                    )

            msg_rec: dict[str, Any] | None = None
            post_persist: tuple[dict[str, Any], str, str, bool, bool] | None = None
            try:
                msg_rec = self._execute_job(job)
                post_persist = job.pop("_post_persist", None)
            finally:
                with self._lock:
                    next_in_flight = (
                        self._in_flight
                        if job.get("in_flight_released")
                        else max(0, self._in_flight - 1)
                    )
                    still_running = next_in_flight > 0 or bool(self._queue) or self.store.has_pending()
                if msg_rec is not None:
                    # Emit SSE message immediately from memory before disk persistence / FCM push.
                    self._emit(
                        "message",
                        {
                            "message": _public_message(msg_rec),
                            "running": still_running,
                            "engine": job["engine"],
                            "progress": None if not still_running else self._snapshot_active_progress(),
                            "ts": int(self.clock()),
                        },
                    )
                elif job.get("_emit_state_on_finish"):
                    with self._lock:
                        queued_ids = self._queued_message_ids_locked()
                    self._emit(
                        "state",
                        {
                            "running": still_running,
                            "busy_kind": "running" if still_running else None,
                            "busy_reason": None,
                            "busy_since": None,
                            "background_tasks": [],
                            "engine": job["engine"],
                            "queued_ids": queued_ids,
                            "ts": int(self.clock()),
                        },
                    )
                if post_persist is not None:
                    rec_to_save, push_title, push_body, push_err, should_push = post_persist
                    try:
                        self.store.persist_record(rec_to_save)
                    except Exception as exc:
                        print(f"chat store persist error: {exc}", file=sys.stderr, flush=True)
                    if should_push:
                        self._push_reply(
                            push_title,
                            push_body,
                            is_error=push_err,
                            message=_public_message(rec_to_save),
                            running=still_running,
                        )
                with self._lock:
                    if self._active_job is job:
                        self._active_job = None
                    if not job.get("in_flight_released"):
                        job["in_flight_released"] = True
                        self._in_flight = max(0, self._in_flight - 1)
                self._wake_external_tailer()

    @staticmethod
    def _callable_accepts_param(fn: Any, param_name: str) -> bool:
        names, has_var_kw, _, _ = _inspect_callable_sig(fn)
        return has_var_kw or (param_name in names)

    @classmethod
    def _adapter_accepts_on_step(cls, adapter: Any) -> bool:
        return cls._callable_accepts_param(getattr(adapter, "send", None), "on_step")

    def _snapshot_active_progress(self) -> dict[str, Any] | None:
        with self._lock:
            p = self._active_progress
            if p is None:
                return None
            return {
                "engine": p["engine"],
                "started": p["started"],
                "steps": [dict(s) for s in p["steps"]],
            }

    def _execute_job(self, job: dict[str, Any]) -> dict[str, Any] | None:
        engine = job["engine"]
        user_id: str | None = job.get("user_id")
        origin = str(job.get("origin") or "app")
        channel = str(job.get("channel") or "app")
        text = job["text"]
        fresh = bool(job.get("fresh", False))
        attachments = job.get("attachments") or []
        adapter = self._adapter_for(engine)
        label = _engine_label(engine)

        started_ts = float(self.clock())
        phase_started_ts = started_ts
        assistant_msg_id = self._new_id()
        stream_msg_id = assistant_msg_id
        stream_item_key: str | None = None
        stream_msg_id_by_key: dict[str, tuple[str, float]] = {}
        stream_created_at = 0.0
        delivered_midturn_count = [0]
        final_item_meta: list[dict[str, Any] | None] = [None]
        raw_steps: list[dict[str, Any]] = []
        step_index_by_id: dict[str, int] = {}
        html_renders: list[dict[str, Any]] = []
        html_render_index_by_id: dict[str, int] = {}
        progress_lock = threading.Lock()
        last_publish = 0.0
        flush_timer: list[threading.Timer | None] = [None]
        delta_lock = threading.Lock()
        media_lock = threading.Lock()
        media_cache: dict[str, dict[str, Any]] = {}
        last_delta_publish = 0.0
        last_delta_text = ""
        pending_delta_text = ""
        delta_timer: list[threading.Timer | None] = [None]
        job_finished = threading.Event()

        def _snapshot_html_renders() -> list[dict[str, Any]]:
            with progress_lock:
                return [dict(r) for r in html_renders]

        def _publish_delta(text_val: str, *, force_emit: bool = False) -> None:
            nonlocal stream_created_at, last_delta_text
            renders_snap = _snapshot_html_renders()
            if job_finished.is_set() or job.get("stopped"):
                return
            if text_val:
                with media_lock:
                    display_text, _ = self._prepare_assistant_media(
                        text_val,
                        cache=media_cache,
                        streaming=True,
                    )
            else:
                display_text = ""
            if not display_text and not (force_emit and renders_snap):
                return
            with delta_lock:
                cur_sid = stream_msg_id
                cur_key = stream_item_key
                if stream_created_at <= 0.0:
                    stream_created_at = self._monotonic_now()
                cur_created = stream_created_at
                if cur_key:
                    stream_msg_id_by_key[cur_key] = (cur_sid, cur_created)
                prev = last_delta_text
                delta_suffix = display_text[len(prev):] if prev and display_text.startswith(prev) else None
                last_delta_text = display_text
            stream_snap: dict[str, Any] = {
                "id": cur_sid,
                "role": "assistant",
                "engine": engine,
                "text": display_text,
                "created_at": cur_created,
                "status": "streaming",
                "reply_to": user_id,
            }
            if renders_snap:
                stream_snap["htmlRenders"] = renders_snap
            with self._lock:
                if job_finished.is_set() or job.get("stopped"):
                    return
                self._active_stream = stream_snap
            payload: dict[str, Any] = {
                "id": cur_sid,
                "reply_to": user_id,
                "engine": engine,
                "text": display_text,
                "delta": delta_suffix,
                "created_at": cur_created,
                "running": True,
                "ts": int(self.clock()),
            }
            if renders_snap:
                payload["htmlRenders"] = renders_snap
            self._emit("delta", payload)

        def on_html_render(render: dict[str, Any]) -> None:
            if job_finished.is_set() or job.get("stopped") or not isinstance(render, dict):
                return
            rid = str(render.get("id") or "").strip()
            html_str = render.get("html")
            if not rid or not isinstance(html_str, str) or not html_str.strip():
                return
            clean_render = {
                "id": rid,
                "title": _clip(render.get("title") or "Visual", 120) or "Visual",
                "html": html_str,
                "height": max(80, min(2000, int(render.get("height") or 420))),
            }
            changed = False
            with progress_lock:
                if rid in html_render_index_by_id:
                    idx = html_render_index_by_id[rid]
                    if html_renders[idx] != clean_render:
                        html_renders[idx] = clean_render
                        changed = True
                elif len(html_renders) < MAX_HTML_RENDERS_PER_MSG:
                    html_render_index_by_id[rid] = len(html_renders)
                    html_renders.append(clean_render)
                    changed = True
            if changed:
                with delta_lock:
                    cur_txt = pending_delta_text or last_delta_text
                _publish_delta(cur_txt, force_emit=True)

        def on_delta(full_text: str, *, item_key: str | None = None) -> None:
            nonlocal last_delta_publish, pending_delta_text, stream_msg_id, stream_item_key, stream_created_at, last_delta_text
            if job_finished.is_set() or job.get("stopped") or not full_text:
                return
            now_mono = time.monotonic()
            should_publish = False
            with delta_lock:
                if item_key is not None and item_key != stream_item_key:
                    existing_pair = stream_msg_id_by_key.get(item_key)
                    if existing_pair is not None:
                        stream_msg_id, stream_created_at = existing_pair
                    elif stream_item_key is None and delivered_midturn_count[0] == 0:
                        stream_msg_id = assistant_msg_id
                        stream_created_at = 0.0
                    else:
                        stream_msg_id = self._new_id()
                        stream_created_at = 0.0
                    stream_item_key = item_key
                    last_delta_text = ""
                    pending_delta_text = ""
                    last_delta_publish = 0.0
                if full_text == pending_delta_text:
                    return
                pending_delta_text = full_text
                elapsed = now_mono - last_delta_publish
                if last_delta_publish <= 0.0 or elapsed >= DELTA_MIN_INTERVAL:
                    last_delta_publish = now_mono
                    should_publish = True
                    if delta_timer[0] is not None:
                        delta_timer[0].cancel()
                        delta_timer[0] = None
                elif delta_timer[0] is None:
                    delay_s = max(0.01, DELTA_MIN_INTERVAL - elapsed)

                    def _deferred_delta() -> None:
                        nonlocal last_delta_publish
                        with delta_lock:
                            delta_timer[0] = None
                            txt = pending_delta_text
                            last_delta_publish = time.monotonic()
                        if txt:
                            _publish_delta(txt)

                    t = threading.Timer(delay_s, _deferred_delta)
                    t.daemon = True
                    delta_timer[0] = t
                    t.start()
            if should_publish:
                _publish_delta(full_text)

        def _serialize_step(s: dict[str, Any], *, finalize: bool = False, is_error_turn: bool = False) -> dict[str, Any]:
            out_s: dict[str, Any] = {
                "t": s["t"],
                "text": s["text"],
                "kind": s.get("kind") or "tool",
            }
            if s.get("toolName"):
                out_s["toolName"] = s["toolName"]
            if s.get("category"):
                out_s["category"] = s["category"]
            if s.get("summary"):
                out_s["summary"] = s["summary"]
            if s.get("command"):
                out_s["command"] = s["command"]
            if s.get("output"):
                out_s["output"] = s["output"]
            if s.get("fullText"):
                out_s["fullText"] = s["fullText"]
            if s.get("startedAt") is not None:
                out_s["startedAt"] = s["startedAt"]
            st = s.get("status")
            was_running = st == "running"
            if finalize and was_running:
                st = "error" if is_error_turn else "done"
            if st:
                out_s["status"] = st
            elapsed_val = s.get("elapsedMs")
            if finalize and was_running and elapsed_val is None and s.get("startedAt") is not None:
                elapsed_val = max(0, int(round((float(self.clock()) - float(s["startedAt"])) * 1000.0)))
            if elapsed_val is not None:
                out_s["elapsedMs"] = int(elapsed_val)
            return out_s

        def _publish_progress() -> None:
            if job_finished.is_set() or job.get("stopped"):
                return
            with progress_lock:
                snap_steps = [_serialize_step(s) for s in raw_steps[-MAX_PROGRESS_STEPS:]]
                cur_phase_start = phase_started_ts
            snap: dict[str, Any] | None = None
            with self._lock:
                if not job_finished.is_set() and not job.get("stopped"):
                    snap = {
                        "engine": engine,
                        "started": cur_phase_start,
                        "steps": snap_steps,
                    }
                    self._active_progress = snap
            if snap is not None:
                self._emit(
                    "progress",
                    {
                        "running": True,
                        "progress": {
                            "engine": snap["engine"],
                            "started": snap["started"],
                            "steps": snap["steps"],
                        },
                        "ts": int(self.clock()),
                    },
                )

        def on_step(
            step_text: str,
            kind: str = "tool",
            step_id: str | None = None,
            meta: dict[str, Any] | None = None,
        ) -> None:
            nonlocal last_publish
            cleaned = _truncate_inline(step_text, MAX_PROGRESS_STEP_LEN)
            if not cleaned:
                return
            now_mono = time.monotonic()
            now_epoch = float(self.clock())
            should_publish = False
            delay_s = 0.0
            m = meta if isinstance(meta, dict) else {}
            inferred_category = m.get("category") or (
                "other" if kind == "reasoning" else classify_tool_category(str(m.get("toolName") or ""), "", cleaned)
            )
            inferred_status = str(m.get("status") or "done")
            with progress_lock:
                if step_id and step_id in step_index_by_id:
                    idx = step_index_by_id[step_id]
                    cur = raw_steps[idx]
                    prev_sig = (
                        cur.get("text"),
                        cur.get("status"),
                        cur.get("output"),
                        cur.get("command"),
                        cur.get("fullText"),
                    )
                    cur["text"] = cleaned
                    cur["summary"] = cleaned
                    cur["kind"] = kind
                    if m.get("toolName"):
                        cur["toolName"] = m["toolName"]
                    if inferred_category:
                        cur["category"] = inferred_category
                    if m.get("command"):
                        cur["command"] = m["command"]
                    if m.get("output"):
                        cur["output"] = m["output"]
                    if m.get("fullText"):
                        cur["fullText"] = m["fullText"]
                    if m.get("status"):
                        prev_st = cur.get("status")
                        cur["status"] = inferred_status
                        if prev_st == "running" and inferred_status != "running" and cur.get("elapsedMs") is None:
                            s_at = cur.get("startedAt") or cur.get("t") or now_epoch
                            cur["elapsedMs"] = max(0, int(round((now_epoch - float(s_at)) * 1000.0)))
                    if m.get("elapsedMs") is not None:
                        cur["elapsedMs"] = int(m["elapsedMs"])
                    new_sig = (
                        cur.get("text"),
                        cur.get("status"),
                        cur.get("output"),
                        cur.get("command"),
                        cur.get("fullText"),
                    )
                    if prev_sig == new_sig:
                        return
                else:
                    if not step_id and raw_steps and raw_steps[-1]["text"] == cleaned and raw_steps[-1].get("fullText") == m.get("fullText"):
                        return
                    step_started = m.get("startedAt") if isinstance(m.get("startedAt"), (int, float)) else now_epoch
                    entry: dict[str, Any] = {
                        "t": now_epoch,
                        "text": cleaned,
                        "summary": cleaned,
                        "kind": kind,
                        "category": inferred_category,
                        "startedAt": float(step_started),
                        "status": inferred_status,
                    }
                    if m.get("toolName"):
                        entry["toolName"] = m["toolName"]
                    if m.get("command"):
                        entry["command"] = m["command"]
                    if m.get("output"):
                        entry["output"] = m["output"]
                    if m.get("fullText"):
                        entry["fullText"] = m["fullText"]
                    if m.get("elapsedMs") is not None:
                        entry["elapsedMs"] = int(m["elapsedMs"])
                    raw_steps.append(entry)
                    if step_id:
                        step_index_by_id[step_id] = len(raw_steps) - 1
                elapsed = now_mono - last_publish
                if last_publish <= 0.0 or elapsed >= self.progress_min_interval:
                    last_publish = now_mono
                    should_publish = True
                    if flush_timer[0] is not None:
                        flush_timer[0].cancel()
                        flush_timer[0] = None
                elif flush_timer[0] is None:
                    delay_s = max(0.01, self.progress_min_interval - elapsed)

                    def _deferred_flush() -> None:
                        nonlocal last_publish
                        with progress_lock:
                            flush_timer[0] = None
                            last_publish = time.monotonic()
                        _publish_progress()

                    t = threading.Timer(delay_s, _deferred_flush)
                    t.daemon = True
                    flush_timer[0] = t
                    t.start()
            if should_publish:
                _publish_progress()

        def on_t3_state(t3_state: dict[str, Any]) -> None:
            nonlocal started_ts, phase_started_ts
            if job_finished.is_set() or job.get("stopped") or not isinstance(t3_state, dict):
                return
            new_queued = bool(t3_state.get("queued"))
            is_steered_evt = bool(t3_state.get("steered"))
            changed_msg: dict[str, Any] | None = None
            new_tid: str | None = None
            with self._lock:
                if self._active_job is not job:
                    return
                was_t3_queued = bool(job.get("t3_queued_run_id"))
                job["awaiting_t3_dispatch"] = False
                if t3_state.get("thread_id"):
                    new_tid = str(t3_state["thread_id"])
                    job["t3_thread_id"] = new_tid
                if t3_state.get("run_id"):
                    job["t3_run_id"] = str(t3_state["run_id"])
                job["t3_queued_run_id"] = (
                    str(t3_state["queued_run_id"]) if t3_state.get("queued_run_id") else None
                )
                if t3_state.get("active_run_id"):
                    job["t3_active_run_id"] = str(t3_state["active_run_id"])
                if new_queued:
                    if not (
                        isinstance(job.get("t3_external_busy_since"), (int, float))
                        and float(job["t3_external_busy_since"]) > 0.0
                    ):
                        cached_busy = self._t3_busy_cache.get(engine)
                        if isinstance(cached_busy, dict) and cached_busy.get("busy"):
                            cand_since = cached_busy.get("busy_since")
                            if isinstance(cand_since, (int, float)) and float(cand_since) > 0.0:
                                job["t3_external_busy_since"] = float(cand_since)
                            if not job.get("t3_external_busy_reason") and isinstance(cached_busy.get("reason"), str):
                                job["t3_external_busy_reason"] = cached_busy["reason"]
                else:
                    ext_since = job.get("t3_external_busy_since")
                    if (
                        (job.get("t3_promoted_target_run_id") or is_steered_evt)
                        and isinstance(ext_since, (int, float))
                        and float(ext_since) > 0.0
                    ):
                        started_ts = min(started_ts, float(ext_since))
                        if delivered_midturn_count[0] == 0:
                            phase_started_ts = started_ts
                        if self._active_progress is not None:
                            self._active_progress["started"] = phase_started_ts
                    elif was_t3_queued:
                        started_ts = float(self.clock())
                        if delivered_midturn_count[0] == 0:
                            phase_started_ts = started_ts
                        if self._active_progress is not None:
                            self._active_progress["started"] = phase_started_ts
                cur_msg = self.store.get_by_id(user_id) if user_id else None
                if cur_msg is not None and user_id and (
                    bool(cur_msg.get("queued")) != new_queued
                    or (is_steered_evt and not cur_msg.get("steered"))
                ):
                    if not new_queued:
                        upd_kw: dict[str, Any] = {"queued": False}
                        if is_steered_evt:
                            upd_kw["steered"] = True
                        changed_msg = self.store.reposition_to_end(
                            user_id,
                            created_at=float(self.clock()),
                            **upd_kw,
                        )
                    else:
                        changed_msg = self.store.update(user_id, queued=True)
            if new_tid and self._event_watcher is not None:
                self._event_watcher.refresh_threads()
            if changed_msg is not None:
                self._emit(
                    "message",
                    {
                        "message": _public_message(changed_msg),
                        "running": True,
                        "engine": engine,
                        **({"steered": True} if is_steered_evt else {}),
                        "ts": int(self.clock()),
                    },
                )

        def get_promoted_run_id() -> str | None:
            with self._lock:
                val = job.get("t3_promoted_target_run_id")
                return str(val) if isinstance(val, str) and val else None

        def wait_pending_queue_op() -> None:
            with self._lock:
                ev = job.get("t3_queue_op_event")
            if isinstance(ev, threading.Event):
                ev.wait(timeout=2.0)

        accepts_t3_state = self._callable_accepts_param(getattr(adapter, "send", None), "on_t3_state")
        with self._lock:
            cached_busy = self._t3_busy_cache.get(engine)
            if (
                isinstance(cached_busy, dict)
                and cached_busy.get("busy")
                and cached_busy.get("busy_kind") == "running"
                and isinstance(cached_busy.get("busy_since"), (int, float))
                and float(cached_busy["busy_since"]) > 0.0
            ):
                job["t3_external_busy_since"] = float(cached_busy["busy_since"])
                if isinstance(cached_busy.get("reason"), str) and cached_busy["reason"].strip():
                    job["t3_external_busy_reason"] = cached_busy["reason"]
            if accepts_t3_state:
                job["awaiting_t3_dispatch"] = True
            self._active_progress = {
                "engine": engine,
                "started": phase_started_ts,
                "steps": [],
            }

        def _build_progress_from(
            steps_list: list[dict[str, Any]],
            start_epoch: float,
            *,
            is_error_turn: bool = False,
        ) -> dict[str, Any] | None:
            steps_copy = list(steps_list)
            # Drop trailing assistant text steps emitted after the last tool_use (the final reply itself).
            while steps_copy and steps_copy[-1].get("kind") == "text":
                steps_copy.pop()
            if not steps_copy:
                return None
            duration_s = max(1, int(round(max(0.0, float(self.clock()) - start_epoch))))
            tool_count = sum(1 for s in steps_copy if (s.get("kind") or "tool") == "tool")
            reasoning_count = sum(1 for s in steps_copy if s.get("kind") == "reasoning")
            return {
                "started": start_epoch,
                "duration_s": duration_s,
                "step_count": len(steps_copy),
                "tool_count": tool_count,
                "reasoning_count": reasoning_count,
                "steps": [
                    _serialize_step(s, finalize=True, is_error_turn=is_error_turn)
                    for s in steps_copy[-MAX_PROGRESS_STEPS:]
                ],
            }

        def _build_final_progress(*, is_error_turn: bool = False) -> dict[str, Any] | None:
            with progress_lock:
                steps_copy = list(raw_steps)
                cur_start = phase_started_ts
            return _build_progress_from(steps_copy, cur_start, is_error_turn=is_error_turn)

        def on_assistant_message(info: dict[str, Any]) -> bool:
            nonlocal phase_started_ts, assistant_msg_id, stream_msg_id, stream_item_key, stream_created_at
            nonlocal last_delta_text, pending_delta_text, last_delta_publish, last_publish
            if job_finished.is_set() or job.get("stopped") or job.get("cancelled"):
                return False
            if not isinstance(info, dict):
                return False
            raw_txt = str(info.get("text") or "").strip()
            if not raw_txt:
                return False
            tid = str(info.get("thread_id") or "").strip()
            raw_all = info.get("all_message_ids")
            all_mids = (
                [str(m).strip() for m in raw_all if isinstance(m, str) and m.strip()]
                if isinstance(raw_all, list) and raw_all
                else ([str(info["message_id"]).strip()] if info.get("message_id") else [])
            )
            push_fcm = bool(info.get("push_fcm", True))

            with self._delivery_lock:
                if tid and all_mids:
                    if not self.delivery_store.claim_message(tid, all_mids):
                        return False

                with delta_lock:
                    if delta_timer[0] is not None:
                        delta_timer[0].cancel()
                        delta_timer[0] = None
                    bubble_id: str | None = None
                    bubble_ts: float = 0.0
                    lookup_keys = [k for k in (info.get("item_id"), info.get("message_id"), *all_mids) if isinstance(k, str) and k]
                    for k in lookup_keys:
                        if k in stream_msg_id_by_key:
                            bubble_id, bubble_ts = stream_msg_id_by_key[k]
                            break
                    if bubble_id is None:
                        if delivered_midturn_count[0] == 0 and stream_item_key is None:
                            bubble_id = assistant_msg_id
                            assistant_msg_id = self._new_id()
                        else:
                            bubble_id = self._new_id()
                    elif bubble_id == assistant_msg_id:
                        assistant_msg_id = self._new_id()
                    if stream_item_key is None or stream_item_key in lookup_keys or stream_msg_id == bubble_id:
                        stream_item_key = None
                        stream_msg_id = assistant_msg_id
                        stream_created_at = 0.0
                        last_delta_text = ""
                        pending_delta_text = ""
                        last_delta_publish = 0.0

                with progress_lock:
                    if flush_timer[0] is not None:
                        flush_timer[0].cancel()
                        flush_timer[0] = None
                    drained_steps = list(raw_steps)
                    drained_renders = [dict(r) for r in html_renders]
                    prev_phase_start = phase_started_ts
                    raw_steps.clear()
                    step_index_by_id.clear()
                    html_renders.clear()
                    html_render_index_by_id.clear()
                    phase_started_ts = max(float(self.clock()), prev_phase_start + 0.001)
                    next_phase_start = phase_started_ts
                    last_publish = 0.0

                bubble_progress = _build_progress_from(drained_steps, prev_phase_start, is_error_turn=False)
                with media_lock:
                    clean_txt, bubble_atts = self._prepare_assistant_media(
                        raw_txt,
                        cache=media_cache,
                        streaming=False,
                    )
                if not clean_txt and not bubble_atts:
                    return False

                now_ts = bubble_ts if bubble_ts > 0.0 else self._monotonic_now()
                bubble_rec: dict[str, Any] = {
                    "id": bubble_id,
                    "role": "assistant",
                    "engine": engine,
                    "text": clean_txt,
                    "created_at": now_ts,
                    "status": "done",
                    "error": None,
                    "origin": origin,
                    "channel": channel,
                }
                if bubble_atts:
                    bubble_rec["attachments"] = bubble_atts
                if user_id:
                    bubble_rec["reply_to"] = user_id
                if bubble_progress is not None:
                    bubble_rec["progress"] = bubble_progress
                if drained_renders:
                    bubble_rec["htmlRenders"] = drained_renders[:MAX_HTML_RENDERS_PER_MSG]

                fresh_prog = {
                    "engine": engine,
                    "started": next_phase_start,
                    "steps": [],
                }
                with self._lock:
                    if self._active_stream is not None and self._active_stream.get("id") == bubble_id:
                        self._active_stream = None
                    if not job_finished.is_set() and not job.get("stopped"):
                        self._active_progress = dict(fresh_prog)

                saved = self.store.append(bubble_rec)
                delivered_midturn_count[0] += 1
                self._emit(
                    "message",
                    {
                        "message": _public_message(saved),
                        "running": True,
                        "engine": engine,
                        "progress": fresh_prog,
                        "ts": int(now_ts),
                    },
                )
                if push_fcm:
                    push_preview = clean_txt or _attachment_summary(bubble_atts)
                    self._push_reply(
                        label,
                        push_preview,
                        is_error=False,
                        message=_public_message(saved),
                        running=True,
                    )
                return True

        def on_final_item(it: dict[str, Any]) -> None:
            final_item_meta[0] = dict(it) if isinstance(it, dict) else None

        msg_rec: dict[str, Any] | None = None
        try:
            send_kwargs: dict[str, Any] = {"fresh": fresh}
            if attachments:
                send_kwargs["attachments"] = attachments
            if self._adapter_accepts_on_step(adapter):
                send_kwargs["on_step"] = on_step
            if self._callable_accepts_param(getattr(adapter, "send", None), "on_delta"):
                send_kwargs["on_delta"] = on_delta
            if self._callable_accepts_param(getattr(adapter, "send", None), "on_html_render"):
                send_kwargs["on_html_render"] = on_html_render
            if self._callable_accepts_param(getattr(adapter, "send", None), "on_t3_state"):
                send_kwargs["on_t3_state"] = on_t3_state
            if self._callable_accepts_param(getattr(adapter, "send", None), "get_promoted_run_id"):
                send_kwargs["get_promoted_run_id"] = get_promoted_run_id
            if self._callable_accepts_param(getattr(adapter, "send", None), "coordinator"):
                send_kwargs["coordinator"] = self.run_coordinator
            if self._callable_accepts_param(getattr(adapter, "send", None), "is_stopped"):
                send_kwargs["is_stopped"] = lambda: bool(job.get("stopped") or job.get("cancelled") or self._stop)
            if self._callable_accepts_param(getattr(adapter, "send", None), "on_unsolicited_runs"):
                send_kwargs["on_unsolicited_runs"] = (
                    lambda tid, evs, _eng=engine, _adp=adapter: self._dispatch_unsolicited_runs(_eng, _adp, tid, evs)
                )
            if self._callable_accepts_param(getattr(adapter, "send", None), "user_id"):
                send_kwargs["user_id"] = user_id
            if self._callable_accepts_param(getattr(adapter, "send", None), "on_assistant_message"):
                send_kwargs["on_assistant_message"] = on_assistant_message
            if self._callable_accepts_param(getattr(adapter, "send", None), "on_final_item"):
                send_kwargs["on_final_item"] = on_final_item
            if self._callable_accepts_param(getattr(adapter, "send", None), "wait_pending_queue_op"):
                send_kwargs["wait_pending_queue_op"] = wait_pending_queue_op
            if self._callable_accepts_param(getattr(adapter, "send", None), "has_pending_input"):
                send_kwargs["has_pending_input"] = self._has_pending_inputs_for_active_turn
            raw_reply = adapter.send(text, **send_kwargs)
            if job.get("cancelled") or job.get("stopped"):
                msg_rec = None
            else:
                raw_clean = str(raw_reply or "").strip()
                if not raw_clean and (delivered_midturn_count[0] > 0 or self._callable_accepts_param(getattr(adapter, "send", None), "on_assistant_message") and raw_reply == ""):
                    # All messages were already delivered live mid-turn (or absorbed into an already-delivered run):
                    # cleanly finish without emitting a duplicate or empty "(no response)" bubble.
                    msg_rec = None
                    job["_emit_state_on_finish"] = True
                else:
                    if raw_clean:
                        with media_lock:
                            reply, reply_attachments = self._prepare_assistant_media(
                                raw_clean,
                                cache=media_cache,
                                streaming=False,
                            )
                    else:
                        reply, reply_attachments = "", []
                    if not reply and not reply_attachments:
                        reply = "(no response)"
                    final_progress = _build_final_progress(is_error_turn=False)
                    final_html_renders = _snapshot_html_renders()
                    final_id = assistant_msg_id
                    final_created = stream_created_at
                    if final_item_meta[0] is not None:
                        fm = final_item_meta[0]
                        fm_keys = [
                            k
                            for k in (
                                fm.get("item_id"),
                                fm.get("message_id"),
                                *(fm.get("all_message_ids") or []),
                            )
                            if isinstance(k, str) and k
                        ]
                        with delta_lock:
                            for k in fm_keys:
                                if k in stream_msg_id_by_key:
                                    final_id, final_created = stream_msg_id_by_key[k]
                                    break
                    msg_rec = {
                        "id": final_id,
                        "role": "assistant",
                        "engine": engine,
                        "text": reply,
                        "created_at": final_created if final_created > 0.0 else self._monotonic_now(),
                        "status": "done",
                        "error": None,
                        "origin": origin,
                        "channel": channel,
                    }
                    if reply_attachments:
                        msg_rec["attachments"] = reply_attachments
                    if user_id:
                        msg_rec["reply_to"] = user_id
                    if final_progress is not None:
                        msg_rec["progress"] = final_progress
                    if final_html_renders:
                        msg_rec["htmlRenders"] = final_html_renders
                    self.store.append_memory(msg_rec)
                    push_preview = reply or _attachment_summary(reply_attachments) or "(no response)"
                    job["_post_persist"] = (msg_rec, label, push_preview, False, True)
        except Exception as exc:
            if job.get("stopped") or job.get("cancelled"):
                msg_rec = None
            else:
                err = _clip(str(exc) or type(exc).__name__, 300)
                final_progress = _build_final_progress(is_error_turn=True)
                msg_rec = {
                    "id": assistant_msg_id,
                    "role": "assistant",
                    "engine": engine,
                    "text": "",
                    "created_at": self._monotonic_now(),
                    "status": "error",
                    "error": err,
                    "origin": origin,
                    "channel": channel,
                }
                if user_id:
                    msg_rec["reply_to"] = user_id
                if final_progress is not None:
                    msg_rec["progress"] = final_progress
                self.store.append_memory(msg_rec)
                job["_post_persist"] = (msg_rec, f"{label} · Error", err, True, True)
        finally:
            job_finished.set()
            with progress_lock:
                if flush_timer[0] is not None:
                    flush_timer[0].cancel()
                    flush_timer[0] = None
            with delta_lock:
                if delta_timer[0] is not None:
                    delta_timer[0].cancel()
                    delta_timer[0] = None
            cleared_user: dict[str, Any] | None = None
            with self._lock:
                self._active_progress = None
                self._active_stream = None
                self._t3_busy_cache.pop(engine, None)
                job["t3_queued_run_id"] = None
                job["awaiting_t3_dispatch"] = False
                cur_u = self.store.get_by_id(user_id) if user_id else None
                if cur_u is not None and user_id and cur_u.get("queued"):
                    cleared_user = self.store.update(user_id, queued=False)
            if cleared_user is not None:
                self._emit(
                    "message",
                    {
                        "message": _public_message(cleared_user),
                        "running": self.is_running(),
                        "engine": engine,
                        "ts": int(self.clock()),
                    },
                )
        return msg_rec

    @staticmethod
    def _build_chat_push_extra(
        message: dict[str, Any] | None,
        *,
        running: bool | None = None,
        is_error: bool = False,
    ) -> dict[str, str]:
        """Build compact, backwards-compatible FCM data metadata for instant Android cache hydration.
        Never includes secrets; exact byte budget is enforced downstream by `Notify.send`."""
        if not isinstance(message, dict):
            return {}
        msg_id = str(message.get("id") or "").strip()
        if not msg_id:
            return {}
        extra: dict[str, str] = {
            "chat_event": "message",
            "chat_msg_id": msg_id,
            "chat_role": str(message.get("role") or "assistant"),
            "chat_engine": str(message.get("engine") or "claude"),
            "chat_status": str(message.get("status") or ("error" if is_error else "done")),
        }
        created_at = message.get("created_at")
        if isinstance(created_at, (int, float)) and created_at > 0:
            extra["chat_created_at"] = f"{float(created_at):.6f}"
        reply_to = message.get("reply_to")
        if isinstance(reply_to, str) and reply_to.strip():
            extra["chat_reply_to"] = reply_to.strip()
        if running is not None:
            extra["chat_running"] = "1" if running else "0"
        if message.get("attachments") or message.get("job_attachments"):
            extra["chat_has_attachments"] = "1"
        err_val = message.get("error")
        if isinstance(err_val, str) and err_val.strip():
            extra["chat_error"] = _clip(err_val, 300)
        raw_text = message.get("text")
        if isinstance(raw_text, str):
            # Cap pre-trimming so huge replies stay fast to serialize; Notify.send enforces exact UTF-8 byte cap.
            max_chars = 2400
            if len(raw_text) > max_chars:
                extra["chat_text"] = raw_text[:max_chars]
                extra["chat_text_truncated"] = "1"
            else:
                extra["chat_text"] = raw_text
        return extra

    def _send_notify(self, cat: str, title: str, body: str, *, extra: dict[str, str] | None = None) -> bool:
        if self.notify is None:
            return False
        fn = getattr(self.notify, "send_async", None) or getattr(self.notify, "send", None)
        if fn is None:
            return False
        kwargs: dict[str, Any] = {"link": "pccontrol://chat"}
        if extra and self._callable_accepts_param(fn, "extra"):
            kwargs["extra"] = extra
        fn(cat, title, body, **kwargs)
        return True

    def _push_reply(
        self,
        title: str,
        body: str,
        *,
        is_error: bool = False,
        message: dict[str, Any] | None = None,
        running: bool | None = None,
    ) -> bool:
        if self.notify is None:
            return False
        preview = _clip(body, 240)
        extra = self._build_chat_push_extra(message, running=running, is_error=is_error)
        try:
            return self._send_notify("chat", title, preview, extra=extra or None)
        except Exception as exc:
            print(f"chat notify failed: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
        return False

    def wait_idle(self, timeout: float = 5.0) -> bool:
        """Test helper: wait until queued jobs and pending unsolicited deliveries finish."""
        deadline = time.monotonic() + timeout
        while True:
            with self._lock:
                idle = (
                    self._in_flight == 0
                    and not self._queue
                    and self._active_job is None
                    and not self._steering_ids
                    and not self.store.has_pending()
                )
            if idle and (self._event_watcher is None or not self._event_watcher.has_pending_deliveries()):
                return True
            if time.monotonic() >= deadline:
                return False
            time.sleep(0.02)

    # ---- attachment storage

    def _resolve_uploaded_file(self, att_id: str) -> tuple[str, str] | None:
        if not isinstance(att_id, str) or not _ATT_ID_RE.match(att_id):
            return None
        with self._upload_index_lock:
            cached = self._upload_index.get(att_id)
        if cached is not None:
            cand, orig_name = cached
            if not os.path.islink(cand) and os.path.isfile(cand):
                return cand, orig_name
            with self._upload_index_lock:
                if self._upload_index.get(att_id) == cached:
                    self._upload_index.pop(att_id, None)
        if not os.path.isdir(self.uploads_dir):
            return None
        prefix = f"{att_id}_"
        root_real = os.path.realpath(self.uploads_dir)
        try:
            for entry in os.listdir(self.uploads_dir):
                if not entry.startswith(prefix):
                    continue
                cand = os.path.realpath(os.path.join(self.uploads_dir, entry))
                if not cand.startswith(root_real + os.sep):
                    continue
                if os.path.isfile(cand):
                    result = (cand, entry[len(prefix) :])
                    with self._upload_index_lock:
                        if len(self._upload_index) >= 2048:
                            self._upload_index.clear()
                        self._upload_index[att_id] = result
                    return result
        except OSError:
            return None
        return None

    def _save_uploaded_bytes(
        self,
        data: bytes,
        *,
        raw_name: Any,
        raw_mime: Any,
    ) -> tuple[int, dict[str, Any]]:
        if not data:
            return 400, {"error": "attachment is empty"}
        if len(data) > MAX_ATTACHMENT_BYTES:
            return 413, {"error": "attachment exceeds 15 MB limit"}

        safe_name = _sanitize_filename(raw_name, str(raw_mime or ""))
        mime_type = _sanitize_mime(raw_mime, safe_name)
        kind = _attachment_kind(mime_type, safe_name)
        att_id = self._new_id()

        os.makedirs(self.uploads_dir, mode=0o700, exist_ok=True)
        dest = os.path.join(self.uploads_dir, f"{att_id}_{safe_name}")
        fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(data)
        except Exception:
            try:
                os.remove(dest)
            except OSError:
                pass
            raise
        try:
            real_dest = os.path.realpath(dest)
            with self._upload_index_lock:
                if len(self._upload_index) >= 2048:
                    self._upload_index.clear()
                self._upload_index[att_id] = (real_dest, safe_name)
        except OSError:
            pass

        info: dict[str, Any] = {
            "id": att_id,
            "name": safe_name,
            "mime_type": mime_type,
            "size_bytes": len(data),
            "kind": kind,
            "url": f"/pc/api/chat/file/{att_id}",
        }
        if kind == "video":
            info.update(self._ensure_video_meta(att_id, dest))
        return 200, info

    # ---- video attachments (poster + ffprobe metadata cached in uploads_dir/.video-meta)

    @property
    def _video_meta_dir(self) -> str:
        return os.path.join(self.uploads_dir, ".video-meta")

    def _video_meta_paths(self, att_id: str) -> tuple[str, str]:
        base = os.path.join(self._video_meta_dir, att_id)
        return base + ".json", base + ".jpg"

    @staticmethod
    def _public_video_fields(att_id: str, meta: dict[str, Any]) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for key in ("duration_ms", "width", "height"):
            val = meta.get(key)
            if isinstance(val, int) and not isinstance(val, bool) and val > 0:
                out[key] = val
        if meta.get("poster"):
            out["poster_url"] = f"/pc/api/chat/file/{att_id}/poster"
        return out

    def _load_video_meta(self, att_id: str) -> dict[str, Any] | None:
        if not _ATT_ID_RE.match(att_id or ""):
            return None
        meta_path, poster_path = self._video_meta_paths(att_id)
        try:
            with open(meta_path, "r", encoding="utf-8") as f:
                meta = json.load(f)
        except (OSError, ValueError):
            return None
        if not isinstance(meta, dict):
            return None
        meta["poster"] = bool(meta.get("poster")) and os.path.isfile(poster_path)
        return self._public_video_fields(att_id, meta)

    def _ensure_video_meta(self, att_id: str, video_path: str) -> dict[str, Any]:
        """Probe duration/size and render a poster once per attachment; returns public fields."""
        cached = self._load_video_meta(att_id)
        if cached is not None:
            return cached
        meta_path, poster_path = self._video_meta_paths(att_id)
        try:
            os.makedirs(self._video_meta_dir, mode=0o700, exist_ok=True)
        except OSError:
            return {}
        meta: dict[str, Any] = dict(_chat_video.probe_video(video_path))
        try:
            meta["poster"] = _chat_video.make_poster(
                video_path, poster_path, duration_ms=meta.get("duration_ms")
            )
        except OSError:
            meta["poster"] = False
        try:
            tmp = meta_path + ".part"
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(meta, f)
            os.replace(tmp, meta_path)
        except OSError:
            pass
        return self._public_video_fields(att_id, meta)

    def video_poster_path(self, att_id: str) -> str | None:
        if not isinstance(att_id, str) or not _ATT_ID_RE.match(att_id):
            return None
        _, poster_path = self._video_meta_paths(att_id)
        if os.path.islink(poster_path) or not os.path.isfile(poster_path):
            return None
        return poster_path

    def _save_local_video_copy(self, real_path: str, raw_name: str) -> dict[str, Any] | None:
        """Chunk-copy a local video (<= 150 MB) into uploads_dir and attach poster/metadata."""
        safe_name = _sanitize_filename(raw_name)
        mime_type = _sanitize_mime(None, safe_name)
        att_id = self._new_id()
        os.makedirs(self.uploads_dir, mode=0o700, exist_ok=True)
        dest = os.path.join(self.uploads_dir, f"{att_id}_{safe_name}")
        try:
            size = _chat_video.copy_file_capped(real_path, dest, _chat_video.MAX_VIDEO_ATTACHMENT_BYTES)
        except (OSError, ValueError):
            return None
        if size <= 0:
            try:
                os.remove(dest)
            except OSError:
                pass
            return None
        with self._upload_index_lock:
            if len(self._upload_index) >= 2048:
                self._upload_index.clear()
            self._upload_index[att_id] = (os.path.realpath(dest), safe_name)
        info: dict[str, Any] = {
            "id": att_id,
            "name": safe_name,
            "mime_type": mime_type,
            "size_bytes": size,
            "kind": "video",
            "url": f"/pc/api/chat/file/{att_id}",
        }
        info.update(self._ensure_video_meta(att_id, dest))
        info["path"] = dest
        return info

    def _register_local_file(
        self,
        raw_path: str,
        *,
        cache: dict[str, dict[str, Any]] | None = None,
        max_files: int = MAX_ASSISTANT_ATTACHMENTS,
    ) -> dict[str, Any] | None:
        """Safely copy an existing local regular file into `uploads_dir` as a chat attachment."""
        local_path = _parse_local_file_path(raw_path)
        if not local_path:
            return None
        if not os.path.exists(local_path) and "%" in local_path:
            unquoted = urllib.parse.unquote(local_path)
            if unquoted.startswith("/") and not unquoted.startswith("//") and "\x00" not in unquoted:
                if os.path.exists(unquoted):
                    local_path = unquoted
        try:
            real_path = os.path.realpath(local_path)
        except OSError:
            return None
        if cache is not None and real_path in cache:
            return dict(cache[real_path])
        if cache is not None and len(cache) >= max_files:
            return None
        try:
            st = os.stat(real_path)
        except OSError:
            return None
        if not stat.S_ISREG(st.st_mode):
            return None
        if _chat_video.is_video_name(real_path):
            if st.st_size <= 0 or st.st_size > _chat_video.MAX_VIDEO_ATTACHMENT_BYTES:
                return None
            stored = self._save_local_video_copy(real_path, os.path.basename(real_path))
            if stored is not None and cache is not None:
                cache[real_path] = dict(stored)
            return stored
        if st.st_size <= 0 or st.st_size > MAX_ATTACHMENT_BYTES:
            return None
        try:
            with open(real_path, "rb") as f:
                data = f.read(MAX_ATTACHMENT_BYTES + 1)
        except OSError:
            return None
        if not data or len(data) > MAX_ATTACHMENT_BYTES:
            return None

        raw_name = os.path.basename(real_path)
        guessed_mime = mimetypes.guess_type(raw_name)[0] or ""
        raw_mime = guessed_mime or _sniff_image_mime(data)
        if raw_mime in _SNIFFED_MIME_EXTS and not os.path.splitext(raw_name)[1]:
            raw_name = f"{raw_name}{_SNIFFED_MIME_EXTS[raw_mime]}"

        try:
            code, info = self._save_uploaded_bytes(data, raw_name=raw_name, raw_mime=raw_mime)
        except OSError:
            return None
        if code != 200:
            return None
        stored = dict(info)
        stored["path"] = os.path.join(self.uploads_dir, f"{info['id']}_{info['name']}")
        if cache is not None:
            cache[real_path] = dict(stored)
        return stored

    def _prepare_assistant_media(
        self,
        text: str,
        *,
        cache: dict[str, dict[str, Any]] | None = None,
        streaming: bool = False,
    ) -> tuple[str, list[dict[str, Any]]]:
        """Register local files from inline Markdown images and `SEND_FILE:` lines in assistant text."""
        if not text or ("![" not in text and "SEND_FILE:" not in text):
            return (text if streaming else text.strip()), []
        eff_cache = cache if cache is not None else {}
        return _process_assistant_media_text(
            text,
            lambda p: self._register_local_file(p, cache=eff_cache),
            streaming=streaming,
        )

    def handle_upload_binary(
        self,
        data: bytes,
        *,
        name: str = "attachment",
        mime_type: str = "",
    ) -> tuple[int, dict[str, Any]]:
        return self._save_uploaded_bytes(data, raw_name=name, raw_mime=mime_type)

    def handle_upload(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        raw_b64 = body.get("data_base64")
        if not isinstance(raw_b64, str) or not raw_b64.strip():
            return 400, {"error": "data_base64 is required"}
        cleaned_b64 = "".join(raw_b64.split())
        # Quick upper-bound check before allocating decoded bytes.
        if len(cleaned_b64) > ((MAX_ATTACHMENT_BYTES + 2) // 3) * 4 + 4:
            return 413, {"error": "attachment exceeds 15 MB limit"}
        try:
            data = base64.b64decode(cleaned_b64, validate=True)
        except ValueError:
            return 400, {"error": "data_base64 is not valid base64"}
        return self._save_uploaded_bytes(
            data,
            raw_name=body.get("name"),
            raw_mime=body.get("mime_type"),
        )

    def handle_get_file(self, att_id: str) -> tuple[bytes, str, str] | None:
        found = self._resolve_uploaded_file(att_id)
        if found is None:
            return None
        abs_path, safe_name = found
        try:
            data = Path(abs_path).read_bytes()
        except OSError:
            return None
        mime_type = _safe_serve_mime(_sanitize_mime(None, safe_name))
        return data, mime_type, safe_name

    def resolve_file_for_serving(self, att_id: str) -> tuple[str, str, str, int] | None:
        """Return `(abs_path, serve_mime, safe_name, size)` for streaming without buffering."""
        found = self._resolve_uploaded_file(att_id)
        if found is None:
            return None
        abs_path, safe_name = found
        try:
            size = os.path.getsize(abs_path)
        except OSError:
            return None
        return abs_path, _safe_serve_mime(_sanitize_mime(None, safe_name)), safe_name, size

    # ---- HTTP handlers

    def handle_get_messages(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        before = (qs.get("before") or [""])[0].strip() or None
        after = (qs.get("after") or [""])[0].strip() or None
        include_id = (qs.get("include_id") or [""])[0].strip() or None
        compact = (qs.get("compact") or [""])[0].strip().lower() in ("1", "true", "yes")
        raw_limit = (qs.get("limit") or [str(DEFAULT_LIMIT)])[0]
        try:
            limit = int(raw_limit)
        except ValueError:
            return 400, {"error": "limit must be an integer"}
        after_found: bool | None = None
        if after and not before and not include_id:
            messages, has_more, after_found = self.store.get_messages_after(after, limit=limit)
        else:
            messages, has_more = self.store.get_messages(before=before, limit=limit, include_id=include_id)
        cur_engine = self._current_engine()
        with self._lock:
            queued_ids = self._queued_message_ids_locked()
            local_running = self._local_running_locked()
            p = self._active_progress
            prog = (
                {
                    "engine": p["engine"],
                    "started": p["started"],
                    "steps": [dict(s) for s in p["steps"]],
                }
                if p is not None
                else None
            )
            streaming = self._snapshot_active_stream_locked()
            event_seq = self._event_seq
            ext_override, ext_since, ext_reason = self._active_t3_queued_external_busy_locked(cur_engine, prog)
        running = local_running
        busy_kind: str | None = "running" if local_running else None
        busy_reason: str | None = None
        busy_since: float | None = None
        background_tasks: list[dict[str, Any]] = []
        if not local_running:
            probed = self._probe_t3_thread_busy(cur_engine, emit_on_change=True)
            if probed["busy"]:
                running = True
                busy_kind = probed.get("busy_kind")
                busy_reason = probed["reason"]
                busy_since = probed.get("busy_since")
                background_tasks = list(probed.get("background_tasks") or [])
                if prog is None:
                    prog = self._snapshot_ext_progress(cur_engine)
                if streaming is None:
                    streaming = self._snapshot_ext_stream(cur_engine)
        elif ext_override:
            ext_p = self._snapshot_ext_progress(cur_engine)
            prog = ext_p if (ext_p and ext_p.get("steps")) else None
            busy_reason = ext_reason
            busy_since = ext_since
            if busy_since is None:
                probed = self._probe_t3_thread_busy(cur_engine, emit_on_change=False)
                if probed["busy"]:
                    busy_since = probed.get("busy_since")
                    if probed.get("reason"):
                        busy_reason = probed["reason"]
        if local_running and not background_tasks:
            probed_bg = self._probe_t3_thread_busy(cur_engine, emit_on_change=False)
            background_tasks = list(probed_bg.get("background_tasks") or [])
        if compact and len(messages) > COMPACT_FULL_STEPS_TAIL:
            cutoff = len(messages) - COMPACT_FULL_STEPS_TAIL
            pub_messages = [
                _public_message(m, strip_progress_steps=(idx < cutoff))
                for idx, m in enumerate(messages)
            ]
        else:
            pub_messages = [_public_message(m) for m in messages]
        payload: dict[str, Any] = {
            "messages": pub_messages,
            "engine": cur_engine,
            "running": running,
            "busy_kind": busy_kind,
            "busy_reason": busy_reason,
            "busy_since": busy_since,
            "background_tasks": background_tasks,
            "browser_handoffs": self._active_browser_handoffs(),
            "progress": prog,
            "streaming": streaming,
            "queued_ids": queued_ids,
            "has_more": has_more,
            "last_event_id": event_seq,
            "ts": int(self.clock()),
        }
        if after_found is not None:
            payload["delta"] = after_found
            payload["after_found"] = after_found
        return 200, payload

    def handle_search(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        query = (qs.get("q") or [""])[0].strip()
        raw_limit = (qs.get("limit") or ["100"])[0]
        try:
            limit = int(raw_limit)
        except ValueError:
            return 400, {"error": "limit must be an integer"}
        if not query:
            return 200, {
                "query": "",
                "total": 0,
                "matches": [],
                "ts": int(self.clock()),
            }
        matches, total = self.store.search(query, limit=limit)
        return 200, {
            "query": query,
            "total": total,
            "matches": matches,
            "ts": int(self.clock()),
        }

    def _check_chat_rbac(self) -> tuple[int, dict[str, Any]] | None:
        if _auth_users_mod is None:
            return None
        principal = _auth_users_mod.get_current_principal()
        if principal is None or getattr(principal, "is_admin", True):
            return None
        caps = _auth_users_mod.capabilities_for_principal(principal)
        if not caps.get("chat"):
            return 403, {"error": "Forbidden: insufficient permissions for chat"}
        return None

    def _parse_and_resolve_job_attachments(
        self,
        raw_jobs: Any,
    ) -> tuple[int | None, dict[str, Any] | None, list[dict[str, Any]], list[str]]:
        """Validate `job_attachments`, enforce RBAC, resolve live job details, and build prompt blocks."""
        if raw_jobs is None:
            return None, None, [], []
        if not isinstance(raw_jobs, list):
            return 400, {"error": "job_attachments must be an array"}, [], []
        if len(raw_jobs) > MAX_JOB_ATTACHMENTS_PER_MSG:
            return 400, {"error": f"at most {MAX_JOB_ATTACHMENTS_PER_MSG} job attachments allowed"}, [], []
        if not raw_jobs:
            return None, None, [], []

        denied = self._check_chat_rbac()
        if denied is not None:
            return denied[0], denied[1], [], []

        jobs_svc = self.jobs_fn() if callable(self.jobs_fn) else None
        if jobs_svc is not None and hasattr(jobs_svc, "known_profiles"):
            known_profiles = frozenset(jobs_svc.known_profiles())
        elif jobs_svc is not None and hasattr(jobs_svc, "services"):
            known_profiles = frozenset(jobs_svc.services.keys())
        elif _jobs_mod is not None:
            known_profiles = frozenset(_jobs_mod.PROFILES_BY_ID.keys())
        else:
            known_profiles = frozenset({"ayush", "amrita"})

        principal = _auth_users_mod.get_current_principal() if _auth_users_mod is not None else None
        snapshots: list[dict[str, Any]] = []
        prompt_blocks: list[str] = []
        seen_keys: set[tuple[str, int]] = set()

        for item in raw_jobs:
            if not isinstance(item, dict):
                return 400, {"error": "invalid job attachment entry"}, [], []
            raw_profile = item.get("profile")
            if raw_profile is None:
                profile = _jobs_mod.DEFAULT_PROFILE if _jobs_mod is not None else "ayush"
            elif isinstance(raw_profile, str):
                profile = raw_profile.strip().lower()
            else:
                return 400, {"error": "job profile must be a string"}, [], []
            if not profile or not _JOB_PROFILE_RE.fullmatch(profile) or profile not in known_profiles:
                return 400, {"error": f"unknown job profile: {profile or '(empty)'}"}, [], []

            raw_jid = item.get("job_id")
            if raw_jid is None and "id" in item:
                raw_jid = item.get("id")
            if isinstance(raw_jid, bool):
                return 400, {"error": "job_id must be a positive integer"}, [], []
            try:
                if isinstance(raw_jid, int):
                    job_id = raw_jid
                elif isinstance(raw_jid, str) and raw_jid.strip().isdigit():
                    job_id = int(raw_jid.strip())
                else:
                    raise ValueError("not an int")
            except (TypeError, ValueError):
                return 400, {"error": "job_id must be a positive integer"}, [], []
            if job_id <= 0 or job_id > 10**12:
                return 400, {"error": "job_id must be a positive integer"}, [], []

            if principal is not None and not getattr(principal, "is_admin", True) and _auth_users_mod is not None:
                ok_prof, err_prof = _auth_users_mod.check_jobs_profile_access(
                    principal,
                    body={"profile": profile},
                    known_profiles=known_profiles,
                )
                if not ok_prof:
                    return 403, {"error": err_prof or "forbidden"}, [], []

            key = (profile, job_id)
            if key in seen_keys:
                continue
            seen_keys.add(key)

            detail: dict[str, Any] | None = None
            if jobs_svc is not None and hasattr(jobs_svc, "resolve_job_for_chat"):
                try:
                    detail = jobs_svc.resolve_job_for_chat(profile, job_id)
                except PermissionError as exc:
                    return 403, {"error": str(exc) or "forbidden"}, [], []
                except ValueError as exc:
                    return 400, {"error": str(exc) or "invalid job profile"}, [], []
                except Exception:
                    detail = None

            if _jobs_mod is not None:
                snap = _jobs_mod.job_attachment_snapshot(detail, profile=profile, job_id=job_id, fallback=item)
                block = _jobs_mod.format_attached_job_prompt(snap, detail)
            else:  # pragma: no cover
                snap = {
                    "profile": profile,
                    "job_id": job_id,
                    "title": str(item.get("title") or f"Job #{job_id}")[:240],
                    "company": str(item.get("company") or "")[:160],
                    "location": str(item.get("location") or "")[:160],
                    "salary": str(item.get("salary") or "")[:160],
                    "status": str(item.get("status") or "")[:32],
                    "url": str(item.get("url") or "")[:500],
                }
                block = (
                    f'<attached_job profile="{_xml_attr(profile)}" job_id="{job_id}" source="snapshot">\n'
                    f'Title: {snap["title"]}\nCompany: {snap["company"]}\n</attached_job>'
                )
            snapshots.append(snap)
            prompt_blocks.append(block)

        return None, None, snapshots, prompt_blocks

    def handle_send(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        denied = self._check_chat_rbac()
        if denied is not None:
            return denied

        raw_text = body.get("text")
        if raw_text is None:
            text = ""
        elif isinstance(raw_text, str):
            text = raw_text.strip()
        else:
            return 400, {"error": "text must be a string"}
        if len(text) > MAX_TEXT_LEN:
            return 400, {"error": f"text exceeds {MAX_TEXT_LEN} characters"}

        raw_atts = body.get("attachments")
        resolved_atts: list[dict[str, Any]] = []
        if raw_atts is not None:
            if not isinstance(raw_atts, list):
                return 400, {"error": "attachments must be an array"}
            if len(raw_atts) > MAX_ATTACHMENTS_PER_MSG:
                return 400, {"error": f"at most {MAX_ATTACHMENTS_PER_MSG} attachments allowed"}
            for item in raw_atts:
                if isinstance(item, str):
                    att_id = item.strip()
                    req_name = None
                    req_mime = None
                elif isinstance(item, dict):
                    att_id = str(item.get("id") or "").strip()
                    req_name = item.get("name")
                    req_mime = item.get("mime_type")
                else:
                    return 400, {"error": "invalid attachment entry"}
                found = self._resolve_uploaded_file(att_id)
                if found is None:
                    return 400, {"error": f"unknown attachment id: {att_id or '(empty)'}"}
                abs_path, stored_name = found
                try:
                    size_bytes = os.path.getsize(abs_path)
                except OSError:
                    return 400, {"error": f"attachment unavailable: {att_id}"}
                display_name = _sanitize_filename(req_name, str(req_mime or "")) if isinstance(req_name, str) and req_name.strip() else stored_name
                mime_type = _sanitize_mime(req_mime, stored_name)
                kind = _attachment_kind(mime_type, stored_name)
                resolved = {
                    "id": att_id,
                    "name": display_name,
                    "mime_type": mime_type,
                    "size_bytes": size_bytes,
                    "kind": kind,
                    "url": f"/pc/api/chat/file/{att_id}",
                    "path": abs_path,
                }
                if kind == "video":
                    resolved.update(self._ensure_video_meta(att_id, abs_path))
                resolved_atts.append(resolved)

        job_err_code, job_err_body, resolved_jobs, job_blocks = self._parse_and_resolve_job_attachments(
            body.get("job_attachments")
        )
        if job_err_code is not None and job_err_body is not None:
            return job_err_code, job_err_body

        if not text and not resolved_atts and not resolved_jobs:
            return 400, {"error": "text, attachments, or job_attachments is required"}

        raw_cid = body.get("client_id")
        client_id: str | None = None
        if raw_cid is not None:
            if not isinstance(raw_cid, str) or len(raw_cid.strip()) > MAX_CLIENT_ID_LEN:
                return 400, {"error": "invalid client_id"}
            client_id = raw_cid.strip() or None

        raw_reply_id = body.get("reply_to_id")
        reply_to_id: str | None = None
        if raw_reply_id is not None:
            if not isinstance(raw_reply_id, str) or len(raw_reply_id.strip()) > MAX_CLIENT_ID_LEN:
                return 400, {"error": "invalid reply_to_id"}
            reply_to_id = raw_reply_id.strip() or None

        raw_origin = body.get("origin")
        if raw_origin is None:
            origin = "app"
        elif isinstance(raw_origin, str) and raw_origin.strip().lower() == "app":
            origin = "app"
        else:
            return 400, {"error": "origin must be 'app'"}
        channel = "app"

        raw_mode = body.get("mode")
        if raw_mode is None or (isinstance(raw_mode, str) and not raw_mode.strip()):
            send_mode = "queue"
        elif isinstance(raw_mode, str) and raw_mode.strip().lower() in ("queue", "steer"):
            send_mode = raw_mode.strip().lower()
        else:
            return 400, {"error": "mode must be 'queue' or 'steer'"}

        if send_mode == "steer":
            steer_active_job: dict[str, Any] | None = None
            steer_t3_thread_id: str | None = None
            steer_ext_busy = False
            steer_engine = ""
            steer_adapter: Any = None
            steer_dispatch_text = text
            steer_reply_to_obj: dict[str, Any] | None = None
            can_attempt_steer = False

            with self._lock:
                if client_id:
                    existing = self.store.find_by_client_id(client_id)
                    if existing is not None:
                        user_msg, asst_msg = existing
                        return 200, {
                            "ok": True,
                            "deduped": True,
                            "user_message": _public_message(user_msg),
                            "assistant_message": _public_message(asst_msg) if asst_msg is not None else None,
                            "engine": self._current_engine(),
                            "running": self._in_flight > 0 or self.store.has_pending(),
                        }
                steer_engine = self._current_engine()
                steer_adapter = self._adapter_for(steer_engine)
                fresh_pending = self._fresh_next.get(steer_engine, False)
                reply_target = self.store.get_by_id(reply_to_id) if reply_to_id else None
                steer_reply_to_obj = _build_reply_to(reply_target) if reply_target is not None else None
                steer_with_reply = _prepend_reply_context(reply_target, text) if reply_target is not None else text
                steer_dispatch_text = _prepend_job_context(job_blocks, steer_with_reply)
                if not fresh_pending and hasattr(steer_adapter, "steer"):
                    if self._active_job is not None and self._active_job.get("engine") == steer_engine:
                        steer_active_job = self._active_job
                        steer_t3_thread_id = steer_active_job.get("t3_thread_id")
                        can_attempt_steer = True

            if not can_attempt_steer and steer_adapter is not None and hasattr(steer_adapter, "steer"):
                with self._lock:
                    no_local_active = self._active_job is None and not self._fresh_next.get(steer_engine, False)
                if no_local_active:
                    probed = self._probe_t3_thread_busy(steer_engine, emit_on_change=False)
                    if probed.get("busy") and probed.get("busy_kind") != "waiting_for_children":
                        steer_ext_busy = True
                        can_attempt_steer = True

            if can_attempt_steer:
                steer_succeeded = False
                steer_res: Any = None
                try:
                    steer_kwargs: dict[str, Any] = {}
                    if resolved_atts and self._callable_accepts_param(steer_adapter.steer, "attachments"):
                        steer_kwargs["attachments"] = resolved_atts
                    if steer_t3_thread_id and self._callable_accepts_param(steer_adapter.steer, "thread_id"):
                        steer_kwargs["thread_id"] = steer_t3_thread_id
                    steer_res = steer_adapter.steer(steer_dispatch_text, **steer_kwargs)
                    steer_succeeded = True
                except Exception as exc:
                    if not _is_not_running_steer_error(exc):
                        return 502, {"error": _clip(str(exc) or "Failed to steer message", 240)}

                if steer_succeeded:
                    with self._lock:
                        if client_id:
                            existing = self.store.find_by_client_id(client_id)
                            if existing is not None:
                                user_msg, asst_msg = existing
                                return 200, {
                                    "ok": True,
                                    "deduped": True,
                                    "user_message": _public_message(user_msg),
                                    "assistant_message": _public_message(asst_msg) if asst_msg is not None else None,
                                    "engine": self._current_engine(),
                                    "running": self._in_flight > 0 or self.store.has_pending() or steer_ext_busy,
                                }
                        now = self._monotonic_now()
                        user_id = self._new_id()
                        user_msg = self.store.append(
                            {
                                "id": user_id,
                                "role": "user",
                                "engine": steer_engine,
                                "text": text,
                                "created_at": now,
                                "status": "done",
                                "error": None,
                                "queued": False,
                                "steered": True,
                                "origin": origin,
                                "channel": channel,
                                **({"client_id": client_id} if client_id else {}),
                                **({"attachments": resolved_atts} if resolved_atts else {}),
                                **({"job_attachments": resolved_jobs} if resolved_jobs else {}),
                                **({"reply_to": steer_reply_to_obj} if steer_reply_to_obj is not None else {}),
                            }
                        )
                        if steer_active_job is not None:
                            steer_active_job.setdefault("steered_user_ids", []).append(user_id)
                        still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending() or steer_ext_busy

                    if isinstance(steer_res, dict):
                        steer_run_obj = steer_res.get("run") if isinstance(steer_res.get("run"), dict) else {}
                        raw_srid = steer_res.get("runId") or steer_res.get("queuedRunId") or steer_run_obj.get("runId")
                        steer_tid = steer_t3_thread_id or (
                            steer_adapter.active_thread_id() if hasattr(steer_adapter, "active_thread_id") else None
                        )
                        active_rid = steer_active_job.get("t3_run_id") if steer_active_job is not None else None
                        if (
                            isinstance(steer_tid, str)
                            and steer_tid.strip()
                            and isinstance(raw_srid, str)
                            and raw_srid.strip()
                            and raw_srid.strip() != active_rid
                        ):
                            self.delivery_store.record_submitted(
                                steer_tid.strip(), raw_srid.strip(), user_id=user_id
                            )

                    self._record_last_channel(now, channel=channel)
                    pub_user = _public_message(user_msg)
                    self._emit(
                        "message",
                        {
                            "message": pub_user,
                            "running": still_running,
                            "engine": steer_engine,
                            "steered": True,
                            "ts": int(now),
                        },
                    )
                    return 202, {
                        "ok": True,
                        "deduped": False,
                        "user_message": pub_user,
                        "assistant_message": None,
                        "engine": steer_engine,
                        "running": still_running,
                    }

        with self._lock:
            if client_id:
                existing = self.store.find_by_client_id(client_id)
                if existing is not None:
                    user_msg, asst_msg = existing
                    return 200, {
                        "ok": True,
                        "deduped": True,
                        "user_message": _public_message(user_msg),
                        "assistant_message": _public_message(asst_msg) if asst_msg is not None else None,
                        "engine": self._current_engine(),
                        "running": self._in_flight > 0 or self.store.has_pending(),
                    }

            engine = self._current_engine()
            now = self._monotonic_now()
            user_id = self._new_id()

            reply_target = self.store.get_by_id(reply_to_id) if reply_to_id else None
            reply_to_obj = _build_reply_to(reply_target) if reply_target is not None else None
            text_with_reply = _prepend_reply_context(reply_target, text) if reply_target is not None else text
            dispatch_text = _prepend_job_context(job_blocks, text_with_reply)
            is_queued = self._in_flight > 0

            user_msg = self.store.append(
                {
                    "id": user_id,
                    "role": "user",
                    "engine": engine,
                    "text": text,
                    "created_at": now,
                    "status": "done",
                    "error": None,
                    "queued": is_queued,
                    "origin": origin,
                    "channel": channel,
                    **({"client_id": client_id} if client_id else {}),
                    **({"attachments": resolved_atts} if resolved_atts else {}),
                    **({"job_attachments": resolved_jobs} if resolved_jobs else {}),
                    **({"reply_to": reply_to_obj} if reply_to_obj is not None else {}),
                }
            )
            fresh = self._fresh_next.get(engine, False)
            if fresh:
                self._fresh_next[engine] = False
            self._in_flight += 1
            self._queue.append(
                {
                    "engine": engine,
                    "text": dispatch_text,
                    "user_id": user_id,
                    "fresh": fresh,
                    "queued": is_queued,
                    "origin": origin,
                    "channel": channel,
                    **({"attachments": resolved_atts} if resolved_atts else {}),
                    **({"job_attachments": resolved_jobs} if resolved_jobs else {}),
                }
            )
            self._cond.notify()

        self._record_last_channel(now, channel=channel)
        pub_user = _public_message(user_msg)
        self._emit(
            "message",
            {
                "message": pub_user,
                "running": True,
                "engine": engine,
                "ts": int(now),
            },
        )

        return 202, {
            "ok": True,
            "deduped": False,
            "user_message": pub_user,
            "assistant_message": None,
            "engine": engine,
            "running": True,
        }

    def handle_steer(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """Promote a queued user message to steer the currently active turn immediately."""
        raw_id = body.get("message_id")
        if not isinstance(raw_id, str) or not raw_id.strip():
            return 400, {"error": "message_id is required"}
        msg_id = raw_id.strip()

        msg = self.store.get_by_id(msg_id)
        if msg is None or msg.get("role") != "user":
            return 404, {"error": "message not found"}

        mode = ""
        job: dict[str, Any] | None = None
        active_job: dict[str, Any] | None = None
        t3_thread_id: str | None = None
        t3_queued_run_id: str | None = None
        t3_active_run_id: str | None = None
        updated_msg: dict[str, Any] | None = None
        emit_stale_clear = False

        with self._lock:
            if msg_id in self._steering_ids:
                cur = self.store.get_by_id(msg_id) or msg
                return 200, {
                    "ok": True,
                    "status": "steering",
                    "steered": False,
                    "user_message": _public_message(cur),
                    "running": self._in_flight > 0 or bool(self._queue) or self.store.has_pending(),
                }

            queued_idx = next(
                (i for i, j in enumerate(self._queue) if j.get("user_id") == msg_id),
                None,
            )
            if queued_idx is not None:
                job = self._queue[queued_idx]
                active_job = self._active_job
                if active_job is None:
                    # Race: active turn just completed before steer ran; promote to front of local queue.
                    del self._queue[queued_idx]
                    job["queued"] = False
                    self._queue.appendleft(job)
                    self._cond.notify()
                    updated_msg = (
                        self.store.reposition_to_end(msg_id, created_at=float(self.clock()), queued=False)
                        or msg
                    )
                    mode = "dispatched"
                else:
                    engine = job["engine"]
                    adapter = self._adapter_for(engine)
                    if job.get("fresh") or engine != active_job.get("engine") or not hasattr(adapter, "steer"):
                        return 409, {"error": "Cannot steer this message into the active turn"}
                    del self._queue[queued_idx]
                    self._steering_ids.add(msg_id)
                    t3_thread_id = active_job.get("t3_thread_id")
                    mode = "local_steer"
            elif self._active_job is not None and self._active_job.get("user_id") == msg_id:
                active_job = self._active_job
                t3_queued_run_id = active_job.get("t3_queued_run_id")
                t3_thread_id = active_job.get("t3_thread_id")
                t3_active_run_id = active_job.get("t3_active_run_id")
                engine = active_job["engine"]
                adapter = self._adapter_for(engine)
                if t3_queued_run_id and t3_thread_id and hasattr(adapter, "promote_queued_run"):
                    self._steering_ids.add(msg_id)
                    mode = "t3_promote"
                else:
                    cur = self.store.get_by_id(msg_id) or msg
                    if cur.get("queued"):
                        updated_msg = self.store.update(msg_id, queued=False) or cur
                        emit_stale_clear = True
                    else:
                        updated_msg = cur
                    mode = "already_running"
            else:
                cur = self.store.get_by_id(msg_id) or msg
                if cur.get("queued"):
                    updated_msg = self.store.update(msg_id, queued=False) or cur
                    emit_stale_clear = True
                else:
                    updated_msg = cur
                mode = "already_steered" if updated_msg.get("steered") else "already_completed"

        if mode == "dispatched":
            assert updated_msg is not None
            pub = _public_message(updated_msg)
            running = self.is_running()
            self._emit(
                "message",
                {
                    "message": pub,
                    "running": running,
                    "engine": updated_msg.get("engine") or self._current_engine(),
                    "ts": int(self.clock()),
                },
            )
            return 200, {
                "ok": True,
                "status": "dispatched",
                "steered": False,
                "user_message": pub,
                "running": running,
            }

        if mode in ("already_running", "already_steered", "already_completed"):
            assert updated_msg is not None
            pub = _public_message(updated_msg)
            running = self.is_running()
            if emit_stale_clear:
                self._emit(
                    "message",
                    {
                        "message": pub,
                        "running": running,
                        "engine": updated_msg.get("engine") or self._current_engine(),
                        "ts": int(self.clock()),
                    },
                )
            return 200, {
                "ok": True,
                "status": mode,
                "steered": mode == "already_steered",
                "user_message": pub,
                "running": running,
            }

        if mode == "local_steer":
            assert job is not None
            engine = job["engine"]
            adapter = self._adapter_for(engine)
            try:
                steer_kwargs: dict[str, Any] = {}
                if job.get("attachments") and self._callable_accepts_param(adapter.steer, "attachments"):
                    steer_kwargs["attachments"] = job["attachments"]
                if t3_thread_id and self._callable_accepts_param(adapter.steer, "thread_id"):
                    steer_kwargs["thread_id"] = t3_thread_id
                steer_res = adapter.steer(job["text"], **steer_kwargs)
            except Exception as exc:
                is_race = _is_not_running_steer_error(exc)
                with self._lock:
                    self._steering_ids.discard(msg_id)
                    active_gone = self._active_job is None
                    if is_race or active_gone:
                        # Active turn finished before steer reached T3: put back at front so worker executes it next.
                        job["queued"] = False if active_gone else True
                        self._queue.appendleft(job)
                        self._cond.notify()
                        if not job["queued"]:
                            updated = (
                                self.store.reposition_to_end(
                                    msg_id,
                                    created_at=float(self.clock()),
                                    queued=False,
                                )
                                or msg
                            )
                        else:
                            updated = self.store.update(msg_id, queued=True) or msg
                    else:
                        # Genuine failure while active turn is still running: preserve message in queue.
                        job["queued"] = True
                        self._queue.appendleft(job)
                        self._cond.notify()
                        updated = self.store.get_by_id(msg_id) or msg
                    running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                pub = _public_message(updated)
                if is_race or active_gone:
                    self._emit(
                        "message",
                        {
                            "message": pub,
                            "running": running,
                            "engine": engine,
                            "ts": int(self.clock()),
                        },
                    )
                    return 200, {
                        "ok": True,
                        "status": "dispatched",
                        "steered": False,
                        "user_message": pub,
                        "running": running,
                    }
                return 502, {
                    "error": _clip(str(exc) or "Failed to steer message", 240),
                    "user_message": pub,
                    "running": running,
                }

            if isinstance(steer_res, dict):
                steer_run_obj = steer_res.get("run") if isinstance(steer_res.get("run"), dict) else {}
                raw_srid = steer_res.get("runId") or steer_res.get("queuedRunId") or steer_run_obj.get("runId")
                steer_tid = t3_thread_id or (
                    adapter.active_thread_id() if hasattr(adapter, "active_thread_id") else None
                )
                active_rid = active_job.get("t3_run_id") if active_job is not None else None
                if (
                    isinstance(steer_tid, str)
                    and steer_tid.strip()
                    and isinstance(raw_srid, str)
                    and raw_srid.strip()
                    and raw_srid.strip() != active_rid
                ):
                    self.delivery_store.record_submitted(
                        steer_tid.strip(), raw_srid.strip(), user_id=msg_id
                    )

            removed_pending_id: str | None = None
            with self._lock:
                self._steering_ids.discard(msg_id)
                self._in_flight = max(0, self._in_flight - 1)
                if active_job is not None:
                    active_job.setdefault("steered_user_ids", []).append(msg_id)
                updated = (
                    self.store.reposition_to_end(
                        msg_id,
                        created_at=float(self.clock()),
                        queued=False,
                        steered=True,
                    )
                    or msg
                )
                removed_pending_id = self.store.remove_pending_assistant_for(msg_id)
                still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
            pub = _public_message(updated)
            self._emit(
                "message",
                {
                    "message": pub,
                    "running": still_running,
                    "engine": engine,
                    "steered": True,
                    **({"removed_message_id": removed_pending_id} if removed_pending_id else {}),
                    "ts": int(self.clock()),
                },
            )
            return 200, {
                "ok": True,
                "status": "steered",
                "steered": True,
                "user_message": pub,
                "running": still_running,
            }

        # mode == "t3_promote"
        assert active_job is not None and t3_thread_id and t3_queued_run_id
        engine = active_job["engine"]
        adapter = self._adapter_for(engine)
        queue_op_ev = threading.Event()
        with self._lock:
            if self._active_job is active_job:
                active_job["t3_queue_op_event"] = queue_op_ev
        try:
            try:
                promote_res = adapter.promote_queued_run(
                    thread_id=t3_thread_id,
                    queued_run_id=t3_queued_run_id,
                    target_run_id=t3_active_run_id,
                )
            except Exception as exc:
                is_race = _is_not_running_steer_error(exc)
                with self._lock:
                    self._steering_ids.discard(msg_id)
                    if is_race:
                        if self._active_job is active_job:
                            active_job["t3_queued_run_id"] = None
                        updated = (
                            self.store.reposition_to_end(msg_id, created_at=float(self.clock()), queued=False)
                            or msg
                        )
                    else:
                        updated = self.store.get_by_id(msg_id) or msg
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                pub = _public_message(updated)
                if is_race:
                    self._emit(
                        "message",
                        {
                            "message": pub,
                            "running": still_running,
                            "engine": engine,
                            "ts": int(self.clock()),
                        },
                    )
                    return 200, {
                        "ok": True,
                        "status": "already_running",
                        "steered": False,
                        "user_message": pub,
                        "running": still_running,
                    }
                return 502, {
                    "error": _clip(str(exc) or "Failed to promote queued run", 240),
                    "user_message": pub,
                    "running": still_running,
                }

            promoted_target = (
                str(
                    (promote_res.get("targetRunId") if isinstance(promote_res, dict) else None)
                    or (promote_res.get("runId") if isinstance(promote_res, dict) else None)
                    or t3_active_run_id
                    or ""
                ).strip()
                or None
            )
            removed_pending_id = None
            with self._lock:
                self._steering_ids.discard(msg_id)
                if self._active_job is active_job:
                    active_job["t3_queued_run_id"] = None
                    if promoted_target:
                        active_job["t3_promoted_target_run_id"] = promoted_target
                    ext_since = active_job.get("t3_external_busy_since")
                    if (
                        self._active_progress is not None
                        and isinstance(ext_since, (int, float))
                        and float(ext_since) > 0.0
                    ):
                        cur_started = self._active_progress.get("started")
                        if not isinstance(cur_started, (int, float)) or float(ext_since) < float(cur_started):
                            self._active_progress["started"] = float(ext_since)
                updated = (
                    self.store.reposition_to_end(
                        msg_id,
                        created_at=float(self.clock()),
                        queued=False,
                        steered=True,
                    )
                    or msg
                )
                removed_pending_id = self.store.remove_pending_assistant_for(msg_id)
                still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
        finally:
            with self._lock:
                if active_job.get("t3_queue_op_event") is queue_op_ev:
                    active_job.pop("t3_queue_op_event", None)
            queue_op_ev.set()
        pub = _public_message(updated)
        self._emit(
            "message",
            {
                "message": pub,
                "running": still_running,
                "engine": engine,
                "steered": True,
                **({"removed_message_id": removed_pending_id} if removed_pending_id else {}),
                "ts": int(self.clock()),
            },
        )
        return 200, {
            "ok": True,
            "status": "steered",
            "steered": True,
            "user_message": pub,
            "running": still_running,
        }

    def delete_queued(self, msg_id: str) -> tuple[int, dict[str, Any]]:
        """Delete a queued user message (either from the local queue or a T3-queued active run)."""
        if not isinstance(msg_id, str) or not msg_id.strip():
            return 400, {"error": "id is required"}
        msg_id = msg_id.strip()

        msg = self.store.get_by_id(msg_id)
        if msg is None or msg.get("role") != "user":
            return 404, {"error": "message not found"}

        mode = ""
        active_job: dict[str, Any] | None = None
        t3_thread_id: str | None = None
        t3_queued_run_id: str | None = None
        engine = str(msg.get("engine") or self._current_engine())

        with self._lock:
            queued_idx = next(
                (i for i, j in enumerate(self._queue) if j.get("user_id") == msg_id),
                None,
            )
            if queued_idx is not None:
                job = self._queue[queued_idx]
                engine = str(job.get("engine") or engine)
                del self._queue[queued_idx]
                if not job.get("in_flight_released"):
                    job["in_flight_released"] = True
                    self._in_flight = max(0, self._in_flight - 1)
                self.store.delete_message(msg_id)
                self.store.remove_pending_assistant_for(msg_id)
                queued_ids = self._queued_message_ids_locked()
                still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                mode = "local_deleted"
            elif self._active_job is not None and self._active_job.get("user_id") == msg_id:
                active_job = self._active_job
                t3_queued_run_id = active_job.get("t3_queued_run_id")
                t3_thread_id = active_job.get("t3_thread_id")
                engine = str(active_job.get("engine") or engine)
                if t3_queued_run_id and t3_thread_id:
                    mode = "t3_cancel"
                else:
                    return 409, {"error": "Message already started running"}
            else:
                return 409, {"error": "Message is not queued"}

        if mode == "local_deleted":
            now_ts = int(self.clock())
            self._emit("message_deleted", {"id": msg_id, "ts": now_ts})
            self._emit(
                "state",
                {
                    "running": still_running,
                    "engine": engine,
                    "queued_ids": queued_ids,
                    "ts": now_ts,
                },
            )
            return 200, {
                "ok": True,
                "id": msg_id,
                "deleted": True,
                "queued_ids": queued_ids,
                "running": still_running,
            }

        # mode == "t3_cancel"
        assert active_job is not None and t3_thread_id and t3_queued_run_id
        adapter = self._adapter_for(engine)
        cancel_op_ev = threading.Event()
        with self._lock:
            if self._active_job is active_job:
                active_job["t3_queue_op_event"] = cancel_op_ev
        try:
            try:
                if hasattr(adapter, "cancel_queued_run"):
                    adapter.cancel_queued_run(thread_id=t3_thread_id, queued_run_id=t3_queued_run_id)
                elif hasattr(adapter, "client") and hasattr(adapter.client, "call_tool"):
                    adapter.client.call_tool(
                        "t3_queue",
                        {
                            "action": "cancel",
                            "threadId": t3_thread_id,
                            "queuedRunId": t3_queued_run_id,
                        },
                    )
                else:
                    return 409, {"error": "Message cannot be cancelled"}
            except Exception as exc:
                err_lower = str(exc).lower()
                is_not_queued = _is_not_running_steer_error(exc) or any(
                    p in err_lower for p in ("already running", "no longer queued", "not queued", "not found")
                )
                if is_not_queued:
                    with self._lock:
                        if self._active_job is active_job:
                            active_job["t3_queued_run_id"] = None
                        cur_u = self.store.get_by_id(msg_id)
                        updated_u = self.store.update(msg_id, queued=False) if (cur_u and cur_u.get("queued")) else None
                        still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                    if updated_u is not None:
                        self._emit(
                            "message",
                            {
                                "message": _public_message(updated_u),
                                "running": still_running,
                                "engine": engine,
                                "ts": int(self.clock()),
                            },
                        )
                    return 409, {"error": "Message already started running"}
                return 502, {"error": _clip(str(exc) or "Failed to cancel queued run", 240)}

            self.delivery_store.clear_submitted(t3_thread_id, t3_queued_run_id)
            with self._lock:
                active_job["cancelled"] = True
                active_job["stopped"] = True
                active_job["t3_queued_run_id"] = None
                self.store.delete_message(msg_id)
                self.store.remove_pending_assistant_for(msg_id)
                queued_ids = self._queued_message_ids_locked()
                still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
        finally:
            with self._lock:
                if active_job.get("t3_queue_op_event") is cancel_op_ev:
                    active_job.pop("t3_queue_op_event", None)
            cancel_op_ev.set()

        now_ts = int(self.clock())
        self._emit("message_deleted", {"id": msg_id, "ts": now_ts})
        self._emit(
            "state",
            {
                "running": still_running,
                "engine": engine,
                "queued_ids": queued_ids,
                "ts": now_ts,
            },
        )
        return 200, {
            "ok": True,
            "id": msg_id,
            "deleted": True,
            "queued_ids": queued_ids,
            "running": still_running,
        }

    def handle_delete_queued(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        raw_id = body.get("id")
        if raw_id is None:
            raw_id = body.get("message_id")
        if not isinstance(raw_id, str) or not raw_id.strip():
            return 400, {"error": "id is required"}
        return self.delete_queued(raw_id.strip())

    def handle_push(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        raw_text = body.get("text")
        if not isinstance(raw_text, str):
            return 400, {"error": "text must be a string"}
        text = raw_text.strip()
        if not text:
            return 400, {"error": "text is required"}
        if len(text) > MAX_TEXT_LEN:
            return 400, {"error": f"text exceeds {MAX_TEXT_LEN} characters"}

        raw_engine = body.get("engine")
        if raw_engine is None:
            engine = self._current_engine()
        elif isinstance(raw_engine, str) and raw_engine.strip().lower() in VALID_ENGINES:
            engine = raw_engine.strip().lower()
        else:
            return 400, {"error": "engine must be claude or gemini"}

        pub, pushed = self._append_and_push_standalone(engine=engine, text=text)
        return 200, {
            "ok": True,
            "message": pub,
            "pushed": pushed,
        }

    def handle_wake(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/wake — dispatch a `<wake ...>` turn to the active engine's T3 thread."""
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}
        raw_label = body.get("label")
        raw_text = body.get("text")
        label = raw_label.strip() if isinstance(raw_label, str) and raw_label.strip() else ""
        if not label and not (isinstance(raw_text, str) and raw_text.strip()):
            return 400, {"error": "label or text is required"}

        raw_engine = body.get("engine")
        if raw_engine is None:
            engine = self._current_engine()
        elif isinstance(raw_engine, str) and raw_engine.strip().lower() in VALID_ENGINES:
            engine = raw_engine.strip().lower()
        else:
            return 400, {"error": "engine must be 'claude' or 'gemini'"}

        raw_channel = body.get("channel")
        if raw_channel is None:
            channel = self._read_last_channel()
        elif isinstance(raw_channel, str) and raw_channel.strip().lower() in VALID_CHANNELS:
            channel = raw_channel.strip().lower()
        else:
            return 400, {"error": "channel must be 'app'"}

        raw_tid = body.get("thread_id") if body.get("thread_id") is not None else body.get("threadId")
        wake_thread_id = raw_tid.strip() if isinstance(raw_tid, str) and raw_tid.strip() else None

        if isinstance(raw_text, str) and raw_text.strip() and not label:
            prompt = raw_text.strip()
            wake_block = prompt
            wake_is_thread_watch = bool(wake_thread_id or body.get("event"))
            label = "wake"
        else:
            wake_block, wake_instruction = format_wake_block(body, channel=channel)
            prompt = f"{wake_block}\n{wake_instruction}"
            wake_is_thread_watch = bool(wake_thread_id or body.get("event"))
        if len(prompt) > MAX_TEXT_LEN:
            prompt = prompt[:MAX_TEXT_LEN]

        dry_run = bool(body.get("dry_run", False))
        if dry_run:
            return 200, {
                "ok": True,
                "dry_run": True,
                "engine": engine,
                "channel": channel,
                "label": label,
                "prompt": prompt,
            }

        with self._lock:
            self._in_flight += 1
            self._queue.append(
                {
                    "engine": engine,
                    "text": prompt,
                    "user_id": None,
                    "fresh": False,
                    "queued": self._in_flight > 1,
                    "origin": "wake",
                    "channel": channel,
                    "wake_label": label,
                    "wake_thread_id": wake_thread_id,
                    "wake_block": wake_block,
                    "wake_is_thread_watch": wake_is_thread_watch,
                }
            )
            self._cond.notify()

        self._emit(
            "state",
            {
                "running": True,
                "engine": engine,
                "ts": int(self.clock()),
            },
        )
        return 202, {
            "ok": True,
            "engine": engine,
            "channel": channel,
            "label": label,
            "running": True,
        }

    def drain_pending_wakes(self, pending_file: str | None = None) -> int:
        """Drain any wake events spooled while pc-api was restarting."""
        path_str = pending_file if pending_file is not None else (
            self.wake_pending_file if self.wake_pending_file is not None else WAKE_PENDING_FILE
        )
        if not path_str:
            return 0
        p = Path(os.path.abspath(os.path.expanduser(path_str)))
        if not p.is_file():
            return 0
        lines: list[str] = []
        try:
            with p.open("r+", encoding="utf-8") as fh:
                try:
                    fcntl.flock(fh.fileno(), fcntl.LOCK_EX)
                except OSError:
                    pass
                lines = fh.read().splitlines()
                if lines:
                    fh.seek(0)
                    fh.truncate(0)
                    fh.flush()
        except OSError:
            return 0
        dispatched = 0
        for line in lines:
            s = line.strip()
            if not s:
                continue
            try:
                ev = json.loads(s)
            except ValueError:
                continue
            if isinstance(ev, dict):
                code, _ = self.handle_wake(ev)
                if code in (200, 202):
                    dispatched += 1
        return dispatched

    def _on_watched_thread_event(
        self,
        thread_id: str,
        event_name: str,
        data: dict[str, Any],
        meta: dict[str, Any],
        *,
        _already_consumed: bool = False,
    ) -> None:
        watcher = self._event_watcher
        expected_wid = meta.get("_watch_id")
        if not _already_consumed and watcher is not None:
            cur_meta = watcher.get_external_watch(thread_id)
            if cur_meta is None:
                return
            if expected_wid and cur_meta.get("_watch_id") and cur_meta.get("_watch_id") != expected_wid:
                return
            meta = cur_meta
            expected_wid = cur_meta.get("_watch_id")

        status = str(data.get("status") or data.get("outcome") or "").strip()
        norm_status = status.lower()

        if (
            event_name == "thread.run_settled"
            and not _already_consumed
            and norm_status not in ("failed", "interrupted", "cancelled", "rolled_back")
        ):
            try:
                client, _, _ = self._resolve_t3_context(thread_id=thread_id)
                if hasattr(client, "call_tool"):
                    res = client.call_tool("t3_thread_read", {"threadId": thread_id, "limit": 1})
                    res = res if isinstance(res, dict) else {}
                    thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
                    live_status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
                    pending_count = int(thread_obj.get("pendingRequestCount") or res.get("pendingRequestCount") or 0)
                    if pending_count > 0:
                        event_name = "thread.needs_input"
                        status = live_status or "waiting"
                        norm_status = status.lower()
                    elif _is_watched_t3_thread_active(res):
                        # Thread is still waiting, running background tasks, or already active on a new run.
                        # Keep the watcher armed on the live SSE streams and suppress the premature wake.
                        return
                    elif live_status == "interrupted":
                        status = live_status
                        norm_status = live_status
                    elif live_status and not status:
                        status = live_status
                        norm_status = live_status
            except Exception as exc:
                if _is_thread_missing_error(exc):
                    if watcher is not None:
                        watcher.consume_external_watch(thread_id, expected_watch_id=expected_wid)
                    return

        if not _already_consumed and watcher is not None:
            claimed = watcher.consume_external_watch(thread_id, expected_watch_id=expected_wid)
            if claimed is None:
                return
            meta = claimed

        notify_interrupted = bool(meta.get("notify_interrupted", False))
        if event_name == "thread.run_settled" and norm_status == "interrupted" and not notify_interrupted:
            # Silently cleaned up: interrupted threads do not wake chat unless explicitly opted in.
            return

        label = str(meta.get("label") or f"t3-watch-{thread_id[:24]}").strip()
        note = str(meta.get("note") or "").strip()
        summary = f"{event_name} thread={thread_id}" + (f" status={status}" if status else "")
        if note:
            summary = f"{summary}\n{note}"
        payload: dict[str, Any] = {
            "label": label,
            "thread_id": thread_id,
            "event": event_name,
            "status": status or ("needs_input" if event_name == "thread.needs_input" else "settled"),
            "note": summary,
        }
        if meta.get("channel") in VALID_CHANNELS:
            payload["channel"] = meta["channel"]
        if meta.get("engine") in VALID_ENGINES:
            payload["engine"] = meta["engine"]
        self.handle_wake(payload)

    def handle_watch_thread(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/watch-thread — zero-TOCTOU watch on an external T3 thread."""
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}
        raw_tid = body.get("thread_id") if body.get("thread_id") is not None else body.get("threadId")
        if not isinstance(raw_tid, str) or not raw_tid.strip() or len(raw_tid.strip()) > 200:
            return 400, {"error": "thread_id is required"}
        tid = raw_tid.strip()
        if any(ch.isspace() for ch in tid):
            return 400, {"error": "invalid thread_id"}

        label = str(body.get("label") or f"t3-watch-{tid[:24]}").strip()
        note = str(body.get("note") or "").strip()
        raw_notify_int = (
            body.get("notify_interrupted")
            if "notify_interrupted" in body
            else body.get("notifyInterrupted", False)
        )
        notify_interrupted = bool(raw_notify_int)
        raw_channel = body.get("channel")
        channel: str | None = None
        if raw_channel is not None:
            if not isinstance(raw_channel, str) or raw_channel.strip().lower() not in VALID_CHANNELS:
                return 400, {"error": "channel must be 'app'"}
            channel = raw_channel.strip().lower()
        raw_engine = body.get("engine")
        engine: str | None = None
        if raw_engine is not None:
            if not isinstance(raw_engine, str) or raw_engine.strip().lower() not in VALID_ENGINES:
                return 400, {"error": "engine must be 'claude' or 'gemini'"}
            engine = raw_engine.strip().lower()

        client, _, _ = self._resolve_t3_context(thread_id=tid)
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        watcher = self.start_event_watcher()
        watch_id = secrets.token_hex(8)
        meta: dict[str, Any] = {
            "label": label,
            "note": note,
            "registered_at": float(self.clock()),
            "notify_interrupted": notify_interrupted,
            "_watch_id": watch_id,
        }
        if channel:
            meta["channel"] = channel
        if engine:
            meta["engine"] = engine

        # 1. Register on SSE streams BEFORE reading initial thread status (zero TOCTOU).
        watcher.register_external_watch(tid, meta, ready_timeout=5.0)

        # 2. Validate thread exists & inspect initial status.
        try:
            res = client.call_tool("t3_thread_read", {"threadId": tid, "limit": 1})
        except Exception as exc:
            watcher.consume_external_watch(tid, expected_watch_id=watch_id)
            if _is_thread_missing_error(exc):
                return 404, {"error": "T3 thread not found", "thread_id": tid}
            return 502, {"error": _clip(str(exc) or "Failed to read T3 thread", 240)}

        res = res if isinstance(res, dict) else {}
        thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
        status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
        pending_count = int(thread_obj.get("pendingRequestCount") or 0)

        if pending_count > 0:
            claimed = watcher.consume_external_watch(tid, expected_watch_id=watch_id)
            if claimed is not None:
                self._on_watched_thread_event(
                    tid,
                    "thread.needs_input",
                    {"threadId": tid, "status": status or "waiting", "pendingRequestCount": pending_count},
                    claimed,
                    _already_consumed=True,
                )
            return 200, {
                "ok": True,
                "thread_id": tid,
                "label": label,
                "watching": False,
                "already_settled": True,
                "event": "thread.needs_input",
                "status": status or "waiting",
                "pending_requests": pending_count,
            }

        is_active = _is_watched_t3_thread_active(res)
        if not is_active and status:
            claimed = watcher.consume_external_watch(tid, expected_watch_id=watch_id)
            notified = False
            if claimed is not None:
                if not (status == "interrupted" and not notify_interrupted):
                    self._on_watched_thread_event(
                        tid,
                        "thread.run_settled",
                        {"threadId": tid, "status": status},
                        claimed,
                        _already_consumed=True,
                    )
                    notified = True
            return 200, {
                "ok": True,
                "thread_id": tid,
                "label": label,
                "watching": False,
                "already_settled": True,
                "event": "thread.run_settled",
                "status": status,
                "notified": notified,
            }

        return 200, {
            "ok": True,
            "thread_id": tid,
            "label": label,
            "watching": True,
            "already_settled": False,
            "status": status or "running",
            "notify_interrupted": notify_interrupted,
        }

    def handle_unwatch_thread(
        self,
        body: dict[str, Any] | None = None,
        *,
        qs: dict[str, list[str]] | None = None,
    ) -> tuple[int, dict[str, Any]]:
        """DELETE /pc/api/chat/watch-thread — cancel a watched thread and purge any queued wake."""
        body_dict = body if isinstance(body, dict) else {}
        qs_dict = qs if isinstance(qs, dict) else {}
        raw_tid = body_dict.get("thread_id") if body_dict.get("thread_id") is not None else body_dict.get("threadId")
        if raw_tid is None:
            q_vals = qs_dict.get("thread_id") or qs_dict.get("threadId") or []
            raw_tid = q_vals[0] if q_vals else None
        if not isinstance(raw_tid, str) or not raw_tid.strip() or len(raw_tid.strip()) > 200:
            return 400, {"error": "thread_id is required"}
        tid = raw_tid.strip()
        if any(ch.isspace() for ch in tid):
            return 400, {"error": "invalid thread_id"}

        removed_watcher = (
            self._event_watcher.unregister_external_watch(tid)
            if self._event_watcher is not None
            else False
        )
        removed_store = self.delivery_store.pop_external_watch(tid) is not None
        unwatched = removed_watcher or removed_store

        purged_wakes = 0
        still_running = False
        with self._lock:
            if self._queue:
                kept: collections.deque[dict[str, Any]] = collections.deque()
                for j in self._queue:
                    if j.get("origin") == "wake" and j.get("wake_thread_id") == tid:
                        purged_wakes += 1
                    else:
                        kept.append(j)
                if purged_wakes:
                    self._queue = kept
                    self._in_flight = max(0, self._in_flight - purged_wakes)
            still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()

        if purged_wakes and not still_running:
            self._emit(
                "state",
                {
                    "running": False,
                    "engine": self._current_engine(),
                    "ts": int(self.clock()),
                },
            )

        return 200, {
            "ok": True,
            "thread_id": tid,
            "unwatched": unwatched,
            "purged_wakes": purged_wakes,
        }

    def handle_list_watched_threads(self) -> tuple[int, dict[str, Any]]:
        watches = self._event_watcher.list_external_watches() if self._event_watcher is not None else {}
        return 200, {"ok": True, "watches": watches, "ts": int(self.clock())}

    def handle_new(self, _body: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
        engine = self._current_engine()
        adapter = self._adapter_for(engine)
        rotated_tid: str | None = None
        if hasattr(adapter, "rotate_thread"):
            try:
                rot = adapter.rotate_thread(archive_old=True)
                if isinstance(rot, dict) and isinstance(rot.get("thread_id"), str) and rot["thread_id"]:
                    rotated_tid = rot["thread_id"]
                    self.delivery_store.record_consumed(rotated_tid, max_position=-1)
                    if self._event_watcher is not None:
                        self._event_watcher.refresh_threads()
            except Exception as exc:
                print(f"chat thread rotation failed ({engine}), falling back to freshContext: {exc}", file=sys.stderr, flush=True)
        now = self._monotonic_now()
        with self._lock:
            self._fresh_next[engine] = rotated_tid is None
            boundary = self.store.append(
                {
                    "id": self._new_id(),
                    "role": "system",
                    "kind": "session_break",
                    "engine": engine,
                    "text": "New conversation",
                    "created_at": now,
                    "status": "done",
                    "error": None,
                }
            )
            running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
        self._emit(
            "message",
            {
                "message": _public_message(boundary),
                "running": running,
                "engine": engine,
                "ts": int(now),
            },
        )
        res: dict[str, Any] = {
            "ok": True,
            "engine": engine,
            "boundary_message": boundary,
            "running": running,
        }
        if rotated_tid:
            res["thread_id"] = rotated_tid
        return 200, res

    def handle_prewarm(self, _body: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
        """Best-effort rate-limited pre-warm of T3 keep-alive socket & cached position (zero LLM tokens)."""
        engine = self._current_engine()
        now_mono = time.monotonic()
        with self._lock:
            last = self._last_prewarm.get(engine, 0.0)
            if last > 0.0 and (now_mono - last) < PREWARM_COOLDOWN_S:
                return 200, {"ok": True, "engine": engine, "warmed": False, "cached": True}
            self._last_prewarm[engine] = now_mono
        adapter = self._adapter_for(engine)
        if hasattr(adapter, "prewarm"):
            def _bg_prewarm() -> None:
                try:
                    adapter.prewarm(self.delivery_store)
                except Exception:
                    pass

            t = threading.Thread(target=_bg_prewarm, name="pcapi-chat-prewarm", daemon=True)
            t.start()
            return 200, {"ok": True, "engine": engine, "warmed": True, "cached": False}
        return 200, {"ok": True, "engine": engine, "warmed": False, "cached": False}

    def handle_stop(self, _body: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
        """Interrupt the active T3 chat turn and settle any in-flight/queued chat job state."""
        stop_reason = "Stopped by user from PC Control Chat"
        with self._lock:
            active_job = self._active_job
            engine = active_job["engine"] if active_job is not None else self._current_engine()
            job_thread_id = (
                str(active_job.get("t3_thread_id")).strip()
                if active_job is not None and isinstance(active_job.get("t3_thread_id"), str)
                else ""
            ) or None
            marked_stopped = False
            if active_job is not None and not active_job.get("stopped"):
                active_job["stopped"] = True
                marked_stopped = True
        if job_thread_id:
            self.run_coordinator.wake_thread(job_thread_id)
        else:
            self.run_coordinator.wake_all()

        adapter = self._adapter_for(engine)
        thread_id = job_thread_id
        if not thread_id and hasattr(adapter, "active_thread_id"):
            try:
                thread_id = adapter.active_thread_id()
            except Exception:
                thread_id = None

        interrupted = False
        if thread_id and hasattr(adapter, "interrupt"):
            try:
                res = adapter.interrupt(thread_id=thread_id, reason=stop_reason)
                if isinstance(res, dict) and isinstance(res.get("interrupted"), bool):
                    interrupted = res["interrupted"]
                elif isinstance(res, dict) and str(res.get("status") or "").strip().lower() in (
                    "idle",
                    "not_running",
                    "noop",
                ):
                    interrupted = False
                else:
                    interrupted = True
            except Exception as exc:
                if _is_not_running_interrupt_error(exc):
                    interrupted = False
                else:
                    if marked_stopped and active_job is not None:
                        with self._lock:
                            active_job["stopped"] = False
                    return 502, {
                        "ok": False,
                        "error": _clip(str(exc) or "Failed to interrupt active chat turn", 240),
                        "engine": engine,
                        "threadId": thread_id,
                    }

        cleared_updates: list[tuple[dict[str, Any], str | None]] = []
        with self._lock:
            self._active_progress = None
            self._active_stream = None
            jobs_to_clear: list[dict[str, Any]] = []
            if active_job is not None:
                jobs_to_clear.append(active_job)
                if self._active_job is active_job:
                    self._active_job = None
            if self._queue:
                jobs_to_clear.extend(list(self._queue))
                self._queue.clear()

            for j in jobs_to_clear:
                j["stopped"] = True
                j["t3_queued_run_id"] = None
                if not j.get("in_flight_released"):
                    j["in_flight_released"] = True
                    self._in_flight = max(0, self._in_flight - 1)
                uid = j.get("user_id")
                if isinstance(uid, str) and uid:
                    removed_pending_id = self.store.remove_pending_assistant_for(uid)
                    cur_u = self.store.get_by_id(uid)
                    if cur_u is not None and cur_u.get("queued"):
                        updated_u = self.store.reposition_to_end(
                            uid,
                            created_at=float(self.clock()),
                            queued=False,
                        )
                        if updated_u is not None:
                            cleared_updates.append((updated_u, removed_pending_id))
                    elif removed_pending_id:
                        if cur_u is not None:
                            cleared_updates.append((cur_u, removed_pending_id))

        snap = self.snapshot_state()
        now_ts = int(self.clock())
        for updated_u, removed_pending_id in cleared_updates:
            self._emit(
                "message",
                {
                    "message": _public_message(updated_u),
                    "running": snap["running"],
                    "engine": updated_u.get("engine") or engine,
                    **({"removed_message_id": removed_pending_id} if removed_pending_id else {}),
                    "ts": now_ts,
                },
            )
        self._emit("snapshot", snap)

        return 200, {
            "ok": True,
            "interrupted": interrupted,
            "engine": engine,
            "threadId": thread_id,
            "running": snap["running"],
        }

    # ---- T3 Live Thread Peek, Pending Requests & Queue endpoints

    def _resolve_t3_context(
        self,
        *,
        thread_id: str | None = None,
        engine: str | None = None,
    ) -> tuple[Any, str | None, str]:
        """Resolve `(t3_client, thread_id, engine)` for T3 MCP inspection/control endpoints."""
        eng = (
            engine.strip().lower()
            if isinstance(engine, str) and engine.strip().lower() in VALID_ENGINES
            else self._current_engine()
        )
        primary = self._adapter_for(eng)
        client = getattr(primary, "client", None)
        if client is None:
            for cand_adapter in (self.claude_adapter, self.gemini_adapter, self.kiro_adapter, self.codex_adapter):
                if cand_adapter is not primary:
                    c = getattr(cand_adapter, "client", None)
                    if c is not None:
                        client = c
                        break
        if client is None:
            client = get_shared_client()

        tid = thread_id.strip() if isinstance(thread_id, str) and thread_id.strip() else None
        if not tid:
            with self._lock:
                if self._active_job is not None and self._active_job.get("engine") == eng:
                    jt = self._active_job.get("t3_thread_id")
                    if isinstance(jt, str) and jt.strip():
                        tid = jt.strip()
        if not tid and primary is not None and hasattr(primary, "active_thread_id"):
            try:
                cand = primary.active_thread_id()
                if isinstance(cand, str) and cand.strip():
                    tid = cand.strip()
            except Exception:
                tid = None
        return client, tid, eng

    def handle_t3_thread_peek(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/chat/t3-thread?threadId=<id> — live T3 thread status & recent messages peek."""
        raw_tid = ((qs.get("threadId") or qs.get("thread_id") or [""])[0] or "").strip()
        if not raw_tid or len(raw_tid) > 400:
            return 400, {"error": "threadId is required"}

        client, _, _ = self._resolve_t3_context(thread_id=raw_tid)
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}
        try:
            res = client.call_tool(
                "t3_thread_read",
                {
                    "threadId": raw_tid,
                    "view": "messages",
                    "limit": 12,
                    "maxCharsPerItem": 4000,
                },
            )
        except Exception as exc:
            if _is_thread_missing_error(exc):
                return 404, {"error": "T3 thread not found", "threadId": raw_tid}
            return 502, {"error": _clip(str(exc) or "Failed to read T3 thread", 240)}

        res = res if isinstance(res, dict) else {}
        thread_obj = res.get("thread") if isinstance(res.get("thread"), dict) else {}
        recent_runs = res.get("recentRuns") if isinstance(res.get("recentRuns"), list) else []
        raw_items = res.get("items") if isinstance(res.get("items"), list) else []

        title = str(thread_obj.get("title") or res.get("title") or "").strip()
        raw_status = str(thread_obj.get("status") or res.get("status") or "").strip().lower()
        active_run_id = thread_obj.get("activeRunId") or res.get("activeRunId")

        latest_run = recent_runs[-1] if recent_runs and isinstance(recent_runs[-1], dict) else {}
        latest_run_status = str(latest_run.get("status") or "").strip().lower()

        messages: list[dict[str, Any]] = []
        for idx, item in enumerate(raw_items):
            if not isinstance(item, dict):
                continue
            itype = str(item.get("type") or "").strip().lower()
            if itype not in ("user_message", "assistant_message"):
                continue
            txt = str(item.get("text") or "").strip()
            if not txt:
                continue
            mid = str(item.get("itemId") or item.get("messageId") or f"m-{idx}")
            ts_val = (
                _extract_epoch_seconds(item.get("createdAt"))
                or _extract_epoch_seconds(item.get("timestamp"))
                or 0.0
            )
            messages.append(
                {
                    "id": mid,
                    "role": "user" if itype == "user_message" else "assistant",
                    "text": txt,
                    "createdAt": ts_val,
                }
            )

        last_assistant = next((m["text"] for m in reversed(messages) if m["role"] == "assistant"), "")

        if active_run_id or raw_status in ("running", "starting", "in_progress", "queued", "preparing", "waiting"):
            norm_status = "working"
        elif raw_status in ("failed", "error", "cancelled", "interrupted", "rolled_back") or (
            not raw_status and latest_run_status in ("failed", "error", "cancelled", "interrupted", "rolled_back")
        ):
            norm_status = "failed"
        elif raw_status == "completed" or latest_run_status == "completed" or bool(last_assistant):
            norm_status = "completed"
        else:
            norm_status = "idle"

        model_sel = thread_obj.get("modelSelection") if isinstance(thread_obj.get("modelSelection"), dict) else {}
        model_val = (
            model_sel.get("model")
            or thread_obj.get("model")
            or latest_run.get("model")
            or res.get("model")
        )
        provider_val = (
            model_sel.get("provider")
            or model_sel.get("instanceId")
            or thread_obj.get("provider")
            or latest_run.get("provider")
            or res.get("provider")
        )

        elapsed_ms: int | None = None
        for k in ("elapsedMs", "durationMs"):
            v = latest_run.get(k)
            if isinstance(v, (int, float)) and v >= 0:
                elapsed_ms = int(round(v))
                break
        if elapsed_ms is None:
            r_start = (
                _extract_epoch_seconds(latest_run.get("startedAt"))
                or _extract_epoch_seconds(latest_run.get("createdAt"))
                or _extract_epoch_seconds(thread_obj.get("createdAt"))
            )
            if r_start is not None:
                r_end = (
                    _extract_epoch_seconds(latest_run.get("completedAt"))
                    or _extract_epoch_seconds(latest_run.get("finishedAt"))
                    or (float(self.clock()) if norm_status == "working" else _extract_epoch_seconds(thread_obj.get("updatedAt")))
                )
                if r_end is not None and r_end >= r_start:
                    elapsed_ms = int(round((r_end - r_start) * 1000.0))

        return 200, {
            "ok": True,
            "threadId": raw_tid,
            "title": title,
            "status": norm_status,
            "rawStatus": raw_status or latest_run_status or norm_status,
            "model": str(model_val).strip() if isinstance(model_val, str) and model_val.strip() else None,
            "provider": str(provider_val).strip() if isinstance(provider_val, str) and provider_val.strip() else None,
            "elapsedMs": elapsed_ms,
            "runCount": len(recent_runs),
            "lastAssistantMessage": _clip(last_assistant, 2000) if last_assistant else "",
            "messages": messages[-8:],
            "ts": int(self.clock()),
        }

    # ---------------------------------------------------------------- Pending input cards

    def _start_pending_input_poller(self) -> None:
        if self._pending_poll_thread is not None and self._pending_poll_thread.is_alive():
            return
        self._pending_poll_stop.clear()
        self._pending_poll_thread = threading.Thread(
            target=self._pending_input_loop, name="pcapi-pending-input", daemon=True
        )
        self._pending_poll_thread.start()

    def _on_t3_needs_input(
        self,
        thread_id: str,
        event_name: str,
        data: dict[str, Any],
    ) -> None:
        """React immediately to SEP-3415 `thread.needs_input` / `thread.input_resolved` on main chat threads."""
        self._pending_poll_wake.set()
        self._wake_external_tailer()
        try:
            self.scan_pending_inputs(force=True)
        except Exception as exc:
            print(f"chat needs_input scan failed: {type(exc).__name__}", file=sys.stderr, flush=True)
        try:
            self._emit_queue_snapshot()
        except Exception:
            pass

    def _emit_queue_snapshot(self, engine: str | None = None, *, force: bool = False) -> None:
        """Fetch current T3 queued runs and emit a `queue` SSE event when items change."""
        with self._lock:
            if not (self._subscribers or self._seq_subscribers):
                return
        try:
            code, payload = self.handle_get_queue({"engine": [engine]} if engine else {})
            if code == 200 and isinstance(payload, dict):
                items = list(payload.get("items") or [])
                sig = json.dumps(items, sort_keys=True, separators=(",", ":"))
                prev_sig = getattr(self, "_last_queue_sse_sig", "[]")
                if not force and sig == prev_sig:
                    return
                self._last_queue_sse_sig = sig
                self._emit(
                    "queue",
                    {
                        "threadId": payload.get("threadId"),
                        "engine": payload.get("engine"),
                        "items": items,
                        "ts": int(self.clock()),
                    },
                )
        except Exception:
            pass

    def _pending_input_loop(self) -> None:
        """Event-driven pending-input scanner: sleeps indefinitely when idle (0 idle wakeups/day!).

        Wakes immediately on `_pending_poll_wake` (from SEP-3415 `thread.needs_input` /
        `thread.input_resolved` / `thread.run_settled` / send / answer). Only keeps a slow
        reconcile timer while a turn is actively running or pending input cards are open.
        """
        while not self._pending_poll_stop.is_set():
            woke = self._pending_poll_wake.is_set()
            self._pending_poll_wake.clear()
            try:
                with self._pending_lock:
                    has_inputs = bool(self._pending_inputs)
                running = self.is_running()
                if woke or has_inputs or running:
                    self.scan_pending_inputs(force=True)
                    with self._pending_lock:
                        has_inputs = bool(self._pending_inputs)
                    running = self.is_running()
            except Exception as exc:
                print(f"chat pending-input scan failed: {type(exc).__name__}", file=sys.stderr, flush=True)
                has_inputs = False
                running = False
            if self._pending_poll_stop.is_set():
                return
            if has_inputs or running:
                # While active/pending, use a slow safety reconcile (main updates come via SEP-3415 events).
                client, _, _ = self._resolve_t3_context()
                interval = 20.0 if getattr(client, "supports_multi_event_streams", False) else 4.0
                self._pending_poll_wake.wait(interval)
            else:
                # Completely idle: sleep indefinitely with 0 wakeups!
                self._pending_poll_wake.wait()

    def _read_thread_activity(self, client: Any, thread_id: str, limit: int = 4) -> dict[str, Any] | None:
        try:
            res = client.call_tool("t3_thread_read", {"threadId": thread_id, "view": "activity", "limit": limit})
        except Exception:
            return None
        return res if isinstance(res, dict) else None

    def _child_activity(self, client: Any, thread_id: str, *, max_age: float = 3.0) -> dict[str, Any] | None:
        now = time.monotonic()
        with self._pending_lock:
            hit = self._child_cache.get(thread_id)
        if hit is not None and now - hit[0] < max_age:
            return hit[1]
        res = self._read_thread_activity(client, thread_id)
        if res is None:
            return hit[1] if hit is not None else None
        with self._pending_lock:
            self._child_cache[thread_id] = (now, res)
            if len(self._child_cache) > 64:
                oldest = sorted(self._child_cache.items(), key=lambda kv: kv[1][0])[:16]
                for k, _ in oldest:
                    self._child_cache.pop(k, None)
        return res

    def _enrich_background_tasks(self, client: Any, tasks: list[dict[str, Any]]) -> list[dict[str, Any]]:
        """Add `model`, `status`, `latest_step` from each child thread's newest activity (cached ~3s)."""
        out: list[dict[str, Any]] = []
        for idx, task in enumerate(tasks):
            t = dict(task)
            ctid = t.get("thread_id")
            if isinstance(ctid, str) and ctid and idx < 8 and hasattr(client, "call_tool"):
                res = self._child_activity(client, ctid)
                if isinstance(res, dict):
                    th = res.get("thread") if isinstance(res.get("thread"), dict) else {}
                    if not t.get("model") and isinstance(th.get("model"), str) and th["model"].strip():
                        t["model"] = th["model"].strip()
                    st = str(th.get("status") or "").strip().lower()
                    if st:
                        t["status"] = st
                    if int(th.get("pendingRequestCount") or 0) > 0:
                        t["status"] = "needs_input"
                    step = _latest_activity_step(res.get("items"))
                    if step:
                        t["latest_step"] = step
                    if not t.get("link") and isinstance(th.get("link"), str):
                        t["link"] = th["link"]
            out.append(t)
        return out

    def _question_inputs_for(self, client: Any, thread_id: str, read: dict[str, Any], *,
                             title: str | None, is_child: bool) -> list[dict[str, Any]]:
        th = read.get("thread") if isinstance(read.get("thread"), dict) else {}
        ids = th.get("pendingQuestionRequestIds") if isinstance(th.get("pendingQuestionRequestIds"), list) else None
        if ids is None:
            if int(th.get("pendingRequestCount") or 0) <= 0:
                return []
            try:
                listed = client.call_tool("t3_pending_request", {"action": "list", "threadId": thread_id})
            except Exception:
                return []
            ids = listed.get("requestIds") if isinstance(listed, dict) else None
        out: list[dict[str, Any]] = []
        for rid in (ids or [])[:6]:
            if not isinstance(rid, str) or not rid.strip():
                continue
            key = (thread_id, rid)
            with self._pending_lock:
                cached = self._question_cache.get(key, False)
            if cached is False:
                try:
                    detail = client.call_tool(
                        "t3_pending_request", {"action": "read", "threadId": thread_id, "requestId": rid}
                    )
                except Exception:
                    continue
                cached = _question_input(
                    detail if isinstance(detail, dict) else {}, thread_id, rid,
                    thread_title=title, is_child=is_child,
                )
                with self._pending_lock:
                    if len(self._question_cache) > 200:
                        self._question_cache.clear()
                    self._question_cache[key] = cached
            if cached:
                out.append(dict(cached))
        return out

    def _secret_inputs_for(self, thread_id: str, read: dict[str, Any], *, title: str | None,
                           is_child: bool) -> list[dict[str, Any]]:
        th = read.get("thread") if isinstance(read.get("thread"), dict) else {}
        items = read.get("items") if isinstance(read.get("items"), list) else []
        hinted = [
            it for it in items
            if isinstance(it, dict)
            and (it.get("type") == "secret_request" or str(it.get("itemId") or "").startswith(_SECRET_ITEM_PREFIX))
            and str(it.get("status") or "") == "waiting"
        ]
        maybe_blocked = bool(th.get("activeRunId")) and str(th.get("status") or "").lower() == "waiting"
        if not hinted and not maybe_blocked:
            with self._pending_lock:
                self._projection_cache.pop(thread_id, None)
            return []
        now = time.monotonic()
        with self._pending_lock:
            hit = self._projection_cache.get(thread_id)
        pending: list[dict[str, Any]] | None = None
        if hit is not None and now - hit[0] < 5.0:
            pending = hit[1]
        else:
            try:
                proj = self.native_client_factory().get_thread_projection(thread_id)
                pending = _pending_secret_items(proj)
                with self._pending_lock:
                    self._projection_cache[thread_id] = (now, pending)
            except Exception as exc:
                print(f"chat secret-request lookup failed: {type(exc).__name__}", file=sys.stderr, flush=True)
                pending = None
        if pending is None:
            # Native API unavailable: show the card from the activity summary (single masked field).
            pending = hinted
        out = []
        for it in pending:
            entry = _secret_input_from_item(it, thread_id, thread_title=title, is_child=is_child)
            if entry is not None:
                out.append(entry)
        return out

    def scan_pending_inputs(self, engine: str | None = None, *, force: bool = False) -> dict[str, Any]:
        """Discover pending T3 questions and secret prompts for the active chat thread and its child agents."""
        client, tid, eng = self._resolve_t3_context(engine=engine)
        now = time.monotonic()
        with self._pending_lock:
            if (
                not force
                and tid == self._pending_inputs_tid
                and now - self._pending_checked_at < self._pending_scan_ttl
            ):
                return {
                    "threadId": tid,
                    "engine": eng,
                    "pendingInputs": [dict(x) for x in self._pending_inputs],
                    "backgroundTasks": [dict(x) for x in self._pending_bg_tasks],
                }
        inputs: list[dict[str, Any]] = []
        bg_tasks: list[dict[str, Any]] = []
        if tid and hasattr(client, "call_tool"):
            read = self._read_thread_activity(client, tid)
            if read is not None:
                th = read.get("thread") if isinstance(read.get("thread"), dict) else {}
                ptitle = str(th.get("title") or "").strip() or None
                inputs.extend(self._question_inputs_for(client, tid, read, title=ptitle, is_child=False))
                inputs.extend(self._secret_inputs_for(tid, read, title=ptitle, is_child=False))
                raw_bg = th.get("pendingBackgroundTasks") if isinstance(th.get("pendingBackgroundTasks"), list) else []
                bg_tasks = self._enrich_background_tasks(client, _extract_pending_background_tasks(raw_bg))
                for task in bg_tasks:
                    ctid = task.get("thread_id")
                    if not isinstance(ctid, str) or not ctid:
                        continue
                    cread = self._child_activity(client, ctid)
                    if cread is None:
                        continue
                    ctitle = task.get("title") or None
                    inputs.extend(self._question_inputs_for(client, ctid, cread, title=ctitle, is_child=True))
                    inputs.extend(self._secret_inputs_for(ctid, cread, title=ctitle, is_child=True))
        with self._pending_lock:
            old_sig = _pending_inputs_sig(self._pending_inputs)
            old_bg = [(t.get("task_id"), t.get("status"), t.get("latest_step"), t.get("model")) for t in self._pending_bg_tasks]
            prev_ids = set(old_sig)
            self._pending_inputs = inputs
            self._pending_inputs_tid = tid
            self._pending_bg_tasks = bg_tasks
            self._pending_checked_at = time.monotonic()
            new_sig = _pending_inputs_sig(inputs)
            new_bg = [(t.get("task_id"), t.get("status"), t.get("latest_step"), t.get("model")) for t in bg_tasks]
            fresh = [i for i in inputs if i["id"] not in prev_ids and i["id"] not in self._pending_notified]
            for i in fresh:
                self._pending_notified[i["id"]] = time.time()
            while len(self._pending_notified) > 200:
                self._pending_notified.popitem(last=False)
        if old_sig != new_sig or old_bg != new_bg:
            self._emit(
                "pending_inputs",
                {
                    "threadId": tid,
                    "engine": eng,
                    "pendingInputs": [dict(x) for x in inputs],
                    "backgroundTasks": [dict(x) for x in bg_tasks],
                    "ts": int(self.clock()),
                },
            )
        for item in fresh:
            self._push_pending_input(item)
        return {
            "threadId": tid,
            "engine": eng,
            "pendingInputs": [dict(x) for x in inputs],
            "backgroundTasks": [dict(x) for x in bg_tasks],
        }

    def _push_pending_input(self, item: dict[str, Any]) -> None:
        if self.notify is None:
            return
        who = f" · {item['threadTitle']}" if item.get("isChild") and item.get("threadTitle") else ""
        if item.get("kind") == "secret":
            title = f"🔒 Agent needs {item.get('label') or 'a secret'}{who}"
            body = item.get("reason") or "Open PC Control to enter it securely."
        else:
            qs = item.get("questions") or [{}]
            title = f"Agent asked a question{who}"
            body = str(qs[0].get("question") or "Open PC Control to answer.")
        extra: dict[str, str] = {
            "chat_event": "pending_input",
            "chat_pending_kind": str(item.get("kind") or "question"),
        }
        req_id = str(item.get("requestId") or "").strip()
        if req_id:
            extra["chat_request_id"] = req_id
        tid = str(item.get("threadId") or "").strip()
        if tid:
            extra["chat_thread_id"] = tid
        try:
            self._send_notify("chat", _clip(title, 120), _clip(body, 400), extra=extra)
        except Exception as exc:
            print(f"chat pending-input notify failed: {type(exc).__name__}", file=sys.stderr, flush=True)

    def handle_get_pending_inputs(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/chat/pending-input — question & secret cards + live background agents."""
        force = ((qs.get("refresh") or [""])[0] or "").strip().lower() in ("1", "true", "yes")
        res = self.scan_pending_inputs(force=force)
        return 200, {"ok": True, **res, "ts": int(self.clock())}

    def _find_pending_input(self, kind: str, thread_id: str, request_id: str) -> dict[str, Any] | None:
        key = f"{kind}:{thread_id}:{request_id}"
        for attempt in range(2):
            with self._pending_lock:
                for item in self._pending_inputs:
                    if item.get("id") == key:
                        return dict(item)
            if attempt == 0:
                with self._pending_lock:
                    self._projection_cache.pop(thread_id, None)
                self.scan_pending_inputs(force=True)
        return None

    def handle_answer_pending_input(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/pending-input/answer — answer a question or a secret card.

        Secret values go straight to T3's `secrets.answerRequest`; they are never logged,
        stored, emitted over SSE, or echoed in the response.
        """
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}
        kind = str(body.get("kind") or "").strip().lower()
        if kind not in ("question", "secret"):
            return 400, {"error": "kind must be question or secret"}
        thread_id = body.get("threadId")
        request_id = body.get("requestId")
        if not isinstance(thread_id, str) or not thread_id.strip() or len(thread_id) > 600:
            return 400, {"error": "threadId is required"}
        if not isinstance(request_id, str) or not request_id.strip() or len(request_id) > 800:
            return 400, {"error": "requestId is required"}
        thread_id, request_id = thread_id.strip(), request_id.strip()
        entry = self._find_pending_input(kind, thread_id, request_id)
        if entry is None:
            return 410, {"error": "This request is no longer pending", "reason": "not_pending"}

        if kind == "question":
            answers = body.get("answers")
            if not isinstance(answers, dict) or not answers:
                return 400, {"error": "answers must be a non-empty object"}
            clean: dict[str, Any] = {}
            for k, v in answers.items():
                if isinstance(v, str):
                    clean[str(k)] = v
                elif isinstance(v, list) and all(isinstance(x, str) for x in v):
                    clean[str(k)] = list(v)
                else:
                    return 400, {"error": "each answer must be a string or a list of strings"}
            client, _, _ = self._resolve_t3_context(thread_id=thread_id)
            try:
                client.call_tool(
                    "t3_pending_request",
                    {"action": "respond", "threadId": thread_id, "requestId": request_id, "answers": clean},
                )
            except Exception as exc:
                return 502, {"error": _clip(str(exc) or "Failed to answer the question", 240)}
            result = {"ok": True, "kind": "question", "threadId": thread_id, "requestId": request_id}
        else:
            try:
                answer = _build_secret_answer(entry, body)
            except ValueError as exc:
                return 400, {"error": str(exc)}
            try:
                self.native_client_factory().answer_secret_request(thread_id, request_id, answer)
            except T3RpcError as exc:
                reason = exc.reason or "failed"
                code = 410 if reason in ("not_found", "already_answered", "agent_stopped") else 502
                return code, {"error": f"T3 rejected the answer: {reason}", "reason": reason}
            except Exception as exc:
                return 502, {"error": f"T3 secret answer failed: {type(exc).__name__}"}
            finally:
                answer = None  # drop the only reference to the values
            result = {
                "ok": True,
                "kind": "secret",
                "threadId": thread_id,
                "requestId": request_id,
                "action": "decline" if str(body.get("action") or "").lower() == "decline" else "save",
            }

        with self._pending_lock:
            self._projection_cache.pop(thread_id, None)
            self._child_cache.pop(thread_id, None)
            self._question_cache.pop((thread_id, request_id), None)
            self._pending_inputs = [i for i in self._pending_inputs if i.get("id") != entry["id"]]
            remaining = [dict(x) for x in self._pending_inputs]
            bg = [dict(x) for x in self._pending_bg_tasks]
        self._emit(
            "pending_inputs",
            {"threadId": self._pending_inputs_tid, "pendingInputs": remaining, "backgroundTasks": bg,
             "ts": int(self.clock())},
        )
        self._pending_poll_wake.set()
        return 200, {**result, "pendingInputs": remaining, "ts": int(self.clock())}

    def handle_get_pending_requests(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/chat/pending-requests — list + read pending interactive user questions in T3."""
        req_tid = ((qs.get("threadId") or qs.get("thread_id") or [""])[0] or "").strip() or None
        req_eng = ((qs.get("engine") or [""])[0] or "").strip() or None
        client, tid, eng = self._resolve_t3_context(thread_id=req_tid, engine=req_eng)
        if not tid:
            return 200, {"ok": True, "threadId": None, "engine": eng, "requests": [], "ts": int(self.clock())}
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        try:
            listed = client.call_tool("t3_pending_request", {"action": "list", "threadId": tid})
        except Exception as exc:
            if _is_thread_missing_error(exc):
                return 200, {"ok": True, "threadId": tid, "engine": eng, "requests": [], "ts": int(self.clock())}
            return 502, {"error": _clip(str(exc) or "Failed to list pending requests", 240)}

        listed = listed if isinstance(listed, dict) else {}
        raw_list = (
            listed.get("requests")
            or listed.get("requestIds")
            or listed.get("items")
            or listed.get("pendingRequests")
            or []
        )
        detailed: list[dict[str, Any]] = []
        if isinstance(raw_list, list):
            for entry in raw_list[:10]:
                rid = (
                    entry.strip()
                    if isinstance(entry, str) and entry.strip()
                    else str(entry.get("requestId") or entry.get("id") or "").strip()
                    if isinstance(entry, dict)
                    else ""
                )
                if not rid:
                    continue
                if isinstance(entry, dict) and entry.get("questions"):
                    detailed.append(entry)
                    continue
                try:
                    detail = client.call_tool(
                        "t3_pending_request",
                        {"action": "read", "threadId": tid, "requestId": rid},
                    )
                    if isinstance(detail, dict):
                        item_out = dict(detail)
                        item_out.setdefault("requestId", rid)
                        detailed.append(item_out)
                except Exception:
                    detailed.append({"requestId": rid})

        return 200, {
            "ok": True,
            "threadId": tid,
            "engine": eng,
            "requests": detailed,
            "ts": int(self.clock()),
        }

    def handle_respond_pending_request(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/pending-requests/respond — answer a pending T3 user question."""
        raw_rid = body.get("requestId") or body.get("request_id")
        if not isinstance(raw_rid, str) or not raw_rid.strip():
            return 400, {"error": "requestId is required"}
        answers = body.get("answers")
        if not isinstance(answers, dict):
            return 400, {"error": "answers must be an object"}
        req_tid = body.get("threadId") or body.get("thread_id")
        req_eng = body.get("engine")
        client, tid, eng = self._resolve_t3_context(
            thread_id=req_tid if isinstance(req_tid, str) else None,
            engine=req_eng if isinstance(req_eng, str) else None,
        )
        if not tid:
            return 404, {"error": "No active T3 thread"}
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        try:
            res = client.call_tool(
                "t3_pending_request",
                {
                    "action": "respond",
                    "threadId": tid,
                    "requestId": raw_rid.strip(),
                    "answers": answers,
                },
            )
        except Exception as exc:
            return 502, {"error": _clip(str(exc) or "Failed to respond to pending request", 240)}

        return 200, {
            "ok": True,
            "threadId": tid,
            "engine": eng,
            "requestId": raw_rid.strip(),
            "result": res if isinstance(res, dict) else {},
            "ts": int(self.clock()),
        }

    def handle_get_queue(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        """GET /pc/api/chat/queue — inspect T3 queued messages for the active thread."""
        req_tid = ((qs.get("threadId") or qs.get("thread_id") or [""])[0] or "").strip() or None
        req_eng = ((qs.get("engine") or [""])[0] or "").strip() or None
        client, tid, eng = self._resolve_t3_context(thread_id=req_tid, engine=req_eng)
        if not tid:
            return 200, {"ok": True, "threadId": None, "engine": eng, "items": [], "ts": int(self.clock())}
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        try:
            res = client.call_tool("t3_queue", {"action": "list", "threadId": tid})
        except Exception as exc:
            if _is_thread_missing_error(exc):
                return 200, {"ok": True, "threadId": tid, "engine": eng, "items": [], "ts": int(self.clock())}
            return 502, {"error": _clip(str(exc) or "Failed to list T3 queue", 240)}

        res = res if isinstance(res, dict) else {}
        raw_items = res.get("items") or res.get("queuedRuns") or res.get("queue") or []
        items = _filter_user_queued_items(raw_items)
        with self._pending_lock:
            self._last_queue_items = [dict(x) if isinstance(x, dict) else x for x in items]
        return 200, {
            "ok": True,
            "threadId": tid,
            "engine": eng,
            "items": items,
            "ts": int(self.clock()),
        }

    def handle_queue_action(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/queue/action — edit, cancel, or promote_to_steer a queued T3 run."""
        action = str(body.get("action") or "").strip().lower()
        if action not in ("edit", "cancel", "promote_to_steer"):
            return 400, {"error": "action must be edit, cancel, or promote_to_steer"}
        raw_qid = body.get("queuedRunId") or body.get("queued_run_id")
        if not isinstance(raw_qid, str) or not raw_qid.strip():
            return 400, {"error": "queuedRunId is required"}

        req_tid = body.get("threadId") or body.get("thread_id")
        req_eng = body.get("engine")
        client, tid, eng = self._resolve_t3_context(
            thread_id=req_tid if isinstance(req_tid, str) else None,
            engine=req_eng if isinstance(req_eng, str) else None,
        )
        if not tid:
            return 404, {"error": "No active T3 thread"}
        if not hasattr(client, "call_tool"):
            return 503, {"error": "T3 client unavailable"}

        qrid = raw_qid.strip()
        call_args: dict[str, Any] = {
            "action": action,
            "threadId": tid,
            "queuedRunId": qrid,
        }
        matched_active_job: dict[str, Any] | None = None
        matched_user_id: str | None = None
        active_target_run_id: str | None = None
        with self._lock:
            if (
                self._active_job is not None
                and self._active_job.get("t3_queued_run_id") == qrid
                and (not self._active_job.get("t3_thread_id") or self._active_job.get("t3_thread_id") == tid)
            ):
                matched_active_job = self._active_job
                uid = matched_active_job.get("user_id")
                matched_user_id = str(uid) if isinstance(uid, str) and uid.strip() else None
                cand_active = matched_active_job.get("t3_active_run_id")
                if isinstance(cand_active, str) and cand_active.strip() and cand_active.strip() != qrid:
                    active_target_run_id = cand_active.strip()

        edited_clean_text: str | None = None
        edited_jobs: list[dict[str, Any]] | None = None
        if action == "edit":
            denied = self._check_chat_rbac()
            if denied is not None:
                return denied
            raw_text = body.get("text")
            if raw_text is None:
                clean_edit = ""
            elif isinstance(raw_text, str):
                clean_edit = raw_text.strip()
            else:
                return 400, {"error": "text must be a string"}
            if len(clean_edit) > MAX_TEXT_LEN:
                return 400, {"error": f"text exceeds {MAX_TEXT_LEN} characters"}
            if "job_attachments" in body:
                raw_edit_jobs = body.get("job_attachments")
            elif matched_user_id:
                existing_u = self.store.get_by_id(matched_user_id)
                raw_edit_jobs = existing_u.get("job_attachments") if isinstance(existing_u, dict) else None
            else:
                raw_edit_jobs = None
            j_code, j_err, resolved_edit_jobs, edit_job_blocks = self._parse_and_resolve_job_attachments(raw_edit_jobs)
            if j_code is not None and j_err is not None:
                return j_code, j_err
            if not clean_edit and not resolved_edit_jobs:
                return 400, {"error": "text is required for edit"}
            edited_clean_text = clean_edit
            edited_jobs = resolved_edit_jobs if ("job_attachments" in body or resolved_edit_jobs) else None
            call_args["text"] = _prepend_job_context(edit_job_blocks, clean_edit)
        elif action == "promote_to_steer":
            raw_target = body.get("targetRunId") or body.get("target_run_id")
            resolved_target = (
                raw_target.strip()
                if isinstance(raw_target, str) and raw_target.strip()
                else active_target_run_id
            )
            if not resolved_target:
                try:
                    head = client.call_tool(
                        "t3_thread_read",
                        {"threadId": tid, "view": "activity", "limit": 1},
                    )
                    head_thread = head.get("thread") if isinstance(head.get("thread"), dict) else {}
                    cand = head_thread.get("activeRunId") or head_thread.get("latestRunId")
                    if isinstance(cand, str) and cand.strip() and cand.strip() != qrid:
                        resolved_target = cand.strip()
                except Exception:
                    pass
            if resolved_target:
                call_args["targetRunId"] = resolved_target

        queue_op_ev: threading.Event | None = None
        if matched_active_job is not None and action in ("promote_to_steer", "cancel"):
            queue_op_ev = threading.Event()
            with self._lock:
                if self._active_job is matched_active_job:
                    matched_active_job["t3_queue_op_event"] = queue_op_ev

        res_dict: dict[str, Any] = {}
        pub_user: dict[str, Any] | None = None
        still_running: bool | None = None
        emit_steer_payload: dict[str, Any] | None = None
        emit_cancel_state: tuple[str | None, list[str], bool] | None = None
        try:
            try:
                res = client.call_tool("t3_queue", call_args)
            except Exception as exc:
                if action == "promote_to_steer" and matched_active_job is not None and _is_not_running_steer_error(exc):
                    updated_msg: dict[str, Any] | None = None
                    with self._lock:
                        if self._active_job is matched_active_job:
                            matched_active_job["t3_queued_run_id"] = None
                        if matched_user_id:
                            updated_msg = self.store.reposition_to_end(
                                matched_user_id,
                                created_at=float(self.clock()),
                                queued=False,
                            )
                        still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                    pub = _public_message(updated_msg) if updated_msg is not None else None
                    if pub is not None:
                        self._emit(
                            "message",
                            {
                                "message": pub,
                                "running": still_running,
                                "engine": eng,
                                "ts": int(self.clock()),
                            },
                        )
                    return 200, {
                        "ok": True,
                        "action": action,
                        "status": "already_running",
                        "threadId": tid,
                        "engine": eng,
                        "queuedRunId": qrid,
                        **({"user_message": pub} if pub is not None else {}),
                        "running": still_running,
                        "result": {},
                        "ts": int(self.clock()),
                    }
                return 502, {"error": _clip(str(exc) or f"Failed to {action} queued run", 240)}

            res_dict = res if isinstance(res, dict) else {}
            if action == "promote_to_steer" and matched_active_job is not None:
                promoted_target = (
                    str(
                        res_dict.get("targetRunId")
                        or res_dict.get("runId")
                        or call_args.get("targetRunId")
                        or ""
                    ).strip()
                    or None
                )
                removed_pending_id: str | None = None
                updated_msg = None
                with self._lock:
                    if self._active_job is matched_active_job:
                        matched_active_job["t3_queued_run_id"] = None
                        if promoted_target:
                            matched_active_job["t3_promoted_target_run_id"] = promoted_target
                        ext_since = matched_active_job.get("t3_external_busy_since")
                        if (
                            self._active_progress is not None
                            and isinstance(ext_since, (int, float))
                            and float(ext_since) > 0.0
                        ):
                            cur_started = self._active_progress.get("started")
                            if not isinstance(cur_started, (int, float)) or float(ext_since) < float(cur_started):
                                self._active_progress["started"] = float(ext_since)
                    if matched_user_id:
                        updated_msg = self.store.reposition_to_end(
                            matched_user_id,
                            created_at=float(self.clock()),
                            queued=False,
                            steered=True,
                        )
                        removed_pending_id = self.store.remove_pending_assistant_for(matched_user_id)
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                if updated_msg is not None:
                    pub_user = _public_message(updated_msg)
                    emit_steer_payload = {
                        "message": pub_user,
                        "running": still_running,
                        "engine": eng,
                        "steered": True,
                        **({"removed_message_id": removed_pending_id} if removed_pending_id else {}),
                        "ts": int(self.clock()),
                    }
            elif action == "edit" and matched_user_id and edited_clean_text is not None:
                with self._lock:
                    update_fields: dict[str, Any] = {"text": edited_clean_text}
                    if edited_jobs is not None:
                        update_fields["job_attachments"] = edited_jobs
                    updated_edit = self.store.update(matched_user_id, **update_fields)
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                if updated_edit is not None:
                    pub_user = _public_message(updated_edit)
                    emit_steer_payload = {
                        "message": pub_user,
                        "running": still_running,
                        "engine": eng,
                        "ts": int(self.clock()),
                    }
            elif action == "cancel" and matched_active_job is not None:
                self.delivery_store.clear_submitted(tid, qrid)
                with self._lock:
                    matched_active_job["cancelled"] = True
                    matched_active_job["stopped"] = True
                    matched_active_job["t3_queued_run_id"] = None
                    if matched_user_id:
                        self.store.delete_message(matched_user_id)
                        self.store.remove_pending_assistant_for(matched_user_id)
                    queued_ids = self._queued_message_ids_locked()
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                emit_cancel_state = (matched_user_id, queued_ids, bool(still_running))
        finally:
            if queue_op_ev is not None and matched_active_job is not None:
                with self._lock:
                    if matched_active_job.get("t3_queue_op_event") is queue_op_ev:
                        matched_active_job.pop("t3_queue_op_event", None)
                queue_op_ev.set()

        if emit_steer_payload is not None:
            self._emit("message", emit_steer_payload)
        if emit_cancel_state is not None:
            del_uid, queued_ids, sr_val = emit_cancel_state
            now_ts = int(self.clock())
            if del_uid:
                self._emit("message_deleted", {"id": del_uid, "ts": now_ts})
            self._emit(
                "state",
                {
                    "running": sr_val,
                    "engine": eng,
                    "queued_ids": queued_ids,
                    "ts": now_ts,
                },
            )

        self._emit_queue_snapshot(engine=eng, force=True)
        return 200, {
            "ok": True,
            "action": action,
            "threadId": tid,
            "engine": eng,
            "queuedRunId": qrid,
            **({"user_message": pub_user} if pub_user is not None else {}),
            **({"running": still_running} if still_running is not None else {}),
            "result": res_dict,
            "ts": int(self.clock()),
        }
