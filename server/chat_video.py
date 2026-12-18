"""Video helpers for PC Control Chat attachments.

- `probe_video`: duration / display dimensions via `ffprobe` (rotation-aware).
- `make_poster`: small JPEG poster frame via `ffmpeg` (~0.5 s in, falls back to the first frame).
- `parse_byte_range`: single-range `Range: bytes=...` parsing for 206 Partial Content serving.
- `copy_file_capped`: chunked file copy with a hard byte cap (no whole-file buffering).

Everything here degrades to "no metadata" when ffmpeg/ffprobe are missing or fail, so a video
always still attaches as a playable file.
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
from typing import Any

VIDEO_MIME_BY_EXT = {
    ".mp4": "video/mp4",
    ".m4v": "video/mp4",
    ".mov": "video/quicktime",
    ".webm": "video/webm",
    ".mkv": "video/x-matroska",
}
VIDEO_EXTS = frozenset(VIDEO_MIME_BY_EXT)
MAX_VIDEO_ATTACHMENT_BYTES = 150 * 1024 * 1024
PROBE_TIMEOUT_S = 15.0
POSTER_TIMEOUT_S = 20.0
POSTER_MAX_WIDTH = 720
POSTER_MAX_BYTES = 2 * 1024 * 1024
COPY_CHUNK = 1024 * 1024


def is_video_name(name: str) -> bool:
    return os.path.splitext(str(name or ""))[1].lower() in VIDEO_EXTS


def _which(tool: str) -> str | None:
    return shutil.which(tool) or (f"/usr/bin/{tool}" if os.path.isfile(f"/usr/bin/{tool}") else None)


def _to_float(v: Any) -> float | None:
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    return f if f == f and f >= 0 else None  # drop NaN / negatives


def _rotation_of(stream: dict[str, Any]) -> int:
    rot: Any = None
    tags = stream.get("tags")
    if isinstance(tags, dict):
        rot = tags.get("rotate")
    for sd in stream.get("side_data_list") or []:
        if isinstance(sd, dict) and sd.get("rotation") is not None:
            rot = sd.get("rotation")
    try:
        return int(float(rot)) % 360 if rot is not None else 0
    except (TypeError, ValueError):
        return 0


def probe_video(path: str, *, timeout: float = PROBE_TIMEOUT_S) -> dict[str, int]:
    """Return `{"duration_ms", "width", "height"}` (display orientation), any subset, or `{}`."""
    ffprobe = _which("ffprobe")
    if not ffprobe:
        return {}
    cmd = [
        ffprobe, "-v", "error",
        "-select_streams", "v:0",
        "-show_entries", "stream=width,height,duration:stream_tags=rotate:stream_side_data=rotation:format=duration",
        "-of", "json",
        path,
    ]
    try:
        res = subprocess.run(cmd, capture_output=True, timeout=timeout, check=False)
    except (OSError, subprocess.SubprocessError):
        return {}
    if res.returncode != 0 or not res.stdout:
        return {}
    try:
        data = json.loads(res.stdout.decode("utf-8", "replace"))
    except ValueError:
        return {}
    out: dict[str, int] = {}
    streams = data.get("streams") if isinstance(data, dict) else None
    stream = streams[0] if isinstance(streams, list) and streams and isinstance(streams[0], dict) else {}
    w, h = stream.get("width"), stream.get("height")
    if isinstance(w, int) and isinstance(h, int) and w > 0 and h > 0:
        if _rotation_of(stream) in (90, 270):
            w, h = h, w
        out["width"], out["height"] = w, h
    fmt = data.get("format") if isinstance(data, dict) else None
    dur = _to_float(fmt.get("duration")) if isinstance(fmt, dict) else None
    if dur is None:
        dur = _to_float(stream.get("duration"))
    if dur is not None and dur > 0:
        out["duration_ms"] = int(round(dur * 1000))
    return out


def make_poster(path: str, dest: str, *, duration_ms: int | None = None, timeout: float = POSTER_TIMEOUT_S) -> bool:
    """Write a JPEG poster for `path` to `dest`. Tries ~0.5 s in, then the first frame."""
    ffmpeg = _which("ffmpeg")
    if not ffmpeg:
        return False
    offsets = ["0.5", "0"]
    if duration_ms is not None and duration_ms <= 600:
        offsets = ["0"]
    tmp = dest + ".part.jpg"
    for ss in offsets:
        cmd = [
            ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
            "-ss", ss, "-i", path,
            "-frames:v", "1", "-an", "-sn",
            "-vf", f"scale='min({POSTER_MAX_WIDTH},iw)':-2",
            "-q:v", "4",
            tmp,
        ]
        try:
            res = subprocess.run(cmd, capture_output=True, timeout=timeout, check=False)
        except (OSError, subprocess.SubprocessError):
            res = None
        try:
            size = os.path.getsize(tmp)
        except OSError:
            size = 0
        if res is not None and res.returncode == 0 and 0 < size <= POSTER_MAX_BYTES:
            os.replace(tmp, dest)
            os.chmod(dest, 0o600)
            return True
        try:
            os.remove(tmp)
        except OSError:
            pass
    return False


def parse_byte_range(header: str | None, size: int) -> tuple[int, int] | None | str:
    """Parse a single `bytes=` range against `size`.

    Returns `(start, end)` inclusive, `None` to serve the full body (absent, malformed or
    multi-range headers), or `"unsatisfiable"` for a 416.
    """
    if not header:
        return None
    h = header.strip()
    if not h.lower().startswith("bytes="):
        return None
    spec = h[6:].strip()
    if not spec or "," in spec or "-" not in spec:
        return None
    first, _, last = spec.partition("-")
    first, last = first.strip(), last.strip()
    if size <= 0:
        return "unsatisfiable"
    try:
        if first == "":
            if not last.isdigit():
                return None
            n = int(last)
            if n <= 0:
                return "unsatisfiable"
            return max(0, size - n), size - 1
        if not first.isdigit() or (last and not last.isdigit()):
            return None
        start = int(first)
        end = int(last) if last else size - 1
    except ValueError:
        return None
    if start >= size:
        return "unsatisfiable"
    if end < start:
        return None
    return start, min(end, size - 1)


def copy_file_capped(src: str, dest: str, max_bytes: int) -> int:
    """Copy `src` to a new 0600 `dest` in chunks. Raises ValueError past `max_bytes`."""
    total = 0
    with open(src, "rb") as fin:
        fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            with os.fdopen(fd, "wb") as fout:
                while True:
                    chunk = fin.read(COPY_CHUNK)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > max_bytes:
                        raise ValueError("file exceeds size cap")
                    fout.write(chunk)
        except BaseException:
            try:
                os.remove(dest)
            except OSError:
                pass
            raise
    return total
