"""Assistant local-media rewriting, attachment sanitizing, and job/reply context helpers."""

from __future__ import annotations

import mimetypes
import os
import re
import urllib.parse
from typing import Any, Callable

import chat_video as _chat_video

from .constants import (
    _FILENAME_BAD_CHARS_RE,
    _FILENAME_MULTI_US_RE,
    _IMAGE_EXTS,
    _MD_FENCE_OPEN_RE,
    _MIME_RE,
    _SEND_FILE_LINE_RE,
    _SERVER_ROUTE_PREFIXES,
    _STREAM_SEND_FILE_LINE_RE,
    _UNSAFE_SERVE_MIMES,
    MAX_REPLY_PROMPT_LEN,
    MAX_REPLY_SNIPPET_LEN,
)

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
    norm = text.replace("\r\n", "\n").replace("\r", "\n") if "\r" in text else text
    lines = norm.split("\n")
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
        end = len(kept_lines)
        while end > 0 and not kept_lines[end - 1].strip():
            end -= 1
        start = 0
        while start < end and not kept_lines[start].strip():
            start += 1
        if start > 0 or end < len(kept_lines):
            kept_lines = kept_lines[start:end]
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
    cleaned = _FILENAME_BAD_CHARS_RE.sub("_", base)
    cleaned = _FILENAME_MULTI_US_RE.sub("_", cleaned).lstrip("._")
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

