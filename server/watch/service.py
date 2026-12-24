"""WatchService composition class wiring all Watch domain mixins and caches."""

import os
import threading

from .browse import BrowseMixin
from .downloads import DownloadsMixin
from .home import HomeMixin
from .jellyfin_client import JellyfinClientMixin
from .playback import PlaybackMixin
from .quick_connect import QuickConnectMixin
from .subtitles import SubtitlesMixin
from .syncplay import SyncPlayMixin
from .transcoder import TranscoderMixin
from .watchlist import WatchlistStore


class WatchService(
    JellyfinClientMixin,
    DownloadsMixin,
    HomeMixin,
    BrowseMixin,
    SubtitlesMixin,
    PlaybackMixin,
    SyncPlayMixin,
    TranscoderMixin,
    QuickConnectMixin,
):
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
        # Kept for backwards-compatible constructor signature with pcapi.py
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
        self._syncplay_key_locks: dict[str, threading.Lock] = {}
        self._syncplay_mem_cache: dict[str, tuple[float, object, dict]] = {}
        self._user_id_cache: dict[str, tuple[float, str]] = {}
        self._user_name_cache: dict[str, str] = {}
        self._server_id_cache: dict[str, tuple[float, str]] = {}
        self._transcoder_health_cache = (0.0, False)
        self._home_caches: dict[str, tuple[float, dict]] = {}
        self._home_generations: dict[str, int] = {}
        self._home_inflight_events: dict[str, threading.Event] = {}
        self._rails_cache = (0.0, None)  # (ts, raw_rails_list)
        self._rails_inflight_event = None
        self._rails_swr_running = False
        self._library_index_caches: dict[str, tuple[float, dict]] = {}
        self._library_inflight_events: dict[str, threading.Event] = {}
        self._genres_cache = {}  # "movie"|"tv" -> (ts, list)
        self._segments_cache = {}  # (jf_base_url, item_id) -> (ts, list)
        self._tv_meta_cache = {}  # (jf_base_url, item_id, series_id, ms_id) -> (ts, dict)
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
