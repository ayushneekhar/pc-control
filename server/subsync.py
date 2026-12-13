"""Server-side external subtitle auto-sync (ffsubsync), millisecond shifting, cue lookup, and backup/restore.

Designed for Jellyfin + PC Control Watch:
- Zero non-stdlib Python dependencies in pc-api (invokes ffsubsync from its dedicated venv).
- Strict path validation confined to local Jellyfin media roots (never writes to read-only gdrive-media).
- One-time `<sub_path>.orig` backup before any mutation, atomic same-directory replacement, and Jellyfin refresh.
"""

import contextlib
import fcntl
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time
import urllib.parse

HOME = os.path.expanduser("~")
DEFAULT_HDD_MNT = os.environ.get("PCAPI_HDD_MNT", "/run/media/ayushlive/New Volume")
DEFAULT_FFSUBSYNC_BIN = os.environ.get(
    "PCAPI_FFSUBSYNC_BIN",
    os.path.join(HOME, ".local", "share", "ffsubsync-venv", "bin", "ffsubsync"),
)
DEFAULT_GDRIVE_MOUNT = os.environ.get(
    "PCAPI_GDRIVE_MOUNT",
    os.path.join(HOME, "remote-pc", "mounts", "gdrive-media"),
)

EXTERNAL_SYNC_EXTS = {".srt", ".vtt", ".ass", ".ssa"}
SHIFT_SUPPORTED_EXTS = {".srt", ".vtt"}
MIN_OFFSET_MS = -300_000
MAX_OFFSET_MS = 300_000
DEFAULT_CUES_WINDOW_MS = 20_000
MAX_CUES_WINDOW_MS = 120_000
DEFAULT_FFSUBSYNC_TIMEOUT_SEC = 300

_SRT_TIMING_RE = re.compile(
    r"^(\d{1,3}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,3}):(\d{2}):(\d{2})[,.](\d{1,3})(.*)$"
)
# WebVTT allows optional hours: MM:SS.mmm or HH:MM:SS.mmm
_VTT_TIMING_RE = re.compile(
    r"^(?:(\d{1,3}):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,3}):)?(\d{2}):(\d{2})[.,](\d{1,3})(.*)$"
)
_TAG_STRIP_RE = re.compile(r"<[^>]+>|\{\\[^}]*\}")
_VTT_HEADER_RE = re.compile(r"^WEBVTT(?:\s|$)", re.IGNORECASE)
_VTT_NON_CUE_RE = re.compile(r"^(?:WEBVTT|STYLE|REGION|NOTE)(?:\s|$)", re.IGNORECASE)
_VTT_META_BLOCK_RE = re.compile(r"^(?:STYLE|REGION|NOTE)(?:\s|$)", re.IGNORECASE)
_BLOCK_SPLIT_RE = re.compile(r"\n[ \t]*\n+")
_OFFSET_RE = re.compile(r"offset\s+seconds\s*:\s*([+-]?\d+(?:\.\d+)?)", re.IGNORECASE)
_FRAMERATE_RE = re.compile(r"framerate\s+scale\s+factor\s*:\s*([+-]?\d+(?:\.\d+)?)", re.IGNORECASE)
_SCORE_RE = re.compile(r"(?:^|\b)score\s*:\s*([+-]?\d+(?:\.\d+)?)", re.IGNORECASE | re.MULTILINE)

_LOCKS_GUARD = threading.Lock()
_PATH_LOCKS = {}


class _PathLockEntry:
    __slots__ = ("rlock", "depth", "fd")

    def __init__(self):
        self.rlock = threading.RLock()
        self.depth = 0
        self.fd = None


class SubsyncError(Exception):
    """Structured error carrying an HTTP status code and user-friendly message."""

    def __init__(self, status, message):
        super().__init__(message)
        self.status = int(status)
        self.message = str(message)


def get_auto_subsync_state_file():
    """Return path to the shared auto-subsync state.json file."""
    override = os.environ.get("PCAPI_AUTO_SUBSYNC_STATE_FILE", "").strip()
    if override:
        return os.path.abspath(override)
    state_home = os.environ.get("XDG_STATE_HOME", os.path.join(HOME, ".local", "state"))
    return os.path.join(state_home, "auto-subsync", "state.json")


def get_lock_dir():
    """Return directory for cross-process flock lockfiles (never clutters media folders)."""
    override = os.environ.get("PCAPI_SUBSYNC_LOCK_DIR", "").strip()
    if override:
        return os.path.abspath(override)
    state_dir = os.path.dirname(os.path.abspath(get_auto_subsync_state_file()))
    return os.path.join(state_dir, "locks")


@contextlib.contextmanager
def path_lock(path):
    """Reentrant in-process + cross-process (`fcntl.flock`) exclusive lock keyed by canonical path."""
    key = os.path.realpath(path)
    with _LOCKS_GUARD:
        entry = _PATH_LOCKS.get(key)
        if entry is None:
            entry = _PathLockEntry()
            _PATH_LOCKS[key] = entry

    entry.rlock.acquire()
    try:
        if entry.depth == 0:
            lock_dir = get_lock_dir()
            try:
                os.makedirs(lock_dir, exist_ok=True)
            except OSError:
                lock_dir = os.path.join(tempfile.gettempdir(), "pc-subsync-locks")
                os.makedirs(lock_dir, exist_ok=True)
            digest = hashlib.sha256(key.encode("utf-8", errors="surrogatepass")).hexdigest()[:32]
            lock_path = os.path.join(lock_dir, f"{digest}.lock")
            fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
            try:
                fcntl.flock(fd, fcntl.LOCK_EX)
            except Exception:
                os.close(fd)
                raise
            entry.fd = fd
        entry.depth += 1
        try:
            yield
        finally:
            entry.depth -= 1
            if entry.depth == 0 and entry.fd is not None:
                fd = entry.fd
                entry.fd = None
                try:
                    fcntl.flock(fd, fcntl.LOCK_UN)
                finally:
                    os.close(fd)
    finally:
        entry.rlock.release()


_path_lock = path_lock


def load_auto_subsync_state(state_file=None):
    """Load persisted auto-subsync state dict `{version, files: {path: {...}}}`."""
    sf = state_file or get_auto_subsync_state_file()
    try:
        with open(sf, "r", encoding="utf-8") as f:
            raw = json.load(f)
        if isinstance(raw, dict) and isinstance(raw.get("files"), dict):
            return raw
    except (OSError, ValueError):
        pass
    return {"version": 1, "files": {}}


def save_auto_subsync_state(state_file, state):
    """Atomically persist auto-subsync state JSON to `state_file`."""
    parent = os.path.dirname(os.path.abspath(state_file)) or "."
    os.makedirs(parent, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".auto-subsync-state-", suffix=".tmp", dir=parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(state, f, indent=2, sort_keys=True)
            f.write("\n")
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp, 0o600)
        os.replace(tmp, state_file)
    except Exception:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def record_auto_subsync_state(sub_path, status="manual", state_file=None, extra=None):
    """Atomically record `(mtime, size)` and `status` in `auto-subsync/state.json`.

    Prevents the 15-minute `auto-subsync.timer` from clobbering manual Save/Undo/Auto-Sync edits.
    """
    real_sub = os.path.realpath(sub_path)
    sf = state_file or get_auto_subsync_state_file()
    try:
        st = os.stat(real_sub)
    except OSError:
        return False
    mtime = round(float(st.st_mtime), 3)
    size = int(st.st_size)
    entry = {
        "mtime": mtime,
        "size": size,
        "status": str(status or "manual"),
        "updatedAt": int(time.time()),
    }
    if isinstance(extra, dict):
        for k, v in extra.items():
            if k not in ("mtime", "size", "status", "updatedAt"):
                entry[k] = v
    try:
        with path_lock(sf):
            state = load_auto_subsync_state(sf)
            files_state = state.setdefault("files", {})
            files_state[real_sub] = entry
            save_auto_subsync_state(sf, state)
        return True
    except OSError:
        return False


def select_media_source(item, media_source_id=None):
    """Return matching MediaSource dict from Jellyfin `item`, falling back to first valid source."""
    if not isinstance(item, dict):
        return {}
    media_sources = item.get("MediaSources")
    if not isinstance(media_sources, list) or not media_sources:
        return {}
    req = str(media_source_id or "").strip()
    if req:
        for ms in media_sources:
            if isinstance(ms, dict) and str(ms.get("Id") or "").strip() == req:
                return ms
    for ms in media_sources:
        if isinstance(ms, dict):
            return ms
    return {}


def get_media_streams(item, media_source_id=None):
    """Return MediaStreams list from the selected MediaSource, falling back to item-level MediaStreams."""
    ms = select_media_source(item, media_source_id=media_source_id)
    streams = ms.get("MediaStreams") if isinstance(ms.get("MediaStreams"), list) else None
    if streams is not None:
        return streams
    if isinstance(item, dict) and isinstance(item.get("MediaStreams"), list):
        return item["MediaStreams"]
    return []


def get_media_roots(media_roots=None):
    """Return list of allowed writable local Jellyfin media root directories."""
    if media_roots is not None:
        return [os.path.realpath(r) for r in media_roots if r]
    env_roots = os.environ.get("PCAPI_SUBSYNC_MEDIA_ROOTS", "").strip()
    if env_roots:
        return [os.path.realpath(p.strip()) for p in env_roots.split(os.pathsep) if p.strip()]
    hdd = os.environ.get("PCAPI_HDD_MNT", DEFAULT_HDD_MNT)
    return [os.path.realpath(os.path.join(hdd, "Media"))]


def get_readonly_roots(readonly_roots=None):
    """Return list of read-only media mount roots (e.g. rclone gdrive-media)."""
    if readonly_roots is not None:
        return [os.path.realpath(r) for r in readonly_roots if r]
    gd = os.environ.get("PCAPI_GDRIVE_MOUNT", DEFAULT_GDRIVE_MOUNT)
    roots = [gd, os.path.realpath(gd)]
    out = []
    for r in roots:
        if r and r not in out:
            out.append(r)
    return out


def _is_within_root(path, root):
    if not path or not root:
        return False
    try:
        return os.path.commonpath([path, root]) == root
    except ValueError:
        return False


def validate_media_path(
    path,
    media_roots=None,
    readonly_roots=None,
    require_writable=True,
    allow_readonly_read=True,
):
    """Validate that `path` is an existing file inside allowed Jellyfin media roots.

    Rejects read-only mounts (`gdrive-media`) whenever `require_writable=True`.
    Returns the canonical `realpath`.
    """
    if not isinstance(path, str) or not path.strip():
        raise SubsyncError(400, "Subtitle or media path is missing")

    raw_abs = os.path.abspath(path.strip())
    real_path = os.path.realpath(raw_abs)

    ro_roots = get_readonly_roots(readonly_roots)
    in_readonly = any(
        _is_within_root(raw_abs, r) or _is_within_root(real_path, r)
        for r in ro_roots
    )
    if in_readonly and require_writable:
        raise SubsyncError(
            403,
            "Subtitle is on read-only Google Drive media; restore to local HDD storage first.",
        )

    allowed_roots = get_media_roots(media_roots)
    in_writable_root = any(_is_within_root(real_path, r) for r in allowed_roots)

    if not in_writable_root:
        if not (not require_writable and allow_readonly_read and in_readonly):
            raise SubsyncError(403, "Path is outside allowed Jellyfin media directories")

    if not os.path.isfile(real_path):
        raise SubsyncError(404, f"File not found on disk: {os.path.basename(raw_abs)}")

    return real_path


def backup_path_for(sub_path):
    """Return the one-time backup path (`<sub_path>.orig`)."""
    return f"{sub_path}.orig"


def has_backup(sub_path):
    """Return True if a `<sub_path>.orig` backup currently exists."""
    if not isinstance(sub_path, str) or not sub_path.strip():
        return False
    return os.path.isfile(backup_path_for(sub_path))


def ensure_backup(sub_path):
    """Create `<sub_path>.orig` once if absent (never overwrites an existing `.orig`)."""
    orig = backup_path_for(sub_path)
    if os.path.isfile(orig):
        return orig
    parent = os.path.dirname(sub_path) or "."
    fd, tmp = tempfile.mkstemp(prefix=".subsync-orig-", suffix=".tmp", dir=parent)
    try:
        with open(sub_path, "rb") as src, os.fdopen(fd, "wb") as dst:
            shutil.copyfileobj(src, dst)
            dst.flush()
            os.fsync(dst.fileno())
        os.chmod(tmp, 0o644)
        os.replace(tmp, orig)
    except Exception:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise
    return orig


def decode_subtitle_bytes(raw_bytes):
    """Decode subtitle bytes detecting UTF-16LE/BE BOMs first, then UTF-8-SIG, UTF-8, CP1252, Latin-1."""
    if not raw_bytes:
        return ""
    if raw_bytes.startswith((b"\xff\xfe", b"\xfe\xff")):
        try:
            return raw_bytes.decode("utf-16")
        except UnicodeDecodeError:
            pass
    for enc in ("utf-8-sig", "utf-8", "cp1252", "latin-1"):
        try:
            return raw_bytes.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw_bytes.decode("utf-8", errors="replace")


def _atomic_write_text(target_path, content):
    parent = os.path.dirname(target_path) or "."
    fd, tmp_path = tempfile.mkstemp(prefix=".subsync-write-", suffix=".tmp", dir=parent)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(content.encode("utf-8"))
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp_path, 0o644)
        os.replace(tmp_path, target_path)
    except Exception:
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        raise


def _to_ms(h, m, s, ms_str):
    hours = int(h) if h is not None else 0
    ms = int(ms_str.ljust(3, "0")[:3])
    return ((hours * 3600) + (int(m) * 60) + int(s)) * 1000 + ms


def format_srt_ms(total_ms):
    safe = max(0, int(total_ms))
    hours = safe // 3_600_000
    rem = safe % 3_600_000
    minutes = rem // 60_000
    rem %= 60_000
    seconds = rem // 1000
    millis = rem % 1000
    return f"{hours:02d}:{minutes:02d}:{seconds:02d},{millis:03d}"


def format_vtt_ms(total_ms):
    safe = max(0, int(total_ms))
    hours = safe // 3_600_000
    rem = safe % 3_600_000
    minutes = rem // 60_000
    rem %= 60_000
    seconds = rem // 1000
    millis = rem % 1000
    return f"{hours:02d}:{minutes:02d}:{seconds:02d}.{millis:03d}"


def _clean_cue_text(lines):
    cleaned = []
    for ln in lines:
        txt = _TAG_STRIP_RE.sub("", ln).strip()
        if txt:
            cleaned.append(txt)
    return " ".join(cleaned)


def detect_subtitle_format(path_or_text, explicit_fmt=None):
    """Return 'vtt' or 'srt' based on explicit format, file extension, or content."""
    if explicit_fmt:
        f = str(explicit_fmt).strip().lower().lstrip(".")
        if f in ("vtt", "webvtt"):
            return "vtt"
        if f in ("srt", "subrip"):
            return "srt"
    if isinstance(path_or_text, str):
        low = path_or_text.strip().lower()
        if low.endswith(".vtt"):
            return "vtt"
        if low.endswith(".srt"):
            return "srt"
        if low.lstrip("\ufeff").startswith("webvtt"):
            return "vtt"
    return "srt"


def parse_subtitle_cues(text, fmt=None):
    """Parse SRT or WebVTT content into chronological cue dicts `{index, startMs, endMs, text}`."""
    if not isinstance(text, str) or not text.strip():
        return []
    resolved_fmt = detect_subtitle_format(text, explicit_fmt=fmt)
    normalized = text.lstrip("\ufeff").replace("\r\n", "\n").replace("\r", "\n")
    blocks = _BLOCK_SPLIT_RE.split(normalized.strip())
    timing_re = _VTT_TIMING_RE if resolved_fmt == "vtt" else _SRT_TIMING_RE

    cues = []
    cue_idx = 1
    for block in blocks:
        lines = block.split("\n")
        if not lines:
            continue
        first_stripped = lines[0].strip()
        if _VTT_NON_CUE_RE.match(first_stripped):
            continue
        timing_line_idx = None
        match = None
        for idx, line in enumerate(lines[:3]):
            m = timing_re.match(line.strip())
            if m:
                timing_line_idx = idx
                match = m
                break
        if match is None:
            continue
        start_ms = _to_ms(match.group(1), match.group(2), match.group(3), match.group(4))
        end_ms = _to_ms(match.group(5), match.group(6), match.group(7), match.group(8))
        if end_ms <= start_ms:
            continue
        cue_text = _clean_cue_text(lines[timing_line_idx + 1:])
        if not cue_text:
            continue
        cues.append({
            "index": cue_idx,
            "startMs": start_ms,
            "endMs": end_ms,
            "text": cue_text,
        })
        cue_idx += 1

    cues.sort(key=lambda c: (c["startMs"], c["index"]))
    return cues


def shift_srt_text_ms(srt_text, offset_ms):
    """Shift every SRT cue by exact integer `offset_ms`.

    - Positive `offset_ms` delays subtitles (appear later).
    - Negative `offset_ms` advances subtitles (appear earlier).
    - Negative start timestamps are clamped to `00:00:00,000`; cues ending <= 0 ms are dropped.
    Returns `(shifted_text, cue_count)`.
    """
    if not isinstance(srt_text, str):
        return "", 0
    delta = int(offset_ms)
    normalized = srt_text.lstrip("\ufeff").replace("\r\n", "\n").replace("\r", "\n")
    blocks = _BLOCK_SPLIT_RE.split(normalized.strip())

    out_blocks = []
    cue_num = 1
    for block in blocks:
        lines = block.split("\n")
        if not lines:
            continue
        timing_idx = None
        match = None
        for idx, line in enumerate(lines[:3]):
            m = _SRT_TIMING_RE.match(line.strip())
            if m:
                timing_idx = idx
                match = m
                break
        if match is None:
            continue

        start_ms = _to_ms(match.group(1), match.group(2), match.group(3), match.group(4)) + delta
        end_ms = _to_ms(match.group(5), match.group(6), match.group(7), match.group(8)) + delta
        tail = match.group(9) or ""

        if end_ms <= 0:
            continue
        if start_ms < 0:
            start_ms = 0
        if end_ms <= start_ms:
            end_ms = start_ms + 1

        payload_lines = lines[timing_idx + 1:]
        if not any(ln.strip() for ln in payload_lines):
            continue

        timing_line = f"{format_srt_ms(start_ms)} --> {format_srt_ms(end_ms)}{tail}"
        out_blocks.append("\n".join([str(cue_num), timing_line, *payload_lines]))
        cue_num += 1

    if not out_blocks:
        return "", 0
    return "\n\n".join(out_blocks) + "\n", len(out_blocks)


def shift_vtt_text_ms(vtt_text, offset_ms):
    """Shift every WebVTT cue by exact integer `offset_ms`, preserving header/STYLE/NOTE blocks in place.

    - Negative start timestamps are clamped to `00:00:00.000`; cues ending <= 0 ms are dropped.
    Returns `(shifted_text, cue_count)`.
    """
    if not isinstance(vtt_text, str):
        return "", 0
    delta = int(offset_ms)
    normalized = vtt_text.lstrip("\ufeff").replace("\r\n", "\n").replace("\r", "\n")
    blocks = _BLOCK_SPLIT_RE.split(normalized.strip())

    out_blocks = []
    cue_count = 0
    has_webvtt_header = False

    for block in blocks:
        lines = block.split("\n")
        if not lines:
            continue
        first_stripped = lines[0].strip()
        if _VTT_HEADER_RE.match(first_stripped):
            has_webvtt_header = True
            out_blocks.append(block)
            continue
        if _VTT_META_BLOCK_RE.match(first_stripped):
            out_blocks.append(block)
            continue

        timing_idx = None
        match = None
        for idx, line in enumerate(lines[:3]):
            m = _VTT_TIMING_RE.match(line.strip())
            if m:
                timing_idx = idx
                match = m
                break
        if match is None:
            continue

        start_ms = _to_ms(match.group(1), match.group(2), match.group(3), match.group(4)) + delta
        end_ms = _to_ms(match.group(5), match.group(6), match.group(7), match.group(8)) + delta
        tail = match.group(9) or ""

        if end_ms <= 0:
            continue
        if start_ms < 0:
            start_ms = 0
        if end_ms <= start_ms:
            end_ms = start_ms + 1

        payload_lines = lines[timing_idx + 1:]
        if not any(ln.strip() for ln in payload_lines):
            continue

        prefix_lines = lines[:timing_idx]
        timing_line = f"{format_vtt_ms(start_ms)} --> {format_vtt_ms(end_ms)}{tail}"
        out_blocks.append("\n".join([*prefix_lines, timing_line, *payload_lines]))
        cue_count += 1

    if cue_count == 0:
        return "", 0
    if not has_webvtt_header:
        out_blocks.insert(0, "WEBVTT")
    return "\n\n".join(out_blocks) + "\n", cue_count


def shift_subtitle_text(text, offset_ms, fmt=None):
    """Shift SRT or VTT subtitle text by `offset_ms`. Returns `(shifted_text, cue_count)`."""
    resolved = detect_subtitle_format(text, explicit_fmt=fmt)
    if resolved == "vtt":
        return shift_vtt_text_ms(text, offset_ms)
    return shift_srt_text_ms(text, offset_ms)


def parse_offset_ms(raw):
    """Parse and validate an integer millisecond offset within [MIN_OFFSET_MS, MAX_OFFSET_MS]."""
    if raw is None or isinstance(raw, bool):
        raise SubsyncError(400, "offsetMs must be a finite integer")
    try:
        val = float(raw)
    except (TypeError, ValueError):
        raise SubsyncError(400, "offsetMs must be a finite integer")
    if val != val or val in (float("inf"), float("-inf")):
        raise SubsyncError(400, "offsetMs must be a finite integer")
    ms = int(round(val))
    if ms < MIN_OFFSET_MS or ms > MAX_OFFSET_MS:
        raise SubsyncError(400, f"offsetMs must be between {MIN_OFFSET_MS} and {MAX_OFFSET_MS}")
    return ms


def list_subtitle_cues(
    sub_path,
    position_ms,
    window_ms=DEFAULT_CUES_WINDOW_MS,
    max_cues=15,
    raw_text=None,
    fmt=None,
    media_roots=None,
    readonly_roots=None,
):
    """Return subtitle cues within `[position_ms - window_ms, position_ms + window_ms]`.

    When `raw_text` is omitted, reads and validates `sub_path` from disk (allowing read-only mounts).
    Returns a list of `{index, startMs, endMs, text}` dicts sorted chronologically.
    """
    pos = max(0, int(position_ms or 0))
    win = max(1_000, min(MAX_CUES_WINDOW_MS, int(window_ms or DEFAULT_CUES_WINDOW_MS)))
    limit = max(1, min(50, int(max_cues or 15)))

    if raw_text is None:
        real_sub = validate_media_path(
            sub_path,
            media_roots=media_roots,
            readonly_roots=readonly_roots,
            require_writable=False,
            allow_readonly_read=True,
        )
        ext = os.path.splitext(real_sub)[1].lower()
        if ext not in SHIFT_SUPPORTED_EXTS:
            raise SubsyncError(422, f"Cue listing supports .srt and .vtt files (got {ext or 'unknown'})")
        with open(real_sub, "rb") as f:
            raw_text = decode_subtitle_bytes(f.read(16 * 1024 * 1024))
        resolved_fmt = detect_subtitle_format(real_sub, explicit_fmt=fmt)
    else:
        resolved_fmt = detect_subtitle_format(raw_text, explicit_fmt=fmt)

    all_cues = parse_subtitle_cues(raw_text, fmt=resolved_fmt)
    lo = max(0, pos - win)
    hi = pos + win
    nearby = [
        c for c in all_cues
        if c["endMs"] >= lo and c["startMs"] <= hi
    ]
    if len(nearby) > limit:
        # Keep the `limit` cues closest to `position_ms`, then restore chronological order
        nearby.sort(key=lambda c: abs(c["startMs"] - pos))
        nearby = nearby[:limit]
        nearby.sort(key=lambda c: (c["startMs"], c["index"]))
    return nearby


def parse_ffsubsync_output(output_text):
    """Extract offset seconds/ms, framerate scale factor, and alignment score from ffsubsync output."""
    text = str(output_text or "")
    offset_sec = None
    framerate_scale = None
    score = None

    m_off = _OFFSET_RE.search(text)
    if m_off:
        try:
            offset_sec = float(m_off.group(1))
        except ValueError:
            pass

    m_fr = _FRAMERATE_RE.search(text)
    if m_fr:
        try:
            framerate_scale = float(m_fr.group(1))
        except ValueError:
            pass

    m_sc = _SCORE_RE.search(text)
    if m_sc:
        try:
            score = float(m_sc.group(1))
        except ValueError:
            pass

    offset_ms = int(round(offset_sec * 1000.0)) if offset_sec is not None else 0
    return {
        "offsetSeconds": round(offset_sec, 3) if offset_sec is not None else 0.0,
        "offsetMs": offset_ms,
        "framerateScale": round(framerate_scale, 4) if framerate_scale is not None else None,
        "score": round(score, 3) if score is not None else None,
    }


def auto_sync_subtitle(
    video_path,
    sub_path,
    trigger_refresh=None,
    ffsubsync_bin=None,
    timeout=DEFAULT_FFSUBSYNC_TIMEOUT_SEC,
    media_roots=None,
    readonly_roots=None,
    state_file=None,
):
    """Run `ffsubsync` under `nice -n 19` to sync `sub_path` to `video_path` audio.

    - Validates both paths are inside Jellyfin media roots and `sub_path` is not on read-only gdrive-media.
    - Creates a one-time `<sub_path>.orig` backup right before replacing, only after ffsubsync succeeds.
    - Writes to a temporary file in the same directory and atomically replaces `sub_path`.
    - Updates `auto-subsync/state.json` atomically so the background timer won't clobber this file.
    - Parses offset/framerate from `ffsubsync` output and triggers Jellyfin refresh if provided.
    """
    real_video = validate_media_path(
        video_path,
        media_roots=media_roots,
        readonly_roots=readonly_roots,
        require_writable=False,
        allow_readonly_read=False,
    )
    real_sub = validate_media_path(
        sub_path,
        media_roots=media_roots,
        readonly_roots=readonly_roots,
        require_writable=True,
    )
    ext = os.path.splitext(real_sub)[1].lower()
    if ext not in EXTERNAL_SYNC_EXTS:
        raise SubsyncError(422, f"Unsupported subtitle format for auto-sync: {ext or 'unknown'}")

    ffs_bin = ffsubsync_bin or os.environ.get("PCAPI_FFSUBSYNC_BIN", DEFAULT_FFSUBSYNC_BIN)
    if not ffs_bin or not os.access(ffs_bin, os.X_OK):
        raise SubsyncError(500, f"ffsubsync binary not found or not executable: {ffs_bin}")

    parent = os.path.dirname(real_sub) or "."
    with path_lock(real_sub):
        fd, tmp_out = tempfile.mkstemp(prefix=".subsync-out-", suffix=ext, dir=parent)
        os.close(fd)
        try:
            cmd = [
                "nice",
                "-n",
                "19",
                ffs_bin,
                real_video,
                "-i",
                real_sub,
                "-o",
                tmp_out,
                "--output-encoding",
                "utf-8",
            ]
            env = dict(os.environ)
            cur_path = env.get("PATH", "")
            if "/usr/bin" not in cur_path.split(os.pathsep):
                env["PATH"] = f"/usr/bin:/usr/local/bin{os.pathsep}{cur_path}" if cur_path else "/usr/bin:/usr/local/bin"

            try:
                proc = subprocess.run(
                    cmd,
                    capture_output=True,
                    text=True,
                    timeout=timeout,
                    env=env,
                    check=False,
                )
            except subprocess.TimeoutExpired:
                raise SubsyncError(504, f"ffsubsync timed out after {timeout}s")
            except OSError as e:
                raise SubsyncError(500, f"Failed to run ffsubsync: {e}")

            combined_output = ((proc.stdout or "") + "\n" + (proc.stderr or "")).strip()
            if proc.returncode != 0:
                tail = combined_output[-300:] if combined_output else f"exit code {proc.returncode}"
                raise SubsyncError(502, f"ffsubsync failed: {tail}")

            if not os.path.isfile(tmp_out) or os.path.getsize(tmp_out) == 0:
                raise SubsyncError(502, "ffsubsync produced an empty subtitle output")

            # Create one-time backup only after output succeeded and validated non-empty
            ensure_backup(real_sub)
            os.chmod(tmp_out, 0o644)
            os.replace(tmp_out, real_sub)
        except Exception:
            try:
                if os.path.exists(tmp_out):
                    os.unlink(tmp_out)
            except OSError:
                pass
            raise

        parsed = parse_ffsubsync_output(combined_output)
        record_auto_subsync_state(
            real_sub,
            status="synced",
            state_file=state_file,
            extra={
                "offsetMs": parsed["offsetMs"],
                "framerateScale": parsed["framerateScale"],
            },
        )

    if callable(trigger_refresh):
        try:
            trigger_refresh()
        except Exception:
            pass

    return {
        "ok": True,
        "videoPath": real_video,
        "subPath": real_sub,
        "offsetSeconds": parsed["offsetSeconds"],
        "offsetMs": parsed["offsetMs"],
        "framerateScale": parsed["framerateScale"],
        "score": parsed["score"],
        "hasBackup": has_backup(real_sub),
    }


def shift_subtitle(
    sub_path,
    offset_ms,
    trigger_refresh=None,
    media_roots=None,
    readonly_roots=None,
    state_file=None,
):
    """Permanently shift an external `.srt` or `.vtt` file by exact `offset_ms`.

    Creates `<sub_path>.orig` only after shift validates non-empty, clamps negative timestamps
    to 00:00:00,000, writes atomically, updates auto-subsync state, and triggers refresh.
    """
    ms = parse_offset_ms(offset_ms)
    real_sub = validate_media_path(
        sub_path,
        media_roots=media_roots,
        readonly_roots=readonly_roots,
        require_writable=True,
    )
    ext = os.path.splitext(real_sub)[1].lower()
    if ext not in SHIFT_SUPPORTED_EXTS:
        raise SubsyncError(422, f"Direct shifting supports .srt and .vtt files (got {ext or 'unknown'})")

    with path_lock(real_sub):
        with open(real_sub, "rb") as f:
            raw_text = decode_subtitle_bytes(f.read(16 * 1024 * 1024))
        fmt = detect_subtitle_format(real_sub)
        shifted_text, cue_count = shift_subtitle_text(raw_text, ms, fmt=fmt)
        if cue_count == 0 or not shifted_text.strip():
            raise SubsyncError(422, "Shifting by this offset left no valid subtitle cues")
        ensure_backup(real_sub)
        _atomic_write_text(real_sub, shifted_text)
        record_auto_subsync_state(
            real_sub,
            status="manual_shift",
            state_file=state_file,
            extra={"offsetMs": ms},
        )

    if callable(trigger_refresh):
        try:
            trigger_refresh()
        except Exception:
            pass

    return {
        "ok": True,
        "subPath": real_sub,
        "offsetMs": ms,
        "cuesShifted": cue_count,
        "hasBackup": has_backup(real_sub),
    }


def restore_subtitle(
    sub_path,
    trigger_refresh=None,
    media_roots=None,
    readonly_roots=None,
    state_file=None,
):
    """Restore `<sub_path>.orig` back over `sub_path` atomically and remove the `.orig` backup."""
    real_sub = validate_media_path(
        sub_path,
        media_roots=media_roots,
        readonly_roots=readonly_roots,
        require_writable=True,
    )
    orig = backup_path_for(real_sub)

    parent = os.path.dirname(real_sub) or "."
    with path_lock(real_sub):
        if not os.path.isfile(orig):
            raise SubsyncError(404, "No original backup (.orig) exists for this subtitle")
        fd, tmp = tempfile.mkstemp(prefix=".subsync-restore-", suffix=".tmp", dir=parent)
        try:
            with open(orig, "rb") as src, os.fdopen(fd, "wb") as dst:
                shutil.copyfileobj(src, dst)
                dst.flush()
                os.fsync(dst.fileno())
            os.chmod(tmp, 0o644)
            os.replace(tmp, real_sub)
        except Exception:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise
        try:
            os.unlink(orig)
        except OSError:
            pass
        record_auto_subsync_state(real_sub, status="restored", state_file=state_file)

    if callable(trigger_refresh):
        try:
            trigger_refresh()
        except Exception:
            pass

    return {
        "ok": True,
        "subPath": real_sub,
        "restored": True,
        "hasBackup": False,
    }


def _safe_int(val):
    if val is None or isinstance(val, bool):
        return None
    try:
        return int(val)
    except (TypeError, ValueError):
        return None


def resolve_jellyfin_subtitle(
    jf_get,
    uid,
    item_id,
    subtitle_index,
    media_source_id=None,
    media_roots=None,
    readonly_roots=None,
):
    """Query Jellyfin `/Users/{uid}/Items/{item_id}` and resolve video + subtitle stream paths.

    Returns dict with `item`, `mediaSourceId`, `videoPath`, `subPath`, `isExternal`,
    `canWrite`, `hasBackup`, `codec`, `language`, `displayTitle`, `subtitleIndex`.
    """
    sub_idx = _safe_int(subtitle_index)
    if sub_idx is None or sub_idx < 0:
        raise SubsyncError(400, "Valid non-negative subtitleIndex is required")

    qs = urllib.parse.urlencode({"Fields": "Path,MediaSources,MediaStreams,SeriesId,ParentBackdropItemId,ImageTags,ProviderIds"})
    try:
        item = jf_get(f"/Users/{uid}/Items/{item_id}?{qs}", timeout=8)
    except Exception as e:
        raise SubsyncError(502, f"Jellyfin item lookup failed: {e}")

    if not isinstance(item, dict) or not item.get("Id"):
        raise SubsyncError(404, "Jellyfin item not found")

    ms = select_media_source(item, media_source_id=media_source_id)
    ms_id = str(ms.get("Id") or item_id).strip() or item_id
    video_path = str(ms.get("Path") or item.get("Path") or "").strip()
    raw_streams = get_media_streams(item, media_source_id=media_source_id)

    stream = next(
        (
            st for st in raw_streams
            if isinstance(st, dict)
            and str(st.get("Type") or "") == "Subtitle"
            and _safe_int(st.get("Index")) == sub_idx
        ),
        None,
    )
    if stream is None:
        raise SubsyncError(404, f"Subtitle stream {sub_idx} not found on item")

    is_external = bool(stream.get("IsExternal"))
    sub_path = str(stream.get("Path") or "").strip()
    can_auto_sync = False
    can_shift_file = False
    if is_external and sub_path:
        try:
            validate_media_path(
                sub_path,
                media_roots=media_roots,
                readonly_roots=readonly_roots,
                require_writable=True,
            )
            ext = os.path.splitext(sub_path)[1].lower()
            can_auto_sync = ext in EXTERNAL_SYNC_EXTS
            can_shift_file = ext in SHIFT_SUPPORTED_EXTS
        except SubsyncError:
            can_auto_sync = False
            can_shift_file = False

    return {
        "item": item,
        "itemId": item_id,
        "mediaSourceId": ms_id,
        "videoPath": video_path,
        "subPath": sub_path,
        "isExternal": is_external,
        "canWrite": can_shift_file,
        "canAutoSync": can_auto_sync,
        "canShiftFile": can_shift_file,
        "hasBackup": has_backup(sub_path) if (is_external and sub_path) else False,
        "codec": str(stream.get("Codec") or "").strip().lower(),
        "language": str(stream.get("Language") or "").strip(),
        "displayTitle": str(stream.get("DisplayTitle") or stream.get("Title") or "").strip(),
        "subtitleIndex": sub_idx,
        "stream": stream,
    }
