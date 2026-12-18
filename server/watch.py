"""Watch (Netflix-style media hub) backend endpoints for pc-api.

Aggregates live Jellyfin playback/library state, Seerr/TMDB discovery rails &
episode metadata, Radarr/Sonarr active download progress, and a persisted
My List / Watchlist store.

All upstream calls run concurrently with graceful per-section degradation so a
slow or offline upstream never breaks the Watch experience.
"""

import concurrent.futures
import contextvars
import ipaddress
import socket
import json
import mimetypes
import os
import random
import re
import secrets
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

try:
    import auth_users as _auth_users_mod
except ImportError:  # pragma: no cover
    _auth_users_mod = None

import http_pool as _http_pool
import subsync as _subsync_mod

_select_media_source = _subsync_mod.select_media_source
_get_media_streams = _subsync_mod.get_media_streams


def _submit_ctx(pool, fn, *args, **kwargs):
    """Submit fn to a ThreadPoolExecutor while preserving the caller's contextvars.Context."""
    ctx = contextvars.copy_context()
    return pool.submit(ctx.run, fn, *args, **kwargs)


TICKS_PER_SEC = 10_000_000
HOME_CACHE_TTL_SEC = 30.0
RAILS_CACHE_TTL_SEC = 1500.0  # 25 min fresh TTL for Seerr/TMDB discovery rails
RAILS_CACHE_STALE_SEC = 3600.0  # up to 60 min stale-while-revalidate window
LIBRARY_INDEX_TTL_SEC = 45.0
GENRES_CACHE_TTL_SEC = 3600.0
USER_ID_CACHE_TTL_SEC = 300.0
SEGMENTS_CACHE_TTL_SEC = 300.0
SEGMENTS_CACHE_MAX_ITEMS = 256

MEDIA_SEGMENT_TYPES_BY_LOWER = {
    "intro": "Intro",
    "outro": "Outro",
    "recap": "Recap",
    "preview": "Preview",
    "commercial": "Commercial",
}

JELLYFIN_ITEM_ID_RE = re.compile(r"^[0-9a-fA-F]{32}$")
JELLYFIN_MEDIA_SOURCE_ID_RE = re.compile(r"^[0-9a-zA-Z_-]{1,128}$")
API_KEY_PARAM_RE = re.compile(r"([?&])ApiKey=[^&\"'\s]+(&?)", re.IGNORECASE)
TMDB_IMG_BASE = "https://image.tmdb.org/t/p"
TMDB_ORIG_RE = re.compile(r"^https?://image\.tmdb\.org/t/p/original(/.*)$")

PLAYER_DEVICE_ID = "pc-control-watch"
PLAYER_CLIENT_NAME = "PC Control"
PLAYER_CLIENT_VERSION = "2.8.0"
SYNCPLAY_OBSERVER_DEVICE_ID = "pc-control-syncplay-observer"
SYNCPLAY_DEVICE_ID_RE = re.compile(r"^[0-9a-zA-Z._:-]{3,96}$")
MAX_HERO_ITEMS = 6
USERDATA_PROGRESS_THROTTLE_SEC = 2.0

TEXT_SUBTITLE_CODECS = frozenset({
    "subrip", "srt", "vtt", "webvtt", "ass", "ssa",
    "mov_text", "tx3g", "text", "ttml", "smi", "sami",
})
DIRECT_PLAY_CONTAINERS = frozenset({"mp4", "m4v", "mkv", "webm", "mov"})
DIRECT_PLAY_VIDEO_CODECS = frozenset({"h264", "avc", "hevc", "h265", "vp8", "vp9", "av1"})
DIRECT_PLAY_AUDIO_CODECS = frozenset({
    "aac", "mp3", "opus", "flac", "vorbis", "ac3", "eac3", "pcm", "alac",
    "truehd", "dts", "dca", "dtshd", "mlp",
})

QUALITY_PRESETS = (
    {"id": "original", "label": "Original (Direct)", "maxBitrate": 0, "maxWidth": None, "audioBitrate": 0},
    {"id": "1080p", "label": "1080p (8 Mbps)", "maxBitrate": 8_000_000, "maxWidth": 1920, "audioBitrate": 256_000},
    {"id": "720p", "label": "720p (4 Mbps)", "maxBitrate": 4_000_000, "maxWidth": 1280, "audioBitrate": 192_000},
    {"id": "480p", "label": "480p (1.5 Mbps)", "maxBitrate": 1_500_000, "maxWidth": 854, "audioBitrate": 128_000},
)

CONTAINER_MIME_TYPES = {
    "mp4": "video/mp4",
    "m4v": "video/mp4",
    "mkv": "video/x-matroska",
    "webm": "video/webm",
    "mov": "video/quicktime",
    "avi": "video/x-msvideo",
    "ts": "video/mp2t",
    "m2ts": "video/mp2t",
}

# Curated Netflix-style discovery rails powered by Seerr's local TMDB proxy
HOME_RAIL_SPECS = (
    {
        "id": "trending",
        "title": "Trending now",
        "path": "/discover/trending?page=1",
        "category": "all",
        "mediaType": None,
        "forcedType": None,
    },
    {
        "id": "popular_movies",
        "title": "Popular movies",
        "path": "/discover/movies?page=1",
        "category": "movies",
        "mediaType": "movie",
        "forcedType": "movie",
    },
    {
        "id": "popular_tv",
        "title": "Popular TV shows",
        "path": "/discover/tv?page=1",
        "category": "tv",
        "mediaType": "tv",
        "forcedType": "tv",
    },
    {
        "id": "upcoming_movies",
        "title": "Coming soon",
        "path": "/discover/movies/upcoming?page=1",
        "category": "movies",
        "mediaType": "movie",
        "forcedType": "movie",
    },
    {
        "id": "genre_scifi",
        "title": "Sci-Fi & Thriller",
        "path": "/discover/movies/genre/878?page=1",
        "category": "genre",
        "mediaType": "movie",
        "genreId": 878,
        "forcedType": "movie",
    },
    {
        "id": "genre_comedy",
        "title": "Comedy",
        "path": "/discover/movies/genre/35?page=1",
        "category": "genre",
        "mediaType": "movie",
        "genreId": 35,
        "forcedType": "movie",
    },
    {
        "id": "genre_anime",
        "title": "Anime",
        "path": "/discover/tv?sortBy=popularity.desc&genre=16&language=ja&page=1",
        "category": "genre",
        "mediaType": "tv",
        "genreId": 16,
        "forcedType": "tv",
    },
    {
        "id": "network_netflix",
        "title": "On Netflix",
        "path": "/discover/tv/network/213?page=1",
        "category": "network",
        "mediaType": "tv",
        "networkId": 213,
        "forcedType": "tv",
    },
    {
        "id": "network_hbo",
        "title": "On HBO",
        "path": "/discover/tv/network/49?page=1",
        "category": "network",
        "mediaType": "tv",
        "networkId": 49,
        "forcedType": "tv",
    },
    {
        "id": "network_apple",
        "title": "On Apple TV+",
        "path": "/discover/tv/network/2552?page=1",
        "category": "network",
        "mediaType": "tv",
        "networkId": 2552,
        "forcedType": "tv",
    },
)


def _clip(text, limit=240):
    s = str(text or "").strip()
    if len(s) <= limit:
        return s
    return s[: max(0, limit - 1)].rstrip() + "…"


def _safe_int(val):
    if val is None or isinstance(val, bool):
        return None
    try:
        return int(val)
    except (TypeError, ValueError):
        return None


def _safe_float(val):
    if val is None or isinstance(val, bool):
        return None
    try:
        return float(val)
    except (TypeError, ValueError):
        return None


def _year(date_str):
    m = re.match(r"^(\d{4})", str(date_str or ""))
    return int(m.group(1)) if m else None


def _vote_avg(val):
    f = _safe_float(val)
    if f is None or f <= 0:
        return None
    return round(f, 1)


def _tmdb_img(path, size="w300"):
    if not path or not isinstance(path, str):
        return None
    if path.startswith("http://") or path.startswith("https://"):
        m = TMDB_ORIG_RE.match(path)
        if m:
            return f"{TMDB_IMG_BASE}/{size}{m.group(1)}"
        return path
    return f"{TMDB_IMG_BASE}/{size}{path}"


def _jf_img_url(item_id, image_type="Primary", series_id=None, max_width=None, image_index=None):
    if not isinstance(item_id, str) or not JELLYFIN_ITEM_ID_RE.match(item_id):
        return None
    params = {"type": image_type}
    if isinstance(series_id, str) and JELLYFIN_ITEM_ID_RE.match(series_id) and series_id != item_id:
        params["seriesId"] = series_id
    if isinstance(image_index, int) and not isinstance(image_index, bool) and image_index >= 0:
        params["imageIndex"] = str(image_index)
    if isinstance(max_width, int) and max_width > 0:
        params["maxWidth"] = str(max_width)
    return f"/pc/api/jellyfin/image/{item_id}?{urllib.parse.urlencode(params)}"


def _logo_url_from_item(item, jf_id):
    if not isinstance(item, dict) or not jf_id:
        return None
    img_tags = item.get("ImageTags")
    if isinstance(img_tags, dict) and img_tags.get("Logo"):
        return _jf_img_url(jf_id, "Logo", max_width=600)
    return None


def _format_media_size(size_bytes):
    sz = _safe_int(size_bytes)
    if not sz or sz <= 0:
        return None
    gb = 1024.0 ** 3
    mb = 1024.0 ** 2
    if sz >= gb:
        return f"{sz / gb:.1f} GB"
    if sz >= mb:
        return f"{int(round(sz / mb))} MB"
    return f"{max(1, sz // 1024)} KB"


def _normalize_resolution(width, height):
    w = _safe_int(width) or 0
    h = _safe_int(height) or 0
    if w >= 3800 or h >= 2100:
        return "4K"
    if w >= 2500 or h >= 1400:
        return "1440p"
    if w >= 1800 or h >= 1000:
        return "1080p"
    if w >= 1200 or h >= 700:
        return "720p"
    if w >= 800 or h >= 480:
        return "480p"
    if h > 0:
        return f"{h}p"
    return None


def _normalize_video_codec(codec):
    c = str(codec or "").strip().lower()
    if not c:
        return None
    return {
        "hevc": "HEVC",
        "h265": "HEVC",
        "h264": "H.264",
        "avc": "H.264",
        "av1": "AV1",
        "vp9": "VP9",
        "vp8": "VP8",
        "mpeg4": "MPEG-4",
        "mpeg2video": "MPEG-2",
        "vc1": "VC-1",
    }.get(c, c.upper())


def _normalize_hdr(stream):
    if not isinstance(stream, dict):
        return None
    vrange = str(stream.get("VideoRange") or "").strip().lower()
    vtype = str(stream.get("VideoRangeType") or "").strip().lower()
    dovi = str(stream.get("VideoDoViTitle") or "").strip().lower()
    disp = str(stream.get("DisplayTitle") or "").strip().lower()
    combined = " ".join(p for p in (vtype, dovi, disp) if p)
    if "dovi" in combined or "dolby vision" in combined:
        return "Dolby Vision"
    if "hdr10+" in combined or "hdr10plus" in combined:
        return "HDR10+"
    if "hdr10" in combined:
        return "HDR10"
    if "hlg" in combined:
        return "HLG"
    if vrange == "hdr":
        return "HDR"
    return None


def _normalize_audio_badge(stream):
    if not isinstance(stream, dict):
        return None
    raw_codec = str(stream.get("Codec") or "").strip().lower()
    profile = str(stream.get("Profile") or "").strip().lower()
    disp = str(stream.get("DisplayTitle") or "").strip().lower()
    if not raw_codec:
        return None
    if raw_codec == "truehd":
        codec_lbl = "TrueHD"
    elif raw_codec == "dtshd" or (raw_codec in ("dts", "dca") and ("hd" in profile or "dts-hd" in disp)):
        codec_lbl = "DTS-HD"
    elif raw_codec in ("dts", "dca"):
        codec_lbl = "DTS"
    elif raw_codec in ("eac3", "ec3"):
        codec_lbl = "EAC3"
    elif raw_codec == "ac3":
        codec_lbl = "AC3"
    elif raw_codec == "aac":
        codec_lbl = "AAC"
    elif raw_codec == "opus":
        codec_lbl = "Opus"
    elif raw_codec == "flac":
        codec_lbl = "FLAC"
    elif raw_codec == "alac":
        codec_lbl = "ALAC"
    elif raw_codec == "mp3":
        codec_lbl = "MP3"
    elif raw_codec == "vorbis":
        codec_lbl = "Vorbis"
    elif raw_codec.startswith("pcm"):
        codec_lbl = "PCM"
    else:
        codec_lbl = raw_codec.upper()

    layout = str(stream.get("ChannelLayout") or "").strip().lower()
    channels = _safe_int(stream.get("Channels"))
    ch_lbl = None
    if layout:
        m = re.match(r"^(\d+\.\d+)", layout)
        if m:
            ch_lbl = m.group(1)
        elif layout == "stereo":
            ch_lbl = "2.0"
        elif layout == "mono":
            ch_lbl = "1.0"
    if not ch_lbl and channels:
        ch_lbl = {8: "7.1", 6: "5.1", 2: "2.0", 1: "1.0"}.get(channels)

    if ch_lbl and codec_lbl != "Opus":
        return f"{codec_lbl} {ch_lbl}"
    if ch_lbl and codec_lbl == "Opus" and ch_lbl not in ("2.0", "1.0"):
        return f"{codec_lbl} {ch_lbl}"
    return codec_lbl


def extract_media_badges(media_source, include_size=True):
    """Build a concise mediaBadges summary dict from a Jellyfin MediaSource."""
    if not isinstance(media_source, dict):
        return None
    streams = media_source.get("MediaStreams")
    if not isinstance(streams, list):
        streams = []

    video_stream = None
    audio_stream = None
    for st in streams:
        if not isinstance(st, dict):
            continue
        stype = str(st.get("Type") or "")
        if stype == "Video" and video_stream is None:
            video_stream = st
        elif stype == "Audio":
            if audio_stream is None or (bool(st.get("IsDefault")) and not bool(audio_stream.get("IsDefault"))):
                audio_stream = st

    resolution = _normalize_resolution(
        video_stream.get("Width") if video_stream else None,
        video_stream.get("Height") if video_stream else None,
    )
    video_codec = _normalize_video_codec(video_stream.get("Codec") if video_stream else None)
    hdr = _normalize_hdr(video_stream)
    audio_codec = _normalize_audio_badge(audio_stream)
    raw_size = _safe_int(media_source.get("Size")) if include_size else None
    size_bytes = raw_size if (raw_size and raw_size > 0) else None
    size_label = _format_media_size(size_bytes) if size_bytes else None

    if not any((resolution, video_codec, hdr, audio_codec, size_bytes)):
        return None
    return {
        "resolution": resolution,
        "videoCodec": video_codec,
        "hdr": hdr,
        "audioCodec": audio_codec,
        "sizeBytes": size_bytes,
        "sizeLabel": size_label,
    }


def summarize_media_sources(media_sources):
    """Build a list of selectable version summaries for Jellyfin multi-version MediaSources."""
    if not isinstance(media_sources, list):
        return []
    out = []
    seen = set()
    for idx, ms in enumerate(media_sources):
        if not isinstance(ms, dict):
            continue
        ms_id = str(ms.get("Id") or "").strip()
        if not ms_id or ms_id in seen:
            continue
        seen.add(ms_id)
        badges = extract_media_badges(ms, include_size=True)
        raw_name = str(ms.get("Name") or "").strip()
        container = str(ms.get("Container") or "").strip().lower().split(",")[0] or None
        size_bytes = max(0, _safe_int(ms.get("Size")) or 0)
        size_label = _format_media_size(size_bytes) if size_bytes > 0 else None
        bitrate = _safe_int(ms.get("Bitrate"))
        parts = []
        if badges:
            for k in ("resolution", "hdr", "videoCodec", "audioCodec"):
                if badges.get(k):
                    parts.append(str(badges[k]))
        if size_label:
            parts.append(size_label)
        label = " · ".join(parts) if parts else (raw_name or f"Version {idx + 1}")
        out.append({
            "id": ms_id,
            "name": _clip(raw_name or label, 160),
            "label": _clip(label, 140),
            "container": container,
            "sizeBytes": size_bytes if size_bytes > 0 else None,
            "sizeLabel": size_label,
            "bitrate": bitrate if (bitrate and bitrate > 0) else None,
            "badges": badges,
        })
    return out


def _estimate_transcode_size_bytes(runtime_ticks, bitrate_bps):
    if not runtime_ticks or runtime_ticks <= 0 or not bitrate_bps or bitrate_bps <= 0:
        return None
    duration_sec = runtime_ticks / float(TICKS_PER_SEC)
    return int(round((duration_sec * float(bitrate_bps)) / 8.0))


def _parse_provider_tmdb(provider_ids):
    if not isinstance(provider_ids, dict):
        return None
    for k in ("Tmdb", "tmdb", "TMDB"):
        raw = provider_ids.get(k)
        val = _safe_int(raw)
        if val is not None and val > 0:
            return val
    return None


def _match_item_by_tmdb(items, tmdb_id):
    """Return the first Jellyfin item whose ProviderIds TMDB entry matches tmdb_id.

    Jellyfin can ignore ``AnyProviderIdEquals`` on ``/Items`` and return every item
    in the library, so callers must request ``Fields=ProviderIds`` and verify the
    returned item's ``ProviderIds`` matches ``str(tmdb_id)``.
    """
    if not isinstance(items, list):
        return None
    target = str(tmdb_id).strip()
    if not target:
        return None
    for item in items:
        if not isinstance(item, dict) or not item.get("Id"):
            continue
        provider_ids = item.get("ProviderIds")
        if not isinstance(provider_ids, dict):
            continue
        for k, v in provider_ids.items():
            if isinstance(k, str) and k.lower() == "tmdb" and v is not None:
                if str(v).strip() == target:
                    return item
    return None


def _parse_timeleft_seconds(raw):
    """Parse Radarr/Sonarr timeleft like '00:48:20' or '1.02:15:00' into integer seconds."""
    if not raw or not isinstance(raw, str):
        return None
    s = raw.strip()
    days = 0
    if "." in s:
        day_part, _, rest = s.partition(".")
        if day_part.isdigit() and ":" in rest:
            days = int(day_part)
            s = rest
    # Strip fractional seconds if present (e.g. 00:12:34.5000000)
    s = s.split(".", 1)[0]
    parts = s.split(":")
    if len(parts) != 3:
        return None
    try:
        h, m, sec = int(parts[0]), int(parts[1]), int(parts[2])
    except ValueError:
        return None
    total = days * 86400 + h * 3600 + m * 60 + sec
    return total if total > 0 else None


def _format_eta(seconds):
    if seconds is None or seconds <= 0:
        return None
    if seconds < 60:
        return "<1m"
    mins = int(round(seconds / 60.0))
    if mins < 60:
        return f"{mins}m"
    hours = mins // 60
    rem_mins = mins % 60
    if hours < 24:
        return f"{hours}h {rem_mins}m" if rem_mins else f"{hours}h"
    days = hours // 24
    rem_hours = hours % 24
    return f"{days}d {rem_hours}h" if rem_hours else f"{days}d"


def _arr_image_url(images, cover_type, size):
    if not isinstance(images, list):
        return None
    for img in images:
        if not isinstance(img, dict):
            continue
        if str(img.get("coverType") or "").lower() == cover_type:
            remote = img.get("remoteUrl")
            if isinstance(remote, str) and remote.startswith(("http://", "https://")):
                return _tmdb_img(remote, size=size)
    return None


def _seerr_media_status(media_info):
    if not isinstance(media_info, dict):
        return "none"
    st = media_info.get("status")
    dl = media_info.get("downloadStatus") or []
    if st == 5:
        return "available"
    if st == 7:
        return "deleted"
    if st == 6:
        return "blocklisted"
    if st == 4:
        return "partial"
    if dl:
        return "grabbing"
    if st in (2, 3):
        return "requested"
    return "none"


def _watchlist_key(media_type, tmdb_id):
    mt = "tv" if str(media_type).strip().lower() == "tv" else "movie"
    return f"{mt}:{int(tmdb_id)}"


class WatchlistStore:
    """Thread-safe per-user JSON persistence for My List / Watchlist items.

    Schema: `{"users": {"ayush": [...], "amrita": [...]}}`.
    Seamlessly migrates legacy flat `{"items": [...]}` payloads under `"ayush"`.
    """

    DEFAULT_USER = "ayush"

    def __init__(self, path=None):
        home = os.path.expanduser("~")
        self.path = path or os.environ.get(
            "PCAPI_WATCHLIST_FILE",
            os.path.join(home, ".local", "state", "pc-control", "watchlist.json"),
        )
        self._lock = threading.Lock()

    @classmethod
    def _resolve_user(cls, user=None):
        if user is not None and str(user).strip():
            return str(user).strip().lower()
        if _auth_users_mod is not None:
            return str(_auth_users_mod.get_active_jellyfin_user(cls.DEFAULT_USER) or cls.DEFAULT_USER).strip().lower() or cls.DEFAULT_USER
        return cls.DEFAULT_USER

    @staticmethod
    def _clean_items(raw_items):
        if not isinstance(raw_items, list):
            return []
        return [x for x in raw_items if isinstance(x, dict) and _safe_int(x.get("id"))]

    def _read_all_locked(self):
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                data = json.load(f)
        except (FileNotFoundError, ValueError, OSError):
            return {}
        if not isinstance(data, dict):
            return {}
        if isinstance(data.get("users"), dict):
            out = {}
            for uname, raw_list in data["users"].items():
                key = str(uname or "").strip().lower()
                if key:
                    out[key] = self._clean_items(raw_list)
            return out
        # Legacy flat schema migration: migrate top-level `items` under "ayush"
        legacy_items = self._clean_items(data.get("items"))
        return {self.DEFAULT_USER: legacy_items} if legacy_items else {}

    def _read_locked(self, user=None):
        ukey = self._resolve_user(user)
        by_user = self._read_all_locked()
        return list(by_user.get(ukey, ()))

    def _write_all_locked(self, by_user):
        parent = os.path.dirname(self.path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        payload = json.dumps({"users": by_user}, ensure_ascii=False, indent=2).encode("utf-8")
        fd, tmp_path = tempfile.mkstemp(prefix=".watchlist.", suffix=".tmp", dir=parent or None)
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(payload)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp_path, self.path)
        except Exception:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass
            raise

    def list_items(self, user=None):
        with self._lock:
            items = self._read_locked(user=user)
        items.sort(key=lambda x: int(x.get("addedAt") or 0), reverse=True)
        return items

    def id_set(self, user=None):
        with self._lock:
            items = self._read_locked(user=user)
        return {_watchlist_key(x.get("mediaType"), x["id"]) for x in items}

    def contains(self, media_type, tmdb_id, user=None):
        mt = "tv" if str(media_type or "").strip().lower() == "tv" else "movie"
        tid = _safe_int(tmdb_id)
        if not tid or tid <= 0:
            return False
        return _watchlist_key(mt, tid) in self.id_set(user=user)

    def mutate(self, tmdb_id, media_type, action="toggle", meta=None, user=None):
        mt = "tv" if str(media_type).strip().lower() == "tv" else "movie"
        key = _watchlist_key(mt, tmdb_id)
        meta = meta if isinstance(meta, dict) else {}
        ukey = self._resolve_user(user)

        with self._lock:
            by_user = self._read_all_locked()
            items = list(by_user.get(ukey, ()))
            existing_idx = next(
                (i for i, x in enumerate(items) if _watchlist_key(x.get("mediaType"), x["id"]) == key),
                None,
            )
            in_list = existing_idx is not None

            if action == "remove" or (action == "toggle" and in_list):
                if existing_idx is not None:
                    items.pop(existing_idx)
                    by_user[ukey] = items
                    self._write_all_locked(by_user)
                new_state = False
            else:
                entry = {
                    "id": int(tmdb_id),
                    "mediaType": mt,
                    "title": _clip(meta.get("title") or "Untitled", 160),
                    "year": _safe_int(meta.get("year")),
                    "poster": meta.get("poster") or None,
                    "backdrop": meta.get("backdrop") or None,
                    "overview": _clip(meta.get("overview") or "", 240),
                    "voteAverage": _vote_avg(meta.get("voteAverage")),
                    "addedAt": int(time.time()),
                }
                if existing_idx is not None:
                    # Preserve original metadata if new call omitted optional fields
                    prev = items[existing_idx]
                    for field in ("title", "year", "poster", "backdrop", "overview", "voteAverage"):
                        if not entry.get(field) and prev.get(field):
                            entry[field] = prev[field]
                    items[existing_idx] = entry
                else:
                    items.insert(0, entry)
                by_user[ukey] = items
                self._write_all_locked(by_user)
                new_state = True

            ids = sorted({_watchlist_key(x.get("mediaType"), x["id"]) for x in items})
            return new_state, len(items), ids


_LAN_NETWORKS = tuple(map(ipaddress.ip_network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))
_lan_cache = (0.0, None)


def lan_ipv4():
    global _lan_cache
    now = time.monotonic()
    expires, address = _lan_cache
    if now >= expires:
        address = None
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                sock.connect(("1.1.1.1", 80))  # Route lookup only, no packets sent.
                ip = ipaddress.IPv4Address(sock.getsockname()[0])
                if any(ip in net for net in _LAN_NETWORKS):
                    address = str(ip)
        except (OSError, ValueError):
            pass
        _lan_cache = (now + 30, address)
    return address


class WatchService:
    """Netflix-style Watch hub service backed by Jellyfin, Seerr, Radarr, and Sonarr."""

    def __init__(
        self,
        seerr_client_fn,
        jellyfin_url_fn,
        jellyfin_key_fn,
        arr_config_fn,
        downloads_fn=None,
        preferred_user_fn=None,
        watchlist_store=None,
        jellyfin_public_url_fn=None,
        syncplay_store_path=None,
        transcoder_url_fn=None,
        subtitle_offset_fn=None,
    ):
        self._seerr_client_fn = seerr_client_fn
        self._jellyfin_url_fn = jellyfin_url_fn
        self._jellyfin_key_fn = jellyfin_key_fn
        self._jellyfin_public_url_fn = jellyfin_public_url_fn or (lambda: "")
        self._arr_config_fn = arr_config_fn
        self._downloads_fn = downloads_fn
        self._preferred_user_fn = preferred_user_fn or (lambda: "ayush")
        self.watchlist = watchlist_store or WatchlistStore()
        self._syncplay_store_path = syncplay_store_path or os.path.join(
            os.path.expanduser("~"), ".local", "share", "pc-control", "syncplay-sessions.json"
        )
        self._transcoder_url_fn = transcoder_url_fn or (
            lambda: os.environ.get("PCAPI_TRANSCODER_URL", "http://127.0.0.1:8925")
        )
        self._subtitle_offset_fn = subtitle_offset_fn or (lambda _item_id: 0.0)

        self._lock = threading.Lock()
        self._syncplay_lock = threading.Lock()
        self._user_id_cache: dict[str, tuple[float, str]] = {}
        self._user_name_cache: dict[str, str] = {}
        self._transcoder_health_cache = (0.0, False)
        self._home_caches: dict[str, tuple[float, dict]] = {}
        self._home_generations: dict[str, int] = {}
        self._home_inflight_events: dict[str, threading.Event] = {}
        self._rails_cache = (0.0, None)  # (ts, raw_rails_list)
        self._rails_inflight_event = None
        self._rails_swr_running = False
        self._library_index_caches: dict[str, tuple[float, dict]] = {}
        self._genres_cache = {}  # "movie"|"tv" -> (ts, list)
        self._segments_cache = {}  # (jf_base_url, item_id) -> (ts, list)
        self._tv_meta_cache = {}  # (jf_base_url, item_id, series_id) -> (ts, dict)
        self._item_update_waiters = {}  # norm_item_id | "*" -> set[threading.Event]
        self._userdata_last_write = {}  # (user_key, item_id) -> (ts, pos_ticks)

    def _active_user_key(self):
        return str(self._preferred_user_fn() or "ayush").strip().lower() or "ayush"

    def _jf_user_name(self, user_key=None):
        ukey = user_key or self._active_user_key()
        with self._lock:
            cached = self._user_name_cache.get(ukey)
        return cached or ukey

    @property
    def _home_cache(self):
        return self._home_caches.get(self._active_user_key(), (0.0, None))

    @_home_cache.setter
    def _home_cache(self, val):
        ukey = self._active_user_key()
        if not val or (isinstance(val, tuple) and len(val) == 2 and val[1] is None):
            self._home_caches.pop(ukey, None)
        else:
            self._home_caches[ukey] = val

    @property
    def _library_index_cache(self):
        return self._library_index_caches.get(self._active_user_key(), (0.0, None))

    @_library_index_cache.setter
    def _library_index_cache(self, val):
        ukey = self._active_user_key()
        if not val or (isinstance(val, tuple) and len(val) == 2 and val[1] is None):
            self._library_index_caches.pop(ukey, None)
        else:
            self._library_index_caches[ukey] = val

    def invalidate_caches(self, clear_library=False, clear_segments=False, user=None):
        with self._lock:
            if user is not None:
                ukey = str(user).strip().lower() or "ayush"
                self._home_caches.pop(ukey, None)
                self._home_generations[ukey] = self._home_generations.get(ukey, 0) + 1
                if clear_library:
                    self._library_index_caches.pop(ukey, None)
                    self._tv_meta_cache.clear()
            else:
                self._home_caches.clear()
                for key in self._home_generations:
                    self._home_generations[key] += 1
                if clear_library:
                    self._library_index_caches.clear()
                    self._tv_meta_cache.clear()
            if clear_segments:
                self._segments_cache.clear()
                self._tv_meta_cache.clear()

    def invalidate_tv_item_metadata(self, item_id=None):
        norm_id = normalize_jf_id(item_id) if item_id else None
        with self._lock:
            if not norm_id:
                self._tv_meta_cache.clear()
            else:
                to_drop = [k for k in self._tv_meta_cache if k[1] == norm_id]
                for k in to_drop:
                    self._tv_meta_cache.pop(k, None)

    def notify_item_updated(self, item_id=None):
        """Wake any callers waiting for Jellyfin to finish refreshing an item's streams."""
        norm_id = normalize_jf_id(item_id) if item_id else None
        self.invalidate_tv_item_metadata(norm_id)
        with self._lock:
            events = set()
            if norm_id:
                events.update(self._item_update_waiters.get(norm_id, ()))
                events.update(self._item_update_waiters.get("*", ()))
            else:
                for ev_set in self._item_update_waiters.values():
                    events.update(ev_set)
        for ev in events:
            ev.set()

    def _register_item_update_waiter(self, item_id):
        norm_id = normalize_jf_id(item_id) or "*"
        ev = threading.Event()
        with self._lock:
            self._item_update_waiters.setdefault(norm_id, set()).add(ev)
        return norm_id, ev

    def _unregister_item_update_waiter(self, norm_id, ev):
        with self._lock:
            bucket = self._item_update_waiters.get(norm_id)
            if bucket is not None:
                bucket.discard(ev)
                if not bucket:
                    self._item_update_waiters.pop(norm_id, None)

    def refresh_item_and_wait(self, item_id, uid=None, predicate=None, timeout=6.0, fields=None):
        """Trigger a Jellyfin item refresh and wait on item-update/library-changed events until predicate passes."""
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        eff_uid = str(uid or "").strip() or None
        if not eff_uid:
            try:
                eff_uid = self._jf_user_id(timeout=4)
            except Exception:
                eff_uid = None
        if not eff_uid:
            return None

        eff_fields = fields or "MediaSources,MediaStreams,Path,Overview,ProviderIds,ImageTags,ParentBackdropItemId,SeriesId"
        wait_key, waiter = self._register_item_update_waiter(norm_id)
        try:
            refresh_qs = urllib.parse.urlencode({
                "MetadataRefreshMode": "Default",
                "ImageRefreshMode": "Default",
                "ReplaceAllMetadata": "false",
                "ReplaceAllImages": "false",
            })
            refresh_ok = False
            try:
                self._jf_request(
                    "POST",
                    f"/Items/{norm_id}/Refresh?{refresh_qs}",
                    body=None,
                    timeout=8,
                    include_client_meta=True,
                )
                refresh_ok = True
            except Exception:
                refresh_ok = False

            deadline = time.monotonic() + max(0.2, float(timeout))
            latest_item = None
            while True:
                try:
                    fetched = self._jf_get(
                        f"/Users/{eff_uid}/Items/{norm_id}?{urllib.parse.urlencode({'Fields': eff_fields})}",
                        timeout=6,
                    )
                    if isinstance(fetched, dict) and fetched.get("Id"):
                        latest_item = fetched
                        if predicate is None or predicate(fetched):
                            break
                except Exception:
                    pass

                if not refresh_ok:
                    break
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                # Wait for real Jellyfin webhook (ItemUpdated) or WebSocket (LibraryChanged) wakeups,
                # capped per slice so environments without the webhook plugin still converge cleanly.
                waiter.wait(timeout=min(1.25, remaining))
                waiter.clear()

            self.invalidate_tv_item_metadata(norm_id)
            return latest_item
        finally:
            self._unregister_item_update_waiter(wait_key, waiter)

    def get_media_segments(self, item_id, uid=None, use_cache=True):
        """Fetch Jellyfin /MediaSegments/{itemId} with 5-minute in-memory TTL caching and graceful fallback."""
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return []
        base_key = self._jellyfin_url_fn().rstrip("/")
        cache_key = (base_key, norm_id)
        now = time.time()
        if use_cache:
            with self._lock:
                cached = self._segments_cache.get(cache_key)
                if cached is not None and (now - cached[0]) < SEGMENTS_CACHE_TTL_SEC:
                    return list(cached[1])

        eff_uid = str(uid or "").strip() or None
        if not eff_uid:
            try:
                eff_uid = self._jf_user_id(timeout=4)
            except Exception:
                eff_uid = None

        path = f"/MediaSegments/{norm_id}"
        if eff_uid:
            path = f"{path}?{urllib.parse.urlencode({'userId': eff_uid})}"

        try:
            raw = self._jf_get(path, timeout=5)
            segments = parse_media_segments(raw)
        except urllib.error.HTTPError as e:
            if e.code in (400, 404):
                segments = []
            else:
                return []
        except Exception:
            return []

        with self._lock:
            if len(self._segments_cache) >= SEGMENTS_CACHE_MAX_ITEMS:
                cutoff = time.time() - SEGMENTS_CACHE_TTL_SEC
                expired = [k for k, (ts, _) in self._segments_cache.items() if ts < cutoff]
                for k in expired:
                    self._segments_cache.pop(k, None)
                if len(self._segments_cache) >= SEGMENTS_CACHE_MAX_ITEMS:
                    oldest = min(self._segments_cache.items(), key=lambda kv: kv[1][0])[0]
                    self._segments_cache.pop(oldest, None)
            self._segments_cache[cache_key] = (time.time(), segments)
        return list(segments)

    def get_tv_item_metadata(self, item_id, series_id=None, uid=None, use_cache=True, media_source_id=None):
        """Fetch cached chapters, trickplay metadata, file name, authoritative subtitle tracks, and TMDB ID."""
        empty = {
            "chapters": [],
            "trickplay": None,
            "tmdbId": None,
            "fileName": None,
            "subtitleTracks": [],
        }
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return empty
        norm_series = normalize_jf_id(series_id) if series_id else None
        norm_ms = str(media_source_id or "").strip()
        base_key = self._jellyfin_url_fn().rstrip("/")
        cache_key = (base_key, norm_id, norm_series or "", norm_ms)
        now = time.time()
        if use_cache:
            with self._lock:
                cached = self._tv_meta_cache.get(cache_key)
                if cached is not None and (now - cached[0]) < SEGMENTS_CACHE_TTL_SEC:
                    return dict(cached[1])

        eff_uid = str(uid or "").strip() or None
        if not eff_uid:
            try:
                eff_uid = self._jf_user_id(timeout=4)
            except Exception:
                eff_uid = None

        fields = "Chapters,Trickplay,ProviderIds,MediaSources,MediaStreams,Path,SeriesId"
        item = None
        if eff_uid:
            try:
                item = self._jf_get(
                    f"/Users/{eff_uid}/Items/{norm_id}?{urllib.parse.urlencode({'Fields': fields})}",
                    timeout=5,
                )
            except Exception:
                item = None
        if not isinstance(item, dict):
            try:
                res = self._jf_get(
                    f"/Items?{urllib.parse.urlencode({'Ids': norm_id, 'Fields': fields})}",
                    timeout=5,
                )
                items = res.get("Items") if isinstance(res, dict) else None
                if isinstance(items, list) and items and isinstance(items[0], dict):
                    item = items[0]
            except Exception:
                item = None

        if not isinstance(item, dict):
            return empty

        ms0 = _select_media_source(item, media_source_id=norm_ms or None)
        ms_id = str(ms0.get("Id") or "").strip() or None
        raw_path = str(ms0.get("Path") or item.get("Path") or "").strip()
        file_name = os.path.basename(raw_path) if raw_path else (str(ms0.get("Name") or "").strip() or None)

        raw_streams = _get_media_streams(item, media_source_id=norm_ms or None)
        subtitle_tracks = []
        for stream in (raw_streams or []):
            if not isinstance(stream, dict) or str(stream.get("Type") or "") != "Subtitle":
                continue
            s_idx = _safe_int(stream.get("Index"))
            if s_idx is None:
                continue
            title = str(
                stream.get("DisplayTitle")
                or stream.get("Title")
                or stream.get("Language")
                or f"Subtitle {s_idx}"
            ).strip()
            subtitle_tracks.append({
                "index": s_idx,
                "displayTitle": title,
                "language": (str(stream["Language"]) if stream.get("Language") else None),
                "codec": (str(stream["Codec"]) if stream.get("Codec") else None),
                "isExternal": bool(stream.get("IsExternal")),
                "isDefault": bool(stream.get("IsDefault")),
            })

        chapters = parse_chapters(item, norm_id)
        trickplay = parse_trickplay_info(item, norm_id, media_source_id=ms_id)

        item_type = str(item.get("Type") or "").strip().lower()
        eff_series_id = norm_series or normalize_jf_id(item.get("SeriesId"))
        tmdb_id = None
        if item_type == "episode" and eff_series_id:
            ukey = self._active_user_key()
            with self._lock:
                lib_ts, lib_idx = self._library_index_caches.get(ukey, (0.0, None))
                if lib_idx and isinstance(lib_idx.get("series_tmdb"), dict):
                    tmdb_id = lib_idx["series_tmdb"].get(eff_series_id)
            if not tmdb_id and eff_uid:
                try:
                    series_item = self._jf_get(
                        f"/Users/{eff_uid}/Items/{eff_series_id}?{urllib.parse.urlencode({'Fields': 'ProviderIds'})}",
                        timeout=4,
                    )
                    if isinstance(series_item, dict):
                        tmdb_id = _parse_provider_tmdb(series_item.get("ProviderIds"))
                except Exception:
                    tmdb_id = None
        else:
            tmdb_id = _parse_provider_tmdb(item.get("ProviderIds"))

        meta = {
            "chapters": chapters,
            "trickplay": trickplay,
            "tmdbId": tmdb_id,
            "fileName": file_name,
            "subtitleTracks": subtitle_tracks,
        }
        with self._lock:
            if len(self._tv_meta_cache) >= SEGMENTS_CACHE_MAX_ITEMS:
                cutoff = time.time() - SEGMENTS_CACHE_TTL_SEC
                expired = [k for k, (ts, _) in self._tv_meta_cache.items() if ts < cutoff]
                for k in expired:
                    self._tv_meta_cache.pop(k, None)
                if len(self._tv_meta_cache) >= SEGMENTS_CACHE_MAX_ITEMS:
                    oldest = min(self._tv_meta_cache.items(), key=lambda kv: kv[1][0])[0]
                    self._tv_meta_cache.pop(oldest, None)
            self._tv_meta_cache[cache_key] = (time.time(), meta)
        return dict(meta)

    # ------------------------------------------------------------------ HTTP helpers

    def jellyfin_auth_headers(self, include_client_meta=False):
        key = self._jellyfin_key_fn()
        if include_client_meta:
            auth = (
                f'MediaBrowser Client="{PLAYER_CLIENT_NAME}", '
                f'Device="Android", '
                f'DeviceId="{PLAYER_DEVICE_ID}", '
                f'Version="{PLAYER_CLIENT_VERSION}", '
                f'Token="{key}"'
            )
        else:
            auth = f'MediaBrowser Token="{key}"'
        return {"Authorization": auth}

    def _jf_request(self, method, path, body=None, timeout=8, include_client_meta=False):
        base = self._jellyfin_url_fn().rstrip("/")
        headers = self.jellyfin_auth_headers(include_client_meta=include_client_meta)
        headers["Accept"] = "application/json"
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        elif method in ("POST", "PUT"):
            data = b""
        return _http_pool.request_json(method, f"{base}{path}", headers=headers, body=data, timeout=timeout)

    def _jf_get(self, path, timeout=8):
        return self._jf_request("GET", path, timeout=timeout)

    def _jf_user_id(self, timeout=6):
        pref = self._active_user_key()
        now = time.time()
        with self._lock:
            entry = self._user_id_cache.get(pref)
            if entry is not None:
                ts, cached = entry
                if cached and (now - ts) < USER_ID_CACHE_TTL_SEC:
                    return cached
        users = self._jf_get("/Users", timeout=timeout)
        if not isinstance(users, list) or not users:
            raise ValueError("No Jellyfin users found")
        chosen = None
        chosen_name = None
        for u in users:
            if isinstance(u, dict) and str(u.get("Name") or "").strip().lower() == pref and u.get("Id"):
                chosen = str(u["Id"])
                chosen_name = str(u.get("Name") or "").strip() or pref
                break
        if not chosen:
            for u in users:
                if isinstance(u, dict) and u.get("Id"):
                    chosen = str(u["Id"])
                    chosen_name = str(u.get("Name") or "").strip() or pref
                    break
        if not chosen:
            raise ValueError("No valid Jellyfin user ID")
        with self._lock:
            self._user_id_cache[pref] = (time.time(), chosen)
            self._user_name_cache[pref] = chosen_name
        return chosen

    def _seerr_get(self, path, timeout=8):
        return self._seerr_client_fn()._req("GET", path, timeout=timeout)

    def _library_index(self, force_refresh=False):
        """Returns dict: by_tmdb {(mediaType, tmdbId): jfId}, series_tmdb {jfSeriesId: tmdbId}, has_logo set, total int."""
        ukey = self._active_user_key()
        now = time.time()
        if not force_refresh:
            with self._lock:
                ts, cached = self._library_index_caches.get(ukey, (0.0, None))
                if cached is not None and (now - ts) < LIBRARY_INDEX_TTL_SEC:
                    return cached

        uid = self._jf_user_id(timeout=5)
        qs = urllib.parse.urlencode({
            "IncludeItemTypes": "Movie,Series",
            "Recursive": "true",
            "Fields": "ProviderIds,ImageTags",
            "Limit": "1000",
        })
        data = self._jf_get(f"/Users/{uid}/Items?{qs}", timeout=8)
        items = data.get("Items") if isinstance(data, dict) else []
        by_tmdb = {}
        series_tmdb = {}
        has_logo = set()
        for it in items if isinstance(items, list) else []:
            if not isinstance(it, dict):
                continue
            jf_id = str(it.get("Id") or "").strip()
            if not JELLYFIN_ITEM_ID_RE.match(jf_id):
                continue
            itype = str(it.get("Type") or "")
            mtype = "tv" if itype == "Series" else "movie" if itype == "Movie" else None
            if not mtype:
                continue
            img_tags = it.get("ImageTags")
            if isinstance(img_tags, dict) and img_tags.get("Logo"):
                has_logo.add(jf_id)
            tid = _parse_provider_tmdb(it.get("ProviderIds"))
            if tid:
                by_tmdb[(mtype, tid)] = jf_id
                if mtype == "tv":
                    series_tmdb[jf_id] = tid

        index = {
            "by_tmdb": by_tmdb,
            "series_tmdb": series_tmdb,
            "has_logo": has_logo,
            "total": int(data.get("TotalRecordCount") or len(items or [])),
        }
        with self._lock:
            self._library_index_caches[ukey] = (time.time(), index)
        return index

    def _get_genres(self, media_type):
        mt = "tv" if media_type == "tv" else "movie"
        now = time.time()
        with self._lock:
            cached = self._genres_cache.get(mt)
            if cached and (now - cached[0]) < GENRES_CACHE_TTL_SEC:
                return cached[1]
        try:
            raw = self._seerr_get(f"/genres/{mt}", timeout=6)
            out = []
            for g in raw if isinstance(raw, list) else []:
                if isinstance(g, dict) and _safe_int(g.get("id")) and g.get("name"):
                    out.append({"id": int(g["id"]), "name": str(g["name"]).strip()})
            if out:
                with self._lock:
                    self._genres_cache[mt] = (time.time(), out)
            return out
        except Exception:
            return []

    # ------------------------------------------------------------------ Normalizers

    def _normalize_seerr_item(self, x, forced_type=None, lib_index=None, watchlist_ids=None, hero_quality=False):
        if not isinstance(x, dict):
            return None
        mtype = forced_type or x.get("mediaType")
        if mtype not in ("movie", "tv"):
            return None
        tid = _safe_int(x.get("id"))
        if not tid or tid <= 0:
            return None
        title = x.get("title") or x.get("name") or x.get("originalTitle") or x.get("originalName") or "Untitled"
        status = _seerr_media_status(x.get("mediaInfo"))
        jf_id = None
        logo_url = None
        if lib_index:
            jf_id = lib_index.get("by_tmdb", {}).get((mtype, tid))
            if jf_id and status in ("none", "deleted", "requested", "partial"):
                status = "available"
            if jf_id and jf_id in (lib_index.get("has_logo") or ()):
                logo_url = _jf_img_url(jf_id, "Logo", max_width=600)

        key = _watchlist_key(mtype, tid)
        return {
            "id": tid,
            "mediaType": mtype,
            "title": _clip(title, 160),
            "year": _year(x.get("releaseDate") or x.get("firstAirDate")),
            "overview": _clip(x.get("overview") or "", 280),
            "poster": _tmdb_img(x.get("posterPath"), size="w500" if hero_quality else "w300"),
            "backdrop": _tmdb_img(x.get("backdropPath"), size="w1280" if hero_quality else "w780"),
            "logoUrl": logo_url,
            "voteAverage": _vote_avg(x.get("voteAverage")),
            "status": status,
            "jellyfinItemId": jf_id,
            "inWatchlist": key in watchlist_ids if watchlist_ids is not None else False,
            "genres": [],
        }

    def _normalize_jf_library_item(self, it, watchlist_ids=None, hero_quality=False):
        if not isinstance(it, dict):
            return None
        jf_id = str(it.get("Id") or "").strip()
        if not JELLYFIN_ITEM_ID_RE.match(jf_id):
            return None
        itype = str(it.get("Type") or "")
        if itype == "Series":
            mtype = "tv"
        elif itype == "Movie":
            mtype = "movie"
        else:
            return None

        tid = _parse_provider_tmdb(it.get("ProviderIds")) or 0
        has_backdrop = bool(it.get("BackdropImageTags"))
        backdrop_w = 1280 if hero_quality else 780
        poster_w = 500 if hero_quality else 400
        poster_url = _jf_img_url(jf_id, "Primary", max_width=poster_w)
        backdrop_url = _jf_img_url(jf_id, "Backdrop", max_width=backdrop_w) if has_backdrop else None
        logo_url = _logo_url_from_item(it, jf_id)
        genres = [str(g) for g in (it.get("Genres") or []) if isinstance(g, str) and g.strip()][:5]

        key = _watchlist_key(mtype, tid) if tid > 0 else ""
        ud = it.get("UserData") if isinstance(it.get("UserData"), dict) else {}
        played = bool(ud.get("Played"))
        pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
        run_ticks = max(0, _safe_int(it.get("RunTimeTicks")) or 0)
        return {
            "id": tid,
            "mediaType": mtype,
            "title": _clip(it.get("Name") or "Untitled", 160),
            "year": _safe_int(it.get("ProductionYear")),
            "overview": _clip(it.get("Overview") or "", 280),
            "poster": poster_url,
            "backdrop": backdrop_url,
            "logoUrl": logo_url,
            "voteAverage": _vote_avg(it.get("CommunityRating")),
            "status": "available",
            "jellyfinItemId": jf_id,
            "played": played,
            "inWatchlist": bool(key and watchlist_ids is not None and key in watchlist_ids),
            "genres": genres,
            "positionTicks": pos_ticks,
            "runtimeTicks": run_ticks,
        }

    def _normalize_continue_item(self, it, series_tmdb, is_next_up=False):
        if not isinstance(it, dict):
            return None
        jf_id = str(it.get("Id") or "").strip()
        if not JELLYFIN_ITEM_ID_RE.match(jf_id):
            return None
        itype = str(it.get("Type") or "")
        ud = it.get("UserData") if isinstance(it.get("UserData"), dict) else {}
        pos_ticks = max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
        run_ticks = max(0, _safe_int(it.get("RunTimeTicks")) or 0)
        played_pct = _safe_float(ud.get("PlayedPercentage"))
        if played_pct is None:
            played_pct = (pos_ticks / run_ticks * 100.0) if (run_ticks > 0 and pos_ticks > 0) else 0.0
        progress_pct = round(max(0.0, min(100.0, played_pct)), 1)

        rem_min = None
        if run_ticks > 0 and run_ticks > pos_ticks:
            rem_min = max(1, int(round((run_ticks - pos_ticks) / TICKS_PER_SEC / 60.0)))

        if itype == "Episode":
            series_id_raw = str(it.get("SeriesId") or "").strip()
            series_id = series_id_raw if JELLYFIN_ITEM_ID_RE.match(series_id_raw) else None
            parent_backdrop_raw = str(it.get("ParentBackdropItemId") or "").strip()
            parent_backdrop_id = parent_backdrop_raw if JELLYFIN_ITEM_ID_RE.match(parent_backdrop_raw) else None
            tmdb_id = series_tmdb.get(series_id) if series_id else None
            sn = _safe_int(it.get("ParentIndexNumber"))
            en = _safe_int(it.get("IndexNumber"))
            if sn is not None and en is not None:
                ep_label = f"S{sn} · E{en}"
            elif en is not None:
                ep_label = f"E{en}"
            else:
                ep_label = None

            # Episode Primary in Jellyfin is a 16:9 still; fall back to Series Backdrop
            img_tags = it.get("ImageTags") if isinstance(it.get("ImageTags"), dict) else {}
            if img_tags.get("Primary"):
                backdrop_url = _jf_img_url(jf_id, "Primary", series_id=series_id, max_width=720)
            else:
                bd_target = parent_backdrop_id or series_id or jf_id
                backdrop_url = _jf_img_url(bd_target, "Backdrop", series_id=series_id, max_width=720)
            poster_url = _jf_img_url(series_id or jf_id, "Primary", max_width=400)

            return {
                "id": int(tmdb_id or 0),
                "mediaType": "tv",
                "title": _clip(it.get("SeriesName") or it.get("Name") or "Untitled", 160),
                "year": _safe_int(it.get("ProductionYear")),
                "status": "available",
                "jellyfinItemId": jf_id,
                "seriesId": series_id,
                "episodeLabel": ep_label,
                "episodeTitle": _clip(it.get("Name") or "", 140) or None,
                "seasonNumber": sn,
                "episodeNumber": en,
                "progressPct": progress_pct,
                "positionTicks": pos_ticks,
                "runtimeTicks": run_ticks,
                "remainingMinutes": rem_min,
                "isNextUp": bool(is_next_up),
                "backdrop": backdrop_url,
                "poster": poster_url,
            }

        if itype == "Movie":
            tmdb_id = _parse_provider_tmdb(it.get("ProviderIds")) or 0
            has_bd = bool(it.get("BackdropImageTags"))
            backdrop_url = _jf_img_url(jf_id, "Backdrop" if has_bd else "Primary", max_width=720)
            poster_url = _jf_img_url(jf_id, "Primary", max_width=400)
            return {
                "id": int(tmdb_id),
                "mediaType": "movie",
                "title": _clip(it.get("Name") or "Untitled", 160),
                "year": _safe_int(it.get("ProductionYear")),
                "status": "available",
                "jellyfinItemId": jf_id,
                "seriesId": None,
                "episodeLabel": None,
                "episodeTitle": None,
                "seasonNumber": None,
                "episodeNumber": None,
                "progressPct": progress_pct,
                "positionTicks": pos_ticks,
                "runtimeTicks": run_ticks,
                "remainingMinutes": rem_min,
                "isNextUp": False,
                "backdrop": backdrop_url,
                "poster": poster_url,
            }
        return None

    # ------------------------------------------------------------------ Sub-fetchers

    def _fetch_continue_watching(self, uid, series_tmdb):
        fields = "ProviderIds,Overview,CommunityRating,ProductionYear,RunTimeTicks,UserData,ImageTags"
        resume_items = []
        nextup_items = []

        def _get_resume():
            qs = urllib.parse.urlencode({"Limit": "15", "Fields": fields, "MediaTypes": "Video"})
            d = self._jf_get(f"/Users/{uid}/Items/Resume?{qs}", timeout=6)
            return d.get("Items") if isinstance(d, dict) else []

        def _get_nextup():
            qs = urllib.parse.urlencode({"UserId": uid, "Limit": "15", "Fields": fields})
            d = self._jf_get(f"/Shows/NextUp?{qs}", timeout=6)
            return d.get("Items") if isinstance(d, dict) else []

        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            f_res = pool.submit(_get_resume)
            f_nxt = pool.submit(_get_nextup)
            try:
                resume_items = f_res.result() or []
            except Exception:
                resume_items = []
            try:
                nextup_items = f_nxt.result() or []
            except Exception:
                nextup_items = []

        out = []
        seen_items = set()
        seen_series = set()

        for raw in resume_items:
            norm = self._normalize_continue_item(raw, series_tmdb, is_next_up=False)
            if not norm:
                continue
            seen_items.add(norm["jellyfinItemId"])
            if norm.get("seriesId"):
                seen_series.add(norm["seriesId"])
            out.append(norm)

        for raw in nextup_items:
            norm = self._normalize_continue_item(raw, series_tmdb, is_next_up=True)
            if not norm:
                continue
            if norm["jellyfinItemId"] in seen_items:
                continue
            if norm.get("seriesId") and norm["seriesId"] in seen_series:
                continue
            seen_items.add(norm["jellyfinItemId"])
            if norm.get("seriesId"):
                seen_series.add(norm["seriesId"])
            out.append(norm)

        return out[:20]

    def _fetch_recently_added(self, uid, watchlist_ids):
        qs = urllib.parse.urlencode({
            "Limit": "18",
            "Fields": "ProviderIds,Overview,Genres,CommunityRating,ProductionYear,RunTimeTicks,UserData,ImageTags",
            "IncludeItemTypes": "Movie,Series",
        })
        data = self._jf_get(f"/Users/{uid}/Items/Latest?{qs}", timeout=6)
        raw_items = data if isinstance(data, list) else (data.get("Items") if isinstance(data, dict) else [])
        out = []
        for raw in raw_items or []:
            norm = self._normalize_jf_library_item(raw, watchlist_ids=watchlist_ids)
            if norm:
                out.append(norm)
        return out

    _ARR_KEY_CACHE_LOCK = threading.Lock()
    _ARR_KEY_CACHE = {}  # path -> (mtime_ns, key)

    @classmethod
    def _read_arr_api_key(cls, conf):
        try:
            mtime_ns = os.stat(conf).st_mtime_ns
        except OSError:
            with cls._ARR_KEY_CACHE_LOCK:
                cls._ARR_KEY_CACHE.pop(conf, None)
            raise
        with cls._ARR_KEY_CACHE_LOCK:
            cached = cls._ARR_KEY_CACHE.get(conf)
            if cached and cached[0] == mtime_ns:
                return cached[1]
        with open(conf, "r", encoding="utf-8") as f:
            m = re.search(r"<ApiKey>(\w+)</ApiKey>", f.read())
        if not m:
            return None
        key = m.group(1)
        with cls._ARR_KEY_CACHE_LOCK:
            cls._ARR_KEY_CACHE[conf] = (mtime_ns, key)
        return key

    def _fetch_arr_queue_raw(self, cat, timeout=4):
        arr = self._arr_config_fn()
        if cat not in arr:
            return []
        app, base, conf = arr[cat]
        key = self._read_arr_api_key(conf)
        if not key:
            return []
        q = "includeMovie=true" if app == "radarr" else "includeSeries=true&includeEpisode=true"
        data = _http_pool.request_json(
            "GET",
            f"{base}/api/v3/queue?pageSize=200&{q}",
            headers={"X-Api-Key": key, "Accept": "application/json"},
            timeout=timeout,
        )
        recs = data.get("records") if isinstance(data, dict) else []
        return recs if isinstance(recs, list) else []

    def _fetch_active_downloads(self, filter_tmdb=None, filter_media_type=None):
        radarr_recs = []
        sonarr_recs = []
        pool = _http_pool.SHARED_EXECUTOR
        f_rad = pool.submit(self._fetch_arr_queue_raw, "radarr")
        f_son = pool.submit(self._fetch_arr_queue_raw, "tv-sonarr")
        try:
            radarr_recs = f_rad.result()
        except Exception:
            radarr_recs = []
        try:
            sonarr_recs = f_son.result()
        except Exception:
            sonarr_recs = []

        # Aggregate by (mediaType, tmdbId) so TV season packs show a clean unified card
        grouped = {}
        for source, recs in (("radarr", radarr_recs), ("sonarr", sonarr_recs)):
            for rec in recs:
                if not isinstance(rec, dict):
                    continue
                if source == "radarr":
                    media = rec.get("movie") if isinstance(rec.get("movie"), dict) else {}
                    mtype = "movie"
                    tid = _safe_int(media.get("tmdbId"))
                    title = media.get("title") or rec.get("title") or "Movie"
                    year = _safe_int(media.get("year"))
                    ep_label = None
                else:
                    media = rec.get("series") if isinstance(rec.get("series"), dict) else {}
                    ep = rec.get("episode") if isinstance(rec.get("episode"), dict) else {}
                    mtype = "tv"
                    tid = _safe_int(media.get("tmdbId"))
                    title = media.get("title") or rec.get("title") or "TV Show"
                    year = _safe_int(media.get("year"))
                    sn = _safe_int(ep.get("seasonNumber"))
                    en = _safe_int(ep.get("episodeNumber"))
                    ep_label = f"S{sn} · E{en}" if (sn is not None and en is not None) else None

                if not tid or tid <= 0:
                    continue
                if filter_tmdb is not None and tid != filter_tmdb:
                    continue
                if filter_media_type and mtype != filter_media_type:
                    continue

                size = max(0, _safe_int(rec.get("size")) or 0)
                size_left = max(0, _safe_int(rec.get("sizeleft")) or 0)
                eta_sec = _parse_timeleft_seconds(rec.get("timeleft"))
                raw_state = str(rec.get("trackedDownloadState") or rec.get("status") or "downloading").strip().lower()
                raw_status = str(rec.get("status") or "").strip().lower()
                if raw_state in ("importpending", "importing"):
                    status = "importing"
                elif raw_status in ("queued", "delay"):
                    status = "queued"
                elif raw_status in ("paused",):
                    status = "paused"
                elif raw_status in ("warning", "failed"):
                    status = "warning"
                else:
                    status = "downloading"

                images = media.get("images")
                poster = _arr_image_url(images, "poster", "w300")
                backdrop = _arr_image_url(images, "fanart", "w780")

                gkey = (mtype, tid)
                if gkey not in grouped:
                    grouped[gkey] = {
                        "tmdbId": tid,
                        "mediaType": mtype,
                        "title": _clip(title, 160),
                        "year": year,
                        "size": size,
                        "sizeLeft": size_left,
                        "etaSeconds": eta_sec,
                        "status": status,
                        "episodeLabels": [ep_label] if ep_label else [],
                        "count": 1,
                        "poster": poster,
                        "backdrop": backdrop,
                        "source": source,
                    }
                else:
                    g = grouped[gkey]
                    g["size"] += size
                    g["sizeLeft"] += size_left
                    g["count"] += 1
                    if ep_label and ep_label not in g["episodeLabels"]:
                        g["episodeLabels"].append(ep_label)
                    if eta_sec is not None:
                        g["etaSeconds"] = max(g["etaSeconds"] or 0, eta_sec)
                    if status == "downloading":
                        g["status"] = "downloading"

        items = []
        for g in grouped.values():
            size = g["size"]
            size_left = min(g["sizeLeft"], size) if size > 0 else g["sizeLeft"]
            pct = round(((size - size_left) / size) * 100.0, 1) if size > 0 else 0.0
            pct = max(0.0, min(100.0, pct))
            ep_labels = g["episodeLabels"]
            if len(ep_labels) == 1:
                ep_label = ep_labels[0]
            elif len(ep_labels) > 1 or g["count"] > 1:
                ep_label = f"{g['count']} episodes" if g["mediaType"] == "tv" else None
            else:
                ep_label = None
            items.append({
                "tmdbId": g["tmdbId"],
                "mediaType": g["mediaType"],
                "title": g["title"],
                "year": g["year"],
                "percent": pct,
                "status": g["status"],
                "eta": _format_eta(g["etaSeconds"]),
                "etaSeconds": g["etaSeconds"],
                "sizeLeft": size_left,
                "size": size,
                "episodeLabel": ep_label,
                "poster": g["poster"],
                "backdrop": g["backdrop"],
                "source": g["source"],
            })

        items.sort(key=lambda x: (0 if x["status"] == "downloading" else 1, -x["percent"], x["title"].lower()))
        return items

    def _fetch_rail_raw(self, spec):
        data = self._seerr_get(spec["path"], timeout=7)
        results = data.get("results") if isinstance(data, dict) else []
        items = []
        for raw in results if isinstance(results, list) else []:
            norm = self._normalize_seerr_item(
                raw,
                forced_type=spec.get("forcedType"),
                lib_index=None,
                watchlist_ids=None,
            )
            if norm:
                items.append(norm)
        if not items:
            return None
        rail = {
            "id": spec["id"],
            "title": spec["title"],
            "category": spec["category"],
            "items": items[:18],
        }
        if spec.get("mediaType"):
            rail["mediaType"] = spec["mediaType"]
        if spec.get("genreId") is not None:
            rail["genreId"] = spec["genreId"]
        if spec.get("networkId") is not None:
            rail["networkId"] = spec["networkId"]
        return rail

    def _enrich_rails(self, raw_rails, lib_index, watchlist_ids):
        by_tmdb = lib_index.get("by_tmdb") if isinstance(lib_index, dict) else {}
        has_logo = lib_index.get("has_logo") if isinstance(lib_index, dict) else ()
        enriched_rails = []
        for rail in raw_rails or []:
            enriched_items = []
            for it in rail.get("items") or []:
                item = dict(it)
                mtype = item.get("mediaType")
                tid = item.get("id")
                jf_id = by_tmdb.get((mtype, tid)) if (by_tmdb and mtype and tid) else None
                status = item.get("status") or "none"
                if jf_id and status in ("none", "deleted", "requested", "partial"):
                    status = "available"
                item["status"] = status
                item["jellyfinItemId"] = jf_id
                item["logoUrl"] = _jf_img_url(jf_id, "Logo", max_width=600) if (jf_id and jf_id in has_logo) else None
                key = _watchlist_key(mtype, tid) if (mtype and tid) else ""
                item["inWatchlist"] = bool(key and watchlist_ids is not None and key in watchlist_ids)
                enriched_items.append(item)
            out_rail = dict(rail)
            out_rail["items"] = enriched_items
            enriched_rails.append(out_rail)
        return enriched_rails

    def _fetch_all_raw_rails(self, pool=None):
        degraded = []
        rails_by_idx = {}
        eff_pool = pool or _http_pool.SHARED_EXECUTOR
        rail_futures = {
            idx: eff_pool.submit(self._fetch_rail_raw, spec)
            for idx, spec in enumerate(HOME_RAIL_SPECS)
        }
        for idx, fut in rail_futures.items():
            try:
                rail = fut.result()
                if rail:
                    rails_by_idx[idx] = rail
            except Exception:
                degraded.append(HOME_RAIL_SPECS[idx]["id"])
        raw_rails = [rails_by_idx[i] for i in sorted(rails_by_idx.keys())]
        return raw_rails, degraded

    def _trigger_rails_swr(self):
        with self._lock:
            if self._rails_swr_running or self._rails_inflight_event is not None:
                return
            self._rails_swr_running = True

        def _bg():
            try:
                raw_rails, _ = self._fetch_all_raw_rails()
                if raw_rails:
                    with self._lock:
                        self._rails_cache = (time.time(), raw_rails)
            except Exception:
                pass
            finally:
                with self._lock:
                    self._rails_swr_running = False

        threading.Thread(target=_bg, daemon=True, name="watch-rails-swr").start()

    def _fetch_rail(self, spec, lib_index, watchlist_ids):
        raw = self._fetch_rail_raw(spec)
        if not raw:
            return None
        enriched = self._enrich_rails([raw], lib_index, watchlist_ids)
        return enriched[0] if enriched else None

    def _upgrade_hero_item(self, item, cw_by_tmdb, cw_by_jf):
        hero = dict(item)
        bd = hero.get("backdrop")
        if hero.get("jellyfinItemId") and isinstance(bd, str) and bd.startswith("/pc/api/jellyfin/image/"):
            hero["backdrop"] = _jf_img_url(hero["jellyfinItemId"], "Backdrop", max_width=1280)
        elif isinstance(bd, str) and "/w780/" in bd:
            hero["backdrop"] = _tmdb_img(bd.replace("/w780/", "/original/"), size="w1280")

        # Enrich with live Continue Watching resume ticks if available
        mtype = hero.get("mediaType")
        tid = _safe_int(hero.get("id")) or 0
        jf_id = hero.get("jellyfinItemId")
        cw = None
        if tid > 0 and (mtype, tid) in cw_by_tmdb:
            cw = cw_by_tmdb[(mtype, tid)]
        elif jf_id and jf_id in cw_by_jf:
            cw = cw_by_jf[jf_id]

        if cw is not None:
            cw_pos = max(0, _safe_int(cw.get("positionTicks")) or 0)
            cw_run = max(0, _safe_int(cw.get("runtimeTicks")) or 0)
            if cw_pos > 0:
                hero["positionTicks"] = cw_pos
                if cw_run > 0:
                    hero["runtimeTicks"] = cw_run
                if cw.get("episodeLabel"):
                    hero["resumeEpisodeLabel"] = cw["episodeLabel"]
                if cw.get("jellyfinItemId"):
                    hero["resumeJellyfinItemId"] = cw["jellyfinItemId"]
        return hero

    def _pick_hero_items(self, recently_added, rails, continue_watching, watchlist_ids, limit=MAX_HERO_ITEMS):
        cw_by_tmdb = {}
        cw_by_jf = {}
        for cw in continue_watching or []:
            if not isinstance(cw, dict):
                continue
            pos = max(0, _safe_int(cw.get("positionTicks")) or 0)
            if pos <= 0:
                continue
            tid = _safe_int(cw.get("id")) or 0
            mt = cw.get("mediaType")
            if tid > 0 and mt in ("movie", "tv") and (mt, tid) not in cw_by_tmdb:
                cw_by_tmdb[(mt, tid)] = cw
            for key_id in (cw.get("seriesId"), cw.get("jellyfinItemId")):
                if key_id and key_id not in cw_by_jf:
                    cw_by_jf[key_id] = cw

        picked = []
        seen = set()

        def _dedupe_key(it):
            mt = it.get("mediaType") or "movie"
            tid = _safe_int(it.get("id")) or 0
            if tid > 0:
                return (mt, tid)
            jf_id = it.get("jellyfinItemId")
            if jf_id:
                return ("jf", jf_id)
            return ("title", mt, str(it.get("title") or "").strip().lower())

        def _try_add(it):
            if len(picked) >= limit or not isinstance(it, dict):
                return False
            k = _dedupe_key(it)
            if k in seen:
                return False
            seen.add(k)
            picked.append(self._upgrade_hero_item(it, cw_by_tmdb, cw_by_jf))
            return True

        trending = next((r["items"] for r in rails if r.get("id") == "trending"), [])

        # 1. Up to 3 best available Jellyfin library highlights with crisp backdrops & overview
        lib_added = 0
        for item in recently_added:
            if lib_added >= 3 or len(picked) >= limit:
                break
            if item.get("id", 0) > 0 and item.get("backdrop") and item.get("overview"):
                if _try_add(item):
                    lib_added += 1

        # 2. Trending items that are already available in Jellyfin with a backdrop
        for item in trending:
            if len(picked) >= limit:
                break
            if item.get("status") == "available" and item.get("backdrop"):
                _try_add(item)

        # 3. Top trending items with a backdrop & overview
        for item in trending:
            if len(picked) >= limit:
                break
            if item.get("backdrop") and item.get("overview"):
                _try_add(item)

        # 4. Any trending item with a backdrop
        for item in trending:
            if len(picked) >= limit:
                break
            if item.get("backdrop"):
                _try_add(item)

        # 5. Remaining recently added items with a backdrop
        for item in recently_added:
            if len(picked) >= limit:
                break
            if item.get("backdrop"):
                _try_add(item)

        # 6. Other rail items with a backdrop
        for r in rails:
            if len(picked) >= limit:
                break
            if r.get("id") == "trending":
                continue
            for item in r.get("items") or []:
                if len(picked) >= limit:
                    break
                if item.get("backdrop"):
                    _try_add(item)

        # 7. Fallbacks without strict backdrop requirement
        if not picked:
            for item in recently_added:
                if _try_add(item) and len(picked) >= limit:
                    break
        if not picked:
            for r in rails:
                for item in r.get("items") or []:
                    if _try_add(item) and len(picked) >= limit:
                        break
                if len(picked) >= limit:
                    break
        if not picked and continue_watching:
            for cw in continue_watching:
                if len(picked) >= limit:
                    break
                key = _watchlist_key(cw["mediaType"], cw["id"]) if cw.get("id", 0) > 0 else ""
                _try_add({
                    "id": cw["id"],
                    "mediaType": cw["mediaType"],
                    "title": cw["title"],
                    "year": cw.get("year"),
                    "overview": cw.get("episodeTitle") or "",
                    "poster": cw.get("poster"),
                    "backdrop": cw.get("backdrop"),
                    "voteAverage": None,
                    "status": "available",
                    "jellyfinItemId": cw.get("jellyfinItemId"),
                    "inWatchlist": key in watchlist_ids,
                    "genres": [],
                    "positionTicks": max(0, _safe_int(cw.get("positionTicks")) or 0),
                    "runtimeTicks": max(0, _safe_int(cw.get("runtimeTicks")) or 0),
                    "resumeEpisodeLabel": cw.get("episodeLabel"),
                    "resumeJellyfinItemId": cw.get("jellyfinItemId"),
                })

        return picked[:limit]

    def _pick_hero(self, recently_added, rails, continue_watching, watchlist_ids):
        items = self._pick_hero_items(recently_added, rails, continue_watching, watchlist_ids, limit=1)
        return items[0] if items else None

    def get_resume_state(self, media_type, tmdb_id):
        """Best-effort live Jellyfin enrichment for detail screens (resume, ClearLogo, mediaBadges, watched state)."""
        mt = "tv" if str(media_type or "").strip().lower() == "tv" else "movie"
        tid = _safe_int(tmdb_id)
        if not tid or tid <= 0:
            return None
        try:
            uid = self._jf_user_id(timeout=3)
            lib_index = self._library_index()
            jf_id = lib_index.get("by_tmdb", {}).get((mt, tid))
            if not jf_id:
                return None

            if mt == "movie":
                it = self._jf_get(
                    f"/Users/{uid}/Items/{jf_id}?Fields=UserData,RunTimeTicks,ImageTags,MediaSources,MediaStreams",
                    timeout=4,
                )
                if not isinstance(it, dict):
                    return None
                ud = it.get("UserData") if isinstance(it.get("UserData"), dict) else {}
                played = bool(ud.get("Played"))
                pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
                run_ticks = max(0, _safe_int(it.get("RunTimeTicks")) or 0)
                ms_list = it.get("MediaSources") if isinstance(it.get("MediaSources"), list) else []
                ms = ms_list[0] if ms_list and isinstance(ms_list[0], dict) else None
                res_dict = {
                    "jellyfinItemId": jf_id,
                    "played": played,
                    "logoUrl": _logo_url_from_item(it, jf_id),
                    "mediaBadges": extract_media_badges(ms, include_size=True),
                    "resumePositionTicks": pos_ticks,
                    "resumeRuntimeTicks": run_ticks,
                    "resumeJellyfinItemId": jf_id,
                    "resumeEpisodeLabel": None,
                    "resumeSeasonNumber": None,
                    "resumeEpisodeNumber": None,
                }
                summarized_ms = summarize_media_sources(ms_list)
                if len(summarized_ms) > 1:
                    res_dict["mediaSources"] = summarized_ms
                return res_dict

            # TV show: fetch series metadata (ClearLogo + watched) alongside Resume/NextUp episode
            def _fetch_series_meta():
                try:
                    return self._jf_get(f"/Users/{uid}/Items/{jf_id}?Fields=UserData,ImageTags", timeout=4)
                except Exception:
                    return None

            def _fetch_tv_episode():
                qs_res = urllib.parse.urlencode({
                    "ParentId": jf_id,
                    "IncludeItemTypes": "Episode",
                    "Recursive": "true",
                    "Limit": "1",
                    "Fields": "UserData,RunTimeTicks,MediaSources,MediaStreams",
                })
                rdata = self._jf_get(f"/Users/{uid}/Items/Resume?{qs_res}", timeout=4)
                ritems = rdata.get("Items") if isinstance(rdata, dict) else []
                ep = ritems[0] if isinstance(ritems, list) and ritems and isinstance(ritems[0], dict) else None
                if ep is None:
                    qs_nu = urllib.parse.urlencode({
                        "UserId": uid,
                        "SeriesId": jf_id,
                        "Limit": "1",
                        "Fields": "UserData,RunTimeTicks,MediaSources,MediaStreams",
                    })
                    ndata = self._jf_get(f"/Shows/NextUp?{qs_nu}", timeout=4)
                    nitems = ndata.get("Items") if isinstance(ndata, dict) else []
                    ep = nitems[0] if isinstance(nitems, list) and nitems and isinstance(nitems[0], dict) else None
                if ep is None:
                    qs_first = urllib.parse.urlencode({
                        "UserId": uid,
                        "Limit": "1",
                        "Fields": "UserData,RunTimeTicks,MediaSources,MediaStreams",
                    })
                    fdata = self._jf_get(f"/Shows/{jf_id}/Episodes?{qs_first}", timeout=4)
                    fitems = fdata.get("Items") if isinstance(fdata, dict) else []
                    ep = fitems[0] if isinstance(fitems, list) and fitems and isinstance(fitems[0], dict) else None
                    if ep is not None:
                        return ep, False
                return ep, True

            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                f_series = _submit_ctx(pool, _fetch_series_meta)
                f_ep = _submit_ctx(pool, _fetch_tv_episode)
                series_meta = f_series.result()
                try:
                    ep, is_resume_or_nextup = f_ep.result()
                except Exception:
                    ep, is_resume_or_nextup = None, False

            series_ud = series_meta.get("UserData") if isinstance(series_meta, dict) and isinstance(series_meta.get("UserData"), dict) else {}
            logo_url = _logo_url_from_item(series_meta, jf_id) if isinstance(series_meta, dict) else (
                _jf_img_url(jf_id, "Logo", max_width=600) if jf_id in (lib_index.get("has_logo") or ()) else None
            )
            ms_list = ep.get("MediaSources") if isinstance(ep, dict) and isinstance(ep.get("MediaSources"), list) else []
            ms = ms_list[0] if ms_list and isinstance(ms_list[0], dict) else None
            media_badges = extract_media_badges(ms, include_size=False)

            out = {
                "jellyfinItemId": jf_id,
                "played": bool(series_ud.get("Played")),
                "logoUrl": logo_url,
                "mediaBadges": media_badges,
                "resumePositionTicks": 0,
                "resumeRuntimeTicks": 0,
                "resumeJellyfinItemId": None,
                "resumeEpisodeLabel": None,
                "resumeSeasonNumber": None,
                "resumeEpisodeNumber": None,
            }
            if ep is not None and is_resume_or_nextup:
                ep_id = normalize_jf_id(ep.get("Id"))
                ud = ep.get("UserData") if isinstance(ep.get("UserData"), dict) else {}
                played = bool(ud.get("Played"))
                pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
                run_ticks = max(0, _safe_int(ep.get("RunTimeTicks")) or 0)
                sn = _safe_int(ep.get("ParentIndexNumber"))
                en = _safe_int(ep.get("IndexNumber"))
                if sn is not None and en is not None:
                    ep_label = f"S{sn} · E{en}"
                elif en is not None:
                    ep_label = f"E{en}"
                else:
                    ep_label = None
                out.update({
                    "resumePositionTicks": pos_ticks,
                    "resumeRuntimeTicks": run_ticks,
                    "resumeJellyfinItemId": ep_id,
                    "resumeEpisodeLabel": ep_label,
                    "resumeSeasonNumber": sn,
                    "resumeEpisodeNumber": en,
                })
            return out
        except Exception:
            return None

    # ------------------------------------------------------------------ Public API handlers

    def home(self, force_refresh=False):
        """GET /pc/api/watch/home"""
        user_key = self._active_user_key()
        now = time.time()
        wait_event = None
        my_event = None
        if not force_refresh:
            with self._lock:
                ts, cached = self._home_caches.get(user_key, (0.0, None))
                if cached is not None and (now - ts) < HOME_CACHE_TTL_SEC:
                    return 200, cached
                existing_ev = self._home_inflight_events.get(user_key)
                if existing_ev is not None:
                    wait_event = existing_ev
                else:
                    my_event = threading.Event()
                    self._home_inflight_events[user_key] = my_event

            if wait_event is not None:
                wait_event.wait(timeout=12.0)
                with self._lock:
                    ts, cached = self._home_caches.get(user_key, (0.0, None))
                    if cached is not None and (time.time() - ts) < HOME_CACHE_TTL_SEC:
                        return 200, cached
                # Leader failed or timed out; fall through and compute ourselves
                with self._lock:
                    if user_key not in self._home_inflight_events:
                        my_event = threading.Event()
                        self._home_inflight_events[user_key] = my_event

        try:
            with self._lock:
                generation = self._home_generations.setdefault(user_key, 0)
            watchlist_ids = self.watchlist.id_set(user=user_key)
            degraded = []

            # Step 1: fetch Jellyfin user + library index (fast, ~15-30ms) so rails & continueWatching can enrich accurately
            uid = None
            lib_index = {"by_tmdb": {}, "series_tmdb": {}, "total": 0}
            try:
                uid = self._jf_user_id(timeout=5)
                lib_index = self._library_index(force_refresh=force_refresh)
            except Exception:
                degraded.append("jellyfin")

            # Check split discovery rails cache (25m fresh TTL + SWR background refresh; bypassed on force_refresh)
            raw_rails = None
            rails_wait_event = None
            my_rails_event = None
            need_sync_rails = True
            trigger_swr = False
            if not force_refresh:
                now_r = time.time()
                with self._lock:
                    r_ts, r_cached = self._rails_cache
                    if r_cached is not None:
                        age = now_r - r_ts
                        if age < RAILS_CACHE_TTL_SEC:
                            raw_rails = r_cached
                            need_sync_rails = False
                        elif age < RAILS_CACHE_STALE_SEC:
                            raw_rails = r_cached
                            need_sync_rails = False
                            trigger_swr = True
                    if need_sync_rails:
                        if self._rails_inflight_event is not None:
                            rails_wait_event = self._rails_inflight_event
                        else:
                            my_rails_event = threading.Event()
                            self._rails_inflight_event = my_rails_event
                if trigger_swr:
                    self._trigger_rails_swr()

            # Step 2: concurrently fetch Continue Watching, Recently Added, Active Downloads, and (if needed) Seerr Rails
            continue_watching = []
            recently_added = []
            downloads = []
            rails_by_idx = {}

            pool = _http_pool.SHARED_EXECUTOR
            f_cw = _submit_ctx(pool, self._fetch_continue_watching, uid, lib_index["series_tmdb"]) if uid else None
            f_latest = _submit_ctx(pool, self._fetch_recently_added, uid, watchlist_ids) if uid else None
            f_dl = _submit_ctx(pool, self._fetch_active_downloads)
            rail_futures = None
            if need_sync_rails and rails_wait_event is None:
                rail_futures = {
                    idx: _submit_ctx(pool, self._fetch_rail_raw, spec)
                    for idx, spec in enumerate(HOME_RAIL_SPECS)
                }

            if f_cw is not None:
                try:
                    continue_watching = f_cw.result()
                except Exception:
                    degraded.append("continue_watching")

            if f_latest is not None:
                try:
                    recently_added = f_latest.result()
                except Exception:
                    degraded.append("recently_added")

            try:
                downloads = f_dl.result()
            except Exception:
                degraded.append("downloads")

            if rail_futures is not None:
                try:
                    for idx, fut in rail_futures.items():
                        try:
                            rail = fut.result()
                            if rail:
                                rails_by_idx[idx] = rail
                        except Exception:
                            degraded.append(HOME_RAIL_SPECS[idx]["id"])
                    raw_rails = [rails_by_idx[i] for i in sorted(rails_by_idx.keys())]
                    if raw_rails:
                        with self._lock:
                            self._rails_cache = (time.time(), raw_rails)
                finally:
                    if my_rails_event is not None:
                        with self._lock:
                            if self._rails_inflight_event is my_rails_event:
                                self._rails_inflight_event = None
                            my_rails_event.set()
            elif rails_wait_event is not None:
                rails_wait_event.wait(timeout=10.0)
                with self._lock:
                    raw_rails = self._rails_cache[1] or []

            rails = self._enrich_rails(raw_rails or [], lib_index, watchlist_ids)
            hero_items = self._pick_hero_items(recently_added, rails, continue_watching, watchlist_ids)
            hero = hero_items[0] if hero_items else None

            payload = {
                "hero": hero,
                "heroItems": hero_items,
                "continueWatching": continue_watching,
                "recentlyAdded": recently_added,
                "downloads": downloads,
                "rails": rails,
                "watchlistIds": sorted(watchlist_ids),
                "libraryCount": lib_index.get("total", 0),
                "ts": int(time.time()),
                "degraded": degraded,
            }
            with self._lock:
                # A stop may have invalidated this user's resume data during the upstream calls.
                if self._home_generations[user_key] == generation:
                    self._home_caches[user_key] = (time.time(), payload)
            return 200, payload
        finally:
            if my_event is not None:
                with self._lock:
                    if self._home_inflight_events.get(user_key) is my_event:
                        self._home_inflight_events.pop(user_key, None)
                    my_event.set()

    def discover(self, category="all", media_type=None, genre_id=None, network_id=None, page=1, sort=None):
        """GET /pc/api/watch/discover"""
        cat = str(category or "all").strip().lower()
        if cat not in ("all", "movies", "tv", "library", "watchlist", "genre", "network"):
            return 400, {"error": f"Unsupported discover category: {cat}"}

        page_num = max(1, min(50, _safe_int(page) or 1))
        mtype_param = str(media_type or "").strip().lower()
        mtype = mtype_param if mtype_param in ("movie", "tv") else None
        gid = _safe_int(genre_id)
        nid = _safe_int(network_id)
        sort_key = str(sort or "").strip().lower()

        watchlist_ids = self.watchlist.id_set(user=self._active_user_key())
        try:
            lib_index = self._library_index()
        except Exception:
            lib_index = {"by_tmdb": {}, "series_tmdb": {}, "total": 0}

        if cat == "library":
            return self._discover_library(mtype=mtype, page=page_num, sort=sort_key or "recent", watchlist_ids=watchlist_ids)

        if cat == "watchlist":
            return self._discover_watchlist(lib_index=lib_index, watchlist_ids=watchlist_ids)

        # Seerr-backed discovery
        seerr_sort = {
            "popular": "popularity.desc",
            "rating": "vote_average.desc",
            "recent": "first_air_date.desc" if (cat == "tv" or mtype == "tv") else "primary_release_date.desc",
        }.get(sort_key)

        params = {"page": str(page_num)}
        forced_type = None
        genres_type = None

        if cat == "all":
            path = f"/discover/trending?{urllib.parse.urlencode(params)}"
        elif cat == "movies":
            forced_type = "movie"
            genres_type = "movie"
            if gid and gid > 0:
                params["genre"] = str(gid)
            if seerr_sort:
                params["sortBy"] = seerr_sort
            path = f"/discover/movies?{urllib.parse.urlencode(params)}"
        elif cat == "tv":
            forced_type = "tv"
            genres_type = "tv"
            if gid and gid > 0:
                params["genre"] = str(gid)
            if nid and nid > 0:
                params["network"] = str(nid)
            if seerr_sort:
                params["sortBy"] = seerr_sort
            path = f"/discover/tv?{urllib.parse.urlencode(params)}"
        elif cat == "genre":
            if not gid or gid <= 0:
                return 400, {"error": "genreId required for category=genre"}
            target_mt = mtype or "movie"
            forced_type = target_mt
            genres_type = target_mt
            if target_mt == "tv" and gid == 16:
                params["sortBy"] = seerr_sort or "popularity.desc"
                params["genre"] = "16"
                params["language"] = "ja"
                path = f"/discover/tv?{urllib.parse.urlencode(params)}"
            else:
                seg = "tv" if target_mt == "tv" else "movies"
                path = f"/discover/{seg}/genre/{gid}?{urllib.parse.urlencode(params)}"
        else:  # network
            if not nid or nid <= 0:
                return 400, {"error": "networkId required for category=network"}
            forced_type = "tv"
            genres_type = "tv"
            path = f"/discover/tv/network/{nid}?{urllib.parse.urlencode(params)}"

        try:
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                f_data = pool.submit(self._seerr_get, path, 10)
                f_genres = pool.submit(self._get_genres, genres_type) if genres_type else None
                data = f_data.result()
                genres = f_genres.result() if f_genres else []
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Seerr discover failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Seerr discover failed: {e}", 240)}

        raw_results = data.get("results") if isinstance(data, dict) else []
        items = []
        for raw in raw_results if isinstance(raw_results, list) else []:
            norm = self._normalize_seerr_item(
                raw,
                forced_type=forced_type,
                lib_index=lib_index,
                watchlist_ids=watchlist_ids,
            )
            if norm:
                items.append(norm)

        return 200, {
            "category": cat,
            "page": _safe_int(data.get("page")) or page_num,
            "totalPages": _safe_int(data.get("totalPages")) or 1,
            "totalResults": _safe_int(data.get("totalResults")) or len(items),
            "items": items,
            "genres": genres,
        }

    def _normalize_box_set(self, it):
        if not isinstance(it, dict):
            return None
        jf_id = normalize_jf_id(it.get("Id"))
        if not jf_id:
            return None
        img_tags = it.get("ImageTags") if isinstance(it.get("ImageTags"), dict) else {}
        has_bd = bool(it.get("BackdropImageTags"))
        return {
            "id": jf_id,
            "name": _clip(it.get("Name") or "Collection", 160),
            "overview": _clip(it.get("Overview") or "", 400),
            "itemCount": max(0, _safe_int(it.get("ChildCount")) or 0),
            "poster": _jf_img_url(jf_id, "Primary", max_width=400) if img_tags.get("Primary") else None,
            "backdrop": _jf_img_url(jf_id, "Backdrop", max_width=780) if has_bd else None,
            "logoUrl": _jf_img_url(jf_id, "Logo", max_width=600) if img_tags.get("Logo") else None,
        }

    def _fetch_box_sets(self, uid):
        qs = urllib.parse.urlencode({
            "Recursive": "true",
            "IncludeItemTypes": "BoxSet",
            "Fields": "Overview,ChildCount,ImageTags,BackdropImageTags",
            "SortBy": "SortName",
            "SortOrder": "Ascending",
            "Limit": "100",
        })
        data = self._jf_get(f"/Users/{uid}/Items?{qs}", timeout=8)
        raw_items = data.get("Items") if isinstance(data, dict) else []
        out = []
        for raw in raw_items if isinstance(raw_items, list) else []:
            norm = self._normalize_box_set(raw)
            if norm:
                out.append(norm)
        return out

    def _discover_library(self, mtype=None, page=1, sort="recent", watchlist_ids=None):
        page_size = 30
        start_index = (page - 1) * page_size
        include_types = "Movie" if mtype == "movie" else ("Series" if mtype == "tv" else "Movie,Series")
        if sort == "title":
            sort_by, sort_order = "SortName", "Ascending"
        elif sort == "rating":
            sort_by, sort_order = "CommunityRating,SortName", "Descending"
        else:
            sort_by, sort_order = "DateCreated,SortName", "Descending"

        collections = []
        try:
            uid = self._jf_user_id(timeout=6)
            qs = urllib.parse.urlencode({
                "IncludeItemTypes": include_types,
                "Recursive": "true",
                "Fields": "ProviderIds,Overview,Genres,CommunityRating,ProductionYear,DateCreated,ImageTags,UserData,RunTimeTicks",
                "SortBy": sort_by,
                "SortOrder": sort_order,
                "StartIndex": str(start_index),
                "Limit": str(page_size),
            })
            if page == 1 and mtype != "tv":
                with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                    f_items = pool.submit(self._jf_get, f"/Users/{uid}/Items?{qs}", 8)
                    f_cols = pool.submit(self._fetch_box_sets, uid)
                    data = f_items.result()
                    try:
                        collections = f_cols.result()
                    except Exception:
                        collections = []
            else:
                data = self._jf_get(f"/Users/{uid}/Items?{qs}", timeout=8)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin library failed: {e}", 240)}

        raw_items = data.get("Items") if isinstance(data, dict) else []
        total = _safe_int(data.get("TotalRecordCount")) or len(raw_items or [])
        total_pages = max(1, (total + page_size - 1) // page_size)
        items = []
        for raw in raw_items or []:
            norm = self._normalize_jf_library_item(raw, watchlist_ids=watchlist_ids)
            if norm:
                items.append(norm)
        return 200, {
            "category": "library",
            "page": page,
            "totalPages": total_pages,
            "totalResults": total,
            "items": items,
            "genres": [],
            "collections": collections,
        }

    def _discover_watchlist(self, lib_index, watchlist_ids):
        saved = self.watchlist.list_items(user=self._active_user_key())
        items = []
        for entry in saved:
            tid = _safe_int(entry.get("id"))
            if not tid:
                continue
            mtype = "tv" if entry.get("mediaType") == "tv" else "movie"
            jf_id = lib_index.get("by_tmdb", {}).get((mtype, tid))
            status = "available" if jf_id else "none"
            items.append({
                "id": tid,
                "mediaType": mtype,
                "title": entry.get("title") or "Untitled",
                "year": _safe_int(entry.get("year")),
                "overview": entry.get("overview") or "",
                "poster": entry.get("poster") or (_jf_img_url(jf_id, "Primary", max_width=400) if jf_id else None),
                "backdrop": entry.get("backdrop") or (_jf_img_url(jf_id, "Backdrop", max_width=780) if jf_id else None),
                "voteAverage": _vote_avg(entry.get("voteAverage")),
                "status": status,
                "jellyfinItemId": jf_id,
                "inWatchlist": True,
                "genres": [],
            })
        return 200, {
            "category": "watchlist",
            "page": 1,
            "totalPages": 1,
            "totalResults": len(items),
            "items": items,
            "genres": [],
        }

    def get_watchlist(self):
        """GET /pc/api/watch/watchlist"""
        watchlist_ids = self.watchlist.id_set(user=self._active_user_key())
        try:
            lib_index = self._library_index()
        except Exception:
            lib_index = {"by_tmdb": {}, "series_tmdb": {}, "total": 0}
        code, res = self._discover_watchlist(lib_index=lib_index, watchlist_ids=watchlist_ids)
        if code != 200:
            return code, res
        return 200, {
            "items": res["items"],
            "ids": sorted(watchlist_ids),
            "count": len(res["items"]),
        }

    def update_watchlist(self, body):
        """POST /pc/api/watch/watchlist"""
        tid = _safe_int(body.get("id") if body.get("id") is not None else body.get("tmdbId"))
        if not tid or tid <= 0:
            return 400, {"error": "Valid id (tmdbId) is required"}
        raw_mt = str(body.get("mediaType") or "movie").strip().lower()
        if raw_mt not in ("movie", "tv"):
            return 400, {"error": "mediaType must be movie or tv"}
        action = str(body.get("action") or "toggle").strip().lower()
        if action not in ("toggle", "add", "remove"):
            return 400, {"error": "action must be toggle, add, or remove"}

        meta = {
            "title": body.get("title"),
            "year": body.get("year"),
            "poster": body.get("poster"),
            "backdrop": body.get("backdrop"),
            "overview": body.get("overview"),
            "voteAverage": body.get("voteAverage"),
        }
        # Best-effort metadata enrichment from Seerr when adding without a title
        if action != "remove" and not str(meta.get("title") or "").strip():
            try:
                code, detail = self._seerr_client_fn().details(raw_mt, tid)
                if code == 200 and isinstance(detail, dict):
                    meta["title"] = detail.get("title")
                    meta["year"] = detail.get("year")
                    meta["poster"] = detail.get("poster")
                    meta["backdrop"] = detail.get("backdrop")
                    meta["overview"] = detail.get("overview")
                    meta["voteAverage"] = detail.get("voteAverage")
            except Exception:
                pass

        in_list, count, ids = self.watchlist.mutate(tid, raw_mt, action=action, meta=meta, user=self._active_user_key())
        self.invalidate_caches(user=self._active_user_key())
        return 200, {"ok": True, "inWatchlist": in_list, "count": count, "ids": ids}

    def episodes(self, tmdb_id_raw, season_raw):
        """GET /pc/api/watch/episodes?tmdbId=<id>&season=<n>"""
        tmdb_id = _safe_int(tmdb_id_raw)
        season_num = _safe_int(season_raw)
        if not tmdb_id or tmdb_id <= 0:
            return 400, {"error": "Valid tmdbId is required"}
        if season_num is None or season_num < 0:
            return 400, {"error": "Valid season number is required"}

        def _fetch_seerr_season():
            return self._seerr_get(f"/tv/{tmdb_id}/season/{season_num}", timeout=10)

        def _fetch_jf_episodes():
            uid = self._jf_user_id(timeout=5)
            lib_index = self._library_index()
            series_id = lib_index.get("by_tmdb", {}).get(("tv", tmdb_id))
            if not series_id:
                # Direct Jellyfin lookup in case the show was added within the index cache TTL
                qs_s = urllib.parse.urlencode({
                    "Recursive": "true",
                    "IncludeItemTypes": "Series",
                    "AnyProviderIdEquals": f"tmdb.{tmdb_id}",
                    "Fields": "ProviderIds",
                })
                sdata = self._jf_get(f"/Items?{qs_s}", timeout=6)
                sitems = sdata.get("Items") if isinstance(sdata, dict) else []
                matched = _match_item_by_tmdb(sitems, tmdb_id)
                if matched:
                    series_id = str(matched["Id"])
            if not series_id:
                return None, []
            qs_e = urllib.parse.urlencode({
                "UserId": uid,
                "Season": str(season_num),
                "Fields": "Overview,UserData,RunTimeTicks,ProviderIds,ImageTags",
            })
            edata = self._jf_get(f"/Shows/{series_id}/Episodes?{qs_e}", timeout=8)
            eps = edata.get("Items") if isinstance(edata, dict) else []
            return series_id, (eps if isinstance(eps, list) else [])

        seerr_data = None
        seerr_err = None
        series_jf_id = None
        jf_eps_raw = []

        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            f_seerr = _submit_ctx(pool, _fetch_seerr_season)
            f_jf = _submit_ctx(pool, _fetch_jf_episodes)
            try:
                seerr_data = f_seerr.result()
            except Exception as e:
                seerr_err = e
            try:
                series_jf_id, jf_eps_raw = f_jf.result()
            except Exception:
                series_jf_id, jf_eps_raw = None, []

        if seerr_data is None and not jf_eps_raw:
            msg = f"Failed to load episodes: {seerr_err}" if seerr_err else "Season not found"
            return 502 if seerr_err else 404, {"error": _clip(msg, 240)}

        jf_by_ep = {}
        for ep in jf_eps_raw:
            if not isinstance(ep, dict):
                continue
            en = _safe_int(ep.get("IndexNumber"))
            if en is None:
                continue
            jf_by_ep[en] = ep

        episodes_out = []
        seen_ep_nums = set()

        seerr_eps = seerr_data.get("episodes") if isinstance(seerr_data, dict) else []
        for raw in seerr_eps if isinstance(seerr_eps, list) else []:
            if not isinstance(raw, dict):
                continue
            en = _safe_int(raw.get("episodeNumber"))
            if en is None:
                continue
            seen_ep_nums.add(en)
            jf_ep = jf_by_ep.get(en)
            episodes_out.append(self._merge_episode(season_num, en, raw, jf_ep, series_jf_id))

        # Include any Jellyfin-only episodes that TMDB/Seerr didn't return
        for en in sorted(jf_by_ep.keys()):
            if en in seen_ep_nums:
                continue
            episodes_out.append(self._merge_episode(season_num, en, None, jf_by_ep[en], series_jf_id))

        episodes_out.sort(key=lambda e: e["episodeNumber"])
        available_count = sum(1 for e in episodes_out if e["available"])
        season_name = (
            (seerr_data.get("name") if isinstance(seerr_data, dict) else None)
            or (f"Specials" if season_num == 0 else f"Season {season_num}")
        )
        return 200, {
            "tmdbId": tmdb_id,
            "seasonNumber": season_num,
            "name": _clip(season_name, 120),
            "overview": _clip((seerr_data.get("overview") if isinstance(seerr_data, dict) else "") or "", 400),
            "seriesJellyfinId": series_jf_id,
            "availableCount": available_count,
            "totalCount": len(episodes_out),
            "episodes": episodes_out,
        }

    def _merge_episode(self, season_num, ep_num, seerr_ep, jf_ep, series_jf_id):
        seerr_ep = seerr_ep if isinstance(seerr_ep, dict) else {}
        jf_ep = jf_ep if isinstance(jf_ep, dict) else None

        jf_id = None
        played = False
        progress_pct = 0.0
        pos_ticks = 0
        run_ticks = 0
        jf_runtime_min = None

        if jf_ep is not None:
            raw_id = str(jf_ep.get("Id") or "").strip()
            if JELLYFIN_ITEM_ID_RE.match(raw_id):
                jf_id = raw_id
            ud = jf_ep.get("UserData") if isinstance(jf_ep.get("UserData"), dict) else {}
            played = bool(ud.get("Played"))
            pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
            run_ticks = max(0, _safe_int(jf_ep.get("RunTimeTicks")) or 0)
            pct = 0.0 if played else _safe_float(ud.get("PlayedPercentage"))
            if pct is None and run_ticks > 0 and pos_ticks > 0:
                pct = (pos_ticks / run_ticks) * 100.0
            progress_pct = round(max(0.0, min(100.0, pct or 0.0)), 1)
            if run_ticks > 0:
                jf_runtime_min = max(1, int(round(run_ticks / TICKS_PER_SEC / 60.0)))

        still = _tmdb_img(seerr_ep.get("stillPath"), size="w500")
        if not still and jf_id:
            still = _jf_img_url(jf_id, "Primary", series_id=series_jf_id, max_width=500)

        runtime_min = _safe_int(seerr_ep.get("runtime")) or jf_runtime_min
        name = seerr_ep.get("name") or (jf_ep.get("Name") if jf_ep else None) or f"Episode {ep_num}"
        overview = seerr_ep.get("overview") or (jf_ep.get("Overview") if jf_ep else None) or ""
        air_date = seerr_ep.get("airDate") or None

        return {
            "episodeNumber": ep_num,
            "seasonNumber": season_num,
            "name": _clip(name, 160),
            "overview": _clip(overview, 320),
            "airDate": air_date,
            "still": still,
            "runtimeMinutes": runtime_min,
            "voteAverage": _vote_avg(seerr_ep.get("voteAverage")),
            "available": jf_id is not None,
            "jellyfinItemId": jf_id,
            "played": played,
            "progressPct": progress_pct,
            "positionTicks": pos_ticks,
            "runtimeTicks": run_ticks,
        }

    def downloads(self, tmdb_id_raw=None, media_type_raw=None):
        """GET /pc/api/watch/downloads"""
        tid = _safe_int(tmdb_id_raw) if tmdb_id_raw else None
        mt_raw = str(media_type_raw or "").strip().lower()
        mt = mt_raw if mt_raw in ("movie", "tv") else None
        items = self._fetch_active_downloads(filter_tmdb=tid, filter_media_type=mt)
        return 200, {"items": items, "ts": int(time.time())}

    # ------------------------------------------------------------------ Power Pack (v2.5.0)

    def set_watched(self, body):
        """POST /pc/api/watch/watched"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}
        item_id = normalize_jf_id(body.get("jellyfinItemId"))
        if not item_id:
            return 400, {"error": "Valid jellyfinItemId is required"}
        played = body.get("played")
        if not isinstance(played, bool):
            return 400, {"error": "played must be true or false"}

        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        method = "POST" if played else "DELETE"
        try:
            self._jf_request(
                method,
                f"/Users/{uid}/PlayedItems/{item_id}",
                body=None,
                timeout=8,
                include_client_meta=True,
            )
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Jellyfin item not found"}
            return 502, {"error": f"Jellyfin watched update failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin watched update failed: {e}", 240)}

        self.invalidate_caches(user=self._active_user_key())
        return 200, {"ok": True, "jellyfinItemId": item_id, "played": played}

    def surprise_me(self):
        """GET /pc/api/watch/surprise"""
        watchlist_ids = self.watchlist.id_set(user=self._active_user_key())
        try:
            uid = self._jf_user_id(timeout=5)
            qs = urllib.parse.urlencode({
                "IncludeItemTypes": "Movie",
                "Recursive": "true",
                "Fields": "ProviderIds,Overview,Genres,CommunityRating,ProductionYear,RunTimeTicks,UserData,ImageTags",
                "Limit": "500",
            })
            data = self._jf_get(f"/Users/{uid}/Items?{qs}", timeout=8)
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Jellyfin surprise lookup failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin surprise lookup failed: {e}", 240)}

        raw_items = data.get("Items") if isinstance(data, dict) else []
        movies = []
        for raw in raw_items if isinstance(raw_items, list) else []:
            norm = self._normalize_jf_library_item(raw, watchlist_ids=watchlist_ids, hero_quality=True)
            if norm and norm.get("mediaType") == "movie":
                movies.append(norm)

        if not movies:
            return 404, {"error": "No movies found in Jellyfin library"}

        unwatched = [m for m in movies if not m.get("played")]
        # Prefer items with valid TMDB ID so tapping opens rich Detail screen seamlessly
        unwatched_with_tmdb = [m for m in unwatched if (m.get("id") or 0) > 0]
        all_with_tmdb = [m for m in movies if (m.get("id") or 0) > 0]
        pool = unwatched_with_tmdb or unwatched or all_with_tmdb or movies
        chosen = random.choice(pool)
        return 200, {
            "item": chosen,
            "unwatchedCount": len(unwatched),
            "totalMovies": len(movies),
        }

    def list_collections(self):
        """GET /pc/api/watch/collections"""
        try:
            uid = self._jf_user_id(timeout=5)
            cols = self._fetch_box_sets(uid)
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Jellyfin collections failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin collections failed: {e}", 240)}
        return 200, {"collections": cols, "count": len(cols)}

    def collection_items(self, box_set_id_raw):
        """GET /pc/api/watch/collections/{boxSetId}"""
        box_id = normalize_jf_id(box_set_id_raw)
        if not box_id:
            return 400, {"error": "Valid collection ID is required"}
        watchlist_ids = self.watchlist.id_set(user=self._active_user_key())
        try:
            uid = self._jf_user_id(timeout=5)
            qs_children = urllib.parse.urlencode({
                "ParentId": box_id,
                "Fields": "ProviderIds,Overview,Genres,CommunityRating,ProductionYear,RunTimeTicks,UserData,ImageTags",
                "SortBy": "PremiereDate,ProductionYear,SortName",
                "SortOrder": "Ascending",
                "Limit": "200",
            })
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                f_meta = pool.submit(
                    self._jf_get,
                    f"/Users/{uid}/Items/{box_id}?Fields=Overview,ChildCount,ImageTags,BackdropImageTags",
                    8,
                )
                f_kids = pool.submit(self._jf_get, f"/Users/{uid}/Items?{qs_children}", 8)
                meta_raw = f_meta.result()
                kids_raw = f_kids.result()
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Collection not found"}
            return 502, {"error": f"Jellyfin collection lookup failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin collection lookup failed: {e}", 240)}

        col_meta = self._normalize_box_set(meta_raw)
        if not col_meta:
            return 404, {"error": "Collection not found"}

        raw_kids = kids_raw.get("Items") if isinstance(kids_raw, dict) else []
        items = []
        for raw in raw_kids if isinstance(raw_kids, list) else []:
            norm = self._normalize_jf_library_item(raw, watchlist_ids=watchlist_ids)
            if norm:
                items.append(norm)
        if col_meta["itemCount"] == 0 and items:
            col_meta["itemCount"] = len(items)
        return 200, {"collection": col_meta, "items": items}

    def search_subtitles(self, jellyfin_item_id_raw, language_raw="eng"):
        """GET /pc/api/watch/subtitles/search?jellyfinItemId=<id>&language=eng"""
        item_id = normalize_jf_id(jellyfin_item_id_raw)
        if not item_id:
            return 400, {"error": "Valid jellyfinItemId is required"}
        lang = str(language_raw or "eng").strip().lower()
        if not re.fullmatch(r"[a-z]{2,3}", lang):
            lang = "eng"

        try:
            raw_results = self._jf_get(f"/Items/{item_id}/RemoteSearch/Subtitles/{lang}", timeout=15)
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Jellyfin item not found"}
            return 502, {"error": f"Jellyfin subtitle search failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin subtitle search failed: {e}", 240)}

        results = []
        for entry in raw_results if isinstance(raw_results, list) else []:
            if not isinstance(entry, dict):
                continue
            sid = str(entry.get("Id") or "").strip()
            if not sid:
                continue
            raw_hi = entry.get("IsHearingImpaired")
            is_hi = bool(raw_hi) if isinstance(raw_hi, bool) else None
            results.append({
                "id": sid,
                "name": _clip(entry.get("Name") or "Subtitle", 180),
                "format": str(entry.get("Format") or "").strip().lower(),
                "language": str(entry.get("ThreeLetterISOLanguageName") or entry.get("Language") or lang).strip().lower(),
                "downloadCount": _safe_int(entry.get("DownloadCount")),
                "communityRating": _vote_avg(entry.get("CommunityRating")),
                "isHashMatch": bool(entry.get("IsHashMatch")),
                "isHearingImpaired": is_hi,
                "providerName": _clip(entry.get("ProviderName") or "", 60),
            })

        results.sort(
            key=lambda s: (
                0 if s["isHashMatch"] else 1,
                -(s["downloadCount"] or 0),
                -(s["communityRating"] or 0.0),
                s["name"].lower(),
            )
        )
        media_file_name = None
        try:
            meta = self.get_tv_item_metadata(item_id, use_cache=True)
            media_file_name = meta.get("fileName")
        except Exception:
            media_file_name = None

        return 200, {
            "jellyfinItemId": item_id,
            "language": lang,
            "mediaFileName": media_file_name,
            "results": results[:25],
        }

    def download_subtitle(self, body):
        """POST /pc/api/watch/subtitles/download"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}
        item_id = normalize_jf_id(body.get("jellyfinItemId"))
        if not item_id:
            return 400, {"error": "Valid jellyfinItemId is required"}
        sub_id = str(body.get("subtitleId") or "").strip()
        if not sub_id or len(sub_id) > 512:
            return 400, {"error": "Valid subtitleId is required"}
        raw_req_ms_id = str(body.get("mediaSourceId") or "").strip()
        req_ms_id = raw_req_ms_id if (raw_req_ms_id and JELLYFIN_MEDIA_SOURCE_ID_RE.match(raw_req_ms_id)) else None

        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        def _stat_sub(path_str):
            if not path_str:
                return None, None
            try:
                st = os.stat(path_str)
                return int(st.st_mtime_ns), int(st.st_size)
            except OSError:
                return None, None

        def _subtitle_snapshot(it):
            if not isinstance(it, dict):
                return set(), {}
            streams = _get_media_streams(it, media_source_id=req_ms_id)
            indices = set()
            ext_sigs = {}
            for st in streams:
                if isinstance(st, dict) and str(st.get("Type") or "") == "Subtitle":
                    idx = _safe_int(st.get("Index"))
                    if idx is not None:
                        indices.add(idx)
                        if bool(st.get("IsExternal")):
                            p = str(st.get("Path") or "").strip()
                            mtime_ns, size = _stat_sub(p)
                            ext_sigs[idx] = (p, mtime_ns, size)
            return indices, ext_sigs

        def _find_overwritten_externals(cur_ext_sigs, before_ext_sigs):
            changed = []
            for idx, (p, mtime_ns, size) in cur_ext_sigs.items():
                prev = before_ext_sigs.get(idx)
                if prev is None:
                    continue
                prev_p, prev_mtime, prev_size = prev
                if p != prev_p:
                    changed.append((mtime_ns or 0, idx, p))
                elif (mtime_ns is not None or size is not None) and (mtime_ns != prev_mtime or size != prev_size):
                    changed.append((mtime_ns or 0, idx, p))
            changed.sort(key=lambda item: item[0], reverse=True)
            return changed

        prev_indices = set()
        prev_ext_sigs = {}
        try:
            before_item = self._jf_get(
                f"/Users/{uid}/Items/{item_id}?{urllib.parse.urlencode({'Fields': 'MediaSources,MediaStreams,Path'})}",
                timeout=5,
            )
            prev_indices, prev_ext_sigs = _subtitle_snapshot(before_item)
        except Exception:
            prev_indices = set()
            prev_ext_sigs = {}

        quoted_sub = urllib.parse.quote(sub_id, safe="")
        try:
            self._jf_request(
                "POST",
                f"/Items/{item_id}/RemoteSearch/Subtitles/{quoted_sub}",
                body=None,
                timeout=15,
                include_client_meta=True,
            )
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Subtitle or Jellyfin item not found"}
            return 502, {"error": f"Jellyfin subtitle download failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin subtitle download failed: {e}", 240)}

        def _download_detected(it):
            cur_indices, cur_ext_sigs = _subtitle_snapshot(it)
            if prev_indices:
                if cur_indices - prev_indices:
                    return True
                if _find_overwritten_externals(cur_ext_sigs, prev_ext_sigs):
                    return True
                return False
            return bool(cur_indices)

        # Refresh item metadata on Jellyfin and wait for the new or overwritten external subtitle stream
        # (wakes immediately on ItemUpdated webhook / LibraryChanged WebSocket event).
        fields = "MediaSources,MediaStreams,Path,Overview,ProviderIds,ImageTags,ParentBackdropItemId,SeriesId"
        item = self.refresh_item_and_wait(
            item_id,
            uid=uid,
            predicate=_download_detected,
            timeout=6.0,
            fields=fields,
        )

        subtitle_tracks = []
        added_track_index = None
        changed_sub_path = None
        if isinstance(item, dict) and item.get("Id"):
            ms = _select_media_source(item, media_source_id=req_ms_id)
            ctx = self._extract_item_media_context(uid, item, ms)
            subtitle_tracks = ctx["subtitleTracks"]
            _, cur_ext_sigs = _subtitle_snapshot(item)
            new_tracks = [t for t in subtitle_tracks if t.get("index") not in prev_indices]
            ext_new = [t for t in new_tracks if t.get("isExternal")]
            chosen = (ext_new[0] if ext_new else (new_tracks[0] if new_tracks else None))
            if chosen is not None:
                added_track_index = chosen.get("index")
                if added_track_index in cur_ext_sigs:
                    changed_sub_path = cur_ext_sigs[added_track_index][0] or None
            else:
                overwritten = _find_overwritten_externals(cur_ext_sigs, prev_ext_sigs)
                if overwritten:
                    _, ov_idx, ov_path = overwritten[0]
                    added_track_index = ov_idx
                    changed_sub_path = ov_path or None

        # Remove any stale `.orig` backup when a subtitle file is freshly downloaded/overwritten
        version_token = None
        if changed_sub_path:
            orig_path = _subsync_mod.backup_path_for(changed_sub_path)
            if os.path.isfile(orig_path):
                try:
                    with _subsync_mod.path_lock(changed_sub_path):
                        if os.path.isfile(orig_path):
                            os.unlink(orig_path)
                except OSError:
                    pass
            mtime_ns, _ = _stat_sub(changed_sub_path)
            if mtime_ns is not None:
                version_token = str(mtime_ns)

        if version_token is None:
            version_token = str(int(time.time() * 1000))

        self.invalidate_tv_item_metadata(item_id)

        pushed_sessions = self._push_subtitle_to_active_sessions(
            item_id,
            added_track_index,
            reload=True,
            version_token=version_token,
        )

        return 200, {
            "ok": True,
            "jellyfinItemId": item_id,
            "subtitleId": sub_id,
            "addedTrackIndex": added_track_index,
            "subtitleTracks": subtitle_tracks,
            "pushedSessions": pushed_sessions,
        }

    def _push_subtitle_to_active_sessions(self, item_id, stream_index, reload=True, version_token=None):
        """Best-effort push SetSubtitleStreamIndex (with Reload/Version) to active Jellyfin sessions playing item_id."""
        if stream_index is None or isinstance(stream_index, bool):
            return []
        try:
            idx = int(stream_index)
        except (TypeError, ValueError):
            return []
        if idx < 0:
            return []
        target_norm = normalize_jf_id(item_id)
        if not target_norm:
            return []
        target_lower = target_norm.lower()

        try:
            sessions = self._jf_get("/Sessions", timeout=4)
        except Exception:
            return []
        if not isinstance(sessions, list):
            return []

        cmd_args = {"Index": str(idx)}
        if reload:
            cmd_args["Reload"] = "true"
            cmd_args["Version"] = str(version_token if version_token is not None else int(time.time() * 1000))

        pushed = []
        for sess in sessions:
            if not isinstance(sess, dict):
                continue
            sid = str(sess.get("Id") or "").strip()
            if not sid:
                continue
            if str(sess.get("DeviceId") or "").strip() == PLAYER_DEVICE_ID:
                continue
            if sess.get("SupportsRemoteControl") is False:
                continue
            supported_cmds = sess.get("SupportedCommands")
            if not isinstance(supported_cmds, list) or not any(
                isinstance(c, str) and c == "SetSubtitleStreamIndex" for c in supported_cmds
            ):
                continue

            now_item = sess.get("NowPlayingItem")
            if not isinstance(now_item, dict):
                continue
            playing_norm = normalize_jf_id(now_item.get("Id"))
            if not playing_norm or playing_norm.lower() != target_lower:
                continue

            sid_quoted = urllib.parse.quote(sid, safe="")
            try:
                self._jf_request(
                    "POST",
                    f"/Sessions/{sid_quoted}/Command",
                    body={
                        "Name": "SetSubtitleStreamIndex",
                        "Arguments": dict(cmd_args),
                    },
                    timeout=4,
                )
                label = str(sess.get("DeviceName") or sess.get("Client") or sid).strip()
                pushed.append(label)
            except Exception:
                continue
        return pushed

    # ------------------------------------------------------------------ Phase 2: Native Playback & Offline Downloads

    def _resolve_playable_item_id(self, uid, jellyfin_item_id=None, tmdb_id=None, media_type=None, season=None, episode=None):
        """Resolve a playable Jellyfin Movie or Episode item ID."""
        raw_id = normalize_jf_id(jellyfin_item_id)
        if raw_id:
            # Verify whether the provided ID is a Series; if so, pick NextUp or first Episode
            try:
                it = self._jf_get(f"/Users/{uid}/Items/{raw_id}", timeout=6)
                if isinstance(it, dict) and str(it.get("Type") or "") == "Series":
                    ep_id = self._resolve_series_episode_id(uid, raw_id, season=season, episode=episode)
                    if ep_id:
                        return ep_id
            except Exception:
                pass
            return raw_id

        tid = _safe_int(tmdb_id)
        if not tid or tid <= 0:
            return None

        mt = "tv" if str(media_type or "").strip().lower() in ("tv", "series", "episode") else "movie"
        lib_index = {}
        try:
            lib_index = self._library_index()
        except Exception:
            lib_index = {"by_tmdb": {}, "series_tmdb": {}, "total": 0}

        jf_id = lib_index.get("by_tmdb", {}).get((mt, tid))
        if not jf_id:
            include_type = "Series" if mt == "tv" else "Movie"
            qs = urllib.parse.urlencode({
                "Recursive": "true",
                "IncludeItemTypes": include_type,
                "AnyProviderIdEquals": f"tmdb.{tid}",
                "Fields": "ProviderIds",
            })
            data = self._jf_get(f"/Items?{qs}", timeout=6)
            items = data.get("Items") if isinstance(data, dict) else []
            matched = _match_item_by_tmdb(items, tid)
            if matched:
                jf_id = normalize_jf_id(matched["Id"])

        if not jf_id:
            return None
        if mt == "tv":
            return self._resolve_series_episode_id(uid, jf_id, season=season, episode=episode)
        return jf_id

    def _resolve_series_episode(self, uid, series_id, season=None, episode=None):
        """Resolve a TV series to (episode_id, resume_position_ticks).
        Prefers explicit season/episode if provided, then an in-progress (resumable) episode
        of the series, then NextUp (with EnableResumable=true), then the first episode."""
        norm_series_id = normalize_jf_id(series_id)

        def _extract_ep_resume(ep):
            if not isinstance(ep, dict):
                return None, None
            eid = normalize_jf_id(ep.get("Id"))
            if not eid:
                return None, None
            ud = ep.get("UserData") if isinstance(ep.get("UserData"), dict) else {}
            played = bool(ud.get("Played"))
            pos_ticks = 0 if played else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)
            return eid, (pos_ticks if pos_ticks > 0 else None)

        sn = _safe_int(season)
        en = _safe_int(episode)
        if sn is not None and en is not None:
            qs = urllib.parse.urlencode({"UserId": uid, "Season": str(sn), "Fields": "UserData"})
            edata = self._jf_get(f"/Shows/{series_id}/Episodes?{qs}", timeout=6)
            for ep in (edata.get("Items") if isinstance(edata, dict) else []) or []:
                if isinstance(ep, dict) and _safe_int(ep.get("IndexNumber")) == en:
                    eid, pos_ticks = _extract_ep_resume(ep)
                    if eid:
                        return eid, pos_ticks

        # Prefer an in-progress (resumable) episode of this series first
        try:
            qs_res = urllib.parse.urlencode({
                "ParentId": series_id,
                "IncludeItemTypes": "Episode",
                "Recursive": "true",
                "Limit": "1",
                "Fields": "UserData",
            })
            rdata = self._jf_get(f"/Users/{uid}/Items/Resume?{qs_res}", timeout=6)
            ritems = rdata.get("Items") if isinstance(rdata, dict) else []
            for ep in ritems if isinstance(ritems, list) else []:
                if not isinstance(ep, dict):
                    continue
                ep_type = str(ep.get("Type") or "").strip()
                if ep_type and ep_type != "Episode":
                    continue
                ep_series = normalize_jf_id(ep.get("SeriesId"))
                if ep_series and norm_series_id and ep_series != norm_series_id:
                    continue
                eid, pos_ticks = _extract_ep_resume(ep)
                if eid:
                    return eid, pos_ticks
        except Exception:
            pass

        # Next, try NextUp for this series (including resumable episodes if Jellyfin returns them)
        try:
            qs_nu = urllib.parse.urlencode({
                "UserId": uid,
                "SeriesId": series_id,
                "Limit": "1",
                "EnableResumable": "true",
                "Fields": "UserData",
            })
            nu = self._jf_get(f"/Shows/NextUp?{qs_nu}", timeout=6)
            nu_items = nu.get("Items") if isinstance(nu, dict) else []
            for ep in nu_items if isinstance(nu_items, list) else []:
                if not isinstance(ep, dict):
                    continue
                ep_series = normalize_jf_id(ep.get("SeriesId"))
                if ep_series and norm_series_id and ep_series != norm_series_id:
                    continue
                eid, pos_ticks = _extract_ep_resume(ep)
                if eid:
                    return eid, pos_ticks
        except Exception:
            pass

        # Fallback: first episode of the series
        qs_all = urllib.parse.urlencode({"UserId": uid, "Limit": "50", "Fields": "UserData"})
        all_eps = self._jf_get(f"/Shows/{series_id}/Episodes?{qs_all}", timeout=6)
        ep_items = all_eps.get("Items") if isinstance(all_eps, dict) else []
        for ep in ep_items if isinstance(ep_items, list) else []:
            eid, pos_ticks = _extract_ep_resume(ep)
            if eid:
                return eid, pos_ticks
        return None, None

    def _resolve_series_episode_id(self, uid, series_id, season=None, episode=None):
        ep_id, _ = self._resolve_series_episode(uid, series_id, season=season, episode=episode)
        return ep_id

    def _build_hls_url(self, item_id, media_source_id, play_session_id, max_bitrate, max_width=None, audio_bitrate=192_000, audio_stream_index=None):
        eff_audio = min(int(audio_bitrate or 192_000), max(64_000, int(max_bitrate) // 4))
        video_bitrate = max(300_000, int(max_bitrate) - eff_audio)
        params = {
            "MediaSourceId": media_source_id,
            "VideoCodec": "h264",
            "AudioCodec": "aac",
            "VideoBitrate": str(video_bitrate),
            "AudioBitrate": str(eff_audio),
            "SegmentContainer": "ts",
            "SegmentLength": "6",
            "MinSegments": "2",
            "PlaySessionId": play_session_id,
            "DeviceId": PLAYER_DEVICE_ID,
            "TranscodingMaxAudioChannels": "2",
            "RequireAvc": "false",
            "EnableAudioVbrEncoding": "true",
        }
        if max_width:
            params["MaxWidth"] = str(int(max_width))
        if audio_stream_index is not None:
            params["AudioStreamIndex"] = str(int(audio_stream_index))
        return f"/pc/api/watch/stream/{item_id}/master.m3u8?{urllib.parse.urlencode(params)}"

    def _find_next_episode(self, uid, series_id, current_item_id, current_season, current_episode):
        if not series_id:
            return None
        try:
            qs = urllib.parse.urlencode({
                "UserId": uid,
                "Fields": "ImageTags,Overview,RunTimeTicks",
            })
            data = self._jf_get(f"/Shows/{series_id}/Episodes?{qs}", timeout=6)
            raw_eps = data.get("Items") if isinstance(data, dict) else []
            if not isinstance(raw_eps, list) or not raw_eps:
                return None

            # Sort regular seasons before specials (or keep Jellyfin order)
            def _sort_key(ep):
                sn = _safe_int(ep.get("ParentIndexNumber"))
                en = _safe_int(ep.get("IndexNumber"))
                return (1 if sn == 0 else 0, sn if sn is not None else 9999, en if en is not None else 9999)

            eps = [ep for ep in raw_eps if isinstance(ep, dict) and normalize_jf_id(ep.get("Id"))]
            eps.sort(key=_sort_key)

            next_ep = None
            for idx, ep in enumerate(eps):
                eid = normalize_jf_id(ep.get("Id"))
                if eid == current_item_id:
                    if idx + 1 < len(eps):
                        next_ep = eps[idx + 1]
                    break
            if next_ep is None and current_season is not None and current_episode is not None:
                for ep in eps:
                    sn = _safe_int(ep.get("ParentIndexNumber"))
                    en = _safe_int(ep.get("IndexNumber"))
                    if sn is None or en is None or sn == 0:
                        continue
                    if (sn == current_season and en > current_episode) or sn > current_season:
                        next_ep = ep
                        break

            if next_ep is None:
                return None
            nid = normalize_jf_id(next_ep.get("Id"))
            img_tags = next_ep.get("ImageTags") if isinstance(next_ep.get("ImageTags"), dict) else {}
            still_url = (
                _jf_img_url(nid, "Primary", series_id=series_id, max_width=720)
                if img_tags.get("Primary")
                else _jf_img_url(series_id, "Backdrop", max_width=720)
            )
            return {
                "jellyfinItemId": nid,
                "title": _clip(next_ep.get("Name") or "Next episode", 160),
                "seasonNumber": _safe_int(next_ep.get("ParentIndexNumber")),
                "episodeNumber": _safe_int(next_ep.get("IndexNumber")),
                "stillUrl": still_url,
            }
        except Exception:
            return None

    def _extract_item_media_context(self, uid, item, media_source):
        item_id = normalize_jf_id(item.get("Id"))
        itype = str(item.get("Type") or "")
        is_episode = itype == "Episode"
        series_id = normalize_jf_id(item.get("SeriesId")) if is_episode else None
        sn = _safe_int(item.get("ParentIndexNumber")) if is_episode else None
        en = _safe_int(item.get("IndexNumber")) if is_episode else None

        if is_episode:
            title = _clip(item.get("SeriesName") or item.get("Name") or "Untitled", 160)
            ep_name = _clip(item.get("Name") or "", 140)
            parts = []
            if sn is not None and en is not None:
                parts.append(f"S{sn} · E{en}")
            elif en is not None:
                parts.append(f"E{en}")
            if ep_name:
                parts.append(ep_name)
            subtitle = " · ".join(parts) if parts else None
            media_type = "episode"
            img_tags = item.get("ImageTags") if isinstance(item.get("ImageTags"), dict) else {}
            parent_bd = normalize_jf_id(item.get("ParentBackdropItemId"))
            still_url = (
                _jf_img_url(item_id, "Primary", series_id=series_id, max_width=720)
                if img_tags.get("Primary")
                else _jf_img_url(parent_bd or series_id or item_id, "Backdrop", series_id=series_id, max_width=720)
            )
            backdrop_url = _jf_img_url(parent_bd or series_id or item_id, "Backdrop", max_width=1280)
            poster_url = _jf_img_url(series_id or item_id, "Primary", max_width=400)
        else:
            title = _clip(item.get("Name") or "Untitled", 160)
            yr = _safe_int(item.get("ProductionYear"))
            subtitle = str(yr) if yr else None
            media_type = "movie"
            has_bd = bool(item.get("BackdropImageTags"))
            backdrop_url = _jf_img_url(item_id, "Backdrop" if has_bd else "Primary", max_width=1280)
            still_url = _jf_img_url(item_id, "Backdrop" if has_bd else "Primary", max_width=720)
            poster_url = _jf_img_url(item_id, "Primary", max_width=400)

        tmdb_id = None
        if is_episode and series_id:
            try:
                tmdb_id = self._library_index().get("series_tmdb", {}).get(series_id)
            except Exception:
                tmdb_id = None
        if not tmdb_id:
            tmdb_id = _parse_provider_tmdb(item.get("ProviderIds"))

        ms_id = str((media_source or {}).get("Id") or item_id).strip()
        if not JELLYFIN_MEDIA_SOURCE_ID_RE.match(ms_id):
            ms_id = item_id

        streams = (media_source or {}).get("MediaStreams")
        if not isinstance(streams, list):
            streams = item.get("MediaStreams") if isinstance(item.get("MediaStreams"), list) else []

        audio_tracks = []
        subtitle_tracks = []
        video_codec = ""
        default_audio_codec = ""
        found_default_audio = False
        for st in streams:
            if not isinstance(st, dict):
                continue
            stype = str(st.get("Type") or "")
            idx = _safe_int(st.get("Index"))
            if idx is None or idx < 0:
                continue
            codec = str(st.get("Codec") or "").strip().lower()
            if stype == "Video" and not video_codec:
                video_codec = codec
            elif stype == "Audio":
                is_def = bool(st.get("IsDefault"))
                if (is_def and not found_default_audio) or not default_audio_codec:
                    default_audio_codec = codec
                    if is_def:
                        found_default_audio = True
                lang = str(st.get("Language") or "").strip()
                disp = str(st.get("DisplayTitle") or st.get("Title") or "").strip()
                if not disp:
                    disp = " · ".join(p for p in (lang.upper() if lang else "Audio", codec.upper() if codec else "") if p)
                audio_tracks.append({
                    "index": idx,
                    "language": lang,
                    "displayTitle": _clip(disp, 120),
                    "codec": codec,
                    "channels": _safe_int(st.get("Channels")),
                    "isDefault": is_def,
                })
            elif stype == "Subtitle":
                is_text = bool(st.get("IsTextSubtitleStream")) or codec in TEXT_SUBTITLE_CODECS
                if not is_text:
                    continue
                lang = str(st.get("Language") or "").strip()
                disp = str(st.get("DisplayTitle") or st.get("Title") or "").strip()
                if not disp:
                    disp = lang.upper() if lang else f"Subtitle {idx}"
                is_ext = bool(st.get("IsExternal"))
                sub_rev = None
                if is_ext:
                    sp = str(st.get("Path") or "").strip()
                    if sp:
                        try:
                            stat_res = os.stat(sp)
                            sub_rev = f"{int(stat_res.st_mtime_ns)}:{int(stat_res.st_size)}"
                        except OSError:
                            sub_rev = None
                sub_entry = {
                    "index": idx,
                    "language": lang,
                    "displayTitle": _clip(disp, 120),
                    "codec": codec,
                    "isExternal": is_ext,
                    "isDefault": bool(st.get("IsDefault")),
                    "isForced": bool(st.get("IsForced")),
                    "deliveryUrl": f"/pc/api/watch/subtitles/{item_id}/{ms_id}/{idx}.vtt",
                }
                if sub_rev is not None:
                    sub_entry["revision"] = sub_rev
                subtitle_tracks.append(sub_entry)

        return {
            "jellyfinItemId": item_id,
            "mediaSourceId": ms_id,
            "title": title,
            "subtitle": subtitle,
            "mediaType": media_type,
            "tmdbId": tmdb_id,
            "seriesId": series_id,
            "seasonNumber": sn,
            "episodeNumber": en,
            "backdropUrl": backdrop_url,
            "stillUrl": still_url,
            "posterUrl": poster_url,
            "audioTracks": audio_tracks,
            "subtitleTracks": subtitle_tracks,
            "videoCodec": video_codec,
            "defaultAudioCodec": default_audio_codec,
        }

    def _lan_media(self, item_id, source_id):
        try:
            address = lan_ipv4()
            origin = urllib.parse.urlsplit(self._jellyfin_url_fn())
            if not address or origin.hostname not in ("localhost", "127.0.0.1", "::1") or origin.scheme != "http":
                return {}
            server_id = self._jf_get("/System/Info/Public", timeout=2).get("Id")
            if not server_id:
                return {}
            base = f"http://{address}:{origin.port or 80}{origin.path.rstrip('/')}"
            query = urllib.parse.urlencode({"mediaSourceId": source_id, "static": "true"})
            return {
                "lanBaseUrl": base,
                "lanDirectUrl": f"{base}/Videos/{item_id}/stream?{query}",
                "lanServerId": server_id,
                "lanToken": self.get_user_access_token(),
            }
        except Exception:
            # Optional LAN discovery or user authentication must never block proxy playback.
            return {}

    def playback_info(self, body):
        """POST /pc/api/watch/playback-info (Tailscale-only)"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}

        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        try:
            item_id = self._resolve_playable_item_id(
                uid,
                jellyfin_item_id=body.get("jellyfinItemId"),
                tmdb_id=body.get("tmdbId"),
                media_type=body.get("mediaType"),
                season=body.get("season") if body.get("season") is not None else body.get("seasonNumber"),
                episode=body.get("episode") if body.get("episode") is not None else body.get("episodeNumber"),
            )
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Jellyfin lookup failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin lookup failed: {e}", 240)}

        if not item_id:
            return 404, {"error": "Playable item not found in Jellyfin library"}

        raw_bitrate = _safe_int(body.get("maxBitrate"))
        requested_bitrate = raw_bitrate if (raw_bitrate is not None and raw_bitrate > 0) else 8_000_000
        req_audio_idx = _safe_int(body.get("audioStreamIndex"))
        raw_req_ms_id = str(body.get("mediaSourceId") or "").strip()
        req_ms_id = raw_req_ms_id if (raw_req_ms_id and JELLYFIN_MEDIA_SOURCE_ID_RE.match(raw_req_ms_id)) else None

        pb_payload = {
            "UserId": uid,
            "MaxStreamingBitrate": requested_bitrate,
            "DeviceProfile": _build_device_profile(requested_bitrate),
        }
        if req_audio_idx is not None and req_audio_idx >= 0:
            pb_payload["AudioStreamIndex"] = req_audio_idx
        if req_ms_id:
            pb_payload["MediaSourceId"] = req_ms_id

        fields = "MediaSources,MediaStreams,Chapters,Overview,ProviderIds,ImageTags,ParentBackdropItemId,SeriesId,UserData,RunTimeTicks,Trickplay"
        segments = []
        try:
            with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
                f_item = pool.submit(self._jf_get, f"/Users/{uid}/Items/{item_id}?Fields={fields}", 8)
                f_pb = pool.submit(
                    self._jf_request,
                    "POST",
                    f"/Items/{item_id}/PlaybackInfo?UserId={uid}",
                    pb_payload,
                    10,
                    True,
                )
                f_segs = pool.submit(self.get_media_segments, item_id, uid, True)
                item = f_item.result()
                pb = f_pb.result()
                try:
                    segments = f_segs.result() or []
                except Exception:
                    segments = []
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Jellyfin item not found"}
            return 502, {"error": f"Jellyfin playback info failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin playback info failed: {e}", 240)}

        if not isinstance(item, dict) or not item.get("Id"):
            return 404, {"error": "Jellyfin item not found"}

        media_sources = pb.get("MediaSources") if isinstance(pb, dict) else None
        if not isinstance(media_sources, list) or not media_sources:
            media_sources = item.get("MediaSources") if isinstance(item.get("MediaSources"), list) else []
        all_item_sources = item.get("MediaSources") if isinstance(item.get("MediaSources"), list) else media_sources
        summarized_sources = summarize_media_sources(all_item_sources or media_sources)
        ms = _select_media_source({"MediaSources": media_sources}, media_source_id=req_ms_id)
        if not ms and req_ms_id:
            ms = _select_media_source({"MediaSources": all_item_sources}, media_source_id=req_ms_id)

        play_session_id = str((pb.get("PlaySessionId") if isinstance(pb, dict) else None) or secrets.token_hex(16))
        ctx = self._extract_item_media_context(uid, item, ms)

        audio_tracks = ctx["audioTracks"]
        selected_audio_idx = req_audio_idx
        if selected_audio_idx is None:
            default_audio = next((a for a in audio_tracks if a["isDefault"]), audio_tracks[0] if audio_tracks else None)
            if default_audio is not None:
                selected_audio_idx = default_audio["index"]

        direct_url = f"/pc/api/watch/stream/{item_id}/direct?{urllib.parse.urlencode({'mediaSourceId': ctx['mediaSourceId']})}"
        quality_options = []
        hls_by_bitrate = {}
        for preset in QUALITY_PRESETS:
            if preset["id"] == "original":
                quality_options.append({
                    "id": "original",
                    "label": preset["label"],
                    "maxBitrate": 0,
                    "maxWidth": None,
                    "streamUrl": direct_url,
                    "isHls": False,
                })
            else:
                hls_u = self._build_hls_url(
                    item_id=item_id,
                    media_source_id=ctx["mediaSourceId"],
                    play_session_id=play_session_id,
                    max_bitrate=preset["maxBitrate"],
                    max_width=preset["maxWidth"],
                    audio_bitrate=preset["audioBitrate"],
                    audio_stream_index=selected_audio_idx,
                )
                hls_by_bitrate[preset["maxBitrate"]] = hls_u
                quality_options.append({
                    "id": preset["id"],
                    "label": preset["label"],
                    "maxBitrate": preset["maxBitrate"],
                    "maxWidth": preset["maxWidth"],
                    "streamUrl": hls_u,
                    "isHls": True,
                })

        # Primary hlsUrl matches requested_bitrate (or 8 Mbps 1080p default)
        if requested_bitrate in hls_by_bitrate:
            hls_url = hls_by_bitrate[requested_bitrate]
        else:
            max_w = 1920 if requested_bitrate >= 6_000_000 else (1280 if requested_bitrate >= 2_500_000 else 854)
            hls_url = self._build_hls_url(
                item_id=item_id,
                media_source_id=ctx["mediaSourceId"],
                play_session_id=play_session_id,
                max_bitrate=requested_bitrate,
                max_width=max_w,
                audio_stream_index=selected_audio_idx,
            )

        container = str(ms.get("Container") or "").strip().lower().split(",")[0]
        can_direct_play = (
            (not container or container in DIRECT_PLAY_CONTAINERS)
            and (not ctx["videoCodec"] or ctx["videoCodec"] in DIRECT_PLAY_VIDEO_CODECS)
            and (not ctx["defaultAudioCodec"] or ctx["defaultAudioCodec"] in DIRECT_PLAY_AUDIO_CODECS)
        )
        recommended_quality = "original" if (raw_bitrate in (None, 0) and can_direct_play) else (
            "480p" if requested_bitrate <= 1_500_000
            else ("720p" if requested_bitrate <= 4_000_000 else ("original" if can_direct_play else "1080p"))
        )

        ud = item.get("UserData") if isinstance(item.get("UserData"), dict) else {}
        runtime_ticks = max(0, _safe_int(ms.get("RunTimeTicks")) or _safe_int(item.get("RunTimeTicks")) or 0)
        resume_ticks = 0 if ud.get("Played") else max(0, _safe_int(ud.get("PlaybackPositionTicks")) or 0)

        chapters = []
        raw_chapters = item.get("Chapters") if isinstance(item.get("Chapters"), list) else []
        for raw_idx, ch in enumerate(raw_chapters):
            if not isinstance(ch, dict):
                continue
            st_ticks = _safe_int(ch.get("StartPositionTicks"))
            if st_ticks is None or st_ticks < 0:
                continue
            img_tag = ch.get("ImageTag")
            ch_img = (
                _jf_img_url(item_id, "Chapter", max_width=320, image_index=raw_idx)
                if isinstance(img_tag, str) and img_tag.strip()
                else None
            )
            chapters.append({
                "name": _clip(ch.get("Name") or f"Chapter {len(chapters) + 1}", 120),
                "startPositionTicks": st_ticks,
                "imageUrl": ch_img,
            })

        next_ep = None
        if ctx["mediaType"] == "episode" and ctx["seriesId"]:
            next_ep = self._find_next_episode(
                uid=uid,
                series_id=ctx["seriesId"],
                current_item_id=item_id,
                current_season=ctx["seasonNumber"],
                current_episode=ctx["episodeNumber"],
            )

        trickplay = parse_trickplay_info(item, item_id, media_source_id=ctx["mediaSourceId"])
        # Never inject TV `.offset.srt` store offsets into /playback-info (Web & Android render live
        # in-memory VTT offsets, so injecting a baked `.offset.srt` offset would double-apply or affect
        # unrelated tracks).
        sub_offset_sec = 0.0

        return 200, {
            "jellyfinItemId": item_id,
            "mediaSourceId": ctx["mediaSourceId"],
            "mediaSources": summarized_sources,
            "playSessionId": play_session_id,
            "title": ctx["title"],
            "subtitle": ctx["subtitle"],
            "mediaType": ctx["mediaType"],
            "tmdbId": ctx["tmdbId"],
            "seriesId": ctx["seriesId"],
            "seasonNumber": ctx["seasonNumber"],
            "episodeNumber": ctx["episodeNumber"],
            "backdropUrl": ctx["backdropUrl"],
            "posterUrl": ctx["posterUrl"],
            "runtimeTicks": runtime_ticks,
            "resumePositionTicks": resume_ticks,
            "hlsUrl": hls_url,
            "directStreamUrl": direct_url,
            **self._lan_media(item_id, ctx["mediaSourceId"]),
            "recommendedQualityId": recommended_quality,
            "qualityOptions": quality_options,
            "audioTracks": audio_tracks,
            "subtitleTracks": ctx["subtitleTracks"],
            "subtitleOffsetSeconds": sub_offset_sec,
            "chapters": chapters,
            "nextEpisode": next_ep,
            "segments": segments,
            "trickplay": trickplay,
        }

    def report_progress(self, body):
        """POST /pc/api/watch/progress"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}

        item_id = normalize_jf_id(body.get("jellyfinItemId"))
        if not item_id:
            return 400, {"error": "Valid jellyfinItemId is required"}

        event = str(body.get("event") or "progress").strip().lower()
        if event not in ("start", "progress", "stop"):
            return 400, {"error": "event must be start, progress, or stop"}

        pos_ticks = max(0, _safe_int(body.get("positionTicks")) or 0)
        runtime_ticks = max(0, _safe_int(body.get("runtimeTicks")) or 0)
        # Android distinguishes STATE_ENDED from Back in the credits. Keep the
        # percentage heuristic for existing clients that cannot signal completion.
        completed = body.get("completed")
        is_complete = (event == "stop" and completed) if isinstance(completed, bool) else (
            runtime_ticks > 0 and pos_ticks >= runtime_ticks * 0.90
        )
        if is_complete and runtime_ticks and completed is True:
            pos_ticks = runtime_ticks
        is_paused = bool(body.get("isPaused", False))
        media_source_id = str(body.get("mediaSourceId") or item_id).strip()
        if not JELLYFIN_MEDIA_SOURCE_ID_RE.match(media_source_id):
            media_source_id = item_id
        play_session_id = str(body.get("playSessionId") or "").strip()[:128]

        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        jf_payload = {
            "ItemId": item_id,
            "MediaSourceId": media_source_id,
            "PositionTicks": pos_ticks,
            "IsPaused": is_paused,
            "CanSeek": True,
            "PlayMethod": "DirectStream",
        }
        if play_session_id:
            jf_payload["PlaySessionId"] = play_session_id

        endpoint = {
            "start": "/Sessions/Playing",
            "progress": "/Sessions/Playing/Progress",
            "stop": "/Sessions/Playing/Stopped",
        }[event]
        if event == "progress":
            jf_payload["EventName"] = "pause" if is_paused else "timeupdate"

        session_ok = False
        session_err = None
        try:
            self._jf_request("POST", endpoint, body=jf_payload, timeout=6, include_client_meta=True)
            session_ok = True
        except Exception as e:
            session_err = e

        marked_played = False

        # Persist UserData directly for the active Jellyfin user so Continue Watching & Resume timestamps
        # always stick even if Jellyfin ignores /Sessions/Playing/* updates.
        user_key = self._active_user_key()
        ud_key = (user_key, item_id)
        userdata_ok = False
        should_write_userdata = event == "stop" or (event == "progress" and is_paused)
        if event == "progress" and not should_write_userdata:
            now_ts = time.time()
            with self._lock:
                prev_ts, prev_pos = self._userdata_last_write.get(ud_key, (0.0, -1))
                if (now_ts - prev_ts) >= USERDATA_PROGRESS_THROTTLE_SEC or abs(pos_ticks - prev_pos) >= (5 * TICKS_PER_SEC):
                    should_write_userdata = True

        if should_write_userdata:
            try:
                data = {"Played": is_complete, "PlaybackPositionTicks": 0 if is_complete else pos_ticks}
                try:
                    self._jf_request(
                        "POST", f"/UserItems/{item_id}/UserData?userId={uid}",
                        body=data, timeout=6, include_client_meta=True,
                    )
                except urllib.error.HTTPError as exc:
                    if exc.code not in (404, 405):
                        raise
                    self._jf_request(
                        "POST", f"/Users/{uid}/Items/{item_id}/UserData",
                        body=data, timeout=6, include_client_meta=True,
                    )
                userdata_ok = True
                if is_complete:
                    marked_played = True
                    try:
                        self._jf_request(
                            "POST", f"/Users/{uid}/PlayedItems/{item_id}",
                            body=None, timeout=6, include_client_meta=True,
                        )
                    except Exception:
                        pass
                with self._lock:
                    self._userdata_last_write[ud_key] = (time.time(), 0 if is_complete else pos_ticks)
            except Exception:
                pass

        if event == "stop":
            if play_session_id:
                try:
                    qs = urllib.parse.urlencode({
                        "DeviceId": PLAYER_DEVICE_ID,
                        "PlaySessionId": play_session_id,
                    })
                    self._jf_request("DELETE", f"/Videos/ActiveEncodings?{qs}", timeout=4, include_client_meta=True)
                except Exception:
                    pass
            self.invalidate_tv_item_metadata(item_id)
            self.invalidate_caches(user=user_key)
        elif userdata_ok:
            # Ensure Watch home reflects fresh resume timestamps on return
            self.invalidate_tv_item_metadata(item_id)
            self.invalidate_caches(user=user_key)

        if not session_ok and not userdata_ok and session_err is not None:
            return 502, {"error": _clip(f"Jellyfin progress report failed: {session_err}", 240)}

        return 200, {
            "ok": True,
            "event": event,
            "jellyfinItemId": item_id,
            "positionTicks": 0 if marked_played else pos_ticks,
            "markedPlayed": marked_played,
            "userdataPersisted": userdata_ok,
        }

    def download_info(
        self,
        jellyfin_item_id_raw=None,
        tmdb_id_raw=None,
        media_type_raw=None,
        season_raw=None,
        episode_raw=None,
        media_source_id_raw=None,
    ):
        """GET /pc/api/watch/download-info?jellyfinItemId=<id> (Tailscale-only)"""
        try:
            uid = self._jf_user_id(timeout=5)
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        try:
            item_id = self._resolve_playable_item_id(
                uid,
                jellyfin_item_id=jellyfin_item_id_raw,
                tmdb_id=tmdb_id_raw,
                media_type=media_type_raw,
                season=season_raw,
                episode=episode_raw,
            )
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin lookup failed: {e}", 240)}

        if not item_id:
            return 404, {"error": "Downloadable item not found in Jellyfin library"}

        fields = "MediaSources,MediaStreams,Path,Overview,ProviderIds,ImageTags,ParentBackdropItemId,SeriesId,RunTimeTicks"
        try:
            item = self._jf_get(f"/Users/{uid}/Items/{item_id}?Fields={fields}", timeout=8)
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return 404, {"error": "Jellyfin item not found"}
            return 502, {"error": f"Jellyfin download info failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin download info failed: {e}", 240)}

        if not isinstance(item, dict) or not item.get("Id"):
            return 404, {"error": "Jellyfin item not found"}

        media_sources = item.get("MediaSources") if isinstance(item.get("MediaSources"), list) else []
        req_ms_id = str(media_source_id_raw or "").strip()
        if req_ms_id and not JELLYFIN_MEDIA_SOURCE_ID_RE.match(req_ms_id):
            req_ms_id = ""
        ms = _select_media_source(item, media_source_id=req_ms_id or None)
        ctx = self._extract_item_media_context(uid, item, ms)

        raw_path = str(ms.get("Path") or item.get("Path") or "").strip()
        container = str(ms.get("Container") or "").strip().lower().split(",")[0]
        if not container and raw_path:
            _, ext = os.path.splitext(raw_path)
            container = ext.lstrip(".").lower()
        if not container:
            container = "mp4"

        if raw_path:
            file_name = _sanitize_filename(os.path.basename(raw_path), default_ext=container)
        else:
            base_label = f"{ctx['title']} {ctx['subtitle']}" if ctx["subtitle"] else ctx["title"]
            file_name = _sanitize_filename(f"{base_label}.{container}", default_ext=container)

        size_bytes = max(0, _safe_int(ms.get("Size")) or 0)
        if size_bytes == 0 and raw_path and os.path.isfile(raw_path):
            try:
                size_bytes = os.path.getsize(raw_path)
            except OSError:
                size_bytes = 0

        mime_type = _mime_for_container(container, file_name)
        download_url = f"/pc/api/watch/download/{item_id}?{urllib.parse.urlencode({'mediaSourceId': ctx['mediaSourceId']})}"

        subtitles = []
        for sub in ctx["subtitleTracks"]:
            lang_slug = re.sub(r"[^a-zA-Z0-9_-]+", "", sub.get("language") or "und") or "und"
            dl_sub = {
                "index": sub["index"],
                "language": sub["language"],
                "displayTitle": sub["displayTitle"],
                "codec": sub["codec"],
                "isDefault": sub["isDefault"],
                "isForced": sub["isForced"],
                "isExternal": bool(sub.get("isExternal")),
                "format": "vtt",
                "fileName": f"sub_{sub['index']}_{lang_slug}.vtt",
                "downloadUrl": sub["deliveryUrl"],
            }
            if sub.get("revision"):
                dl_sub["revision"] = sub["revision"]
            subtitles.append(dl_sub)

        runtime_ticks = max(0, _safe_int(ms.get("RunTimeTicks")) or _safe_int(item.get("RunTimeTicks")) or 0)
        transcode_avail = self.is_transcoder_available()
        est_1080 = _estimate_transcode_size_bytes(runtime_ticks, 4_200_000)
        est_720 = _estimate_transcode_size_bytes(runtime_ticks, 2_100_000)
        download_profiles = [
            {
                "id": "original",
                "label": "Original",
                "estimatedBytes": size_bytes if size_bytes > 0 else None,
                "available": True,
            },
            {
                "id": "1080p",
                "label": "1080p Smaller",
                "estimatedBytes": est_1080,
                "available": transcode_avail,
            },
            {
                "id": "720p",
                "label": "720p Compact",
                "estimatedBytes": est_720,
                "available": transcode_avail,
            },
        ]

        return 200, {
            "jellyfinItemId": item_id,
            "mediaSourceId": ctx["mediaSourceId"],
            "mediaSources": summarize_media_sources(media_sources),
            "title": ctx["title"],
            "subtitle": ctx["subtitle"],
            "mediaType": ctx["mediaType"],
            "tmdbId": ctx["tmdbId"],
            "seriesId": ctx["seriesId"],
            "seasonNumber": ctx["seasonNumber"],
            "episodeNumber": ctx["episodeNumber"],
            "runtimeTicks": runtime_ticks,
            "fileName": file_name,
            "sizeBytes": size_bytes,
            "mimeType": mime_type,
            "downloadUrl": download_url,
            **self._lan_media(item_id, ctx["mediaSourceId"]),
            "posterUrl": ctx["posterUrl"],
            "stillUrl": ctx["stillUrl"],
            "subtitles": subtitles,
            "transcodeAvailable": transcode_avail,
            "downloadProfiles": download_profiles,
        }

    # ------------------------------------------------------------------ SyncPlay Session & Group Discovery

    @staticmethod
    def _sanitize_auth_token_field(value, default, limit=80):
        cleaned = re.sub(r'["\r\n\\]+', " ", str(value or "")).strip()
        cleaned = re.sub(r"\s+", " ", cleaned)
        return (cleaned[:limit] or default)

    def _syncplay_auth_header(self, device_id, device_name, token=None):
        safe_dev_name = self._sanitize_auth_token_field(device_name, "Android", 64)
        safe_dev_id = self._sanitize_auth_token_field(device_id, "pc-control-android", 96)
        parts = [
            f'Client="{PLAYER_CLIENT_NAME}"',
            f'Device="{safe_dev_name}"',
            f'DeviceId="{safe_dev_id}"',
            f'Version="{PLAYER_CLIENT_VERSION}"',
        ]
        if token:
            safe_tok = self._sanitize_auth_token_field(token, "", 256)
            if safe_tok:
                parts.append(f'Token="{safe_tok}"')
        return "MediaBrowser " + ", ".join(parts)

    def _jf_user_request(self, method, path, auth_header, body=None, timeout=8):
        base = self._jellyfin_url_fn().rstrip("/")
        headers = {"Authorization": auth_header, "Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        elif method in ("POST", "PUT"):
            data = b""
        req = urllib.request.Request(f"{base}{path}", data=data, headers=headers, method=method)
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
        return json.loads(raw) if raw.strip() else {}

    def _load_syncplay_store_locked(self):
        try:
            with open(self._syncplay_store_path, "r", encoding="utf-8") as f:
                data = json.load(f)
            return data if isinstance(data, dict) else {}
        except (FileNotFoundError, ValueError, OSError):
            return {}

    def _save_syncplay_store_locked(self, data):
        path = self._syncplay_store_path
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        fd, tmp = tempfile.mkstemp(prefix=".syncplay-", suffix=".tmp", dir=parent or ".")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(data, f, indent=2)
            os.chmod(tmp, 0o600)
            os.replace(tmp, path)
        except Exception:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise

    def _get_or_mint_syncplay_token(self, uid, user_name, device_id, device_name, force_refresh=False):
        base = self._jellyfin_url_fn().rstrip("/")
        store_key = f"{base}|{uid}|{device_id}"
        with self._syncplay_lock:
            store = self._load_syncplay_store_locked()
            cached = store.get(store_key) if not force_refresh else None
            if isinstance(cached, dict) and cached.get("accessToken"):
                tok = str(cached["accessToken"]).strip()
                if tok:
                    auth_hdr = self._syncplay_auth_header(device_id, device_name, token=tok)
                    try:
                        me = self._jf_user_request("GET", "/Users/Me", auth_hdr, timeout=5)
                        if isinstance(me, dict) and str(me.get("Id") or "").replace("-", "").lower() == uid.replace("-", "").lower():
                            return {
                                "accessToken": tok,
                                "userId": uid,
                                "userName": str(me.get("Name") or user_name or "ayush").strip(),
                                "deviceId": device_id,
                                "deviceName": device_name,
                            }
                    except Exception:
                        pass

            # Mint a real user-scoped access token via Jellyfin QuickConnect + admin Authorize
            client_auth = self._syncplay_auth_header(device_id, device_name, token=None)
            init_res = self._jf_user_request("POST", "/QuickConnect/Initiate", client_auth, timeout=8)
            code = str((init_res or {}).get("Code") or "").strip()
            secret = str((init_res or {}).get("Secret") or "").strip()
            if not code or not secret:
                raise ValueError("Jellyfin QuickConnect initiation failed (is QuickConnect enabled?)")

            qs = urllib.parse.urlencode({"code": code, "userId": uid})
            self._jf_request("POST", f"/QuickConnect/Authorize?{qs}", body=None, timeout=8)

            auth_res = self._jf_user_request(
                "POST",
                "/Users/AuthenticateWithQuickConnect",
                client_auth,
                body={"Secret": secret},
                timeout=8,
            )
            access_token = str((auth_res or {}).get("AccessToken") or "").strip()
            if not access_token:
                raise ValueError("Jellyfin QuickConnect authentication returned no AccessToken")
            user_obj = (auth_res or {}).get("User") if isinstance((auth_res or {}).get("User"), dict) else {}
            resolved_name = str(user_obj.get("Name") or user_name or "ayush").strip()

            record = {
                "accessToken": access_token,
                "userId": uid,
                "userName": resolved_name,
                "deviceId": device_id,
                "deviceName": device_name,
                "mintedAt": int(time.time()),
            }
            store[store_key] = record
            try:
                self._save_syncplay_store_locked(store)
            except OSError:
                pass
            return record

    @staticmethod
    def _derive_voice_signaling_url(pub_url):
        override = str(os.environ.get("WATCH_TOGETHER_VOICE_URL") or "").strip()
        if override:
            return override
        raw = str(pub_url or "").strip()
        if not raw:
            return ""
        parsed = urllib.parse.urlsplit(raw)
        host = parsed.hostname
        if not host:
            return ""
        scheme = "wss" if parsed.scheme.lower() == "https" else "ws"
        host_part = f"[{host}]" if ":" in host else host
        return f"{scheme}://{host_part}:8925/api/voice/ws"

    @staticmethod
    def _is_projector_session(device_name, client):
        combined = f"{device_name or ''} {client or ''}".strip().lower()
        if not combined:
            return False
        return ("lumio" in combined) or ("projector" in combined)

    @staticmethod
    def _is_internal_observer_session(session):
        if not isinstance(session, dict):
            return True
        dev_id = str(session.get("DeviceId") or "").strip().lower()
        if dev_id in (SYNCPLAY_OBSERVER_DEVICE_ID.lower(), "pc-control-transcoder"):
            return True
        dev_name = str(session.get("DeviceName") or "").strip().lower()
        if dev_name in ("pc control observer", "pc control server"):
            return True
        return False

    def _fetch_voice_rooms(self, timeout=1.5):
        url = str(os.environ.get("WATCH_TOGETHER_VOICE_ROOMS_URL") or "").strip()
        if not url:
            url = f"{self._transcoder_base_url()}/api/voice/rooms"
        try:
            data = _http_pool.request_json("GET", url, timeout=timeout)
        except Exception:
            return {}
        if not isinstance(data, dict):
            return {}
        raw_rooms = data.get("rooms")
        if not isinstance(raw_rooms, dict):
            return {}
        out = {}
        for room_id, raw_peers in raw_rooms.items():
            rid = str(room_id or "").strip()
            if not rid or not isinstance(raw_peers, list):
                continue
            cleaned_peers = []
            for peer in raw_peers:
                if not isinstance(peer, dict):
                    continue
                pid = str(peer.get("peerId") or "").strip()
                if not pid:
                    continue
                cleaned_peers.append({
                    "peerId": pid,
                    "userId": str(peer.get("userId") or "").strip(),
                    "userName": _clip(peer.get("userName") or "", 80),
                    "deviceName": _clip(peer.get("deviceName") or "", 100),
                    "muted": bool(peer.get("muted", False)),
                    "speaking": bool(peer.get("speaking", False)),
                    "joinedAt": peer.get("joinedAt"),
                })
            out[rid] = cleaned_peers
        return out

    def syncplay_session(self, body):
        """POST /pc/api/watch/syncplay/session (Tailscale-only) — bootstrap user Jellyfin session for SyncPlay."""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}

        raw_dev_id = str(body.get("deviceId") or "pc-control-android").strip()
        if not SYNCPLAY_DEVICE_ID_RE.match(raw_dev_id):
            return 400, {"error": "Invalid deviceId"}
        device_name = self._sanitize_auth_token_field(body.get("deviceName"), "PC Control", 64)
        force_refresh = bool(body.get("forceRefresh", False))

        try:
            uid = self._jf_user_id(timeout=5)
            user_name = self._jf_user_name()
            rec = self._get_or_mint_syncplay_token(
                uid=uid,
                user_name=user_name,
                device_id=raw_dev_id,
                device_name=device_name,
                force_refresh=force_refresh,
            )
        except urllib.error.HTTPError as e:
            return 502, {"error": f"Jellyfin SyncPlay auth failed: HTTP {e.code}"}
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin SyncPlay auth failed: {e}", 240)}

        pub_url = str(self._jellyfin_public_url_fn() or "").strip().rstrip("/")
        if not pub_url:
            pub_url = self._jellyfin_url_fn().rstrip("/")

        return 200, {
            "jellyfinUrl": pub_url,
            "voiceSignalingUrl": self._derive_voice_signaling_url(pub_url),
            "accessToken": rec["accessToken"],
            "userId": rec["userId"],
            "userName": rec["userName"],
            "deviceId": rec["deviceId"],
            "deviceName": rec["deviceName"],
        }

    def syncplay_groups(self):
        """GET /pc/api/watch/syncplay/groups — list open Jellyfin SyncPlay groups enriched with playing item, device, and voice peer metadata."""
        try:
            uid = self._jf_user_id(timeout=5)
            user_name = self._jf_user_name()
        except (OSError, ValueError) as e:
            return 502, {"error": _clip(f"Jellyfin user lookup failed: {e}", 240)}

        raw_groups = None
        for attempt in range(2):
            try:
                rec = self._get_or_mint_syncplay_token(
                    uid=uid,
                    user_name=user_name,
                    device_id=SYNCPLAY_OBSERVER_DEVICE_ID,
                    device_name="PC Control Observer",
                    force_refresh=(attempt > 0),
                )
                auth_hdr = self._syncplay_auth_header(
                    SYNCPLAY_OBSERVER_DEVICE_ID,
                    "PC Control Observer",
                    token=rec["accessToken"],
                )
                raw_groups = self._jf_user_request("GET", "/SyncPlay/List", auth_hdr, timeout=6)
                break
            except urllib.error.HTTPError as e:
                if e.code == 401 and attempt == 0:
                    continue
                return 502, {"error": f"Jellyfin SyncPlay list failed: HTTP {e.code}"}
            except (OSError, ValueError) as e:
                return 502, {"error": _clip(f"Jellyfin SyncPlay list failed: {e}", 240)}

        if not isinstance(raw_groups, list):
            raw_groups = []

        # Enrich open groups with active /Sessions metadata and Watch Together voice presence concurrently (best-effort)
        playing_by_user = {}
        sessions_by_user = {}
        voice_rooms = {}
        if raw_groups:
            def _load_sessions():
                try:
                    res = self._jf_get("/Sessions", timeout=5)
                    return res if isinstance(res, list) else []
                except Exception:
                    return []

            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                fut_sessions = pool.submit(_load_sessions)
                fut_voice = pool.submit(self._fetch_voice_rooms, 1.5)
                sessions = fut_sessions.result()
                voice_rooms = fut_voice.result()

            for s in sessions:
                if not isinstance(s, dict) or self._is_internal_observer_session(s):
                    continue
                uname = str(s.get("UserName") or "").strip().lower()
                if not uname:
                    continue
                sessions_by_user.setdefault(uname, []).append(s)
                npi = s.get("NowPlayingItem")
                if isinstance(npi, dict) and npi.get("Id"):
                    # Prefer the most recent active playing session per user
                    if uname not in playing_by_user:
                        playing_by_user[uname] = (npi, s.get("PlayState") or {})

        current_user_names = {
            str(user_name or "").strip().lower(),
            str(self._preferred_user_fn() or "").strip().lower(),
        }
        current_user_names.discard("")

        groups = []
        for g in raw_groups:
            if not isinstance(g, dict):
                continue
            gid = str(g.get("GroupId") or "").strip()
            if not gid:
                continue
            participants = [
                str(p).strip()
                for p in (g.get("Participants") if isinstance(g.get("Participants"), list) else [])
                if p and str(p).strip()
            ]
            includes_current_user = any(p.lower() in current_user_names for p in participants)

            matched_npi = None
            matched_ps = None
            for p in participants:
                hit = playing_by_user.get(p.lower())
                if hit is not None:
                    matched_npi, matched_ps = hit
                    break

            np_item_id = None
            np_series_id = None
            np_title = None
            np_ep_label = None
            np_media_type = None
            np_pos_ticks = None
            if isinstance(matched_npi, dict):
                np_item_id = normalize_jf_id(matched_npi.get("Id"))
                itype = str(matched_npi.get("Type") or "")
                if itype == "Episode":
                    np_media_type = "episode"
                    np_series_id = normalize_jf_id(matched_npi.get("SeriesId"))
                    np_title = _clip(matched_npi.get("SeriesName") or matched_npi.get("Name") or "", 160) or None
                    sn = _safe_int(matched_npi.get("ParentIndexNumber"))
                    en = _safe_int(matched_npi.get("IndexNumber"))
                    ep_name = _clip(matched_npi.get("Name") or "", 100)
                    parts = []
                    if sn is not None and en is not None:
                        parts.append(f"S{sn} · E{en}")
                    elif en is not None:
                        parts.append(f"E{en}")
                    if ep_name:
                        parts.append(ep_name)
                    np_ep_label = " · ".join(parts) if parts else None
                else:
                    np_media_type = "movie"
                    np_title = _clip(matched_npi.get("Name") or "", 160) or None
                if isinstance(matched_ps, dict):
                    np_pos_ticks = _safe_int(matched_ps.get("PositionTicks"))

            participant_devices = []
            seen_device_keys = set()
            for p in participants:
                p_low = p.lower()
                user_sessions = sessions_by_user.get(p_low, [])
                if not user_sessions:
                    continue
                # Prefer sessions playing the matched item, then any playing session, then active/all sessions
                same_item_sessions = [
                    s for s in user_sessions
                    if np_item_id
                    and isinstance(s.get("NowPlayingItem"), dict)
                    and normalize_jf_id(s["NowPlayingItem"].get("Id")) == np_item_id
                ]
                playing_sessions = [
                    s for s in user_sessions
                    if isinstance(s.get("NowPlayingItem"), dict) and s["NowPlayingItem"].get("Id")
                ]
                chosen_sessions = same_item_sessions or playing_sessions or user_sessions
                for s in chosen_sessions:
                    sid = str(s.get("Id") or "").strip()
                    dev_name = _clip(s.get("DeviceName") or "", 100)
                    client_name = _clip(s.get("Client") or "", 80)
                    dedup_key = (p_low, sid or f"{dev_name.lower()}|{client_name.lower()}")
                    if dedup_key in seen_device_keys:
                        continue
                    seen_device_keys.add(dedup_key)
                    participant_devices.append({
                        "userName": str(s.get("UserName") or p).strip(),
                        "deviceName": dev_name,
                        "client": client_name,
                        "sessionId": sid,
                        "isProjector": self._is_projector_session(dev_name, client_name),
                    })

            groups.append({
                "groupId": gid,
                "groupName": _clip(g.get("GroupName") or "SyncPlay group", 120),
                "state": str(g.get("State") or "Idle"),
                "participants": participants,
                "includesCurrentUser": includes_current_user,
                "participantDevices": participant_devices,
                "voicePeers": voice_rooms.get(gid, []),
                "lastUpdatedAt": str(g.get("LastUpdatedAt") or ""),
                "nowPlayingItemId": np_item_id,
                "nowPlayingSeriesId": np_series_id,
                "nowPlayingTitle": np_title,
                "nowPlayingEpisodeLabel": np_ep_label,
                "nowPlayingMediaType": np_media_type,
                "nowPlayingPositionTicks": np_pos_ticks,
            })

        return 200, {"groups": groups}

    # ------------------------------------------------------------------ Upstream URL builders for proxy

    def build_stream_upstream_url(self, item_id, subpath, query_str=""):
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        clean_sub = (subpath or "").lstrip("/")
        if not clean_sub:
            return None
        base = self._jellyfin_url_fn().rstrip("/")
        clean_q = sanitize_upstream_query(query_str)
        if clean_sub == "direct":
            params = urllib.parse.parse_qsl(clean_q, keep_blank_values=False)
            filtered = [(k, v) for k, v in params if k.lower() != "static"]
            filtered.append(("static", "true"))
            return f"{base}/Videos/{norm_id}/stream?{urllib.parse.urlencode(filtered)}"
        url = f"{base}/videos/{norm_id}/{clean_sub}"
        if clean_q:
            url = f"{url}?{clean_q}"
        return url

    def build_download_upstream_url(self, item_id, query_str=""):
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        base = self._jellyfin_url_fn().rstrip("/")
        clean_q = sanitize_upstream_query(query_str)
        params = urllib.parse.parse_qsl(clean_q, keep_blank_values=False)
        filtered = [(k, v) for k, v in params if k.lower() != "static"]
        filtered.append(("static", "true"))
        return f"{base}/Videos/{norm_id}/stream?{urllib.parse.urlencode(filtered)}"

    def build_subtitle_upstream_url(self, item_id, media_source_id, index_raw, ext_raw):
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        ms_id = str(media_source_id or "").strip()
        if not JELLYFIN_MEDIA_SOURCE_ID_RE.match(ms_id):
            return None
        idx = _safe_int(index_raw)
        if idx is None or idx < 0:
            return None
        ext = str(ext_raw or "").strip().lower()
        if ext not in ("vtt", "srt"):
            return None
        base = self._jellyfin_url_fn().rstrip("/")
        return f"{base}/Videos/{norm_id}/{ms_id}/Subtitles/{idx}/0/Stream.{ext}"

    def build_trickplay_upstream_url(self, item_id, width_raw, tile_index_raw, media_source_id=None):
        norm_id = normalize_jf_id(item_id)
        if not norm_id:
            return None
        width = _safe_int(width_raw)
        if width is None or width <= 0 or width > 4096:
            return None
        tile_idx = _safe_int(tile_index_raw)
        if tile_idx is None or tile_idx < 0 or tile_idx > 100_000:
            return None
        base = self._jellyfin_url_fn().rstrip("/")
        url = f"{base}/Videos/{norm_id}/Trickplay/{width}/{tile_idx}.jpg"
        if media_source_id is not None:
            ms_id = str(media_source_id).strip()
            if ms_id:
                if not JELLYFIN_MEDIA_SOURCE_ID_RE.match(ms_id):
                    return None
                url = f"{url}?{urllib.parse.urlencode({'mediaSourceId': ms_id})}"
        return url

    # ------------------------------------------------------------------ NVENC Transcoder Proxy (shared 20 GiB LRU cache)

    _TRANSCODE_JOB_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,80}$")

    def _transcoder_base_url(self):
        return str(self._transcoder_url_fn() or "http://127.0.0.1:8925").strip().rstrip("/")

    def get_user_access_token(self, force_refresh=False):
        """Return a cached/minted Jellyfin user access token for local service calls (e.g. transcoder)."""
        uid = self._jf_user_id(timeout=5)
        user_name = self._jf_user_name()
        rec = self._get_or_mint_syncplay_token(
            uid=uid,
            user_name=user_name,
            device_id="pc-control-transcoder",
            device_name="PC Control Server",
            force_refresh=force_refresh,
        )
        return str(rec["accessToken"])

    def is_transcoder_available(self, force_refresh=False):
        now = time.monotonic()
        with self._lock:
            ts, cached = self._transcoder_health_cache
            if not force_refresh and (now - ts) < 30.0:
                return bool(cached)
        base = self._transcoder_base_url()
        ok = False
        try:
            data = _http_pool.request_json("GET", f"{base}/api/health", timeout=1.5)
            ok = isinstance(data, dict) and bool(data.get("ok"))
        except Exception:
            ok = False
        with self._lock:
            self._transcoder_health_cache = (now, ok)
        return ok

    def transcoder_health(self):
        """GET /pc/api/watch/transcode/health"""
        base = self._transcoder_base_url()
        try:
            data = _http_pool.request_json("GET", f"{base}/api/health", timeout=3)
            if isinstance(data, dict):
                out = dict(data)
                out.setdefault("available", bool(data.get("ok")))
                with self._lock:
                    self._transcoder_health_cache = (time.monotonic(), bool(data.get("ok")))
                return 200, out
            return 502, {"ok": False, "available": False, "error": "Invalid transcoder response"}
        except Exception as e:
            with self._lock:
                self._transcoder_health_cache = (time.monotonic(), False)
            return 503, {"ok": False, "available": False, "error": _clip(f"Transcoder unavailable: {e}", 200)}

    def _transcoder_request(self, method, path, body=None, timeout=15):
        base = self._transcoder_base_url()
        url = f"{base}{path}"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        for attempt in range(2):
            token = self.get_user_access_token(force_refresh=(attempt > 0))
            headers = {
                "Accept": "application/json",
                "X-Emby-Token": token,
            }
            if data is not None:
                headers["Content-Type"] = "application/json"
            try:
                return 200, _http_pool.request_json(method, url, headers=headers, body=data, timeout=timeout)
            except urllib.error.HTTPError as e:
                if e.code == 401 and attempt == 0:
                    continue
                err_msg = f"Transcoder HTTP {e.code}"
                try:
                    raw = e.read(4096)
                    parsed = json.loads(raw.decode("utf-8", "replace"))
                    if isinstance(parsed, dict) and parsed.get("error"):
                        err_msg = str(parsed["error"])
                except Exception:
                    pass
                return e.code, {"error": _clip(err_msg, 240)}
        return 401, {"error": "Transcoder authentication failed"}

    @staticmethod
    def _decorate_transcode_job(job):
        if not isinstance(job, dict):
            return job
        out = dict(job)
        jid = str(out.get("id") or "").strip()
        if jid:
            out["downloadUrl"] = f"/pc/api/watch/transcode/{jid}/file"
        return out

    def transcoder_start_job(self, body):
        """POST /pc/api/watch/transcode (Tailscale-only)"""
        if not isinstance(body, dict):
            return 400, {"error": "JSON object required"}
        profile = str(body.get("profile") or "").strip().lower()
        if profile not in ("1080p", "720p"):
            return 400, {"error": "profile must be '1080p' or '720p'"}
        raw_item_id = body.get("jellyfinItemId") or body.get("itemId")
        item_id = normalize_jf_id(raw_item_id)
        if not item_id:
            try:
                uid = self._jf_user_id(timeout=5)
                item_id = self._resolve_playable_item_id(
                    uid,
                    jellyfin_item_id=raw_item_id,
                    tmdb_id=body.get("tmdbId"),
                    media_type=body.get("mediaType"),
                    season=body.get("season") if body.get("season") is not None else body.get("seasonNumber"),
                    episode=body.get("episode") if body.get("episode") is not None else body.get("episodeNumber"),
                )
            except (OSError, ValueError) as e:
                return 502, {"error": _clip(f"Jellyfin lookup failed: {e}", 240)}
        if not item_id:
            return 404, {"error": "Playable item not found in Jellyfin library"}
        try:
            code, res = self._transcoder_request(
                "POST",
                "/api/transcode",
                body={"itemId": item_id, "profile": profile},
                timeout=15,
            )
            if code == 200 and isinstance(res, dict):
                return 200, self._decorate_transcode_job(res)
            return code, res if isinstance(res, dict) else {"error": "Transcoder failed"}
        except (OSError, ValueError) as e:
            return 503, {"error": _clip(f"Transcoder unreachable: {e}", 240)}

    def transcoder_list_jobs(self):
        """GET /pc/api/watch/transcode (Tailscale-only)"""
        try:
            code, res = self._transcoder_request("GET", "/api/transcode", timeout=10)
            if code == 200 and isinstance(res, dict):
                out = dict(res)
                if isinstance(out.get("jobs"), list):
                    out["jobs"] = [self._decorate_transcode_job(j) for j in out["jobs"]]
                return 200, out
            return code, res if isinstance(res, dict) else {"error": "Transcoder failed"}
        except (OSError, ValueError) as e:
            return 503, {"error": _clip(f"Transcoder unreachable: {e}", 240)}

    def transcoder_get_job(self, job_id):
        """GET /pc/api/watch/transcode/<jobId> (Tailscale-only)"""
        jid = str(job_id or "").strip()
        if not self._TRANSCODE_JOB_ID_RE.match(jid):
            return 400, {"error": "Invalid transcode job id"}
        try:
            code, res = self._transcoder_request("GET", f"/api/transcode/{jid}", timeout=10)
            if code == 200 and isinstance(res, dict):
                return 200, self._decorate_transcode_job(res)
            return code, res if isinstance(res, dict) else {"error": "Transcoder failed"}
        except (OSError, ValueError) as e:
            return 503, {"error": _clip(f"Transcoder unreachable: {e}", 240)}

    def transcoder_delete_job(self, job_id):
        """DELETE /pc/api/watch/transcode/<jobId> (Tailscale-only)"""
        jid = str(job_id or "").strip()
        if not self._TRANSCODE_JOB_ID_RE.match(jid):
            return 400, {"error": "Invalid transcode job id"}
        try:
            return self._transcoder_request("DELETE", f"/api/transcode/{jid}", timeout=10)
        except (OSError, ValueError) as e:
            return 503, {"error": _clip(f"Transcoder unreachable: {e}", 240)}

    def build_transcode_file_upstream_url(self, job_id):
        jid = str(job_id or "").strip()
        if not self._TRANSCODE_JOB_ID_RE.match(jid):
            return None
        return f"{self._transcoder_base_url()}/api/transcode/{jid}/file"


def parse_media_segments(raw):
    """Normalize Jellyfin /MediaSegments/{itemId} response into valid sorted segment dicts."""
    if isinstance(raw, dict):
        items = raw.get("Items")
    elif isinstance(raw, list):
        items = raw
    else:
        items = []
    if not isinstance(items, list):
        return []
    out = []
    for entry in items:
        if not isinstance(entry, dict):
            continue
        raw_type = str(entry.get("Type") or entry.get("type") or "").strip().lower()
        seg_type = MEDIA_SEGMENT_TYPES_BY_LOWER.get(raw_type)
        if not seg_type:
            continue
        start_ticks = _safe_int(entry.get("StartTicks") if "StartTicks" in entry else entry.get("startTicks"))
        end_ticks = _safe_int(entry.get("EndTicks") if "EndTicks" in entry else entry.get("endTicks"))
        if start_ticks is None or end_ticks is None or start_ticks < 0 or end_ticks <= start_ticks:
            continue
        out.append({
            "type": seg_type,
            "startTicks": start_ticks,
            "endTicks": end_ticks,
        })
    out.sort(key=lambda s: (s["startTicks"], s["endTicks"]))
    return out


def parse_chapters(item, item_id):
    """Normalize Jellyfin item Chapters into sorted chapter dicts matching WatchChapter."""
    norm_id = normalize_jf_id(item_id)
    if not isinstance(item, dict):
        return []
    raw_chapters = item.get("Chapters") if isinstance(item.get("Chapters"), list) else []
    chapters = []
    for raw_idx, ch in enumerate(raw_chapters):
        if not isinstance(ch, dict):
            continue
        st_ticks = _safe_int(ch.get("StartPositionTicks"))
        if st_ticks is None or st_ticks < 0:
            continue
        img_tag = ch.get("ImageTag")
        ch_img = (
            _jf_img_url(norm_id, "Chapter", max_width=320, image_index=raw_idx)
            if (norm_id and isinstance(img_tag, str) and img_tag.strip())
            else None
        )
        chapters.append({
            "name": _clip(ch.get("Name") or f"Chapter {len(chapters) + 1}", 120),
            "startPositionTicks": st_ticks,
            "imageUrl": ch_img,
        })
    chapters.sort(key=lambda c: c["startPositionTicks"])
    return chapters


def parse_trickplay_info(item, item_id, media_source_id=None, preferred_width=320):
    """Parse Jellyfin item Trickplay metadata, choosing the width closest to preferred_width (default 320)."""
    norm_id = normalize_jf_id(item_id)
    if not norm_id or not isinstance(item, dict):
        return None
    tp_root = item.get("Trickplay")
    if not isinstance(tp_root, dict) or not tp_root:
        return None

    chosen_ms = None
    widths_map = None
    for candidate_key in (media_source_id, norm_id):
        if candidate_key and isinstance(tp_root.get(candidate_key), dict) and tp_root[candidate_key]:
            chosen_ms = str(candidate_key).strip()
            widths_map = tp_root[candidate_key]
            break
    if widths_map is None:
        for k, v in tp_root.items():
            if isinstance(k, str) and k.strip() and isinstance(v, dict) and v:
                chosen_ms = k.strip()
                widths_map = v
                break
    if not isinstance(widths_map, dict) or not widths_map:
        return None

    candidates = []
    for k, meta in widths_map.items():
        if not isinstance(meta, dict):
            continue
        w = _safe_int(meta.get("Width")) or _safe_int(k)
        h = _safe_int(meta.get("Height"))
        tw = _safe_int(meta.get("TileWidth"))
        th = _safe_int(meta.get("TileHeight"))
        cnt = _safe_int(meta.get("ThumbnailCount"))
        interval = _safe_int(meta.get("Interval"))
        if not (w and w > 0 and h and h > 0 and tw and tw > 0 and th and th > 0 and cnt and cnt > 0 and interval and interval > 0):
            continue
        candidates.append({
            "width": w,
            "height": h,
            "tileWidth": tw,
            "tileHeight": th,
            "thumbnailCount": cnt,
            "intervalMs": interval,
        })
    if not candidates:
        return None

    best = min(candidates, key=lambda c: (abs(c["width"] - preferred_width), -c["width"]))
    norm_ms = chosen_ms if (chosen_ms and JELLYFIN_MEDIA_SOURCE_ID_RE.match(chosen_ms)) else norm_id
    best["tileUrlTemplate"] = (
        f"/pc/api/watch/trickplay/{norm_id}/{best['width']}/{{tileIndex}}.jpg"
        f"?mediaSourceId={urllib.parse.quote(norm_ms, safe='')}"
    )
    return best


def normalize_jf_id(raw):
    if not isinstance(raw, str):
        return None
    s = raw.strip().replace("-", "")
    return s if JELLYFIN_ITEM_ID_RE.match(s) else None


def sanitize_upstream_query(query_str):
    if not query_str:
        return ""
    pairs = urllib.parse.parse_qsl(query_str, keep_blank_values=True)
    filtered = [(k, v) for k, v in pairs if k.lower() not in ("apikey", "api_key")]
    return urllib.parse.urlencode(filtered)


def sanitize_m3u8(text):
    """Strip any Jellyfin ApiKey query parameters from proxied HLS playlists."""
    if not text:
        return text

    def _repl(match):
        lead, trail = match.group(1), match.group(2)
        if lead == "?" and trail == "&":
            return "?"
        if lead == "&" and trail == "&":
            return "&"
        return ""

    return API_KEY_PARAM_RE.sub(_repl, text)


def _sanitize_filename(name, default_ext="mp4"):
    cleaned = re.sub(r'[\\/:*?"<>|\x00-\x1f]+', " ", str(name or "")).strip()
    cleaned = re.sub(r"\s+", " ", cleaned).strip(". ")
    if not cleaned:
        return f"video.{default_ext}"
    if "." not in cleaned:
        cleaned = f"{cleaned}.{default_ext}"
    return cleaned[:180]


def _mime_for_container(container, file_name=""):
    c = str(container or "").strip().lower()
    if c in CONTAINER_MIME_TYPES:
        return CONTAINER_MIME_TYPES[c]
    guessed, _ = mimetypes.guess_type(file_name or f"file.{c}")
    return guessed or "video/mp4"


def _build_device_profile(max_bitrate):
    return {
        "MaxStreamingBitrate": int(max_bitrate),
        "DirectPlayProfiles": [
            {
                "Container": "mp4,m4v,mkv,webm,mov",
                "Type": "Video",
                "VideoCodec": "h264,hevc,vp8,vp9,av1",
                "AudioCodec": "aac,mp3,opus,flac,vorbis,ac3,eac3,truehd,dts,dca",
            }
        ],
        "TranscodingProfiles": [
            {
                "Container": "ts",
                "Type": "Video",
                "VideoCodec": "h264",
                "AudioCodec": "aac",
                "Protocol": "hls",
                "Context": "Streaming",
                "MaxAudioChannels": "2",
                "SegmentLength": 6,
                "MinSegments": 2,
            }
        ],
        "SubtitleProfiles": [
            {"Format": "vtt", "Method": "External"},
            {"Format": "srt", "Method": "External"},
            {"Format": "subrip", "Method": "External"},
            {"Format": "ass", "Method": "External"},
            {"Format": "ssa", "Method": "External"},
        ],
    }
