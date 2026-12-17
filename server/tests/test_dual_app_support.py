"""Comprehensive tests for Wave 1B dual-app backend support (PC Control + standalone Watch)."""
from __future__ import annotations

import io
import json
import os
import shutil
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import auth_users as auth_users_mod  # noqa: E402
import pcapi  # noqa: E402


class _FakeGoogleFCM(BaseHTTPRequestHandler):
    """Minimal OAuth2 + FCM HTTP v1 fake that records every delivered message."""

    log: list[dict] = []

    def log_message(self, *args):
        pass

    def _reply(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        if self.path == "/token":
            return self._reply(200, {"access_token": "tok-dual-app", "expires_in": 3600})
        msg = json.loads(raw)["message"]
        self.log.append(msg)
        return self._reply(200, {"name": "projects/test/messages/1"})


class _FakeUpstreamResponse:
    def __init__(self, body: bytes, content_length: int | None = None):
        self._buf = io.BytesIO(body)
        self.headers = {"Content-Length": str(len(body) if content_length is None else content_length)}

    def read(self, n=-1):
        return self._buf.read(n)

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self._buf.close()


def _make_fake_sa(tmp_dir: str, token_uri: str) -> str:
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import rsa

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048).private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ).decode("ascii")
    sa_path = os.path.join(tmp_dir, "sa.json")
    with open(sa_path, "w", encoding="utf-8") as f:
        json.dump(
            {
                "type": "service_account",
                "project_id": "test-proj",
                "private_key_id": "kid1",
                "private_key": key,
                "client_email": "fcm@test-proj.iam.gserviceaccount.com",
                "token_uri": token_uri,
            },
            f,
        )
    return sa_path


class DualAppPushRoutingTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fcm_srv = ThreadingHTTPServer(("127.0.0.1", 0), _FakeGoogleFCM)
        threading.Thread(target=cls.fcm_srv.serve_forever, daemon=True).start()
        cls.fcm_base = f"http://127.0.0.1:{cls.fcm_srv.server_address[1]}"
        cls.root_dir = tempfile.mkdtemp(prefix="dual-app-push-")
        cls.sa_path = _make_fake_sa(cls.root_dir, cls.fcm_base + "/token")

    @classmethod
    def tearDownClass(cls):
        cls.fcm_srv.shutdown()
        cls.fcm_srv.server_close()
        shutil.rmtree(cls.root_dir, ignore_errors=True)

    def setUp(self):
        _FakeGoogleFCM.log.clear()
        self.data_dir = tempfile.mkdtemp(dir=self.root_dir)
        self.push = pcapi.Push(sa_path=self.sa_path, data_dir=self.data_dir, api=self.fcm_base)
        self.notify = pcapi.Notify(self.push, data_dir=self.data_dir)
        # Enable Watch-relevant categories that default OFF so Notify.send exercises FCM delivery.
        self.notify.update(
            {
                "categories": {
                    "available": {"app": True},
                    "grabbed": {"app": True},
                    "problems": {"app": True},
                    "qwen_done": {"app": True},
                    "cats": {"app": True},
                }
            }
        )
        self.tok_pc = "pc_tok:" + "a" * 40
        self.tok_watch = "watch_tok:" + "b" * 40
        self.tok_amrita_pc = "amrita_pc:" + "c" * 40
        self.tok_amrita_watch = "amrita_wt:" + "d" * 40

    def _wait_for_messages(self, count: int, timeout: float = 2.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if len(_FakeGoogleFCM.log) >= count:
                return
            time.sleep(0.02)

    def test_register_app_validation_defaults_persistence_and_status(self):
        # Omitted app defaults to "pccontrol"
        code, res = self.push.register(self.tok_pc, "Pixel PC")
        self.assertEqual(code, 200)
        self.assertEqual(res["app"], "pccontrol")
        self.assertEqual(res["devices"], 1)

        # Explicit "watch" (case/whitespace normalized)
        code, res = self.push.register(self.tok_watch, "Pixel Watch", app="  Watch ")
        self.assertEqual(code, 200)
        self.assertEqual(res["app"], "watch")
        self.assertEqual(res["devices"], 2)

        # Invalid app values rejected with 400
        for bad_app in ("unknown", "netflix", 123, True, ["watch"]):
            code, err = self.push.register("bad_app_tok:" + "z" * 30, "Phone", app=bad_app)
            self.assertEqual(code, 400, f"Expected 400 for app={bad_app!r}")
            self.assertIn("error", err)

        # Empty string and None default to "pccontrol"
        tok_empty = "empty_app_tok:" + "e" * 30
        code, res = self.push.register(tok_empty, "Old Build", app="")
        self.assertEqual(code, 200)
        self.assertEqual(res["app"], "pccontrol")

        # Status exposes app per device and summary counts while keeping `devices` as int
        st = self.push.status()
        self.assertEqual(st["devices"], 3)
        self.assertEqual(st["by_app"], {"pccontrol": 2, "watch": 1})
        by_name = {d["name"]: d for d in st["registered_devices"]}
        self.assertEqual(by_name["Pixel PC"]["app"], "pccontrol")
        self.assertEqual(by_name["Pixel Watch"]["app"], "watch")
        self.assertEqual(by_name["Old Build"]["app"], "pccontrol")
        # Never leaks full raw tokens
        for d in st["registered_devices"]:
            self.assertTrue(d["token"].startswith("…"))
            self.assertLessEqual(len(d["token"]), 8)

        # Querying status with a specific token reports its app
        st_watch = self.push.status(self.tok_watch)
        self.assertTrue(st_watch["registered"])
        self.assertEqual(st_watch["app"], "watch")

        # Reloading from disk preserves app and defaults legacy entries without `app` to "pccontrol"
        tokens_file = os.path.join(self.data_dir, "push-tokens.json")
        with open(tokens_file, encoding="utf-8") as f:
            persisted = json.load(f)
        self.assertEqual(persisted[self.tok_watch]["app"], "watch")
        legacy_tok = "legacy_tok:" + "f" * 35
        persisted[legacy_tok] = {"name": "Legacy v2.28", "added": 1700000000, "seen": 1700000000}
        with open(tokens_file, "w", encoding="utf-8") as f:
            json.dump(persisted, f)

        reloaded = pcapi.Push(sa_path=self.sa_path, data_dir=self.data_dir, api=self.fcm_base)
        self.assertEqual(reloaded.status(legacy_tok)["app"], "pccontrol")
        self.assertEqual(reloaded.status(self.tok_watch)["app"], "watch")

    def test_smart_routing_watch_vs_pccontrol_when_both_registered(self):
        self.push.register(self.tok_pc, "Pixel PC", app="pccontrol")
        self.push.register(self.tok_watch, "Pixel Watch", app="watch")

        # 1. Watch-owned categories -> ONLY watch token (no duplicate on PC Control)
        for cat in ("available", "grabbed", "problems", "qwen_done"):
            _FakeGoogleFCM.log.clear()
            res = self.push.send_all({"kind": "notify", "id": f"id-{cat}", "cat": cat, "title": "T", "body": "B"})
            self.assertEqual(len(res), 1, cat)
            self.assertEqual(res[0]["app"], "watch")
            self.assertEqual([m["token"] for m in _FakeGoogleFCM.log], [self.tok_watch], cat)

        # 2. Watch-owned alias categories & payload kinds -> ONLY watch token
        for payload in (
            {"kind": "notify", "id": "m1", "cat": "media", "title": "T", "body": "B"},
            {"kind": "notify", "id": "m2", "cat": "jellyfin", "title": "T", "body": "B"},
            {"kind": "notify", "id": "m3", "cat": "syncplay", "title": "T", "body": "B"},
            {"kind": "downloads", "id": "live", "why": "radarr"},
            {"kind": "tv_session", "id": "tv-session", "state": "playing"},
            {"kind": "tv_remote", "id": "tv-1", "title": "TV"},
            {"kind": "syncplay", "id": "sp-1", "title": "SyncPlay invite"},
            {"kind": "media_ready", "id": "mr-1", "title": "Dune ready"},
        ):
            _FakeGoogleFCM.log.clear()
            res = self.push.send_all(payload)
            self.assertEqual([m["token"] for m in _FakeGoogleFCM.log], [self.tok_watch], payload)
            self.assertEqual(res[0]["app"], "watch")

        # 3. PC-Control-owned categories & kinds -> ONLY pccontrol token (NEVER watch!)
        for payload in (
            {"kind": "notify", "id": "c1", "cat": "chat", "title": "Agent", "body": "Done"},
            {"kind": "notify", "id": "c2", "cat": "root", "title": "Root", "body": "Approve"},
            {"kind": "notify", "id": "c3", "cat": "results", "title": "Done", "body": "ok"},
            {"kind": "notify", "id": "c4", "cat": "system", "title": "Sys", "body": "Alert"},
            {"kind": "notify", "id": "c5", "cat": "service_down", "title": "Svc", "body": "Down"},
            {"kind": "notify", "id": "c6", "cat": "vpn_down", "title": "VPN", "body": "Down"},
            {"kind": "notify", "id": "c7", "cat": "cats", "title": "Cat", "body": "Meow"},
            {"kind": "notify", "id": "c8", "cat": "other", "title": "Other", "body": "Hi"},
            {"kind": "request", "id": "r1", "title": "Root approval needed", "body": "apt"},
            {"kind": "result", "id": "r2", "title": "Command finished", "body": "apt"},
            {"kind": "dismiss", "id": "r3"},
            {"kind": "browser_handoff", "id": "h1", "title": "Browser action needed", "body": "Login"},
            {"kind": "browser_handoff_dismiss", "id": "h1", "event": "completed"},
        ):
            _FakeGoogleFCM.log.clear()
            res = self.push.send_all(payload)
            self.assertEqual([m["token"] for m in _FakeGoogleFCM.log], [self.tok_pc], payload)
            self.assertEqual(res[0]["app"], "pccontrol")

    def test_smart_fallback_to_pccontrol_when_no_watch_token_registered(self):
        # Single-app phone with only legacy PC Control registered
        self.push.register(self.tok_pc, "Pixel PC")

        # Media/Watch alerts MUST fall back to pccontrol so zero alerts are dropped
        for payload in (
            {"kind": "notify", "id": "a1", "cat": "available", "title": "Ready", "body": "Matrix"},
            {"kind": "downloads", "id": "live", "why": "sonarr"},
            {"kind": "tv_session", "id": "tv-session", "state": "playing"},
            {"kind": "syncplay", "id": "sp1", "title": "Watch party"},
        ):
            _FakeGoogleFCM.log.clear()
            res = self.push.send_all(payload)
            self.assertEqual(len(res), 1)
            self.assertEqual(res[0]["app"], "pccontrol")
            self.assertEqual([m["token"] for m in _FakeGoogleFCM.log], [self.tok_pc], payload)

    def test_pccontrol_alerts_never_fall_back_to_watch_when_only_watch_registered(self):
        self.push.register(self.tok_watch, "Pixel Watch Only", app="watch")

        # PC-Control alerts send to ZERO tokens (never leak to Watch!)
        for payload in (
            {"kind": "notify", "id": "ch1", "cat": "chat", "title": "Agent", "body": "Secret reply"},
            {"kind": "request", "id": "rt1", "title": "Root approval needed", "body": "sudo"},
            {"kind": "browser_handoff", "id": "bh1", "title": "Browser", "body": "CAPTCHA"},
            {"kind": "notify", "id": "sy1", "cat": "system", "title": "Backup", "body": "Failed"},
        ):
            _FakeGoogleFCM.log.clear()
            res = self.push.send_all(payload)
            self.assertEqual(res, [], payload)
            self.assertEqual(_FakeGoogleFCM.log, [], payload)

        # Watch alerts still deliver to Watch
        res = self.push.send_all({"kind": "notify", "id": "av1", "cat": "available", "title": "Ready", "body": "Dune"})
        self.assertEqual(len(res), 1)
        self.assertEqual([m["token"] for m in _FakeGoogleFCM.log], [self.tok_watch])

    def test_notify_pipeline_end_to_end_routing(self):
        self.push.register(self.tok_pc, "Pixel PC", app="pccontrol")
        self.push.register(self.tok_watch, "Pixel Watch", app="watch")

        # 1. Media available via Notify.send -> Watch only
        code, res = self.notify.send("available", "🍿 Ready to watch", "Dune (2021)", link="neekharwatch://movie/438631")
        self.assertEqual((code, res["app"]), (200, "queued"))

        # 2. Chat via Notify.send -> PC Control only
        code, res = self.notify.send("chat", "Agent replied", "All tests passed")
        self.assertEqual((code, res["app"]), (200, "queued"))

        # 3. Live download milestone -> Watch only
        self.assertEqual(self.notify.send_downloads_milestone({"event": "completed", "done_names": ["Dune"]}), "queued")

        # 4. TV session transition -> Watch only
        self.assertEqual(self.notify.send_tv_session_transition({"state": "playing", "title": "Dune"}), "queued")

        # 5. Browser handoff -> PC Control only
        self.assertEqual(
            self.notify.send_browser_handoff({"id": "ho_123", "domain": "example.com", "reason": "Sign in"}, "created"),
            "queued",
        )

        self._wait_for_messages(5)
        self.assertEqual(len(_FakeGoogleFCM.log), 5)
        routed = [(m["data"].get("kind"), m["data"].get("cat"), m["token"]) for m in _FakeGoogleFCM.log]
        self.assertEqual(
            routed,
            [
                ("notify", "available", self.tok_watch),
                ("notify", "chat", self.tok_pc),
                ("downloads", None, self.tok_watch),
                ("tv_session", None, self.tok_watch),
                ("browser_handoff", None, self.tok_pc),
            ],
        )

    def test_multi_user_per_owner_smart_routing_and_isolation(self):
        # Ayush has BOTH pccontrol (legacy, no user_id) and watch (user_id="ayush")
        self.push.register(self.tok_pc, "Ayush PC")
        self.push.register(self.tok_watch, "Ayush Watch", app="watch", user_id="ayush")
        # Amrita has ONLY pccontrol initially
        self.push.register(self.tok_amrita_pc, "Amrita Phone", app="pccontrol", user_id="amrita")

        # Broadcast watch alert: Ayush gets Watch ONLY (legacy PC token deduplicated!), Amrita falls back to PC Control!
        _FakeGoogleFCM.log.clear()
        self.push.send_all({"kind": "notify", "id": "b1", "cat": "available", "title": "Ready", "body": "Show"})
        self.assertEqual({m["token"] for m in _FakeGoogleFCM.log}, {self.tok_watch, self.tok_amrita_pc})

        # User-scoped watch alert for Amrita only -> never goes to Ayush
        _FakeGoogleFCM.log.clear()
        self.push.send_all(
            {"kind": "notify", "id": "b2", "cat": "available", "title": "Ready", "body": "Show"},
            user_id="amrita",
        )
        self.assertEqual([m["token"] for m in _FakeGoogleFCM.log], [self.tok_amrita_pc])

        # Once Amrita registers her standalone Watch token, her watch alerts switch to her Watch token ONLY
        self.push.register(self.tok_amrita_watch, "Amrita Watch", app="watch", user_id="amrita")
        _FakeGoogleFCM.log.clear()
        self.push.send_all(
            {"kind": "notify", "id": "b3", "cat": "available", "title": "Ready", "body": "Show"},
            user_id="amrita",
        )
        self.assertEqual([m["token"] for m in _FakeGoogleFCM.log], [self.tok_amrita_watch])

        # User-scoped PC alert for Ayush only -> Ayush's PC token only (never Amrita, never Watch)
        _FakeGoogleFCM.log.clear()
        self.push.send_all(
            {"kind": "notify", "id": "b4", "cat": "chat", "title": "Chat", "body": "Hi"},
            user_id="ayush",
        )
        self.assertEqual([m["token"] for m in _FakeGoogleFCM.log], [self.tok_pc])


class ReleaseTagFilteringAndEndpointsTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="dual-app-http-")
        self.users_file = os.path.join(self.tmp, "users.json")
        self.sessions_file = os.path.join(self.tmp, "sessions.json")
        self.local_tok_file = os.path.join(self.tmp, "local-token")
        self.api_tok_file = os.path.join(self.tmp, "api-token")
        self.cf_file = os.path.join(self.tmp, "cf-access.json")
        with open(self.api_tok_file, "w", encoding="utf-8") as f:
            f.write("admin-api-token-secret\n")
        with open(self.cf_file, "w", encoding="utf-8") as f:
            json.dump({"client_id": "cf-id-1", "client_secret": "cf-sec-1"}, f)

        self.auth_store = auth_users_mod.AuthStore(
            users_path=self.users_file,
            sessions_path=self.sessions_file,
        )
        self.auth_store.ensure_initialized()
        _, inv = self.auth_store.create_invite("amrita")
        _, _, self.amrita_tok = self.auth_store.redeem_invite(
            inv["code"],
            "AmritaSecret99!",
            device_label="Amrita Watch",
        )
        self.amrita_hdrs = {"Authorization": f"Bearer {self.amrita_tok}"}
        self.admin_ts_hdrs = {"Tailscale-User-Login": "ayush@example.com"}

        self.fcm_srv = ThreadingHTTPServer(("127.0.0.1", 0), _FakeGoogleFCM)
        threading.Thread(target=self.fcm_srv.serve_forever, daemon=True).start()
        fcm_base = f"http://127.0.0.1:{self.fcm_srv.server_address[1]}"
        sa_path = _make_fake_sa(self.tmp, fcm_base + "/token")
        self.push = pcapi.Push(sa_path=sa_path, data_dir=self.tmp, api=fcm_base)
        self.notify = pcapi.Notify(self.push, data_dir=self.tmp)

        self.gh_routes: dict[str, object] = {}
        self.gh_calls: list[str] = []

        def fake_open(url, timeout):
            self.gh_calls.append(url)
            val = self.gh_routes.get(url)
            if val is None:
                raise urllib.error.HTTPError(url, 404, "Not Found", {}, io.BytesIO(b"not found"))
            if isinstance(val, Exception):
                raise val
            if callable(val):
                val = val()
            return _FakeUpstreamResponse(val)

        self.catalog = pcapi.GitHubReleaseCatalog(
            repo="ayushneekhar/pc-control",
            opener=fake_open,
            ttl=300.0,
        )
        self.ota_proxy = pcapi.OtaProxy(opener=fake_open, ttl=60.0)

        self.patches = [
            mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", self.local_tok_file),
            mock.patch.object(pcapi, "API_TOKEN_FILE", self.api_tok_file),
            mock.patch.object(pcapi, "CF_ACCESS_TOKEN_FILE", self.cf_file),
            mock.patch.object(pcapi, "AUTH_USERS", self.auth_store),
            mock.patch.object(pcapi, "PUSH", self.push),
            mock.patch.object(pcapi, "NOTIFY", self.notify),
            mock.patch.object(pcapi, "RELEASE_CATALOG", self.catalog),
            mock.patch.object(pcapi, "OTA_PROXY", self.ota_proxy),
            mock.patch.object(pcapi, "OTA_GITHUB_REPO", "ayushneekhar/pc-control"),
            mock.patch.object(pcapi, "get_allowed_logins", return_value={"ayush@example.com"}),
            mock.patch.object(pcapi, "rootd_state", return_value={"state": "ok"}),
            mock.patch.object(pcapi, "apk_info", return_value=None),
        ]
        for p in self.patches:
            p.start()

        self.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        self.port = self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        for p in reversed(self.patches):
            p.stop()
        self.fcm_srv.shutdown()
        self.fcm_srv.server_close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _req(self, method: str, path: str, body=None, headers=None, raw=False):
        hdrs = dict(headers or {})
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            hdrs["Content-Type"] = "application/json"
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}",
            data=data,
            method=method,
            headers=hdrs,
        )
        try:
            with urllib.request.urlopen(req, timeout=5) as r:
                payload = r.read()
                return r.status, (payload if raw else json.loads(payload)), dict(r.headers.items())
        except urllib.error.HTTPError as e:
            payload = e.read()
            return e.code, (payload if raw else json.loads(payload)), dict(e.headers.items())

    def test_release_tag_filtering_strictly_isolates_pccontrol_and_watch(self):
        api_url = "https://api.github.com/repos/ayushneekhar/pc-control/releases?per_page=30"
        watch_manifest_url = "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.1.0/watch-version.json"
        pc_manifest_url = "https://github.com/ayushneekhar/pc-control/releases/download/v2.29.0/version.json"
        watch_apk_url = "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.1.0/neekhar-watch.apk"
        pc_apk_url = "https://github.com/ayushneekhar/pc-control/releases/download/v2.29.0/pc-control.apk"

        releases = [
            # Draft Watch release with higher version: MUST be ignored
            {
                "tag_name": "watch-v9.9.9",
                "name": "Neekhar Watch 9.9.9 (999)",
                "draft": True,
                "prerelease": False,
                "published_at": "2026-12-20T00:00:00Z",
                "assets": [{"name": "neekhar-watch.apk", "browser_download_url": "https://example.com/draft.apk", "size": 10}],
            },
            # Prerelease Watch release: MUST be ignored
            {
                "tag_name": "watch-v2.0.0-beta.1",
                "name": "Neekhar Watch 2.0.0-beta.1 (20)",
                "draft": False,
                "prerelease": True,
                "published_at": "2026-12-19T00:00:00Z",
                "assets": [{"name": "neekhar-watch.apk", "browser_download_url": "https://example.com/beta.apk", "size": 10}],
            },
            # Malformed watch tag with wrong APK asset name: MUST be ignored
            {
                "tag_name": "watch-v1.5.0",
                "name": "Neekhar Watch 1.5.0 (15)",
                "draft": False,
                "prerelease": False,
                "published_at": "2026-12-18T12:00:00Z",
                "assets": [{"name": "pc-control.apk", "browser_download_url": "https://example.com/wrong.apk", "size": 10}],
            },
            # Valid latest Watch release
            {
                "tag_name": "watch-v1.1.0",
                "name": "Neekhar Watch 1.1.0 (11)",
                "body": "Standalone Watch release with SyncPlay.",
                "draft": False,
                "prerelease": False,
                "published_at": "2026-12-18T02:00:00Z",
                "assets": [
                    {"name": "neekhar-watch.apk", "browser_download_url": watch_apk_url, "size": 18_500_000},
                    {"name": "watch-version.json", "browser_download_url": watch_manifest_url, "size": 210},
                ],
            },
            # Older Watch release
            {
                "tag_name": "watch-v1.0.0",
                "name": "Neekhar Watch 1.0.0 (10)",
                "body": "Initial Watch release.",
                "draft": False,
                "prerelease": False,
                "published_at": "2026-12-17T00:00:00Z",
                "assets": [
                    {"name": "neekhar-watch.apk", "browser_download_url": "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.0.0/neekhar-watch.apk", "size": 18_000_000},
                ],
            },
            # Valid latest PC Control release
            {
                "tag_name": "v2.29.0",
                "name": "PC Control 2.29.0 (59)",
                "body": "PC Control dual-app push support.",
                "draft": False,
                "prerelease": False,
                "published_at": "2026-12-18T01:00:00Z",
                "assets": [
                    {"name": "pc-control.apk", "browser_download_url": pc_apk_url, "size": 24_000_000},
                    {"name": "version.json", "browser_download_url": pc_manifest_url, "size": 220},
                ],
            },
            # Older PC Control release
            {
                "tag_name": "v2.28.0",
                "name": "PC Control 2.28.0 (58)",
                "draft": False,
                "prerelease": False,
                "published_at": "2026-12-15T00:00:00Z",
                "assets": [
                    {"name": "pc-control.apk", "browser_download_url": "https://github.com/ayushneekhar/pc-control/releases/download/v2.28.0/pc-control.apk", "size": 23_000_000},
                ],
            },
            # OTA tag (not an APK release)
            {
                "tag_name": "ota-android",
                "draft": False,
                "prerelease": False,
                "assets": [{"name": "bundle.zip", "browser_download_url": "https://example.com/bundle.zip", "size": 100}],
            },
        ]

        sha_watch = "a" * 64
        sha_pc = "b" * 64
        self.gh_routes[api_url] = json.dumps(releases).encode("utf-8")
        self.gh_routes[watch_manifest_url] = json.dumps({"versionName": "1.1.0", "versionCode": 11, "sha256": sha_watch}).encode("utf-8")
        self.gh_routes[pc_manifest_url] = json.dumps({"versionName": "2.29.0", "versionCode": 59, "sha256": sha_pc}).encode("utf-8")

        # 1. GET /pc/api/watch/info returns strictly watch-v1.1.0 (works for BOTH admin and member Amrita!)
        for hdrs in (self.admin_ts_hdrs, self.amrita_hdrs):
            code, data, _ = self._req("GET", "/pc/api/watch/info", headers=hdrs)
            self.assertEqual(code, 200)
            self.assertEqual(data["app"], "watch")
            latest = data["latest"]
            self.assertIsNotNone(latest)
            self.assertEqual(latest["version"], "1.1.0")
            self.assertEqual(latest["version_code"], 11)
            self.assertEqual(latest["tag"], "watch-v1.1.0")
            self.assertEqual(latest["apk_url"], watch_apk_url)
            self.assertEqual(latest["sha256"], sha_watch)
            self.assertEqual(latest["notes"], "Standalone Watch release with SyncPlay.")
            self.assertEqual(latest["published_at"], "2026-12-18T02:00:00Z")

        # Second call served from cache without extra GitHub API fetch
        calls_before = self.gh_calls.count(api_url)
        code, _, _ = self._req("GET", "/pc/api/watch/info", headers=self.admin_ts_hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(self.gh_calls.count(api_url), calls_before)

        # ?refresh=1 forces upstream refresh
        code, _, _ = self._req("GET", "/pc/api/watch/info?refresh=1", headers=self.admin_ts_hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(self.gh_calls.count(api_url), calls_before + 1)

        # 2. GET /pc/api/info returns isolated latest_release (v2.29.0) and latest_watch_release (watch-v1.1.0)
        code, info_admin, _ = self._req("GET", "/pc/api/info", headers=self.admin_ts_hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(info_admin["latest_release"]["tag"], "v2.29.0")
        self.assertEqual(info_admin["latest_release"]["version_code"], 59)
        self.assertEqual(info_admin["latest_release"]["apk_url"], pc_apk_url)
        self.assertEqual(info_admin["latest_watch_release"]["tag"], "watch-v1.1.0")
        self.assertEqual(info_admin["latest_watch_release"]["apk_url"], watch_apk_url)

        # Member (Amrita) also receives sanitized /pc/api/info with latest_watch_release and NO rootd/push
        code, info_member, _ = self._req("GET", "/pc/api/info", headers=self.amrita_hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(info_member["latest_watch_release"]["tag"], "watch-v1.1.0")
        self.assertNotIn("rootd", info_member)
        self.assertNotIn("push", info_member)

        # 3. GET /pc/api/watch/apk streams neekhar-watch.apk for both Admin and Member
        watch_apk_bytes = b"PK-neekhar-watch-apk" * 20
        self.gh_routes[watch_apk_url] = watch_apk_bytes
        for hdrs in (self.admin_ts_hdrs, self.amrita_hdrs):
            code, raw_body, resp_hdrs = self._req("GET", "/pc/api/watch/apk", headers=hdrs, raw=True)
            self.assertEqual(code, 200)
            self.assertEqual(raw_body, watch_apk_bytes)
            self.assertIn("neekhar-watch.apk", resp_hdrs.get("Content-Disposition", ""))

    def test_no_cross_contamination_when_only_one_apps_releases_exist(self):
        api_url = "https://api.github.com/repos/ayushneekhar/pc-control/releases?per_page=30"

        # Only watch-v1.0.0 exists -> PC Control latest MUST be None
        only_watch = [
            {
                "tag_name": "watch-v1.0.0",
                "name": "Neekhar Watch 1.0.0 (1)",
                "draft": False,
                "prerelease": False,
                "published_at": "2026-12-18T00:00:00Z",
                "assets": [
                    {
                        "name": "neekhar-watch.apk",
                        "browser_download_url": "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.0.0/neekhar-watch.apk",
                        "size": 1000,
                    }
                ],
            }
        ]
        self.gh_routes[api_url] = json.dumps(only_watch).encode("utf-8")
        code, info, _ = self._req("GET", "/pc/api/info?refresh=1", headers=self.admin_ts_hdrs)
        self.assertEqual(code, 200)
        self.assertIsNone(info["latest_release"])
        self.assertEqual(info["latest_watch_release"]["tag"], "watch-v1.0.0")
        self.assertEqual(info["latest_watch_release"]["version_code"], 1)

        # Only v2.28.0 exists -> Watch latest MUST be None (and /pc/api/watch/apk returns 404)
        only_pc = [
            {
                "tag_name": "v2.28.0",
                "name": "PC Control 2.28.0 (58)",
                "draft": False,
                "prerelease": False,
                "published_at": "2026-12-18T00:00:00Z",
                "assets": [
                    {
                        "name": "pc-control.apk",
                        "browser_download_url": "https://github.com/ayushneekhar/pc-control/releases/download/v2.28.0/pc-control.apk",
                        "size": 2000,
                    }
                ],
            }
        ]
        self.gh_routes[api_url] = json.dumps(only_pc).encode("utf-8")
        code, winfo, _ = self._req("GET", "/pc/api/watch/info?refresh=1", headers=self.admin_ts_hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(winfo["app"], "watch")
        self.assertIsNone(winfo["latest"])

        code, _, _ = self._req("GET", "/pc/api/watch/apk", headers=self.admin_ts_hdrs)
        self.assertEqual(code, 404)

    def test_ota_proxy_blocks_watch_release_from_contaminating_pccontrol_updater(self):
        api_url = "https://api.github.com/repos/ayushneekhar/pc-control/releases?per_page=30"
        latest_ver_url = "https://github.com/ayushneekhar/pc-control/releases/latest/download/version.json"
        pc_apk_url = "https://github.com/ayushneekhar/pc-control/releases/download/v2.28.0/pc-control.apk"

        # Simulate GitHub `/releases/latest` accidentally pointing to a Watch release!
        self.gh_routes[latest_ver_url] = json.dumps(
            {
                "app": "watch",
                "tag": "watch-v1.0.0",
                "versionName": "1.0.0",
                "versionCode": 999,
                "downloadUrl": "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.0.0/neekhar-watch.apk",
            }
        ).encode("utf-8")
        # Latest `/releases/latest/download/pc-control.apk` is 404 (not in routes) because Watch release has no pc-control.apk!
        self.gh_routes[pc_apk_url] = b"PK-true-pccontrol-v2.28.0"
        self.gh_routes[api_url] = json.dumps(
            [
                {
                    "tag_name": "watch-v1.0.0",
                    "name": "Neekhar Watch 1.0.0 (999)",
                    "draft": False,
                    "prerelease": False,
                    "assets": [
                        {
                            "name": "neekhar-watch.apk",
                            "browser_download_url": "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.0.0/neekhar-watch.apk",
                            "size": 1000,
                        }
                    ],
                },
                {
                    "tag_name": "v2.28.0",
                    "name": "PC Control 2.28.0 (58)",
                    "draft": False,
                    "prerelease": False,
                    "assets": [
                        {"name": "pc-control.apk", "browser_download_url": pc_apk_url, "size": 25},
                    ],
                },
            ]
        ).encode("utf-8")

        # PC Control's /pc/api/ota/apk/version.json MUST NOT return Watch v1.0.0; it synthesizes PC Control v2.28.0!
        code, manifest, _ = self._req("GET", "/pc/api/ota/apk/version.json?refresh=1", headers=self.admin_ts_hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(manifest["versionName"], "2.28.0")
        self.assertEqual(manifest["versionCode"], 58)
        self.assertEqual(manifest["downloadUrl"], pc_apk_url)

        # PC Control's /pc/api/ota/apk/pc-control.apk falls back to v2.28.0 pc-control.apk instead of 404!
        code, apk_bytes, _ = self._req("GET", "/pc/api/ota/apk/pc-control.apk", headers=self.admin_ts_hdrs, raw=True)
        self.assertEqual(code, 200)
        self.assertEqual(apk_bytes, b"PK-true-pccontrol-v2.28.0")

    def test_http_push_register_status_and_public_config_auth_contracts(self):
        tok_pc = "http_pc:" + "1" * 40
        tok_wt = "http_wt:" + "2" * 40

        # Register PC Control (legacy request without `app`) and Watch (`app="watch"`)
        code, res, _ = self._req("POST", "/pc/api/push/register", {"token": tok_pc, "name": "Pixel"}, headers=self.admin_ts_hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(res["app"], "pccontrol")

        code, res, _ = self._req(
            "POST",
            "/pc/api/push/register",
            {"token": tok_wt, "name": "Pixel Watch", "app": "watch"},
            headers=self.admin_ts_hdrs,
        )
        self.assertEqual(code, 200)
        self.assertEqual(res["app"], "watch")

        # Invalid app rejected over HTTP
        code, _, _ = self._req(
            "POST",
            "/pc/api/push/register",
            {"token": "http_bad:" + "3" * 40, "name": "Bad", "app": "bogus"},
            headers=self.admin_ts_hdrs,
        )
        self.assertEqual(code, 400)

        # GET /pc/api/push/status exposes per-device `app` + `by_app`
        code, st, _ = self._req(
            "GET",
            f"/pc/api/push/status?token={urllib.parse.quote(tok_wt)}",
            headers=self.admin_ts_hdrs,
        )
        self.assertEqual(code, 200)
        self.assertTrue(st["registered"])
        self.assertEqual(st["app"], "watch")
        self.assertEqual(st["devices"], 2)
        self.assertEqual(st["by_app"], {"pccontrol": 1, "watch": 1})
        self.assertEqual({d["app"] for d in st["registered_devices"]}, {"pccontrol", "watch"})

        # Admin can sync /pc/api/public-config on Tailscale; Member is strictly blocked (403)
        code, pub, _ = self._req("GET", "/pc/api/public-config", headers=self.admin_ts_hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(pub["api_token"], "admin-api-token-secret")
        code, _, _ = self._req("GET", "/pc/api/public-config", headers=self.amrita_hdrs)
        self.assertEqual(code, 403)


if __name__ == "__main__":
    unittest.main()
