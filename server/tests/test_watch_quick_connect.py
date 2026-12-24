import http.server
import json
import os
import socketserver
import sys
import threading
import unittest
import urllib.parse

SERVER_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
if SERVER_DIR not in sys.path:
    sys.path.insert(0, SERVER_DIR)

import pcapi
import watch as watch_mod
from watch.quick_connect import normalize_quick_connect_code


class _StubJellyfinHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    state = {}

    def log_message(self, fmt, *a):
        pass

    def _send(self, code, payload=None, raw=None):
        body = raw if raw is not None else (json.dumps(payload).encode("utf-8") if payload is not None else b"")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _authorized(self):
        return self.headers.get("Authorization") == 'MediaBrowser Token="good-key"'

    def do_GET(self):
        st = self.state
        if not self._authorized():
            return self._send(401)
        if self.path == "/Users":
            return self._send(200, st.get("users", []))
        if self.path == "/QuickConnect/Enabled":
            return self._send(200, st.get("enabled", True))
        return self._send(404)

    def do_POST(self):
        st = self.state
        u = urllib.parse.urlsplit(self.path)
        if u.path != "/QuickConnect/Authorize":
            return self._send(404)
        st.setdefault("authorize_calls", []).append(dict(urllib.parse.parse_qsl(u.query)))
        if not self._authorized():
            return self._send(401)
        if not st.get("enabled", True):
            return self._send(403, raw=b"Quick connect is disabled")
        q = dict(urllib.parse.parse_qsl(u.query))
        pending = st.setdefault("pending", {})
        if q.get("code") not in pending:
            return self._send(404, raw=b"Error processing request.")
        if pending[q["code"]]:
            return self._send(500, raw=b"Error processing request.")
        pending[q["code"]] = q.get("userId")
        return self._send(200, True)


class _Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class QuickConnectCodeNormalizationTests(unittest.TestCase):
    def test_strips_spaces_and_dashes(self):
        self.assertEqual(normalize_quick_connect_code(" 123 456 "), "123456")
        self.assertEqual(normalize_quick_connect_code("123-456"), "123456")
        self.assertEqual(normalize_quick_connect_code("12\u20133\t45\n6"), "123456")
        self.assertEqual(normalize_quick_connect_code("AbC123"), "AbC123")
        self.assertEqual(normalize_quick_connect_code(123456), "123456")

    def test_rejects_empty_or_bad_input(self):
        for bad in (None, "", "   ", "--", "12;34", "12.34", "abc/def", "x" * 33, True, 1.5, ["1"], {"a": 1}):
            self.assertIsNone(normalize_quick_connect_code(bad), bad)


class QuickConnectAuthorizeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = _Server(("127.0.0.1", 0), _StubJellyfinHandler)
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()

    def setUp(self):
        _StubJellyfinHandler.state = {
            "users": [{"Name": "amrita", "Id": "uid-amrita"}, {"Name": "Ayush", "Id": "uid-ayush"}],
            "enabled": True,
            "pending": {"123456": None},
        }
        self.key = "good-key"
        self.user = "ayush"
        self.svc = self._make_service(f"http://127.0.0.1:{self.port}")

    def _make_service(self, url):
        return watch_mod.WatchService(
            seerr_client_fn=lambda: None,
            jellyfin_url_fn=lambda: url,
            jellyfin_key_fn=lambda: self.key,
            arr_config_fn=lambda: {},
            preferred_user_fn=lambda: self.user,
        )

    def test_success_authorizes_as_active_user(self):
        code, res = self.svc.quick_connect_authorize({"code": " 123 456 "})
        self.assertEqual(code, 200, res)
        self.assertEqual(res, {"ok": True, "user": "Ayush"})
        calls = _StubJellyfinHandler.state["authorize_calls"]
        self.assertEqual(calls, [{"code": "123456", "userId": "uid-ayush"}])
        self.assertEqual(_StubJellyfinHandler.state["pending"]["123456"], "uid-ayush")

    def test_success_with_dashes(self):
        code, res = self.svc.quick_connect_authorize({"code": "123-456"})
        self.assertEqual(code, 200, res)
        self.assertTrue(res["ok"])

    def test_invalid_input_never_calls_jellyfin(self):
        for body in ({}, {"code": ""}, {"code": "  "}, {"code": "12;34"}, None, "123456"):
            code, res = self.svc.quick_connect_authorize(body)
            self.assertEqual(code, 400, body)
            self.assertFalse(res["ok"])
            self.assertEqual(res["reason"], "invalid_input")
        self.assertNotIn("authorize_calls", _StubJellyfinHandler.state)

    def test_unknown_or_expired_code(self):
        code, res = self.svc.quick_connect_authorize({"code": "999999"})
        self.assertEqual(code, 404)
        self.assertFalse(res["ok"])
        self.assertEqual(res["reason"], "invalid_code")
        self.assertIn("invalid or has expired", res["error"])

    def test_already_authorized_code(self):
        self.assertEqual(self.svc.quick_connect_authorize({"code": "123456"})[0], 200)
        code, res = self.svc.quick_connect_authorize({"code": "123456"})
        self.assertEqual(code, 409)
        self.assertEqual(res["reason"], "already_used")

    def test_quick_connect_disabled(self):
        _StubJellyfinHandler.state["enabled"] = False
        code, res = self.svc.quick_connect_authorize({"code": "123456"})
        self.assertEqual(code, 409)
        self.assertEqual(res["reason"], "disabled")
        self.assertIn("Quick Connect is turned off", res["error"])

    def test_bad_api_key(self):
        self.key = "bad-key"
        code, res = self.svc.quick_connect_authorize({"code": "123456"})
        self.assertEqual(code, 502)
        self.assertEqual(res["reason"], "jellyfin_error")

    def test_missing_api_key(self):
        def no_key():
            raise ValueError("no Jellyfin API key")
        self.svc._jellyfin_key_fn = no_key
        code, res = self.svc.quick_connect_authorize({"code": "123456"})
        self.assertEqual(code, 503)
        self.assertEqual(res["reason"], "no_api_key")

    def test_jellyfin_unreachable(self):
        svc = self._make_service("http://127.0.0.1:1")
        code, res = svc.quick_connect_authorize({"code": "123456"})
        self.assertEqual(code, 502)
        self.assertEqual(res["reason"], "unreachable")
        self.assertIn("unreachable", res["error"])

    def test_unknown_jellyfin_user_does_not_fall_back_to_first_user(self):
        self.user = "ghost"
        code, res = self.svc.quick_connect_authorize({"code": "123456"})
        self.assertEqual(code, 403)
        self.assertEqual(res["reason"], "no_user")
        self.assertNotIn("authorize_calls", _StubJellyfinHandler.state)

    def test_member_principal_authorizes_as_own_jellyfin_user(self):
        self.user = "amrita"
        code, res = self.svc.quick_connect_authorize({"code": "123456"})
        self.assertEqual(code, 200, res)
        self.assertEqual(_StubJellyfinHandler.state["pending"]["123456"], "uid-amrita")


class QuickConnectRouteTests(unittest.TestCase):
    def test_post_route_dispatches_to_watch_service(self):
        calls = []

        class _FakeWatch:
            def quick_connect_authorize(self, body):
                calls.append(body)
                return 200, {"ok": True}

        orig = pcapi.WATCH
        pcapi.WATCH = _FakeWatch()
        try:
            res = pcapi.route_round4_post("/api/watch/quick-connect/authorize", {"code": "123456"})
        finally:
            pcapi.WATCH = orig
        self.assertEqual(res, (200, {"ok": True}))
        self.assertEqual(calls, [{"code": "123456"}])

    def test_members_may_authorize_their_own_devices(self):
        import auth_users
        self.assertTrue(auth_users.is_member_allowed_request("POST", "/api/watch/quick-connect/authorize"))


if __name__ == "__main__":
    unittest.main()
