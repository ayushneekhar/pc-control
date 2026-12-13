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
_BLOCK_SPLIT_RE = re.compile(r"\n[ \t]*\n+")
_VTT_NON_CUE_RE = re.compile(r"^(?:WEBVTT|NOTE|STYLE|REGION)(?:\s|$)", re.IGNORECASE)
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
    blocks = _BLOCK_SPLIT_RE.split(normalized.strip())

    out_blocks = []
    cue_num = 1
    for block in blocks:
        lines = [ln for ln in block.split("\n")]
        if not lines:
            continue
        if _VTT_NON_CUE_RE.match(lines[0].strip()):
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
    """Thread-safe persistent per-(item, sourceStreamIndex) subtitle offset registry (`DATA_DIR/subtitle-offsets.json`)."""

    def __init__(self, data_dir):
        self.data_dir = data_dir
        self.path = os.path.join(data_dir, "subtitle-offsets.json")
        self._lock = threading.Lock()
        self._data = self._load()

    @staticmethod
    def _norm_idx(val):
        if val is None or isinstance(val, bool):
            return None
        try:
            return int(val)
        except (TypeError, ValueError):
            return None

    @classmethod
    def _normalize_item_bucket(cls, raw_entry):
        if not isinstance(raw_entry, dict):
            return None
        if isinstance(raw_entry.get("bySource"), dict):
            by_src = {
                str(k): dict(v)
                for k, v in raw_entry["bySource"].items()
                if isinstance(v, dict)
            }
            if not by_src:
                return None
            latest = raw_entry.get("latestSourceKey")
            if latest not in by_src:
                latest = next(iter(by_src.keys()))
            return {"bySource": by_src, "latestSourceKey": str(latest)}
        # Legacy flat entry -> migrate to per-source bucket
        src_idx = cls._norm_idx(raw_entry.get("sourceIndex"))
        key = str(src_idx) if src_idx is not None else "default"
        return {"bySource": {key: dict(raw_entry)}, "latestSourceKey": key}

    def _load(self):
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                raw = json.load(f)
            if not isinstance(raw, dict):
                return {}
            out = {}
            for item_id, entry in raw.items():
                bucket = self._normalize_item_bucket(entry)
                if bucket is not None:
                    out[item_id] = bucket
            return out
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

    def get(self, item_id, stream_index=None):
        """Return stored offset entry for `(item_id, stream_index)` (or latest entry if `stream_index is None`)."""
        if not item_id:
            return None
        idx = self._norm_idx(stream_index)
        with self._lock:
            bucket = self._data.get(item_id)
            if not isinstance(bucket, dict):
                return None
            by_src = bucket.get("bySource")
            if not isinstance(by_src, dict) or not by_src:
                return None
            if idx is not None:
                # Match either the source stream index OR its generated shifted stream index
                direct = by_src.get(str(idx))
                if isinstance(direct, dict):
                    return dict(direct)
                for entry in by_src.values():
                    if not isinstance(entry, dict):
                        continue
                    if self._norm_idx(entry.get("shiftedIndex")) == idx:
                        return dict(entry)
                    if self._norm_idx(entry.get("sourceIndex")) == idx:
                        return dict(entry)
                return None
            latest_key = bucket.get("latestSourceKey")
            entry = by_src.get(latest_key) if latest_key in by_src else next(iter(by_src.values()), None)
            return dict(entry) if isinstance(entry, dict) else None

    def get_all(self, item_id):
        """Return all stored offset entries for `item_id`."""
        if not item_id:
            return []
        with self._lock:
            bucket = self._data.get(item_id)
            if not isinstance(bucket, dict):
                return []
            by_src = bucket.get("bySource")
            if not isinstance(by_src, dict):
                return []
            return [dict(v) for v in by_src.values() if isinstance(v, dict)]

    def get_offset(self, item_id, stream_index=None):
        """Return offsetSeconds for `(item_id, stream_index)` (0.0 when unmatched or disabled)."""
        if stream_index is not None:
            idx = self._norm_idx(stream_index)
            if idx is None or idx < 0:
                return 0.0
        entry = self.get(item_id, stream_index=stream_index)
        if not entry:
            return 0.0
        val = clamp_offset_seconds(entry.get("offsetSeconds"))
        return val if val is not None else 0.0

    def set(self, item_id, entry):
        if not item_id or not isinstance(entry, dict):
            return
        stored = dict(entry)
        stored["updatedAt"] = int(time.time())
        src_idx = self._norm_idx(stored.get("sourceIndex"))
        src_key = str(src_idx) if src_idx is not None else "default"
        with self._lock:
            bucket = self._data.get(item_id)
            if not isinstance(bucket, dict) or not isinstance(bucket.get("bySource"), dict):
                bucket = {"bySource": {}, "latestSourceKey": src_key}
            bucket["bySource"][src_key] = stored
            bucket["latestSourceKey"] = src_key
            self._data[item_id] = bucket
            self._save_locked()

    def delete(self, item_id, stream_index=None):
        if not item_id:
            return None
        idx = self._norm_idx(stream_index)
        with self._lock:
            bucket = self._data.get(item_id)
            if not isinstance(bucket, dict):
                return None
            if idx is None:
                removed = self._data.pop(item_id, None)
                if removed is not None:
                    self._save_locked()
                by_src = removed.get("bySource") if isinstance(removed, dict) else None
                if isinstance(by_src, dict) and by_src:
                    latest_key = removed.get("latestSourceKey")
                    entry = by_src.get(latest_key) or next(iter(by_src.values()))
                    return dict(entry) if isinstance(entry, dict) else None
                return None
            by_src = bucket.get("bySource")
            if not isinstance(by_src, dict):
                return None
            removed_entry = None
            remove_keys = []
            for k, v in by_src.items():
                if not isinstance(v, dict):
                    continue
                if k == str(idx) or self._norm_idx(v.get("sourceIndex")) == idx or self._norm_idx(v.get("shiftedIndex")) == idx:
                    remove_keys.append(k)
                    removed_entry = dict(v)
            for k in remove_keys:
                by_src.pop(k, None)
            if remove_keys:
                if not by_src:
                    self._data.pop(item_id, None)
                elif bucket.get("latestSourceKey") not in by_src:
                    bucket["latestSourceKey"] = next(iter(by_src.keys()))
                self._save_locked()
            return removed_entry
