"""Unit tests for Phases 1-4 server performance optimizations."""

import gzip
import http.server
import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request

_SERVER_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _SERVER_DIR not in sys.path:
    sys.path.insert(0, _SERVER_DIR)

import pcapi
import watch


class GzipAndHelpersTests(unittest.TestCase):
    def test_accepts_gzip_header_parsing(self):
        self.assertTrue(pcapi._accepts_gzip("gzip, deflate, br"))
        self.assertTrue(pcapi._accepts_gzip("deflate, GZIP;q=0.8"))
        self.assertFalse(pcapi._accepts_gzip(""))
        self.assertFalse(pcapi._accepts_gzip("identity"))
        self.assertFalse(pcapi._accepts_gzip("gzip;q=0"))
        self.assertFalse(pcapi._accepts_gzip("gzip; q=0.0, br"))

    def test_send_json_gzip_and_compact(self):
        big_payload = {"items": [{"id": i, "title": f"Movie Title {i}"} for i in range(60)]}
        small_payload = {"ok": True}

        class TestHandler(pcapi.H):
            def do_GET(self):
                if self.path == "/big":
                    return self.send_json(200, big_payload)
                return self.send_json(200, small_payload)

            def log_message(self, *args):
                pass

        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), TestHandler)
        port = srv.server_address[1]
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            # Big payload with Accept-Encoding: gzip -> compressed
            req = urllib.request.Request(f"http://127.0.0.1:{port}/big", headers={"Accept-Encoding": "gzip"})
            with urllib.request.urlopen(req, timeout=5) as r:
                self.assertEqual(r.headers.get("Content-Encoding"), "gzip")
                self.assertEqual(r.headers.get("Vary"), "Accept-Encoding")
                raw = r.read()
                decompressed = gzip.decompress(raw)
                self.assertLess(len(raw), len(decompressed))
                # Compact JSON: no ": " spacing
                self.assertNotIn(b'": ', decompressed)
                self.assertEqual(json.loads(decompressed), big_payload)

            # Big payload without gzip -> plain compact JSON
            req_plain = urllib.request.Request(f"http://127.0.0.1:{port}/big", headers={"Accept-Encoding": "identity"})
            with urllib.request.urlopen(req_plain, timeout=5) as r:
                self.assertIsNone(r.headers.get("Content-Encoding"))
                raw = r.read()
                self.assertNotIn(b'": ', raw)
                self.assertEqual(json.loads(raw), big_payload)

            # Small payload (<1024 bytes) -> never gzipped even when Accept-Encoding: gzip
            req_small = urllib.request.Request(f"http://127.0.0.1:{port}/small", headers={"Accept-Encoding": "gzip"})
            with urllib.request.urlopen(req_small, timeout=5) as r:
                self.assertIsNone(r.headers.get("Content-Encoding"))
                self.assertEqual(json.loads(r.read()), small_payload)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_mtime_key_caches(self):
        with tempfile.TemporaryDirectory() as d:
            jf_file = os.path.join(d, "jf.key")
            arr_file = os.path.join(d, "config.xml")
            seerr_file = os.path.join(d, "settings.json")
            with open(jf_file, "w") as f:
                f.write("jf-key-1\n")
            with open(arr_file, "w") as f:
                f.write("<Config><ApiKey>arrkey1</ApiKey></Config>")
            with open(seerr_file, "w") as f:
                json.dump({"main": {"apiKey": "seerrkey1"}}, f)

            self.assertEqual(pcapi._read_cached_text_key(jf_file), "jf-key-1")
            self.assertEqual(pcapi._read_arr_api_key(arr_file), "arrkey1")
            self.assertEqual(pcapi._read_seerr_api_key(seerr_file), "seerrkey1")

            # Rewrite with bumped mtime_ns and verify cache invalidation
            with open(jf_file, "w") as f:
                f.write("jf-key-2\n")
            st = os.stat(jf_file)
            os.utime(jf_file, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000_000))
            self.assertEqual(pcapi._read_cached_text_key(jf_file), "jf-key-2")

    def test_space_jobs_route_no_rclone(self):
        code, body = pcapi.route_round4_get("/api/space/jobs", {})
        self.assertEqual(code, 200)
        self.assertIn("jobs", body)
        self.assertIsInstance(body["jobs"], list)
        self.assertIn("ts", body)


class HealthCacheTests(unittest.TestCase):
    def test_health_report_ttl_and_invalidation(self):
        calls = {"n": 0}
        orig_sources = pcapi.health_sources

        def fake_sources(timeout=pcapi.HEALTH_TIMEOUT):
            calls["n"] += 1
            return {
                "services": lambda: {"units": []},
                "downloads": lambda: {"qbt": "ok", "stalled": 0},
                "radarr": lambda: {"queue": 0, "needs_action": 0, "items": []},
                "sonarr": lambda: {"queue": 0, "needs_action": 0, "items": []},
                "jellyfin": lambda: {"streams": []},
                "disks": lambda: {"disks": []},
            }

        pcapi.health_sources = fake_sources
        pcapi.invalidate_health_cache()
        try:
            r1 = pcapi.health_report()
            r2 = pcapi.health_report()
            self.assertEqual(calls["n"], 1)
            self.assertEqual(r1, r2)

            pcapi.invalidate_health_cache()
            pcapi.health_report()
            self.assertEqual(calls["n"], 2)
        finally:
            pcapi.health_sources = orig_sources
            pcapi.invalidate_health_cache()


class WatchSplitCacheTests(unittest.TestCase):
    def test_discovery_rails_survive_playback_cache_invalidation(self):
        seerr_calls = {"n": 0}

        class FakeSeerr:
            def _req(self, method, path, body=None, timeout=10):
                seerr_calls["n"] += 1
                return {
                    "results": [
                        {
                            "id": 101,
                            "mediaType": "movie",
                            "title": "Dune",
                            "releaseDate": "2021-10-22",
                            "overview": "Desert planet.",
                            "posterPath": "/dune.jpg",
                            "backdropPath": "/dune_bg.jpg",
                            "voteAverage": 8.0,
                            "mediaInfo": {"status": 1},
                        }
                    ]
                }

        with tempfile.TemporaryDirectory() as d:
            wl = watch.WatchlistStore(os.path.join(d, "wl.json"))
            svc = watch.WatchService(
                seerr_client_fn=lambda: FakeSeerr(),
                jellyfin_url_fn=lambda: "http://127.0.0.1:1",
                jellyfin_key_fn=lambda: "k",
                arr_config_fn=lambda: {},
                downloads_fn=lambda: None,
                watchlist_store=wl,
            )
            svc._jf_user_id = lambda timeout=5: "uid1"
            svc._library_index = lambda force_refresh=False: {"by_tmdb": {}, "series_tmdb": {}, "has_logo": set(), "total": 0}
            svc._fetch_continue_watching = lambda uid, sm: []
            svc._fetch_recently_added = lambda uid, wids: []
            svc._fetch_active_downloads = lambda: []

            code1, p1 = svc.home(force_refresh=False)
            self.assertEqual(code1, 200)
            first_calls = seerr_calls["n"]
            self.assertGreater(first_calls, 0)
            self.assertFalse(p1["rails"][0]["items"][0]["inWatchlist"])

            # Simulate Jellyfin playback webhook + watchlist add
            wl.mutate(101, "movie", action="add", meta={"title": "Dune"})
            svc.invalidate_caches(clear_library=False)

            code2, p2 = svc.home(force_refresh=False)
            self.assertEqual(code2, 200)
            # Zero new Seerr calls; cached rails re-enriched in memory!
            self.assertEqual(seerr_calls["n"], first_calls)
            self.assertTrue(p2["rails"][0]["items"][0]["inWatchlist"])

            # Explicit ?refresh=1 bypasses rails cache
            code3, _ = svc.home(force_refresh=True)
            self.assertEqual(code3, 200)
            self.assertGreater(seerr_calls["n"], first_calls)


class JellyfinImage304AndLruTests(unittest.TestCase):
    def test_image_proxy_lru_and_304(self):
        hits = {"n": 0}
        img_bytes = b"\xff\xd8\xff\xe0" + b"0" * 512

        class FakeJf(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                hits["n"] += 1
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("ETag", '"jf-etag-abc"')
                self.send_header("Content-Length", str(len(img_bytes)))
                self.end_headers()
                self.wfile.write(img_bytes)

            def log_message(self, *args):
                pass

        jf_srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeJf)
        jf_port = jf_srv.server_address[1]
        threading.Thread(target=jf_srv.serve_forever, daemon=True).start()

        orig_jf_url = pcapi.JELLYFIN_URL
        orig_jf_key_file = pcapi.JELLYFIN_KEY_FILE
        orig_allow_local = pcapi.ALLOW_UNAUTH_LOCAL
        orig_local_auth = pcapi.local_token_authorized
        with tempfile.TemporaryDirectory() as d:
            kf = os.path.join(d, "jf.key")
            with open(kf, "w") as f:
                f.write("test-jf-key\n")
            pcapi.JELLYFIN_URL = f"http://127.0.0.1:{jf_port}"
            pcapi.JELLYFIN_KEY_FILE = kf
            pcapi.ALLOW_UNAUTH_LOCAL = True
            pcapi.local_token_authorized = lambda _hdrs: True

            api_srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
            api_port = api_srv.server_address[1]
            threading.Thread(target=api_srv.serve_forever, daemon=True).start()
            try:
                item_id = "a" * 32
                url = f"http://127.0.0.1:{api_port}/pc/api/jellyfin/image/{item_id}?type=Primary&maxWidth=400"
                with urllib.request.urlopen(url, timeout=5) as r1:
                    self.assertEqual(r1.status, 200)
                    etag = r1.headers.get("ETag")
                    self.assertEqual(etag, '"jf-etag-abc"')
                    self.assertEqual(r1.read(), img_bytes)
                self.assertEqual(hits["n"], 1)

                # Second request served from 20 MB LRU cache -> still 1 Jellyfin hit!
                with urllib.request.urlopen(url, timeout=5) as r2:
                    self.assertEqual(r2.status, 200)
                    self.assertEqual(r2.read(), img_bytes)
                self.assertEqual(hits["n"], 1)

                # Third request with matching If-None-Match -> 304 Not Modified
                req3 = urllib.request.Request(url, headers={"If-None-Match": etag})
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(req3, timeout=5)
                self.assertEqual(ctx.exception.code, 304)
                self.assertEqual(ctx.exception.headers.get("ETag"), etag)
                self.assertEqual(hits["n"], 1)
            finally:
                api_srv.shutdown()
                api_srv.server_close()
                jf_srv.shutdown()
                jf_srv.server_close()
                pcapi.JELLYFIN_URL = orig_jf_url
                pcapi.JELLYFIN_KEY_FILE = orig_jf_key_file
                pcapi.ALLOW_UNAUTH_LOCAL = orig_allow_local
                pcapi.local_token_authorized = orig_local_auth


if __name__ == "__main__":
    unittest.main()
