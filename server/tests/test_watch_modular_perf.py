"""Targeted tests for the modular watch/ package boundaries and perf/reliability optimizations."""

import json
import os
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

SERVER_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
if SERVER_DIR not in sys.path:
    sys.path.insert(0, SERVER_DIR)

import watch
from watch.constants import USERDATA_WRITE_CACHE_MAX_ITEMS
from watch.helpers import _put_bounded_ttl_cache


class WatchPackageModularPerfTests(unittest.TestCase):
    def test_package_exports_and_submodules(self):
        self.assertTrue(watch.__file__.endswith(os.path.join("watch", "__init__.py")))
        for attr in (
            "WatchService",
            "WatchlistStore",
            "lan_ipv4",
            "extract_media_badges",
            "summarize_media_sources",
            "parse_media_segments",
            "parse_chapters",
            "parse_trickplay_info",
            "normalize_jf_id",
            "sanitize_upstream_query",
            "sanitize_m3u8",
            "_match_item_by_tmdb",
            "_parse_provider_tmdb",
            "PLAYER_DEVICE_ID",
            "SYNCPLAY_OBSERVER_DEVICE_ID",
        ):
            self.assertTrue(hasattr(watch, attr), f"Missing watch.{attr}")

    def test_watchlist_store_stat_validated_cache_avoids_redundant_parses(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "watchlist.json")
            store = watch.WatchlistStore(path=path)
            store.mutate(603, "movie", action="add", meta={"title": "The Matrix"})

            with mock.patch("watch.watchlist.json.load", wraps=json.load) as mock_load:
                # Warm from mutate() -> zero disk json.load calls
                self.assertTrue(store.contains("movie", 603))
                self.assertEqual(len(store.list_items()), 1)
                self.assertEqual(mock_load.call_count, 0)

                # External modification with bumped mtime_ns invalidates cache immediately
                payload = {"users": {"ayush": [{"id": 157336, "mediaType": "movie", "title": "Interstellar", "addedAt": 10}]}}
                with open(path, "w", encoding="utf-8") as f:
                    json.dump(payload, f)
                st = os.stat(path)
                os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000_000))

                self.assertFalse(store.contains("movie", 603))
                self.assertTrue(store.contains("movie", 157336))
                self.assertEqual(mock_load.call_count, 1)

                # Subsequent read hits cache again
                self.assertEqual(store.id_set(), {"movie:157336"})
                self.assertEqual(mock_load.call_count, 1)

    def test_library_index_single_flight_coalesces_concurrent_requests(self):
        svc = watch.WatchService(
            seerr_client_fn=lambda: None,
            jellyfin_url_fn=lambda: "http://127.0.0.1:8096",
            jellyfin_key_fn=lambda: "jf-key",
            arr_config_fn=lambda: {},
        )
        svc._jf_user_id = lambda timeout=5: "uid-1"

        jf_calls = {"n": 0}
        gate = threading.Event()
        entered = threading.Event()

        def fake_jf_get(path, timeout=8):
            jf_calls["n"] += 1
            entered.set()
            gate.wait(timeout=2.0)
            return {
                "Items": [
                    {"Id": "a" * 32, "Type": "Movie", "ProviderIds": {"Tmdb": "438631"}, "ImageTags": {}}
                ],
                "TotalRecordCount": 1,
            }

        svc._jf_get = fake_jf_get
        results = []

        def worker():
            results.append(svc._library_index())

        threads = [threading.Thread(target=worker) for _ in range(5)]
        for t in threads:
            t.start()
        self.assertTrue(entered.wait(timeout=2.0))
        time.sleep(0.05)
        gate.set()
        for t in threads:
            t.join(timeout=3.0)

        self.assertEqual(len(results), 5)
        self.assertEqual(jf_calls["n"], 1)
        for r in results:
            self.assertEqual(r["by_tmdb"].get(("movie", 438631)), "a" * 32)

    def test_playback_and_download_info_prefetch_item_and_cache_server_id(self):
        item_id = "e" * 32
        item_obj = {
            "Id": item_id,
            "Name": "Arrival",
            "Type": "Movie",
            "ProductionYear": 2016,
            "RunTimeTicks": 6960 * 10_000_000,
            "MediaSources": [
                {
                    "Id": item_id,
                    "Container": "mkv",
                    "Size": 5_000_000_000,
                    "Path": "/media/Arrival.mkv",
                    "MediaStreams": [
                        {"Type": "Video", "Index": 0, "Codec": "h264", "Width": 1920, "Height": 1080},
                        {"Type": "Audio", "Index": 1, "Codec": "aac", "Language": "eng", "IsDefault": True},
                    ],
                }
            ],
            "UserData": {"PlaybackPositionTicks": 0},
        }
        svc = watch.WatchService(
            seerr_client_fn=lambda: None,
            jellyfin_url_fn=lambda: "http://127.0.0.1:8096",
            jellyfin_key_fn=lambda: "jf-key",
            arr_config_fn=lambda: {},
        )
        svc._jf_user_id = lambda timeout=5: "uid-1"
        svc.get_media_segments = lambda iid, uid=None, use_cache=True: []
        svc.get_user_access_token = lambda force_refresh=False: "tok-1"
        svc.is_transcoder_available = lambda force_refresh=False: False

        gets = []

        def fake_jf_get(path, timeout=8):
            gets.append(path)
            if path == "/System/Info/Public":
                return {"Id": "srv-123"}
            if path.startswith(f"/Users/uid-1/Items/{item_id}"):
                return item_obj
            raise AssertionError(f"Unexpected GET {path}")

        svc._jf_get = fake_jf_get
        svc._jf_request = lambda method, path, body=None, timeout=10, include_client_meta=False: {
            "MediaSources": item_obj["MediaSources"],
            "PlaySessionId": "ps-99",
        }

        with mock.patch.object(watch, "lan_ipv4", return_value="192.168.1.50"):
            c1, pb = svc.playback_info({"jellyfinItemId": item_id})
            c2, dl = svc.download_info(jellyfin_item_id_raw=item_id)

        self.assertEqual((c1, c2), (200, 200))
        self.assertEqual(pb["lanServerId"], "srv-123")
        self.assertEqual(dl["lanServerId"], "srv-123")
        # Each endpoint fetched the item only ONCE (no redundant pre-check + full-fetch double GET)
        item_gets = [p for p in gets if p.startswith(f"/Users/uid-1/Items/{item_id}")]
        self.assertEqual(len(item_gets), 2)
        # /System/Info/Public was cached across both calls
        sys_gets = [p for p in gets if p == "/System/Info/Public"]
        self.assertEqual(len(sys_gets), 1)

    def test_syncplay_token_mem_cache_skips_redundant_users_me_and_respects_force_refresh(self):
        with tempfile.TemporaryDirectory() as tmp:
            store_path = os.path.join(tmp, "syncplay.json")
            svc = watch.WatchService(
                seerr_client_fn=lambda: None,
                jellyfin_url_fn=lambda: "http://127.0.0.1:8096",
                jellyfin_key_fn=lambda: "admin-key",
                arr_config_fn=lambda: {},
                syncplay_store_path=store_path,
            )
            calls = []

            def fake_user_req(method, path, auth_header, body=None, timeout=8):
                calls.append((method, path))
                if path == "/QuickConnect/Initiate":
                    return {"Code": "111", "Secret": f"s-{len(calls)}"}
                if path == "/Users/AuthenticateWithQuickConnect":
                    return {"AccessToken": f"tok-{body['Secret']}", "User": {"Id": "uid-1", "Name": "ayush"}}
                if path == "/Users/Me":
                    return {"Id": "uid-1", "Name": "ayush"}
                raise AssertionError(path)

            svc._jf_user_request = fake_user_req
            svc._jf_request = lambda method, path, body=None, timeout=8, include_client_meta=False: True

            r1 = svc._get_or_mint_syncplay_token("uid-1", "ayush", "dev-1", "Phone")
            calls_after_mint = len(calls)
            r2 = svc._get_or_mint_syncplay_token("uid-1", "ayush", "dev-1", "Phone Renamed")
            # Hot-path hit in memory: zero extra /Users/Me network calls
            self.assertEqual(len(calls), calls_after_mint)
            self.assertEqual(r2["accessToken"], r1["accessToken"])
            self.assertEqual(r2["deviceName"], "Phone Renamed")

            # force_refresh bypasses memory & disk cache and mints a fresh token
            r3 = svc._get_or_mint_syncplay_token("uid-1", "ayush", "dev-1", "Phone", force_refresh=True)
            self.assertNotEqual(r3["accessToken"], r1["accessToken"])

    def test_userdata_last_write_cache_is_bounded(self):
        cache = {}
        base_ts = 1000.0
        for i in range(USERDATA_WRITE_CACHE_MAX_ITEMS + 50):
            _put_bounded_ttl_cache(cache, ("ayush", f"item-{i}"), i, 3600.0, USERDATA_WRITE_CACHE_MAX_ITEMS, now=base_ts + i)
        self.assertLessEqual(len(cache), USERDATA_WRITE_CACHE_MAX_ITEMS)
        # Oldest entry evicted, newest preserved
        self.assertNotIn(("ayush", "item-0"), cache)
        self.assertIn(("ayush", f"item-{USERDATA_WRITE_CACHE_MAX_ITEMS + 49}"), cache)


if __name__ == "__main__":
    unittest.main()
