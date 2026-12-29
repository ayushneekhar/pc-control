"""Unit tests for serving the Watch + Projector Remote Web SPA from pcapi at /pc/watch/."""
import gzip
import http.client
import json
import os
import sys
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import pcapi  # noqa: E402


class WatchWebStaticTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

        self.dist = os.path.join(self.tmp.name, "dist")
        self.assets = os.path.join(self.dist, "assets")
        os.makedirs(self.assets, exist_ok=True)

        self.index_html = (
            "<!doctype html><html><head><title>Watch</title></head>"
            "<body><div id='root'></div>" + ("<!-- pad -->" * 60) + "</body></html>"
        ).encode("utf-8")
        self.app_js = ("console.log('watch-web');\n" * 40).encode("utf-8")
        self.app_css = ("body{background:#000;color:#F5F5F5;}\n" * 30).encode("utf-8")
        self.manifest = json.dumps({"name": "Watch", "start_url": "/pc/watch/"}).encode("utf-8")
        self.icon_svg = b"<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 10 10'></svg>"
        self.icon_png = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"

        with open(os.path.join(self.dist, "index.html"), "wb") as f:
            f.write(self.index_html)
        with open(os.path.join(self.assets, "index-abc123.js"), "wb") as f:
            f.write(self.app_js)
        with open(os.path.join(self.assets, "index-xyz789.css"), "wb") as f:
            f.write(self.app_css)
        with open(os.path.join(self.dist, "manifest.json"), "wb") as f:
            f.write(self.manifest)
        with open(os.path.join(self.dist, "icon.svg"), "wb") as f:
            f.write(self.icon_svg)
        with open(os.path.join(self.dist, "icon-192.png"), "wb") as f:
            f.write(self.icon_png)

        # Outside secret file to verify path traversal & symlink escape are blocked
        self.secret_file = os.path.join(self.tmp.name, "secret.txt")
        with open(self.secret_file, "wb") as f:
            f.write(b"TOP-SECRET-DATA")
        os.symlink(self.secret_file, os.path.join(self.dist, "escape.txt"))

        env_patch = mock.patch.dict(os.environ, {"PCAPI_WATCH_WEB_DIST": self.dist})
        env_patch.start()
        self.addCleanup(env_patch.stop)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.addCleanup(self.httpd.server_close)
        self.addCleanup(self.httpd.shutdown)

    def _raw_request(self, method, path, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        try:
            conn.request(method, path, headers=headers or {})
            resp = conn.getresponse()
            body = resp.read()
            hdrs = {k.lower(): v for k, v in resp.getheaders()}
            return resp.status, hdrs, body
        finally:
            conn.close()

    def test_redirect_without_trailing_slash(self):
        status, hdrs, body = self._raw_request("GET", "/pc/watch")
        self.assertEqual(status, 301)
        self.assertEqual(hdrs.get("location"), "/pc/watch/")
        self.assertEqual(body, b"")

        status2, hdrs2, _ = self._raw_request("GET", "/pc/watch?tab=remote")
        self.assertEqual(status2, 301)
        self.assertEqual(hdrs2.get("location"), "/pc/watch/?tab=remote")

    def test_serves_index_and_head_without_api_auth(self):
        # Simulate public request (no Tailscale header, no Bearer token, X-Forwarded-For present)
        pub_hdrs = {"X-Forwarded-For": "203.0.113.5", "Host": "api.neekhar.dev"}
        status, hdrs, body = self._raw_request("GET", "/pc/watch/", headers=pub_hdrs)
        self.assertEqual(status, 200)
        self.assertEqual(hdrs.get("content-type"), "text/html; charset=utf-8")
        self.assertEqual(hdrs.get("cache-control"), "no-cache")
        self.assertEqual(hdrs.get("x-content-type-options"), "nosniff")
        # The shell is served with the Watch link-preview card in place of its <title>.
        self.assertEqual(body, pcapi.inject_link_preview(self.index_html, "watch", "https://api.neekhar.dev"))
        self.assertIn(b'content="https://api.neekhar.dev/pc/watch/og-watch.jpg"', body)

        # HEAD returns headers and empty body
        h_status, h_hdrs, h_body = self._raw_request("HEAD", "/pc/watch/", headers=pub_hdrs)
        self.assertEqual(h_status, 200)
        self.assertEqual(h_hdrs.get("content-type"), "text/html; charset=utf-8")
        self.assertEqual(h_body, b"")

        # Verify /pc/api/* still enforces auth for the same public client
        api_status, _, _ = self._raw_request("GET", "/pc/api/whoami", headers=pub_hdrs)
        self.assertEqual(api_status, 403)

    def test_spa_fallback_routes(self):
        for route in ("/pc/watch/remote", "/pc/watch/discover", "/pc/watch/space", "/pc/watch/movie/550"):
            status, hdrs, body = self._raw_request("GET", route)
            self.assertEqual(status, 200, route)
            self.assertEqual(hdrs.get("content-type"), "text/html; charset=utf-8")
            self.assertEqual(hdrs.get("cache-control"), "no-cache")
            origin = f"https://127.0.0.1:{self.port}"
            self.assertEqual(body, pcapi.inject_link_preview(self.index_html, "watch", origin), route)

    def test_hashed_assets_immutable_cache_and_mime_types(self):
        st_js, h_js, b_js = self._raw_request("GET", "/pc/watch/assets/index-abc123.js")
        self.assertEqual(st_js, 200)
        self.assertEqual(h_js.get("content-type"), "application/javascript; charset=utf-8")
        self.assertEqual(h_js.get("cache-control"), "public, max-age=31536000, immutable")
        self.assertEqual(b_js, self.app_js)

        st_css, h_css, b_css = self._raw_request("GET", "/pc/watch/assets/index-xyz789.css")
        self.assertEqual(st_css, 200)
        self.assertEqual(h_css.get("content-type"), "text/css; charset=utf-8")
        self.assertEqual(h_css.get("cache-control"), "public, max-age=31536000, immutable")
        self.assertEqual(b_css, self.app_css)

        # Gzip compression for text assets
        st_gz, h_gz, b_gz = self._raw_request(
            "GET",
            "/pc/watch/assets/index-abc123.js",
            headers={"Accept-Encoding": "gzip, deflate"},
        )
        self.assertEqual(st_gz, 200)
        self.assertEqual(h_gz.get("content-encoding"), "gzip")
        self.assertEqual(gzip.decompress(b_gz), self.app_js)

    def test_root_static_pwa_assets_mime_and_cache(self):
        cases = [
            ("/pc/watch/manifest.json", "application/json; charset=utf-8", self.manifest),
            ("/pc/watch/icon.svg", "image/svg+xml", self.icon_svg),
            ("/pc/watch/icon-192.png", "image/png", self.icon_png),
        ]
        for path, expected_ct, expected_body in cases:
            st, hdrs, body = self._raw_request("GET", path)
            self.assertEqual(st, 200, path)
            self.assertEqual(hdrs.get("content-type"), expected_ct)
            self.assertEqual(hdrs.get("cache-control"), "public, max-age=3600")
            self.assertEqual(body, expected_body)

    def test_missing_assets_return_404_not_index(self):
        for missing in ("/pc/watch/assets/missing-hash.js", "/pc/watch/assets/missing.css", "/pc/watch/nope.png"):
            st, hdrs, body = self._raw_request("GET", missing)
            self.assertEqual(st, 404, missing)
            self.assertIn("application/json", hdrs.get("content-type", ""))
            self.assertNotIn(b"<!doctype html>", body)

    def test_path_traversal_and_symlink_escape_rejected(self):
        bad_paths = [
            "/pc/watch/../secret.txt",
            "/pc/watch/%2e%2e/secret.txt",
            "/pc/watch/assets/../../secret.txt",
            "/pc/watch/..\\secret.txt",
            "/pc/watch/assets/%2e%2e%2f%2e%2e%2fsecret.txt",
        ]
        for p in bad_paths:
            st, _, body = self._raw_request("GET", p)
            self.assertIn(st, (400, 403), p)
            self.assertNotIn(b"TOP-SECRET-DATA", body)

        # Symlink pointing outside dist root must return 403
        st_sym, _, body_sym = self._raw_request("GET", "/pc/watch/escape.txt")
        self.assertEqual(st_sym, 403)
        self.assertNotIn(b"TOP-SECRET-DATA", body_sym)

    def test_missing_dist_returns_503(self):
        empty_dir = os.path.join(self.tmp.name, "empty-dist")
        os.makedirs(empty_dir, exist_ok=True)
        with mock.patch.dict(os.environ, {"PCAPI_WATCH_WEB_DIST": empty_dir}):
            st, hdrs, body = self._raw_request("GET", "/pc/watch/")
            self.assertEqual(st, 503)
            self.assertIn("application/json", hdrs.get("content-type", ""))
            self.assertIn(b"not built", body)


if __name__ == "__main__":
    unittest.main()
