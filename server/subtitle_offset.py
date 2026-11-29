"""Server-side SRT subtitle time-shifting and per-item offset persistence for TV remote."""

import json
import os
import re
import tempfile
import threading
import time

OFFSET_MIN_SEC = -60.0
OFFSET_MAX_SEC = 60.0
OFFSET_SUFFIX = ".offset.srt"

_SRT_TIMING_RE = re.compile(
    r"^(\d{1,3}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,3}):(\d{2}):(\d{2})[,.](\d{1,3})(.*)$"
)
_LANG_RE = re.compile(r"^[a-z]{2,3}$")


def clamp_offset_seconds(raw):
    """Parse and clamp a subtitle offset in seconds to [-60.0, 60.0] rounded to 0.1 s."""
    if raw is None or isinstance(raw, bool):
        return None
    try:
        val = float(raw)
    except (TypeError, ValueError):
        return None
    if val != val or val in (float("inf"), float("-inf")):
        return None
    clamped = max(OFFSET_MIN_SEC, min(OFFSET_MAX_SEC, val))
    rounded = round(clamped, 1)
    return 0.0 if abs(rounded) < 0.05 else rounded


def _to_ms(h, m, s, ms_str):
    # Normalize 1-3 digit millisecond string (e.g. "5" -> 500, "05" -> 50, "005" -> 5)
    ms = int(ms_str.ljust(3, "0")[:3])
    return ((int(h) * 3600) + (int(m) * 60) + int(s)) * 1000 + ms


def _format_srt_ms(total_ms):
    safe = max(0, int(total_ms))
    hours = safe // 3_600_000
    rem = safe % 3_600_000
    minutes = rem // 60_000
    rem %= 60_000
    seconds = rem // 1000
    millis = rem % 1000
    return f"{hours:02d}:{minutes:02d}:{seconds:02d},{millis:03d}"


def shift_srt_content(srt_text, offset_seconds):
    """Shift every SRT cue by offset_seconds without touching invalid/non-cue text.

    - Positive offset delays subtitles (appear later).
    - Negative offset advances subtitles (appear earlier).
    - Cues ending at or before 0 ms are dropped; cues starting before 0 ms are clamped to 0 ms.
    - Surviving cues are cleanly renumbered sequentially starting from 1.
    """
    if not isinstance(srt_text, str):
        return ""
    offset_ms = int(round(float(offset_seconds) * 1000.0))
    normalized = srt_text.lstrip("\ufeff").replace("\r\n", "\n").replace("\r", "\n")
    blocks = re.split(r"\n{2,}", normalized.strip())

    out_blocks = []
    cue_num = 1
    for block in blocks:
        lines = [ln for ln in block.split("\n")]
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
            # Skip WebVTT header if input came from a VTT-like source
            first_up = lines[0].strip().upper()
            if first_up.startswith("WEBVTT") or first_up.startswith("NOTE"):
                continue
            continue

        start_ms = _to_ms(match.group(1), match.group(2), match.group(3), match.group(4)) + offset_ms
        end_ms = _to_ms(match.group(5), match.group(6), match.group(7), match.group(8)) + offset_ms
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

        timing_line = f"{_format_srt_ms(start_ms)} --> {_format_srt_ms(end_ms)}{tail}"
        out_blocks.append("\n".join([str(cue_num), timing_line, *payload_lines]))
        cue_num += 1

    if not out_blocks:
        return ""
    return "\n\n".join(out_blocks) + "\n"


def sanitize_language_code(language):
    raw = str(language or "").strip().lower()
    if "-" in raw:
        raw = raw.split("-", 1)[0]
    if "_" in raw:
        raw = raw.split("_", 1)[0]
    return raw if _LANG_RE.match(raw) else "und"


def build_offset_subtitle_path(media_path, language=None):
    """Build `<media_stem>.<lang>.offset.srt` next to the media file."""
    if not isinstance(media_path, str) or not media_path.strip():
        return None
    media_dir = os.path.dirname(media_path)
    base = os.path.basename(media_path)
    stem, _ = os.path.splitext(base)
    if not stem:
        return None
    lang = sanitize_language_code(language)
    return os.path.join(media_dir, f"{stem}.{lang}{OFFSET_SUFFIX}")


def is_offset_subtitle_path(path):
    """Safety guard: only files ending in `.offset.srt` may ever be overwritten or removed."""
    return isinstance(path, str) and path.strip().lower().endswith(OFFSET_SUFFIX)


def decode_subtitle_bytes(raw_bytes):
    """Decode subtitle bytes trying UTF-8-SIG, UTF-8, CP1252, and Latin-1."""
    if not raw_bytes:
        return ""
    for enc in ("utf-8-sig", "utf-8", "cp1252", "latin-1"):
        try:
            return raw_bytes.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw_bytes.decode("utf-8", errors="replace")


def write_offset_subtitle_file(target_path, content):
    """Atomically write a shifted `.offset.srt` file with world-readable 0o644 permissions."""
    if not is_offset_subtitle_path(target_path):
        raise ValueError("Refusing to write non-offset subtitle path")
    parent = os.path.dirname(target_path) or "."
    fd, tmp_path = tempfile.mkstemp(prefix=".pc-sub-offset-", suffix=".tmp", dir=parent)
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


def remove_offset_subtitle_file(target_path):
    """Safely remove a generated `.offset.srt` file (never touches original subtitle files)."""
    if not is_offset_subtitle_path(target_path):
        return False
    try:
        os.unlink(target_path)
        return True
    except FileNotFoundError:
        return False


def merge_subtitle_tracks(session_tracks, item_tracks):
    """Merge subtitle tracks from Jellyfin /Items (authoritative) with session snapshot tracks.

    When `/Items` returns refreshed MediaStreams, use them so newly downloaded or generated
    external subtitles appear immediately (and deleted `.offset.srt` files disappear immediately)
    even while Jellyfin's `/Sessions` `NowPlayingItem.MediaStreams` stays stale mid-playback.
    Falls back to `session_tracks` when `item_tracks` is unavailable/empty.
    """
    if item_tracks:
        by_index = {}
        for tr in item_tracks:
            if isinstance(tr, dict) and tr.get("index") is not None:
                by_index[tr["index"]] = dict(tr)
        return sorted(by_index.values(), key=lambda t: t["index"])
    return [dict(tr) for tr in (session_tracks or []) if isinstance(tr, dict)]


class SubtitleOffsetStore:
    """Thread-safe persistent per-item subtitle offset registry (`DATA_DIR/subtitle-offsets.json`)."""

    def __init__(self, data_dir):
        self.data_dir = data_dir
        self.path = os.path.join(data_dir, "subtitle-offsets.json")
        self._lock = threading.Lock()
        self._data = self._load()

    def _load(self):
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                raw = json.load(f)
            return raw if isinstance(raw, dict) else {}
        except (OSError, ValueError):
            return {}

    def _save_locked(self):
        os.makedirs(self.data_dir, exist_ok=True)
        fd, tmp = tempfile.mkstemp(prefix=".subtitle-offsets-", suffix=".tmp", dir=self.data_dir)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(self._data, f, indent=2, sort_keys=True)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, self.path)
        except Exception:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise

    def get(self, item_id):
        if not item_id:
            return None
        with self._lock:
            entry = self._data.get(item_id)
            return dict(entry) if isinstance(entry, dict) else None

    def get_offset(self, item_id):
        entry = self.get(item_id)
        if not entry:
            return 0.0
        val = clamp_offset_seconds(entry.get("offsetSeconds"))
        return val if val is not None else 0.0

    def set(self, item_id, entry):
        if not item_id or not isinstance(entry, dict):
            return
        stored = dict(entry)
        stored["updatedAt"] = int(time.time())
        with self._lock:
            self._data[item_id] = stored
            self._save_locked()

    def delete(self, item_id):
        if not item_id:
            return None
        with self._lock:
            removed = self._data.pop(item_id, None)
            if removed is not None:
                self._save_locked()
            return dict(removed) if isinstance(removed, dict) else None
