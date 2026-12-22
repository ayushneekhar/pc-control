"""Shared constants, regexes, codec allowlists, and discovery rail specs for Watch."""

import ipaddress
import re

TICKS_PER_SEC = 10_000_000
HOME_CACHE_TTL_SEC = 30.0
RAILS_CACHE_TTL_SEC = 1500.0  # 25 min fresh TTL for Seerr/TMDB discovery rails
RAILS_CACHE_STALE_SEC = 3600.0  # up to 60 min stale-while-revalidate window
LIBRARY_INDEX_TTL_SEC = 45.0
GENRES_CACHE_TTL_SEC = 3600.0
USER_ID_CACHE_TTL_SEC = 300.0
SEGMENTS_CACHE_TTL_SEC = 300.0
SEGMENTS_CACHE_MAX_ITEMS = 256
SERVER_ID_CACHE_TTL_SEC = 600.0
SYNCPLAY_TOKEN_MEM_TTL_SEC = 60.0
USERDATA_WRITE_CACHE_MAX_ITEMS = 512
USERDATA_WRITE_CACHE_TTL_SEC = 3600.0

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
TRANSCODE_JOB_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,80}$")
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

_LAN_NETWORKS = tuple(map(ipaddress.ip_network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))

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
