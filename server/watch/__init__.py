"""Watch (Netflix-style media hub) backend package for pc-api.

Aggregates live Jellyfin playback/library state, Seerr/TMDB discovery rails &
episode metadata, Radarr/Sonarr active download progress, SyncPlay sessions &
groups, NVENC offline transcoder proxy, and a persisted My List / Watchlist store.

All upstream calls run concurrently with graceful per-section degradation so a
slow or offline upstream never breaks the Watch experience.
"""

import ipaddress
import socket
import time

from .constants import (
    API_KEY_PARAM_RE,
    CONTAINER_MIME_TYPES,
    DIRECT_PLAY_AUDIO_CODECS,
    DIRECT_PLAY_CONTAINERS,
    DIRECT_PLAY_VIDEO_CODECS,
    GENRES_CACHE_TTL_SEC,
    HOME_CACHE_TTL_SEC,
    HOME_RAIL_SPECS,
    JELLYFIN_ITEM_ID_RE,
    JELLYFIN_MEDIA_SOURCE_ID_RE,
    LIBRARY_INDEX_TTL_SEC,
    MAX_HERO_ITEMS,
    MEDIA_SEGMENT_TYPES_BY_LOWER,
    PLAYER_CLIENT_NAME,
    PLAYER_CLIENT_VERSION,
    PLAYER_DEVICE_ID,
    QUALITY_PRESETS,
    RAILS_CACHE_STALE_SEC,
    RAILS_CACHE_TTL_SEC,
    SEGMENTS_CACHE_MAX_ITEMS,
    SEGMENTS_CACHE_TTL_SEC,
    SERVER_ID_CACHE_TTL_SEC,
    SYNCPLAY_DEVICE_ID_RE,
    SYNCPLAY_OBSERVER_DEVICE_ID,
    SYNCPLAY_TOKEN_MEM_TTL_SEC,
    TEXT_SUBTITLE_CODECS,
    TICKS_PER_SEC,
    TMDB_IMG_BASE,
    TMDB_ORIG_RE,
    TRANSCODE_JOB_ID_RE,
    USERDATA_PROGRESS_THROTTLE_SEC,
    USERDATA_WRITE_CACHE_MAX_ITEMS,
    USERDATA_WRITE_CACHE_TTL_SEC,
    USER_ID_CACHE_TTL_SEC,
    _LAN_NETWORKS,
)
from .helpers import (
    _arr_image_url,
    _build_device_profile,
    _clip,
    _estimate_transcode_size_bytes,
    _format_episode_label,
    _format_eta,
    _format_media_size,
    _jf_img_url,
    _logo_url_from_item,
    _match_item_by_tmdb,
    _mime_for_container,
    _normalize_audio_badge,
    _normalize_hdr,
    _normalize_resolution,
    _normalize_video_codec,
    _parse_provider_tmdb,
    _parse_timeleft_seconds,
    _safe_float,
    _safe_int,
    _sanitize_filename,
    _seerr_media_status,
    _submit_ctx,
    _tmdb_img,
    _vote_avg,
    _watchlist_key,
    _year,
    extract_media_badges,
    normalize_jf_id,
    normalize_media_source_id,
    parse_chapters,
    parse_media_segments,
    parse_trickplay_info,
    sanitize_m3u8,
    sanitize_upstream_query,
    summarize_media_sources,
)
from .service import WatchService
from .watchlist import WatchlistStore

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


__all__ = [
    "API_KEY_PARAM_RE",
    "CONTAINER_MIME_TYPES",
    "DIRECT_PLAY_AUDIO_CODECS",
    "DIRECT_PLAY_CONTAINERS",
    "DIRECT_PLAY_VIDEO_CODECS",
    "GENRES_CACHE_TTL_SEC",
    "HOME_CACHE_TTL_SEC",
    "HOME_RAIL_SPECS",
    "JELLYFIN_ITEM_ID_RE",
    "JELLYFIN_MEDIA_SOURCE_ID_RE",
    "LIBRARY_INDEX_TTL_SEC",
    "MAX_HERO_ITEMS",
    "MEDIA_SEGMENT_TYPES_BY_LOWER",
    "PLAYER_CLIENT_NAME",
    "PLAYER_CLIENT_VERSION",
    "PLAYER_DEVICE_ID",
    "QUALITY_PRESETS",
    "RAILS_CACHE_STALE_SEC",
    "RAILS_CACHE_TTL_SEC",
    "SEGMENTS_CACHE_MAX_ITEMS",
    "SEGMENTS_CACHE_TTL_SEC",
    "SERVER_ID_CACHE_TTL_SEC",
    "SYNCPLAY_DEVICE_ID_RE",
    "SYNCPLAY_OBSERVER_DEVICE_ID",
    "SYNCPLAY_TOKEN_MEM_TTL_SEC",
    "TEXT_SUBTITLE_CODECS",
    "TICKS_PER_SEC",
    "TMDB_IMG_BASE",
    "TMDB_ORIG_RE",
    "TRANSCODE_JOB_ID_RE",
    "USERDATA_PROGRESS_THROTTLE_SEC",
    "USERDATA_WRITE_CACHE_MAX_ITEMS",
    "USERDATA_WRITE_CACHE_TTL_SEC",
    "USER_ID_CACHE_TTL_SEC",
    "WatchService",
    "WatchlistStore",
    "extract_media_badges",
    "lan_ipv4",
    "normalize_jf_id",
    "normalize_media_source_id",
    "parse_chapters",
    "parse_media_segments",
    "parse_trickplay_info",
    "sanitize_m3u8",
    "sanitize_upstream_query",
    "summarize_media_sources",
]
