"""Pure parsing, formatting, URL, media-badge, and concurrency helpers for Watch."""

import concurrent.futures
import contextvars
import mimetypes
import re
import time
import urllib.parse

from .constants import (
    API_KEY_PARAM_RE,
    CONTAINER_MIME_TYPES,
    JELLYFIN_ITEM_ID_RE,
    JELLYFIN_MEDIA_SOURCE_ID_RE,
    MEDIA_SEGMENT_TYPES_BY_LOWER,
    TICKS_PER_SEC,
    TMDB_IMG_BASE,
    TMDB_ORIG_RE,
)

# Dedicated leaf-task pool so nested parallel fetches inside SHARED_EXECUTOR tasks
# never create ephemeral pools per request and cannot deadlock-starve SHARED_EXECUTOR.
_SUBTASK_EXECUTOR = concurrent.futures.ThreadPoolExecutor(
    max_workers=12,
    thread_name_prefix="watch-sub",
)


def _submit_ctx(pool, fn, *args, **kwargs):
    """Submit fn to a ThreadPoolExecutor while preserving the caller's contextvars.Context."""
    ctx = contextvars.copy_context()
    return pool.submit(ctx.run, fn, *args, **kwargs)


def _put_bounded_ttl_cache(cache_dict, key, value, ttl_sec, max_items, now=None):
    """Insert (now, value) into cache_dict while pruning expired/oldest entries above max_items.

    Caller must hold the lock protecting cache_dict.
    """
    ts = time.time() if now is None else now
    if len(cache_dict) >= max_items:
        cutoff = ts - ttl_sec
        expired = [k for k, entry in cache_dict.items() if entry[0] < cutoff]
        for k in expired:
            cache_dict.pop(k, None)
        if len(cache_dict) >= max_items:
            oldest = min(cache_dict.items(), key=lambda kv: kv[1][0])[0]
            cache_dict.pop(oldest, None)
    cache_dict[key] = (ts, value)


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


def _format_episode_label(season_num, episode_num, episode_name=None, require_season=False):
    parts = []
    if season_num is not None and episode_num is not None:
        parts.append(f"S{season_num} · E{episode_num}")
    elif not require_season and episode_num is not None:
        parts.append(f"E{episode_num}")
    if episode_name:
        parts.append(episode_name)
    return " · ".join(parts) if parts else None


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


def parse_chapters(item, item_id, sort=True):
    """Normalize Jellyfin item Chapters into chapter dicts matching WatchChapter."""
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
    if sort:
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


def normalize_media_source_id(raw):
    s = str(raw or "").strip()
    return s if (s and JELLYFIN_MEDIA_SOURCE_ID_RE.match(s)) else None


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
