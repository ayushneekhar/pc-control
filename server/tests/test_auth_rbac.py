"""Comprehensive unit + integration tests for multi-user Auth, 1-tap Invites,
strict allowlist RBAC, SSE topic filtering, Jobs profile confinement, and
per-user Jellyfin Watch isolation.
"""

from __future__ import annotations

import base64
import http.client
import json
import os
import queue
import socket
import stat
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
import auth_users  # noqa: E402
import jobs as jobs_mod  # noqa: E402
import pcapi  # noqa: E402
import watch as watch_mod  # noqa: E402


# ---------------------------------------------------------------- Unit tests for auth_users


class AuthUsersStoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.users_file = os.path.join(self.tmp.name, "users.json")
        self.sessions_file = os.path.join(self.tmp.name, "auth-sessions.json")
        self.wall = [1_700_000_000.0]
        self.mono = [100.0]
        self.store = auth_users.AuthStore(
            users_path=self.users_file,
            sessions_path=self.sessions_file,
            session_ttl_sec=3600,
            rate_limit_max_failures=10,
            rate_limit_window_sec=900.0,
            wall_clock=lambda: self.wall[0],
            mono_clock=lambda: self.mono[0],
        )
        self.store.ensure_initialized()

    def test_seeded_users_and_0600_file_modes(self):
        users_mode = stat.S_IMODE(os.stat(self.users_file).st_mode)
        sessions_mode = stat.S_IMODE(os.stat(self.sessions_file).st_mode)
        self.assertEqual(users_mode, 0o600)
        self.assertEqual(sessions_mode, 0o600)

        listed = self.store.list_users()["users"]
        by_name = {u["username"]: u for u in listed}
        self.assertIn("ayush", by_name)
        self.assertIn("amrita", by_name)
        self.assertEqual(by_name["ayush"]["role"], "admin")
        self.assertEqual(by_name["amrita"]["role"], "member")
        self.assertEqual(by_name["amrita"]["job_profile"], "amrita")
        self.assertEqual(by_name["amrita"]["jellyfin_user"], "amrita")
        self.assertTrue(by_name["amrita"]["enabled"])
        for u in listed:
            self.assertNotIn("password_hash", u)

    def test_password_hashing_and_validation(self):
        for bad in ("", "   ", "short", "1234567", None, 12345678):
            self.assertIsNotNone(auth_users.validate_password(bad))
        with self.assertRaises(ValueError):
            auth_users.hash_password("short")

        h1 = auth_users.hash_password("correct-horse-battery")
        h2 = auth_users.hash_password("correct-horse-battery")
        self.assertTrue(h1.startswith("scrypt$16384$8$1$"))
        self.assertNotEqual(h1, h2)  # random salt
        self.assertTrue(auth_users.verify_password("correct-horse-battery", h1))
        self.assertFalse(auth_users.verify_password("wrong-password-123", h1))
        self.assertFalse(auth_users.verify_password("", h1))

    def test_invite_create_info_single_use_redeem_and_bundle_has_no_admin_token(self):
        code, inv = self.store.create_invite(
            "amrita",
            ttl_hours=24,
            public_api_url="https://api.neekhar.dev",
            cf_access_client_id="cf-id-xyz.access",
            cf_access_client_secret="cf-secret-xyz",
        )
        self.assertEqual(code, 200)
        self.assertTrue(inv["ok"])
        self.assertTrue(inv["web_url"].startswith("https://api.neekhar.dev/invite/"))
        self.assertTrue(inv["android_deep_link"].startswith("pccontrol://invite?bundle="))

        # Raw invite code is NOT stored in users.json (only SHA-256 hash)
        with open(self.users_file, encoding="utf-8") as f:
            raw_disk = f.read()
        self.assertNotIn(inv["code"], raw_disk)

        # Decode Android invite bundle and verify zero admin api_token leakage
        b64 = inv["android_invite_bundle"]
        padded = b64 + "=" * (-len(b64) % 4)
        bundle = json.loads(base64.urlsafe_b64decode(padded.encode("ascii")).decode("utf-8"))
        self.assertEqual(bundle["v"], 1)
        self.assertEqual(bundle["api_url"], "https://api.neekhar.dev")
        self.assertEqual(bundle["cf_access_client_id"], "cf-id-xyz.access")
        self.assertEqual(bundle["cf_access_client_secret"], "cf-secret-xyz")
        self.assertEqual(bundle["code"], inv["code"])
        self.assertEqual(bundle["username"], "amrita")
        self.assertNotIn("api_token", bundle)

        # Info endpoint reports valid without secrets
        ic, info = self.store.invite_info(inv["code"], client_ip="1.2.3.4")
        self.assertEqual(ic, 200)
        self.assertTrue(info["valid"])
        self.assertEqual(info["username"], "amrita")
        self.assertEqual(info["display_name"], "Amrita")

        # Reject short password without consuming invite
        rc_bad, _, tok_bad = self.store.redeem_invite(inv["code"], "short", client_ip="1.2.3.4")
        self.assertEqual(rc_bad, 400)
        self.assertIsNone(tok_bad)

        # Successful redeem mints session token
        rc, res, raw_tok = self.store.redeem_invite(
            inv["code"],
            "AmritaStrongPass!2026",
            device_label="Amrita Galaxy",
            client_ip="1.2.3.4",
        )
        self.assertEqual(rc, 200)
        self.assertTrue(res["ok"])
        self.assertTrue(raw_tok.startswith("pcc_u_"))
        self.assertEqual(res["user"]["username"], "amrita")
        self.assertEqual(res["user"]["role"], "member")
        self.assertFalse(res["capabilities"]["downloadsWrite"])
        self.assertFalse(res["capabilities"]["admin"])

        # Raw session token is NOT stored on disk (only sha256)
        with open(self.sessions_file, encoding="utf-8") as f:
            sess_disk = f.read()
        self.assertNotIn(raw_tok, sess_disk)
        self.assertIn(auth_users.sha256_hex(raw_tok), sess_disk)

        # Single-use: second redemption must fail with 410
        rc2, res2, tok2 = self.store.redeem_invite(inv["code"], "AnotherStrongPass!99", client_ip="1.2.3.4")
        self.assertEqual(rc2, 410)
        self.assertIsNone(tok2)
        self.assertIn("already been used", res2["error"])

        # Invite info now reports invalid/used
        _, info2 = self.store.invite_info(inv["code"], client_ip="1.2.3.4")
        self.assertFalse(info2["valid"])
        self.assertEqual(info2["reason"], "used")

        # Validate minted token -> amrita principal
        p = self.store.authenticate_token(raw_tok)
        self.assertIsNotNone(p)
        self.assertEqual(p.username, "amrita")
        self.assertEqual(p.role, "member")

    def test_invite_expiry_and_revoke(self):
        _, inv1 = self.store.create_invite("amrita", ttl_hours=1)
        _, inv2 = self.store.create_invite("amrita", ttl_hours=2)

        # Revoke inv1
        rc, _ = self.store.revoke_invite(inv1["invite_id"])
        self.assertEqual(rc, 200)
        _, info1 = self.store.invite_info(inv1["code"])
        self.assertFalse(info1["valid"])
        self.assertEqual(info1["reason"], "revoked")
        rc_r, _, _ = self.store.redeem_invite(inv1["code"], "LongEnoughPass123")
        self.assertEqual(rc_r, 410)

        # Expire inv2 by advancing clock
        self.wall[0] += 7205
        _, info2 = self.store.invite_info(inv2["code"])
        self.assertFalse(info2["valid"])
        self.assertEqual(info2["reason"], "expired")
        rc_e, _, _ = self.store.redeem_invite(inv2["code"], "LongEnoughPass123")
        self.assertEqual(rc_e, 410)

    def test_login_rate_limiting_revocation_and_disable_kill_switch(self):
        _, inv = self.store.create_invite("amrita", ttl_hours=1)
        _, _, tok1 = self.store.redeem_invite(inv["code"], "AmritaPass#1234", device_label="Phone 1")

        # 10 failed logins -> 401; 11th -> 429
        for i in range(10):
            c, _, t = self.store.login("amrita", "wrong-pass-xyz", client_ip="10.0.0.5")
            self.assertEqual(c, 401, f"failure {i + 1}")
            self.assertIsNone(t)
        c11, body11, _ = self.store.login("amrita", "AmritaPass#1234", client_ip="10.0.0.5")
        self.assertEqual(c11, 429)
        self.assertGreater(body11["retry_after"], 0)

        # Advance monotonic clock past 15-minute window -> login succeeds again
        self.mono[0] += 905.0
        c_ok, _, tok2 = self.store.login("amrita", "AmritaPass#1234", device_label="Web", client_ip="10.0.0.5")
        self.assertEqual(c_ok, 200)
        self.assertIsNotNone(self.store.authenticate_token(tok1))
        self.assertIsNotNone(self.store.authenticate_token(tok2))

        # Disable user -> existing valid sessions immediately rejected + login returns 403
        dc, _ = self.store.set_user_enabled("amrita", False)
        self.assertEqual(dc, 200)
        self.assertIsNone(self.store.authenticate_token(tok1))
        self.assertIsNone(self.store.authenticate_token(tok2))
        lc, _, _ = self.store.login("amrita", "AmritaPass#1234", client_ip="10.0.0.6")
        self.assertEqual(lc, 403)

        # Cannot disable admin
        bad_c, _ = self.store.set_user_enabled("ayush", False)
        self.assertEqual(bad_c, 400)

        # Re-enable user, then revoke all sessions
        self.store.set_user_enabled("amrita", True)
        self.assertIsNotNone(self.store.authenticate_token(tok1))
        rc, rres = self.store.revoke_user_sessions("amrita")
        self.assertEqual(rc, 200)
        self.assertEqual(rres["revoked_count"], 2)
        self.assertIsNone(self.store.authenticate_token(tok1))
        self.assertIsNone(self.store.authenticate_token(tok2))


# ---------------------------------------------------------------- Fake Bridges / Upstreams for HTTP Integration


class _FakeJobBridge:
    def __init__(self, root, profile_tag):
        self.root = root
        self.DEFAULT_DB_PATH = os.path.join(root, f"{profile_tag}.db")
        self.DEFAULT_RESUMES_DIR = os.path.join(root, f"{profile_tag}_resumes")
        os.makedirs(self.DEFAULT_RESUMES_DIR, exist_ok=True)
        self.profile_tag = profile_tag
        self.pdf_path = os.path.join(self.DEFAULT_RESUMES_DIR, f"{profile_tag}_resume.pdf")
        with open(self.pdf_path, "wb") as f:
            f.write(b"%PDF-1.4\n%fake-" + profile_tag.encode("ascii") + b"\n")
        import sqlite3
        conn = sqlite3.connect(self.DEFAULT_DB_PATH)
        conn.executescript(
            """
            CREATE TABLE companies (domain TEXT PRIMARY KEY, blocked INTEGER NOT NULL DEFAULT 0, last_polled_at TEXT);
            CREATE TABLE resumes (id INTEGER PRIMARY KEY, job_id INTEGER, tex_path TEXT, pdf_path TEXT,
                                  page_count INTEGER, tailor_notes TEXT, created_at TEXT);
            CREATE TABLE outreach (id INTEGER PRIMARY KEY, job_id INTEGER, body TEXT);
            """
        )
        job_id = 1 if profile_tag == "ayush" else 101
        conn.execute(
            "INSERT INTO resumes VALUES (1, ?, '', ?, 1, 'notes', '2026-12-01')",
            (job_id, self.pdf_path),
        )
        conn.commit()
        conn.close()
        self.jobs = {
            job_id: {
                "id": job_id,
                "company_domain": "acme.dev" if profile_tag == "ayush" else "khaitanco.com",
                "company_name": "Acme SWE" if profile_tag == "ayush" else "Khaitan & Co",
                "title": "Staff SWE" if profile_tag == "ayush" else "Corporate Law Intern",
                "location": "Bengaluru",
                "remote_type": "onsite",
                "apply_url": f"https://example.com/{profile_tag}/{job_id}",
                "salary_display": "₹1Cr" if profile_tag == "ayush" else "₹40k/mo",
                "salary_source": "est",
                "comp_tier": "A",
                "meets_comp_floor": True,
                "fit_score": 90,
                "score_breakdown": {},
                "status": "new",
                "posted_at": "2026-12-01T00:00:00+00:00",
                "discovered_at": "2026-12-01T00:00:00+00:00",
                "updated_at": "2026-12-01T00:00:00+00:00",
            }
        }

    def list_jobs(self, filters):
        return {"jobs": list(self.jobs.values()), "total": len(self.jobs)}

    def get_job(self, job_id):
        return self.jobs.get(int(job_id))

    def get_stats(self):
        return {"total": len(self.jobs), "top_matches": 1, "by_status": {"new": 1}}

    def update_status(self, job_id, status):
        j = self.jobs[int(job_id)]
        j["status"] = status
        return {"job": j}

    def trigger_poll(self, **kw):
        return {"ok": True, "companies_polled": 1, "jobs_inserted": 0, "jobs_updated": 0, "errors": []}


class _FakeJellyfinHandler(BaseHTTPRequestHandler):
    """Multi-user mock Jellyfin server distinguishing `ayush` vs `amrita`."""

    user_data_writes = []

    def log_message(self, *a):
        pass

    def _reply(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        u = urllib.parse.urlsplit(self.path)
        p = u.path
        qs = urllib.parse.parse_qs(u.query)
        if p == "/Users":
            return self._reply(200, [
                {"Id": "uid-ayush-0001", "Name": "ayush"},
                {"Id": "uid-amrita-0002", "Name": "amrita"},
            ])
        if p == "/Users/Me":
            auth = self.headers.get("Authorization") or ""
            if "tok-amrita" in auth:
                return self._reply(200, {"Id": "uid-amrita-0002", "Name": "amrita"})
            return self._reply(200, {"Id": "uid-ayush-0001", "Name": "ayush"})
        if p == "/Users/uid-ayush-0001/Items/Resume":
            return self._reply(200, {
                "Items": [{
                    "Id": "a" * 32,
                    "Name": "Ayush Resume Movie",
                    "Type": "Movie",
                    "ProductionYear": 2024,
                    "RunTimeTicks": 72_000_000_000,
                    "ProviderIds": {"Tmdb": "10101"},
                    "UserData": {"PlaybackPositionTicks": 18_000_000_000, "PlayedPercentage": 25.0},
                }]
            })
        if p == "/Users/uid-amrita-0002/Items/Resume":
            return self._reply(200, {
                "Items": [{
                    "Id": "b" * 32,
                    "Name": "Amrita Legal Drama",
                    "Type": "Movie",
                    "ProductionYear": 2025,
                    "RunTimeTicks": 60_000_000_000,
                    "ProviderIds": {"Tmdb": "20202"},
                    "UserData": {"PlaybackPositionTicks": 30_000_000_000, "PlayedPercentage": 50.0},
                }]
            })
        if p == "/Shows/NextUp":
            return self._reply(200, {"Items": []})
        if p.endswith("/Items/Latest"):
            return self._reply(200, [])
        if p.endswith("/Items"):
            return self._reply(200, {
                "TotalRecordCount": 2,
                "Items": [
                    {"Id": "a" * 32, "Name": "Ayush Resume Movie", "Type": "Movie", "ProviderIds": {"Tmdb": "10101"}},
                    {"Id": "b" * 32, "Name": "Amrita Legal Drama", "Type": "Movie", "ProviderIds": {"Tmdb": "20202"}},
                ],
            })
        if p == "/Sessions":
            return self._reply(200, [{
                "Id": "tv-sess-1",
                "DeviceName": "Lumio Arc 7",
                "Client": "AndroidTV",
                "UserName": "ayush",
                "SupportsRemoteControl": True,
            }])
        return self._reply(200, {})

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n > 0 else b""
        u = urllib.parse.urlsplit(self.path)
        p = u.path
        qs = urllib.parse.parse_qs(u.query)
        if p == "/QuickConnect/Initiate":
            return self._reply(200, {"Code": "QC1234", "Secret": "sec-abc"})
        if p == "/QuickConnect/Authorize":
            self._last_qc_uid = (qs.get("userId") or ["uid-ayush-0001"])[0]
            type(self).last_qc_uid = self._last_qc_uid
            return self._reply(200, {"ok": True})
        if p == "/Users/AuthenticateWithQuickConnect":
            uid = getattr(type(self), "last_qc_uid", "uid-ayush-0001")
            if uid == "uid-amrita-0002":
                return self._reply(200, {
                    "AccessToken": "tok-amrita-syncplay",
                    "User": {"Id": "uid-amrita-0002", "Name": "amrita"},
                })
            return self._reply(200, {
                "AccessToken": "tok-ayush-syncplay",
                "User": {"Id": "uid-ayush-0001", "Name": "ayush"},
            })
        if "/UserData" in p or "/PlayedItems/" in p:
            type(self).user_data_writes.append((p, raw.decode("utf-8", errors="replace")))
            return self._reply(200, {"ok": True})
        return self._reply(200, {"ok": True})

    def do_DELETE(self):
        type(self).user_data_writes.append(("DELETE:" + self.path, ""))
        return self._reply(200, {"ok": True})


class _FakeSeerr:
    def _req(self, method, path, body=None, timeout=8):
        return {"results": []}

    def search(self, q):
        return 200, {"results": [{"id": 550, "mediaType": "movie", "title": "Fight Club"}]}

    def requests(self, take=50, status_filter="all"):
        return 200, {"requests": []}

    def details(self, media_type, tmdb_id, force_refresh=False):
        return 200, {"id": int(tmdb_id), "mediaType": media_type, "title": "Test"}


class _FakeDownloads:
    def active(self):
        return {"qbt": "ok", "downloads": [{"hash": "abc", "name": "Test.mkv", "progress": 0.5}]}


class _FakeProjector:
    def get_status(self, force_refresh=False):
        return 200, {"state": "on", "configured": True}

    def handle_power_action(self, b):
        return 200, {"ok": True, "state": "on"}


class _FakeProjectorRemote:
    def get_status(self):
        return 200, {"paired": True, "connected": True}

    def handle_key(self, b):
        return 200, {"ok": True}


class _FakePush:
    def configured(self):
        return False

    def status(self, token=None):
        return {"configured": False, "devices": 0}


class HttpRbacAndIsolationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

        self.users_file = os.path.join(self.tmp.name, "users.json")
        self.sessions_file = os.path.join(self.tmp.name, "auth-sessions.json")
        self.local_tok_file = os.path.join(self.tmp.name, "local-token")
        self.api_tok_file = os.path.join(self.tmp.name, "api-token")
        self.cf_tok_file = os.path.join(self.tmp.name, "cf-access-token.json")
        self.apex_tok_file = os.path.join(self.tmp.name, "apex-sync-token")
        self.watchlist_file = os.path.join(self.tmp.name, "watchlist.json")
        self.syncplay_file = os.path.join(self.tmp.name, "syncplay.json")
        self.web_dist = os.path.join(self.tmp.name, "web_dist")
        os.makedirs(self.web_dist, exist_ok=True)
        with open(os.path.join(self.web_dist, "index.html"), "w", encoding="utf-8") as f:
            f.write("<!doctype html><html><body>SPA</body></html>")

        self.api_token = "admin-api-token-" + "x" * 24
        self.apex_token = "apex-token-" + "z" * 24
        with open(self.api_tok_file, "w", encoding="utf-8") as f:
            f.write(self.api_token + "\n")
        with open(self.apex_tok_file, "w", encoding="utf-8") as f:
            f.write(self.apex_token + "\n")
        with open(self.cf_tok_file, "w", encoding="utf-8") as f:
            json.dump({
                "client_id": "cf-id.access",
                "client_secret": "cf-secret",
                "hostname": "api.neekhar.dev",
            }, f)

        # Legacy flat watchlist.json to verify automatic migration under "ayush"
        with open(self.watchlist_file, "w", encoding="utf-8") as f:
            json.dump({
                "items": [{
                    "id": 550,
                    "mediaType": "movie",
                    "title": "Ayush Legacy Watchlist Film",
                    "addedAt": 1700000000,
                }]
            }, f)

        self.auth_store = auth_users.AuthStore(
            users_path=self.users_file,
            sessions_path=self.sessions_file,
        )
        self.auth_store.ensure_initialized()

        # Start fake multi-user Jellyfin
        _FakeJellyfinHandler.user_data_writes.clear()
        self.jf_srv = ThreadingHTTPServer(("127.0.0.1", 0), _FakeJellyfinHandler)
        threading.Thread(target=self.jf_srv.serve_forever, daemon=True).start()
        self.addCleanup(self.jf_srv.server_close)
        self.addCleanup(self.jf_srv.shutdown)
        self.jf_url = f"http://127.0.0.1:{self.jf_srv.server_address[1]}"

        self.watch_svc = watch_mod.WatchService(
            seerr_client_fn=lambda: _FakeSeerr(),
            jellyfin_url_fn=lambda: self.jf_url,
            jellyfin_key_fn=lambda: "jf-admin-key",
            arr_config_fn=lambda: {},
            downloads_fn=lambda: _FakeDownloads(),
            preferred_user_fn=lambda: auth_users.get_active_jellyfin_user("ayush"),
            watchlist_store=watch_mod.WatchlistStore(path=self.watchlist_file),
            syncplay_store_path=self.syncplay_file,
        )

        # Isolated fake job bridges for ayush and amrita
        ayush_bridge = _FakeJobBridge(self.tmp.name, "ayush")
        amrita_bridge = _FakeJobBridge(self.tmp.name, "amrita")
        ayush_svc = jobs_mod.JobsService(
            profile=jobs_mod.PROFILES_BY_ID["ayush"],
            bridge_loader=lambda: ayush_bridge,
            publish=lambda topic, payload: pcapi.EVENT_BUS.publish(topic, topic, payload),
        )
        amrita_svc = jobs_mod.JobsService(
            profile=jobs_mod.PROFILES_BY_ID["amrita"],
            bridge_loader=lambda: amrita_bridge,
            publish=lambda topic, payload: pcapi.EVENT_BUS.publish(topic, topic, payload),
        )
        self.jobs_reg = jobs_mod.JobsRegistry(
            services={"ayush": ayush_svc, "amrita": amrita_svc},
            default="ayush",
        )

        self.fake_push = _FakePush()
        self.fake_notify = pcapi.Notify(self.fake_push, data_dir=self.tmp.name)

        self.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        self.base = f"http://127.0.0.1:{self.srv.server_address[1]}"

        self.patches = [
            mock.patch.object(pcapi, "AUTH_USERS", self.auth_store),
            mock.patch.object(pcapi, "WATCH", self.watch_svc),
            mock.patch.object(pcapi, "JOBS", self.jobs_reg),
            mock.patch.object(pcapi, "SEERR", _FakeSeerr()),
            mock.patch.object(pcapi, "DOWNLOADS", _FakeDownloads()),
            mock.patch.object(pcapi, "PROJECTOR", _FakeProjector()),
            mock.patch.object(pcapi, "PROJECTOR_REMOTE", _FakeProjectorRemote()),
            mock.patch.object(pcapi, "PUSH", self.fake_push),
            mock.patch.object(pcapi, "NOTIFY", self.fake_notify),
            mock.patch.object(pcapi, "JELLYFIN_URL", self.jf_url),
            mock.patch.object(pcapi, "_jellyfin_api_key", return_value="jf-admin-key"),
            mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", self.local_tok_file),
            mock.patch.object(pcapi, "API_TOKEN_FILE", self.api_tok_file),
            mock.patch.object(pcapi, "CF_ACCESS_TOKEN_FILE", self.cf_tok_file),
            mock.patch.object(pcapi, "APEX_SYNC_TOKEN_FILE", self.apex_tok_file),
            mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayushneekhar@github"}),
            mock.patch.object(pcapi, "_watch_web_dist_dir", return_value=self.web_dist),
            mock.patch.object(pcapi, "downloads_all", return_value={"qbt": "ok", "torrents": [], "total": {}}),
            mock.patch.object(
                pcapi,
                "list_routes",
                return_value=[
                    {"id": "jellyfin", "name": "Jellyfin", "port": 8920, "hidden": False, "target": "app:jf"},
                    {"id": "443/cams/", "name": "Cat cams", "port": 443, "hidden": False, "target": "http://127.0.0.1:1984"},
                    {"id": "7878/", "name": "Radarr", "port": 7878, "hidden": False, "target": "http://127.0.0.1:7878"},
                    {"id": "8080/", "name": "qBittorrent", "port": 8080, "hidden": False, "target": "http://127.0.0.1:8080"},
                ],
            ),
            mock.patch.dict(os.environ, {}, clear=False),
        ]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)
        os.environ.pop("PCAPI_API_TOKEN", None)
        os.environ.pop("PCAPI_CF_ACCESS_TOKEN", None)
        os.environ.pop("PCAPI_PUBLIC_API_URL", None)

        self.local_tok = pcapi.local_token()
        self.admin_api_hdrs = {
            "X-Forwarded-For": "203.0.113.10",
            "Authorization": f"Bearer {self.api_token}",
        }
        self.admin_ts_hdrs = {
            "X-Forwarded-For": "100.64.0.1",
            "Tailscale-User-Login": "ayushneekhar@github",
            "Tailscale-User-Name": "Ayush Neekhar",
        }

        # Onboard Amrita via admin invite -> redeem -> session token
        c_inv, inv_data, _ = self._req("POST", "/pc/api/auth/invites", {"username": "amrita"}, headers=self.admin_ts_hdrs)
        self.assertEqual(c_inv, 200)
        c_red, red_data, red_hdrs = self._req(
            "POST",
            "/pc/api/auth/invite/redeem",
            {"code": inv_data["code"], "password": "AmritaPassword!42", "device_label": "Amrita Phone"},
            headers={"X-Forwarded-For": "203.0.113.77"},
        )
        self.assertEqual(c_red, 200)
        self.amrita_token = red_data["token"]
        self.amrita_cookie = self._extract_cookie(red_hdrs)
        self.amrita_hdrs = {
            "X-Forwarded-For": "203.0.113.77",
            "Authorization": f"Bearer {self.amrita_token}",
        }
        self.amrita_cookie_hdrs = {
            "X-Forwarded-For": "203.0.113.77",
            "Cookie": f"pcc_session={self.amrita_cookie}",
        }

    def _extract_cookie(self, headers):
        sc = headers.get("Set-Cookie") or ""
        for part in sc.split(";"):
            k, _, v = part.strip().partition("=")
            if k == "pcc_session":
                return v
        return ""

    def _req(self, method, path, body=None, headers=None):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        hdrs = dict(headers or {})
        if data is not None:
            hdrs.setdefault("Content-Type", "application/json")
        req = urllib.request.Request(f"{self.base}{path}", data=data, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(req, timeout=8) as r:
                raw = r.read()
                ct = r.headers.get("Content-Type", "")
                parsed = json.loads(raw) if "application/json" in ct else raw
                return r.status, parsed, r.headers
        except urllib.error.HTTPError as e:
            try:
                raw = e.read()
                ct = e.headers.get("Content-Type", "") if e.headers else ""
                parsed = json.loads(raw) if "application/json" in ct and raw else raw
                return e.code, parsed, e.headers
            finally:
                e.close()

    def test_admin_backward_compatibility(self):
        # 1. Existing api-token Bearer -> admin
        c1, who1, _ = self._req("GET", "/pc/api/whoami", headers=self.admin_api_hdrs)
        self.assertEqual(c1, 200)
        self.assertEqual(who1["auth"], "api_token")
        self.assertEqual(who1["role"], "admin")
        self.assertEqual(who1["username"], "ayush")
        self.assertEqual(who1["job_profile"], "ayush")
        self.assertEqual(who1["jellyfin_user"], "ayush")
        self.assertTrue(who1["capabilities"]["admin"])
        self.assertTrue(who1["capabilities"]["downloadsWrite"])

        # 2. Tailscale header -> admin
        c2, who2, _ = self._req("GET", "/pc/api/whoami", headers=self.admin_ts_hdrs)
        self.assertEqual(c2, 200)
        self.assertEqual(who2["auth"], "tailscale")
        self.assertEqual(who2["role"], "admin")
        self.assertEqual(who2["login"], "ayushneekhar@github")

        # 3. Local token -> admin
        c3, who3, _ = self._req("GET", "/pc/api/whoami", headers={"X-PC-Local-Token": self.local_tok})
        self.assertEqual(c3, 200)
        self.assertEqual(who3["auth"], "local")
        self.assertEqual(who3["role"], "admin")

        # Admin sees both job profiles & defaults to ayush
        cj, jobs_default, _ = self._req("GET", "/pc/api/jobs", headers=self.admin_ts_hdrs)
        self.assertEqual(cj, 200)
        self.assertEqual(jobs_default["profile"], "ayush")
        cja, jobs_amrita, _ = self._req("GET", "/pc/api/jobs?profile=amrita", headers=self.admin_ts_hdrs)
        self.assertEqual(cja, 200)
        self.assertEqual(jobs_amrita["profile"], "amrita")

        # Admin can access public-config, users, info (with rootd), and all routes
        cpc, pub, _ = self._req("GET", "/pc/api/public-config", headers=self.admin_ts_hdrs)
        self.assertEqual(cpc, 200)
        self.assertEqual(pub["api_token"], self.api_token)

        ci, info, _ = self._req("GET", "/pc/api/info", headers=self.admin_ts_hdrs)
        self.assertEqual(ci, 200)
        self.assertIn("rootd", info)

        cu, users, _ = self._req("GET", "/pc/api/auth/users", headers=self.admin_ts_hdrs)
        self.assertEqual(cu, 200)
        self.assertEqual({u["username"] for u in users["users"]}, {"ayush", "amrita"})

    def test_member_allowed_endpoints_bearer_and_cookie(self):
        # Identity via Bearer and Cookie
        for hdrs in (self.amrita_hdrs, self.amrita_cookie_hdrs):
            for ep in ("/pc/api/whoami", "/pc/api/auth/me"):
                c, who, _ = self._req("GET", ep, headers=hdrs)
                self.assertEqual(c, 200, ep)
                self.assertEqual(who["role"], "member")
                self.assertEqual(who["username"], "amrita")
                self.assertEqual(who["display_name"], "Amrita")
                self.assertEqual(who["job_profile"], "amrita")
                self.assertEqual(who["jellyfin_user"], "amrita")
                self.assertFalse(who["capabilities"]["admin"])
                self.assertFalse(who["capabilities"]["downloadsWrite"])
                self.assertTrue(who["capabilities"]["downloadsRead"])
                self.assertTrue(who["capabilities"]["jobs"])
                self.assertTrue(who["capabilities"]["watch"])

        # Sanitized /info (no rootd or push)
        c, info, _ = self._req("GET", "/pc/api/info", headers=self.amrita_hdrs)
        self.assertEqual(c, 200)
        self.assertIn("host", info)
        self.assertNotIn("rootd", info)
        self.assertNotIn("push", info)

        # Filtered /routes (only Jellyfin, NEVER Cams/Radarr/qBt, even with ?all=1)
        c, rts, _ = self._req("GET", "/pc/api/routes?all=1", headers=self.amrita_hdrs)
        self.assertEqual(c, 200)
        route_ids = [r["id"] for r in rts["routes"]]
        self.assertEqual(route_ids, ["jellyfin"])
        self.assertNotIn("target", rts["routes"][0])

        # Jobs: defaults to amrita automatically, explicit profile=amrita allowed, profiles returns ONLY amrita
        c, jd, _ = self._req("GET", "/pc/api/jobs", headers=self.amrita_hdrs)
        self.assertEqual(c, 200)
        self.assertEqual(jd["profile"], "amrita")
        self.assertEqual(jd["jobs"][0]["company_name"], "Khaitan & Co")

        c, jp, _ = self._req("GET", "/pc/api/jobs/profiles", headers=self.amrita_hdrs)
        self.assertEqual(c, 200)
        self.assertEqual(jp["default"], "amrita")
        self.assertEqual([p["id"] for p in jp["profiles"]], ["amrita"])

        c, st, _ = self._req("POST", "/pc/api/jobs/101/status", {"status": "saved"}, headers=self.amrita_hdrs)
        self.assertEqual(c, 200)
        self.assertTrue(st["ok"])

        c, pdf_bytes, _ = self._req("GET", "/pc/api/jobs/101/pdf", headers=self.amrita_hdrs)
        self.assertEqual(c, 200)
        self.assertIn(b"fake-amrita", pdf_bytes)

        # Watch & Seerr
        self.assertEqual(self._req("GET", "/pc/api/watch/home", headers=self.amrita_hdrs)[0], 200)
        self.assertEqual(self._req("GET", "/pc/api/watch/watchlist", headers=self.amrita_hdrs)[0], 200)
        self.assertEqual(self._req("GET", "/pc/api/seerr/search?q=matrix", headers=self.amrita_hdrs)[0], 200)
        self.assertEqual(self._req("GET", "/pc/api/seerr/requests", headers=self.amrita_hdrs)[0], 200)

        # Downloads READ-ONLY
        self.assertEqual(self._req("GET", "/pc/api/downloads", headers=self.amrita_hdrs)[0], 200)
        self.assertEqual(self._req("GET", "/pc/api/downloads/all", headers=self.amrita_hdrs)[0], 200)

        # Projector & TV Remote
        self.assertEqual(self._req("GET", "/pc/api/tv/projector/power", headers=self.amrita_hdrs)[0], 200)
        self.assertEqual(self._req("GET", "/pc/api/projector/remote/status", headers=self.amrita_hdrs)[0], 200)
        self.assertEqual(self._req("POST", "/pc/api/projector/remote/key", {"key": "DPAD_UP"}, headers=self.amrita_hdrs)[0], 200)
        self.assertEqual(self._req("GET", "/pc/api/jellyfin/tv/devices", headers=self.amrita_hdrs)[0], 200)

    def test_exhaustive_member_forbidden_rbac_matrix(self):
        forbidden_cases = [
            # Jobs cross-profile isolation (query, body, path, pdf)
            ("GET", "/pc/api/jobs?profile=ayush", None),
            ("GET", "/pc/api/jobs/stats?profile=ayush", None),
            ("GET", "/pc/api/jobs/1/pdf?profile=ayush", None),
            ("POST", "/pc/api/jobs/1/status", {"profile": "ayush", "status": "saved"}),
            ("POST", "/pc/api/jobs/1/status?profile=ayush", {"status": "saved"}),
            ("POST", "/pc/api/jobs/poll", {"profile": "ayush"}),
            ("POST", "/pc/api/jobs/rescore", {"profile": "ayush"}),
            # Downloads mutations (STRICTLY READ-ONLY for member)
            ("POST", "/pc/api/downloads/pause", {"hashes": ["abc"]}),
            ("POST", "/pc/api/downloads/resume", {"hashes": ["abc"]}),
            ("POST", "/pc/api/downloads/delete", {"hashes": ["abc"]}),
            ("POST", "/pc/api/downloads/add", {"magnet": "magnet:?xt=urn:btih:123"}),
            ("POST", "/pc/api/downloads/started", {"hash": "abc", "title": "x"}),
            # Chat: members have their own chat (test_member_chat.py), but no model, thread or wake controls
            ("GET", "/pc/api/chat/agent", None),
            ("POST", "/pc/api/chat/agent", {"engine": "claude"}),
            ("POST", "/pc/api/chat/agent/switch", {"engine": "claude"}),
            ("GET", "/pc/api/chat/t3-thread?threadId=x", None),
            ("POST", "/pc/api/chat/push", {"text": "hi"}),
            ("POST", "/pc/api/chat/wake", {"label": "x"}),
            # Root & Enroll & Root SSE
            ("GET", "/pc/api/root/pending", None),
            ("GET", "/pc/api/root/history", None),
            ("POST", "/pc/api/root/approve", {"id": "1"}),
            ("POST", "/pc/api/enroll", {"name": "x", "pubkey": "y"}),
            ("GET", "/pc/api/enroll/status", None),
            ("GET", "/pc/api/events", None),
            # System / Services / Vitals / Keyring / Lock
            ("GET", "/pc/api/services", None),
            ("POST", "/pc/api/services/pc-api.service/restart", {}),
            ("GET", "/pc/api/health", None),
            ("GET", "/pc/api/vitals", None),
            ("GET", "/pc/api/vitals/stream", None),
            ("GET", "/pc/api/keyring", None),
            ("POST", "/pc/api/keyring/unlock", {"password": "x"}),
            ("GET", "/pc/api/kbd-lock", None),
            ("POST", "/pc/api/kbd-lock", {"locked": True}),
            # Space (HDD / Google Drive)
            ("GET", "/pc/api/space", None),
            ("GET", "/pc/api/space/drive", None),
            ("GET", "/pc/api/space/jobs", None),
            ("GET", "/pc/api/space/jobs/stream", None),
            ("POST", "/pc/api/space/free", {"items": []}),
            ("POST", "/pc/api/space/offload", {"items": []}),
            ("POST", "/pc/api/space/restore", {"items": []}),
            ("POST", "/pc/api/space/drive/delete", {"items": []}),
            # VPN
            ("GET", "/pc/api/vpn", None),
            ("POST", "/pc/api/vpn", {"enabled": True}),
            # Agent / Usage / Schedules / MCP
            ("GET", "/pc/api/agent", None),
            ("POST", "/pc/api/agent", {"engine": "claude"}),
            ("GET", "/pc/api/agent/usage", None),
            ("GET", "/pc/api/agent/settings", None),
            ("GET", "/pc/api/agentview/state", None),
            ("GET", "/pc/api/schedules", None),
            ("POST", "/pc/api/schedules", {"name": "x"}),
            ("GET", "/pc/api/mcp", None),
            # Cams / Detect / PTZ / Music
            ("GET", "/pc/api/catcam", None),
            ("GET", "/pc/api/catdetect/snaps", None),
            ("GET", "/pc/api/detect/status", None),
            ("POST", "/pc/api/ptz/move", {"dir": "left"}),
            ("GET", "/pc/api/music/status", None),
            # Echo / Scenes / Presence
            ("GET", "/pc/api/echo/status", None),
            ("POST", "/pc/api/echo/speak", {"text": "hi"}),
            ("GET", "/pc/api/scenes", None),
            ("POST", "/pc/api/scenes/sleep", {}),
            ("GET", "/pc/api/presence", None),
            ("POST", "/pc/api/presence/hint", {"state": "home"}),
            # Apex
            ("GET", "/pc/api/apex/status", None),
            ("POST", "/pc/api/apex/sync", {}),
            ("GET", "/pc/api/apex/ops", None),
            # Notifications / Push
            ("GET", "/pc/api/notify/settings", None),
            ("POST", "/pc/api/notify", {"title": "x", "body": "y"}),
            ("GET", "/pc/api/push/status", None),
            ("POST", "/pc/api/push/register", {"token": "t", "name": "n"}),
            # Public Config (NEVER leak admin api_token!)
            ("GET", "/pc/api/public-config", None),
            # Admin User & Invite management
            ("GET", "/pc/api/auth/users", None),
            ("GET", "/pc/api/auth/invites", None),
            ("POST", "/pc/api/auth/invites", {"username": "amrita"}),
            ("POST", "/pc/api/auth/users/ayush/revoke-sessions", {}),
            ("POST", "/pc/api/auth/users/ayush/enabled", {"enabled": False}),
            ("DELETE", "/pc/api/auth/invites/inv_deadbeef1234", None),
            # Forbidden SSE topics on /pc/api/stream
            ("GET", "/pc/api/stream?topics=root", None),
            ("GET", "/pc/api/stream?topics=services", None),
            ("GET", "/pc/api/stream?topics=vitals", None),
            ("GET", "/pc/api/stream?topics=space_jobs", None),
            ("GET", "/pc/api/stream?topics=usage,agent,mcp_servers", None),
        ]

        for method, path, body in forbidden_cases:
            code, _, _ = self._req(method, path, body=body, headers=self.amrita_hdrs)
            self.assertEqual(code, 403, f"Expected 403 for member on {method} {path}, got {code}")

    def test_sse_stream_filters_topics_and_jobs_profile_for_member(self):
        # Connect to /pc/api/stream?topics=downloads,space_jobs,jobs as Amrita
        host, port = self.srv.server_address
        conn = http.client.HTTPConnection(host, port, timeout=5)
        conn.request("GET", "/pc/api/stream?topics=downloads,space_jobs,jobs", headers=self.amrita_hdrs)
        resp = conn.getresponse()
        self.assertEqual(resp.status, 200)

        # Read connected + initial snapshots
        chunks = []
        deadline = time.time() + 2.0
        while time.time() < deadline:
            line = resp.fp.readline().decode("utf-8", errors="replace")
            chunks.append(line)
            joined = "".join(chunks)
            if "event: jobs\n" in joined and "\n\n" in joined.split("event: jobs\n", 1)[1]:
                break

        text = "".join(chunks)
        # Connected topics MUST include downloads & jobs, NEVER space_jobs
        self.assertIn('"topics":["downloads","jobs"]', text)
        self.assertNotIn("space_jobs", text)
        # Initial jobs snapshot MUST only include amrita, NEVER ayush
        self.assertIn('"profile":"amrita"', text)
        self.assertNotIn('"ayush"', text)

        # Publish an ayush job event (must be dropped) followed by an amrita job event (must arrive)
        pcapi.EVENT_BUS.publish("jobs", "jobs", {"type": "poll_done", "profile": "ayush", "secret": "swe-only"})
        pcapi.EVENT_BUS.publish("jobs", "jobs", {"type": "poll_done", "profile": "amrita", "marker": "law-ok"})

        live_chunks = []
        deadline2 = time.time() + 2.0
        while time.time() < deadline2:
            line = resp.fp.readline().decode("utf-8", errors="replace")
            live_chunks.append(line)
            if "law-ok" in "".join(live_chunks):
                break
        conn.close()

        live_text = "".join(live_chunks)
        self.assertIn("law-ok", live_text)
        self.assertNotIn("swe-only", live_text)

    def test_per_user_jellyfin_watch_isolation(self):
        # 1. Watch home for Ayush vs Amrita (even back-to-back with warm cache!)
        c_ay, home_ay, _ = self._req("GET", "/pc/api/watch/home", headers=self.admin_ts_hdrs)
        self.assertEqual(c_ay, 200)
        self.assertEqual([x["title"] for x in home_ay["continueWatching"]], ["Ayush Resume Movie"])
        self.assertEqual(home_ay["watchlistIds"], ["movie:550"])  # migrated legacy watchlist!

        c_am, home_am, _ = self._req("GET", "/pc/api/watch/home", headers=self.amrita_hdrs)
        self.assertEqual(c_am, 200)
        self.assertEqual([x["title"] for x in home_am["continueWatching"]], ["Amrita Legal Drama"])
        self.assertEqual(home_am["watchlistIds"], [])  # Ayush's legacy watchlist never leaks to Amrita!

        # Verify _user_id_cache holds BOTH users separately
        self.assertEqual(self.watch_svc._user_id_cache["ayush"][1], "uid-ayush-0001")
        self.assertEqual(self.watch_svc._user_id_cache["amrita"][1], "uid-amrita-0002")

        # 2. Amrita mutates her own watchlist -> Ayush's watchlist unaffected
        cm, wres, _ = self._req(
            "POST",
            "/pc/api/watch/watchlist",
            {"id": 999, "mediaType": "movie", "action": "add", "title": "Amrita Fav"},
            headers=self.amrita_hdrs,
        )
        self.assertEqual(cm, 200)
        self.assertTrue(wres["inWatchlist"])

        _, wl_am, _ = self._req("GET", "/pc/api/watch/watchlist", headers=self.amrita_hdrs)
        _, wl_ay, _ = self._req("GET", "/pc/api/watch/watchlist", headers=self.admin_ts_hdrs)
        self.assertEqual(wl_am["ids"], ["movie:999"])
        self.assertEqual(wl_ay["ids"], ["movie:550"])

        # 3. Amrita marks watched -> hits /Users/uid-amrita-0002/PlayedItems/... (NOT ayush!)
        cw, _, _ = self._req(
            "POST",
            "/pc/api/watch/watched",
            {"jellyfinItemId": "b" * 32, "played": True},
            headers=self.amrita_hdrs,
        )
        self.assertEqual(cw, 200)
        self.assertTrue(any("/Users/uid-amrita-0002/PlayedItems/" in p for p, _ in _FakeJellyfinHandler.user_data_writes))
        self.assertFalse(any("/Users/uid-ayush-0001/PlayedItems/" in p for p, _ in _FakeJellyfinHandler.user_data_writes))

        # 4. SyncPlay session bootstrap (non-public request) -> distinct Jellyfin user identities
        local_amrita = {"Authorization": f"Bearer {self.amrita_token}"}
        cs_am, sp_am, _ = self._req(
            "POST",
            "/pc/api/watch/syncplay/session",
            {"deviceId": "amrita-phone", "deviceName": "Amrita Phone"},
            headers=local_amrita,
        )
        self.assertEqual(cs_am, 200)
        self.assertEqual(sp_am["userId"], "uid-amrita-0002")
        self.assertEqual(sp_am["userName"], "amrita")

        cs_ay, sp_ay, _ = self._req(
            "POST",
            "/pc/api/watch/syncplay/session",
            {"deviceId": "ayush-phone", "deviceName": "Ayush Phone"},
            headers=self.admin_ts_hdrs,
        )
        self.assertEqual(cs_ay, 200)
        self.assertEqual(sp_ay["userId"], "uid-ayush-0001")
        self.assertEqual(sp_ay["userName"], "ayush")

    def test_logout_revokes_session_and_spa_shells_served(self):
        # Static SPA shells served without auth on /login, /pc/login, /invite/<code>, /pc/invite/<code>
        for shell in ("/login", "/pc/login", "/invite/somecode123", "/pc/invite/somecode123"):
            code, raw, _ = self._req("GET", shell, headers={"X-Forwarded-For": "203.0.113.55"})
            self.assertEqual(code, 200, shell)
            self.assertIn(b"SPA", raw)

        # Logout revokes token & clears cookie
        c_lo, lo_res, lo_hdrs = self._req("POST", "/pc/api/auth/logout", {}, headers=self.amrita_hdrs)
        self.assertEqual(c_lo, 200)
        self.assertTrue(lo_res["ok"])
        self.assertIn("Max-Age=0", lo_hdrs.get("Set-Cookie") or "")

        # Subsequent request with revoked token returns 401 (even from localhost without XFF — no escalation!)
        c_after, _, _ = self._req("GET", "/pc/api/whoami", headers={"Authorization": f"Bearer {self.amrita_token}"})
        self.assertEqual(c_after, 401)
        c_cookie_after, _, c_hdrs = self._req("GET", "/pc/api/whoami", headers={"Cookie": f"pcc_session={self.amrita_cookie}"})
        self.assertEqual(c_cookie_after, 401)
        self.assertIn("Max-Age=0", c_hdrs.get("Set-Cookie") or "")

    def test_change_password_and_login_flow(self):
        # Change Amrita's password
        c_bad, _, _ = self._req(
            "POST",
            "/pc/api/auth/change-password",
            {"current_password": "wrong", "new_password": "NewAmritaPass!99"},
            headers=self.amrita_hdrs,
        )
        self.assertEqual(c_bad, 401)

        c_ok, _, _ = self._req(
            "POST",
            "/pc/api/auth/change-password",
            {"current_password": "AmritaPassword!42", "new_password": "NewAmritaPass!99"},
            headers=self.amrita_hdrs,
        )
        self.assertEqual(c_ok, 200)

        # Login with new password succeeds and sets HttpOnly cookie
        c_li, li_res, li_hdrs = self._req(
            "POST",
            "/pc/api/auth/login",
            {"username": "amrita", "password": "NewAmritaPass!99", "device_label": "Laptop Browser"},
            headers={"X-Forwarded-For": "203.0.113.88", "X-Forwarded-Proto": "https"},
        )
        self.assertEqual(c_li, 200)
        self.assertTrue(li_res["ok"])
        self.assertEqual(li_res["user"]["username"], "amrita")
        sc = li_hdrs.get("Set-Cookie") or ""
        self.assertIn("HttpOnly", sc)
        self.assertIn("SameSite=Lax", sc)
        self.assertIn("Secure", sc)


if __name__ == "__main__":
    unittest.main()
