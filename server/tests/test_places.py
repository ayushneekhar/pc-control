"""Shared Places Logbook: store, attribution / per-person ratings, items, URL resolver (Maps, Instagram,
SSRF guards), thumbnail caching, and the HTTP surface for both `ayush` (admin) and `amrita` (member)."""

from __future__ import annotations

import json
import os
import socket
import stat
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.parse
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import auth_users  # noqa: E402
import pcapi  # noqa: E402
import places  # noqa: E402

AYUSH = auth_users.admin_principal("tailscale")
AMRITA = auth_users.Principal(
    user_id="amrita", username="amrita", display_name="Amrita", role="member",
    job_profile="amrita", jellyfin_user="amrita", auth_mode="user_session",
)

PUBLIC_IP = "93.184.216.34"
JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 64


def fake_resolver(table: dict[str, str] | None = None):
    table = table or {}

    def resolve(host, port, type=None, **_kw):  # noqa: A002 - mirrors socket.getaddrinfo
        ip = table.get(host)
        if ip is None:
            if host in ("127.0.0.1", "localhost"):
                ip = "127.0.0.1"
            elif host.replace(".", "").isdigit():
                ip = host
            else:
                ip = PUBLIC_IP
        return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (ip, port))]

    return resolve


class FakeWeb:
    """Routes fake HTTP responses by full URL (scheme://host/path?query)."""

    def __init__(self):
        self.routes: dict[str, places.FetchResult | Exception] = {}
        self.calls: list[tuple[str, str, str]] = []

    def add_html(self, url, html, status=200):
        self.routes[url] = places.FetchResult(status, None, "text/html; charset=utf-8", html.encode("utf-8"))

    def add_redirect(self, url, location, status=302):
        self.routes[url] = places.FetchResult(status, location, "text/html", b"")

    def add_bytes(self, url, data, ctype):
        self.routes[url] = places.FetchResult(200, None, ctype, data)

    def __call__(self, parsed, ip, port, *, user_agent, accept, allowed_types, max_bytes, timeout):
        url = urllib.parse.urlunsplit(parsed)
        self.calls.append((url, ip, user_agent))
        res = self.routes.get(url)
        if res is None:
            return places.FetchResult(404, None, "text/html", b"")
        if isinstance(res, Exception):
            raise res
        mime = res.content_type.split(";", 1)[0].strip().lower()
        if res.status == 200 and mime not in allowed_types:
            return places.FetchResult(200, None, res.content_type, b"")
        return res


def og_html(title=None, desc=None, image=None, title_tag=None):
    metas = []
    if title is not None:
        metas.append(f'<meta property="og:title" content="{title}">')
    if desc is not None:
        metas.append(f'<meta property="og:description" content="{desc}">')
    if image is not None:
        metas.append(f'<meta property="og:image" content="{image}">')
    return f"<html><head><title>{title_tag or ''}</title>{''.join(metas)}</head><body></body></html>"


class _Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "state", "places.db")
        self.now = [1_760_000_000.0]
        self.store = places.PlacesStore(self.db_path, clock=lambda: self.now[0])
        self.addCleanup(self.store.close)
        self.web = FakeWeb()
        self.fetcher = places.SafeFetcher(resolver=fake_resolver(), requester=self.web)
        self.principal = [AYUSH]
        self.svc = places.PlacesService(
            store=self.store, fetcher=self.fetcher, clock=lambda: self.now[0],
            principal_fn=lambda: self.principal[0],
        )

    def as_(self, who):
        self.principal[0] = AYUSH if who == "ayush" else AMRITA

    def call(self, method, path, body=None, qs=None):
        return self.svc.route(method, path, body, qs or {})


# ---------------------------------------------------------------- store + CRUD


class StoreTests(_Base):
    def test_db_file_is_private_wal_with_foreign_keys(self):
        self.assertEqual(stat.S_IMODE(os.stat(self.db_path).st_mode), 0o600)
        with self.store.tx() as c:
            self.assertEqual(c.execute("PRAGMA journal_mode").fetchone()[0].lower(), "wal")
            self.assertEqual(c.execute("PRAGMA foreign_keys").fetchone()[0], 1)

    def test_env_override_for_default_path(self):
        with mock.patch.dict(os.environ, {"PCAPI_PLACES_DB": "/tmp/x/places-test.db"}):
            self.assertEqual(places.default_db_path(), "/tmp/x/places-test.db")
        with mock.patch.dict(os.environ, {"PCAPI_PLACES_DB": ""}):
            self.assertTrue(places.default_db_path().endswith("/.local/state/pc-control/places.db"))

    def test_create_defaults_and_attribution(self):
        code, res = self.call("POST", "/api/places", {"name": "  Toit  ", "area": "Indiranagar"})
        self.assertEqual(code, 201)
        p = res["place"]
        self.assertEqual(p["name"], "Toit")
        self.assertEqual(p["status"], "want_to_go")
        self.assertEqual(p["category"], "other")
        self.assertEqual(p["city"], "Bengaluru")
        self.assertEqual(p["added_by"], "ayush")
        self.assertEqual(p["added_by_name"], "Ayush")
        self.assertIsNone(p["visited_at"])
        self.assertEqual(p["items"], [])
        self.assertEqual(p["created_at"], 1_760_000_000)

        self.as_("amrita")
        code, res = self.call("POST", "/api/places", {"name": "Glen's Bakehouse", "category": "dessert"})
        self.assertEqual(code, 201)
        self.assertEqual(res["place"]["added_by"], "amrita")
        self.assertEqual(res["place"]["added_by_name"], "Amrita")

    def test_create_validation(self):
        for body, frag in (
            ({}, "name is required"),
            ({"name": "   "}, "name is required"),
            ({"name": "x" * 200}, "at most"),
            ({"name": "A", "status": "maybe"}, "status"),
            ({"name": "A", "category": "spa"}, "category"),
            ({"name": "A", "maps_url": "javascript:alert(1)"}, "maps_url"),
            ({"name": "A", "lat": 123}, "lat"),
            ({"name": "A", "visited_at": "yesterday"}, "visited_at"),
            ({"name": "A", "visited_at": "2026-02-30"}, "visited_at"),
            ({"name": "A", "rating": 6}, "rating"),
            ({"name": "A", "rating": True}, "rating"),
            ({"name": "A", "items": "fries"}, "items"),
        ):
            code, res = self.call("POST", "/api/places", body)
            self.assertEqual(code, 400, body)
            self.assertIn(frag, res["error"], body)

    def test_admin_can_attribute_member_cannot(self):
        code, res = self.call("POST", "/api/places", {"name": "Bastian", "added_by": "amrita"})
        self.assertEqual(code, 201)
        self.assertEqual(res["place"]["added_by"], "amrita")
        code, res = self.call("POST", "/api/places", {"name": "Bad", "added_by": "bob"})
        self.assertEqual(code, 400)

        self.as_("amrita")
        code, res = self.call("POST", "/api/places", {"name": "Sneaky", "added_by": "ayush"})
        self.assertEqual(code, 403)
        code, res = self.call("POST", "/api/places", {"name": "Mine", "added_by": "amrita"})
        self.assertEqual(code, 201)
        pid = res["place"]["id"]
        code, res = self.call("PATCH", f"/api/places/{pid}", {"added_by": "ayush"})
        self.assertEqual(code, 403)
        self.as_("ayush")
        code, res = self.call("PATCH", f"/api/places/{pid}", {"added_by": "ayush"})
        self.assertEqual(code, 200)
        self.assertEqual(res["place"]["added_by"], "ayush")

    def test_get_patch_delete(self):
        _, res = self.call("POST", "/api/places", {"name": "Dyu Art Cafe", "category": "cafe", "area": "Koramangala"})
        pid = res["place"]["id"]
        code, res = self.call("GET", f"/api/places/{pid}")
        self.assertEqual(code, 200)
        self.assertEqual(res["place"]["name"], "Dyu Art Cafe")

        self.now[0] += 60
        code, res = self.call("PATCH", f"/api/places/{pid}", {
            "notes": "Try the filter coffee.\nGarden seating.",
            "maps_url": "https://maps.app.goo.gl/AbC123",
            "instagram_url": "https://www.instagram.com/reel/C1x2y3/?igsh=abc&utm_source=ig",
            "lat": "12.93", "lng": 77.62,
            "id": 999, "created_at": 1, "items": [], "added_by_name": "x",  # read-only keys ignored
        })
        self.assertEqual(code, 200)
        p = res["place"]
        self.assertEqual(p["id"], pid)
        self.assertEqual(p["notes"], "Try the filter coffee.\nGarden seating.")
        self.assertEqual(p["instagram_url"], "https://www.instagram.com/reel/C1x2y3/")
        self.assertEqual(p["maps_url"], "https://maps.app.goo.gl/AbC123")
        self.assertEqual((p["lat"], p["lng"]), (12.93, 77.62))
        self.assertEqual(p["updated_at"], 1_760_000_060)
        self.assertEqual(p["created_at"], 1_760_000_000)

        code, res = self.call("PATCH", f"/api/places/{pid}", {"maps_url": None, "notes": ""})
        self.assertIsNone(res["place"]["maps_url"])
        self.assertIsNone(res["place"]["notes"])
        self.assertEqual(res["place"]["instagram_url"], "https://www.instagram.com/reel/C1x2y3/")

        self.as_("amrita")  # members can delete shared places too
        code, res = self.call("DELETE", f"/api/places/{pid}")
        self.assertEqual((code, res), (200, {"ok": True, "deleted": pid}))
        self.assertEqual(self.call("GET", f"/api/places/{pid}")[0], 404)
        self.assertEqual(self.call("PATCH", f"/api/places/{pid}", {"name": "x"})[0], 404)
        self.assertEqual(self.call("DELETE", f"/api/places/{pid}")[0], 404)

    def test_board_position_persists_for_both_people(self):
        _, res = self.call("POST", "/api/places", {"name": "Toit"})
        pid = res["place"]["id"]
        self.assertIsNone(res["place"]["board_x"])
        self.assertIsNone(res["place"]["board_y"])

        for who, (x, y) in (("ayush", (120.5, -340)), ("amrita", (-49_999.95, 50_000))):
            self.as_(who)
            self.now[0] += 60
            code, res = self.call("PATCH", f"/api/places/{pid}", {"board_x": x, "board_y": y})
            self.assertEqual(code, 200, (who, res))
            self.assertEqual((res["place"]["board_x"], res["place"]["board_y"]), (round(x, 1), float(y)))
            # A move is layout, not an edit: it doesn't bump updated_at.
            self.assertEqual(res["place"]["updated_at"], 1_760_000_000)
            _, res = self.call("GET", f"/api/places/{pid}")
            self.assertEqual((res["place"]["board_x"], res["place"]["board_y"]), (round(x, 1), float(y)))
            _, res = self.call("GET", "/api/places")
            listed = next(p for p in res["places"] if p["id"] == pid)
            self.assertEqual((listed["board_x"], listed["board_y"]), (round(x, 1), float(y)))

        # Ordinary edits still bump updated_at and keep the board position.
        code, res = self.call("PATCH", f"/api/places/{pid}", {"notes": "rooftop", "board_x": 10, "board_y": 20})
        self.assertEqual(code, 200)
        self.assertEqual(res["place"]["updated_at"], int(self.now[0]))
        self.assertEqual((res["place"]["board_x"], res["place"]["board_y"]), (10.0, 20.0))

        code, res = self.call("POST", "/api/places", {"name": "Placed", "board_x": 1, "board_y": 2})
        self.assertEqual((code, res["place"]["board_x"], res["place"]["board_y"]), (201, 1.0, 2.0))

    def test_board_position_reset_to_null(self):
        _, res = self.call("POST", "/api/places", {"name": "Truffles"})
        pid = res["place"]["id"]
        for who in ("ayush", "amrita"):
            self.as_(who)
            self.call("PATCH", f"/api/places/{pid}", {"board_x": 5, "board_y": 6})
            code, res = self.call("PATCH", f"/api/places/{pid}", {"board_x": None, "board_y": None})
            self.assertEqual(code, 200, who)
            self.assertIsNone(res["place"]["board_x"])
            self.assertIsNone(res["place"]["board_y"])
            _, res = self.call("GET", f"/api/places/{pid}")
            self.assertIsNone(res["place"]["board_x"])

    def test_board_position_validation(self):
        _, res = self.call("POST", "/api/places", {"name": "Truffles"})
        pid = res["place"]["id"]
        self.call("PATCH", f"/api/places/{pid}", {"board_x": 7, "board_y": 8})
        bad = (
            ({"board_x": 1}, "together"),
            ({"board_y": 1}, "together"),
            ({"board_x": 1, "board_y": None}, "both"),
            ({"board_x": None, "board_y": 1}, "both"),
            ({"board_x": "12", "board_y": 1}, "number"),
            ({"board_x": True, "board_y": 1}, "number"),
            ({"board_x": [1], "board_y": 1}, "number"),
            ({"board_x": float("nan"), "board_y": 1}, "finite"),
            ({"board_x": 1, "board_y": float("inf")}, "finite"),
            ({"board_x": 50_000.5, "board_y": 0}, "between"),
            ({"board_x": 0, "board_y": -60_000}, "between"),
        )
        for who in ("ayush", "amrita"):
            self.as_(who)
            for body, frag in bad:
                code, res = self.call("PATCH", f"/api/places/{pid}", body)
                self.assertEqual(code, 400, (who, body))
                self.assertIn(frag, res["error"], (who, body))
        _, res = self.call("GET", f"/api/places/{pid}")
        self.assertEqual((res["place"]["board_x"], res["place"]["board_y"]), (7.0, 8.0))

    def test_board_columns_migrate_idempotently(self):
        self.store.close()
        legacy = os.path.join(self.tmp.name, "legacy.db")
        import sqlite3
        conn = sqlite3.connect(legacy)
        conn.executescript(
            "CREATE TABLE places (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL,"
            " status TEXT NOT NULL DEFAULT 'want_to_go', category TEXT NOT NULL DEFAULT 'other', area TEXT,"
            " city TEXT, maps_url TEXT, instagram_url TEXT, thumbnail_url TEXT, thumb_file TEXT, notes TEXT,"
            " lat REAL, lng REAL, rating_ayush INTEGER, rating_amrita INTEGER, added_by TEXT NOT NULL,"
            " visited_at TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL);"
            "INSERT INTO places (name, added_by, created_at, updated_at) VALUES ('Old', 'ayush', 1, 1);"
        )
        conn.commit()
        conn.close()
        for _ in range(2):  # second open must be a no-op
            st = places.PlacesStore(legacy)
            cols = {r["name"]: r["type"] for r in st._conn.execute("PRAGMA table_info(places)")}
            self.assertEqual((cols["board_x"], cols["board_y"]), ("REAL", "REAL"))
            row = st.list_all()[0]
            self.assertIsNone(row["board_x"])
            self.assertIsNone(row["board_y"])
            st.close()

    def test_status_toggle_sets_and_clears_visited_at(self):
        _, res = self.call("POST", "/api/places", {"name": "Truffles"})
        pid = res["place"]["id"]
        _, res = self.call("PATCH", f"/api/places/{pid}", {"status": "visited"})
        today = places._today(lambda: self.now[0])
        self.assertEqual(res["place"]["status"], "visited")
        self.assertEqual(res["place"]["visited_at"], today)

        _, res = self.call("PATCH", f"/api/places/{pid}", {"visited_at": "2026-01-15"})
        self.assertEqual(res["place"]["visited_at"], "2026-01-15")
        # Editing something else keeps the date
        _, res = self.call("PATCH", f"/api/places/{pid}", {"notes": "Burgers", "status": "visited"})
        self.assertEqual(res["place"]["visited_at"], "2026-01-15")

        _, res = self.call("PATCH", f"/api/places/{pid}", {"status": "want_to_go"})
        self.assertEqual(res["place"]["status"], "want_to_go")
        self.assertIsNone(res["place"]["visited_at"])

        _, res = self.call("POST", "/api/places", {"name": "Been", "status": "visited", "visited_at": "2025-12-31T20:00:00Z"})
        self.assertEqual(res["place"]["visited_at"], "2025-12-31")
        _, res = self.call("POST", "/api/places", {"name": "Later", "visited_at": "2025-12-31"})
        self.assertIsNone(res["place"]["visited_at"])

    def test_method_and_path_errors(self):
        self.assertIsNone(self.call("GET", "/api/jobs"))
        self.assertEqual(self.call("PUT", "/api/places", {})[0], 405)
        self.assertEqual(self.call("GET", "/api/places/resolve-url")[0], 405)
        self.assertEqual(self.call("GET", "/api/places/abc")[0], 404)
        self.assertEqual(self.call("GET", "/api/places/0")[0], 404)
        self.assertEqual(self.call("GET", "/api/places/1/bogus")[0], 404)

    def test_unknown_member_principal_is_refused(self):
        self.principal[0] = auth_users.Principal(
            user_id="guest", username="guest", display_name="Guest", role="member",
            job_profile="guest", jellyfin_user="guest", auth_mode="user_session",
        )
        self.assertEqual(self.call("POST", "/api/places", {"name": "x"})[0], 403)


# ---------------------------------------------------------------- ratings


class RatingTests(_Base):
    def setUp(self):
        super().setUp()
        _, res = self.call("POST", "/api/places", {"name": "Brahmin's Coffee Bar", "category": "cafe"})
        self.pid = res["place"]["id"]

    def test_per_person_one_tap_ratings_do_not_overwrite(self):
        code, res = self.call("POST", f"/api/places/{self.pid}/rate", {"rating": 5})
        self.assertEqual(code, 200)
        self.assertEqual(res["who"], "ayush")
        self.assertEqual(res["place"]["rating_ayush"], 5)
        self.assertIsNone(res["place"]["rating_amrita"])
        self.assertIsNone(res["place"]["rating_avg"])  # average only once both rated

        self.as_("amrita")
        code, res = self.call("POST", f"/api/places/{self.pid}/rate", {"rating": 4})
        self.assertEqual(code, 200)
        self.assertEqual(res["who"], "amrita")
        self.assertEqual((res["place"]["rating_ayush"], res["place"]["rating_amrita"]), (5, 4))
        self.assertEqual(res["place"]["rating_avg"], 4.5)

        # Clearing (tap the selected star again -> null) only touches her own rating
        code, res = self.call("POST", f"/api/places/{self.pid}/rate", {"rating": None})
        self.assertEqual(code, 200)
        self.assertEqual((res["place"]["rating_ayush"], res["place"]["rating_amrita"]), (5, None))

    def test_who_override_is_admin_only(self):
        self.as_("amrita")
        code, res = self.call("POST", f"/api/places/{self.pid}/rate", {"rating": 1, "who": "ayush"})
        self.assertEqual(code, 403)
        code, res = self.call("POST", f"/api/places/{self.pid}/rate", {"rating": 3, "who": "amrita"})
        self.assertEqual(code, 200)
        self.as_("ayush")
        code, res = self.call("POST", f"/api/places/{self.pid}/rate", {"rating": 2, "who": "amrita"})
        self.assertEqual(code, 200)
        self.assertEqual(res["place"]["rating_amrita"], 2)

    def test_rate_validation(self):
        for body in ({}, {"rating": 0.5}, {"rating": 7}, {"rating": "five"}, {"rating": 3, "who": "bob"}):
            code, _ = self.call("POST", f"/api/places/{self.pid}/rate", body)
            self.assertEqual(code, 400, body)
        self.assertEqual(self.call("POST", "/api/places/9999/rate", {"rating": 3})[0], 404)

    def test_patch_ratings_respect_ownership(self):
        self.call("POST", f"/api/places/{self.pid}/rate", {"rating": 5})
        self.as_("amrita")
        # Sending the partner's unchanged rating back (whole-object PATCH) is fine
        code, res = self.call("PATCH", f"/api/places/{self.pid}", {"rating_ayush": 5, "rating_amrita": 3})
        self.assertEqual(code, 200)
        self.assertEqual((res["place"]["rating_ayush"], res["place"]["rating_amrita"]), (5, 3))
        code, res = self.call("PATCH", f"/api/places/{self.pid}", {"rating_ayush": 1})
        self.assertEqual(code, 403)
        # `rating` shorthand on create means "my rating"
        code, res = self.call("POST", "/api/places", {"name": "Been there", "status": "visited", "rating": 4})
        self.assertEqual((res["place"]["rating_amrita"], res["place"]["rating_ayush"]), (4, None))


# ---------------------------------------------------------------- items


class ItemTests(_Base):
    def setUp(self):
        super().setUp()
        _, res = self.call("POST", "/api/places", {"name": "Meghana Foods", "items": ["Boneless biryani", {"name": "Chicken 65", "verdict": "good"}]})
        self.pid = res["place"]["id"]
        self.items = res["place"]["items"]

    def test_create_with_items_keeps_order(self):
        self.assertEqual([i["name"] for i in self.items], ["Boneless biryani", "Chicken 65"])
        self.assertEqual([i["verdict"] for i in self.items], [None, "good"])
        self.assertEqual({i["added_by"] for i in self.items}, {"ayush"})

    def test_items_crud_and_verdict_toggle(self):
        self.as_("amrita")
        code, res = self.call("POST", f"/api/places/{self.pid}/items", {"name": "Lime soda", "verdict": "loved", "note": "extra salt"})
        self.assertEqual(code, 201)
        item = res["item"]
        self.assertEqual((item["name"], item["verdict"], item["note"], item["added_by"], item["added_by_name"]),
                         ("Lime soda", "loved", "extra salt", "amrita", "Amrita"))
        self.assertEqual([i["name"] for i in res["place"]["items"]], ["Boneless biryani", "Chicken 65", "Lime soda"])

        iid = item["id"]
        code, res = self.call("PATCH", f"/api/places/{self.pid}/items/{iid}", {"verdict": "meh"})
        self.assertEqual(code, 200)
        self.assertEqual(res["item"]["verdict"], "meh")
        self.assertEqual(res["item"]["added_by"], "amrita")  # editing keeps attribution
        code, res = self.call("PATCH", f"/api/places/{self.pid}/items/{iid}", {"verdict": None})
        self.assertIsNone(res["item"]["verdict"])
        code, res = self.call("PATCH", f"/api/places/{self.pid}/items/{iid}", {"verdict": "awful"})
        self.assertEqual(code, 400)
        code, res = self.call("PATCH", f"/api/places/{self.pid}/items/{iid}", {"name": ""})
        self.assertEqual(code, 400)

        code, res = self.call("DELETE", f"/api/places/{self.pid}/items/{iid}")
        self.assertEqual(code, 200)
        self.assertEqual(len(res["place"]["items"]), 2)
        self.assertEqual(self.call("DELETE", f"/api/places/{self.pid}/items/{iid}")[0], 404)

    def test_item_must_belong_to_place(self):
        _, res = self.call("POST", "/api/places", {"name": "Other"})
        other = res["place"]["id"]
        iid = self.items[0]["id"]
        self.assertEqual(self.call("PATCH", f"/api/places/{other}/items/{iid}", {"verdict": "loved"})[0], 404)
        self.assertEqual(self.call("DELETE", f"/api/places/{other}/items/{iid}")[0], 404)
        self.assertEqual(self.call("POST", "/api/places/9999/items", {"name": "x"})[0], 404)
        self.assertEqual(self.call("POST", f"/api/places/{self.pid}/items", {})[0], 400)

    def test_items_cascade_on_place_delete(self):
        self.call("DELETE", f"/api/places/{self.pid}")
        with self.store.tx() as c:
            self.assertEqual(c.execute("SELECT COUNT(*) FROM place_items").fetchone()[0], 0)


# ---------------------------------------------------------------- list / filters / meta


class CommentTests(_Base):
    def test_either_person_comments_and_only_the_author_or_admin_deletes(self):
        _, res = self.call("POST", "/api/places", {"name": "Toit"})
        path = f"/api/places/{res['place']['id']}/comments"
        self.assertEqual(res["place"]["comments"], [])
        self.now[0] += 5
        code, res = self.call("POST", path, {"body": " corner table \n by the window "})
        self.assertEqual(code, 201, res)
        self.assertEqual(res["comment"], {"id": 1, "body": "corner table \n by the window", "added_by": "ayush",
                                          "added_by_name": "Ayush", "created_at": int(self.now[0])})
        self.assertEqual(res["place"]["updated_at"], int(self.now[0]))
        self.as_("amrita")
        self.assertEqual(self.call("DELETE", f"{path}/1")[0], 403)
        code, res = self.call("POST", path, {"body": "mine", "added_by": "ayush"})
        self.assertEqual([c["added_by_name"] for c in res["place"]["comments"]], ["Ayush", "Amrita"])
        self.assertEqual(self.call("GET", "/api/places")[1]["places"][0]["comments"], res["place"]["comments"])
        self.assertEqual(self.call("DELETE", f"{path}/2")[0], 200)
        self.call("POST", path, {"body": "one more"})
        self.as_("ayush")
        self.assertEqual(self.call("DELETE", f"{path}/3")[0], 200)
        self.assertEqual(self.call("GET", "/api/places/1")[1]["place"]["comments"][0]["id"], 1)

    def test_comment_errors_and_cascade(self):
        self.call("POST", "/api/places", {"name": "A"})
        self.call("POST", "/api/places", {"name": "B"})
        for bad in ({}, {"body": "  "}, {"body": "x" * 1001}, {"body": 7 * [1]}):
            self.assertEqual(self.call("POST", "/api/places/1/comments", bad)[0], 400, bad)
        self.assertEqual(self.call("POST", "/api/places/9/comments", {"body": "x"})[0], 404)
        self.assertEqual(self.call("GET", "/api/places/1/comments")[0], 405)
        self.assertEqual(self.call("PATCH", "/api/places/1/comments/1", {"body": "x"})[0], 405)
        self.call("POST", "/api/places/1/comments", {"body": "x"})
        self.assertEqual(self.call("DELETE", "/api/places/2/comments/1")[0], 404)
        self.call("DELETE", "/api/places/1")
        with self.store.tx() as c:
            self.assertEqual(c.execute("SELECT COUNT(*) FROM place_comments").fetchone()[0], 0)


class ListTests(_Base):
    def setUp(self):
        super().setUp()
        self.ids = {}
        rows = [
            ("ayush", {"name": "Toit", "category": "bar", "area": "Indiranagar", "status": "visited", "visited_at": "2026-01-10"}),
            ("amrita", {"name": "Glen's Bakehouse", "category": "dessert", "area": "Indiranagar", "notes": "red velvet"}),
            ("amrita", {"name": "Dyu Art Cafe", "category": "cafe", "area": "Koramangala", "status": "visited", "visited_at": "2026-02-01"}),
            ("ayush", {"name": "Anjuna Flea", "category": "other", "area": "Anjuna", "city": "Goa"}),
        ]
        for who, body in rows:
            self.as_(who)
            self.now[0] += 10
            _, res = self.call("POST", "/api/places", body)
            self.ids[body["name"]] = res["place"]["id"]
        self.as_("ayush")
        self.call("POST", f"/api/places/{self.ids['Toit']}/rate", {"rating": 3})
        self.call("POST", f"/api/places/{self.ids['Dyu Art Cafe']}/rate", {"rating": 5})
        self.call("POST", f"/api/places/{self.ids['Toit']}/items", {"name": "Basmati Blonde"})

    def names(self, qs):
        code, res = self.call("GET", "/api/places", qs={k: [v] for k, v in qs.items()})
        self.assertEqual(code, 200, res)
        return [p["name"] for p in res["places"]], res["meta"]

    def test_default_sort_recent_and_meta(self):
        names, meta = self.names({})
        self.assertEqual(names, ["Anjuna Flea", "Dyu Art Cafe", "Glen's Bakehouse", "Toit"])
        self.assertEqual(meta["counts"], {"all": 4, "want_to_go": 2, "visited": 2, "ayush": 2, "amrita": 2, "total": 4,
                                          "pinned": 0, "photos": 0})
        self.assertEqual(meta["areas"][0], "Indiranagar")
        self.assertEqual(set(meta["areas"]), {"Indiranagar", "Koramangala", "Anjuna"})
        cats = {c["id"]: c["count"] for c in meta["categories"]}
        self.assertEqual(cats["bar"], 1)
        self.assertEqual(cats["street_food"], 0)
        self.assertFalse(cats.keys() & {"activity", "trip"})  # those live on the Activities board now
        self.assertEqual([p["id"] for p in meta["people"]], ["ayush", "amrita"])

    def test_outing_categories_from_old_apps_save_as_other(self):
        for old in ("activity", "trip", "travel"):
            code, res = self.call("POST", "/api/places", {"name": f"Old {old}", "category": old})
            self.assertEqual((code, res["place"]["category"]), (201, "other"))

    def test_filters(self):
        self.assertEqual(self.names({"status": "visited"})[0], ["Dyu Art Cafe", "Toit"])
        self.assertEqual(self.names({"status": "want_to_go", "added_by": "amrita"})[0], ["Glen's Bakehouse"])
        self.assertEqual(self.names({"category": "cafe"})[0], ["Dyu Art Cafe"])
        self.assertEqual(self.names({"area": "indiranagar"})[0], ["Glen's Bakehouse", "Toit"])
        self.assertEqual(self.names({"q": "velvet"})[0], ["Glen's Bakehouse"])
        self.assertEqual(self.names({"q": "basmati"})[0], ["Toit"])  # item names are searchable
        self.assertEqual(self.names({"q": "goa"})[0], ["Anjuna Flea"])
        self.assertEqual(self.names({"status": "all", "added_by": "all", "category": "all"})[0].__len__(), 4)

    def test_facet_counts_ignore_their_own_filter(self):
        _, meta = self.names({"status": "visited", "added_by": "amrita"})
        # status counts reflect the person filter, person counts reflect the status filter
        self.assertEqual(meta["counts"]["all"], 2)
        self.assertEqual(meta["counts"]["visited"], 1)
        self.assertEqual(meta["counts"]["want_to_go"], 1)
        self.assertEqual(meta["counts"]["ayush"], 1)
        self.assertEqual(meta["counts"]["amrita"], 1)

    def test_sorts(self):
        self.assertEqual(self.names({"sort": "name"})[0], ["Anjuna Flea", "Dyu Art Cafe", "Glen's Bakehouse", "Toit"])
        self.assertEqual(self.names({"sort": "rating"})[0][:2], ["Dyu Art Cafe", "Toit"])
        self.assertEqual(self.names({"sort": "visited"})[0][:2], ["Dyu Art Cafe", "Toit"])

    def test_bad_filters(self):
        for qs in ({"status": "gone"}, {"added_by": "bob"}, {"category": "spa"}, {"sort": "random"}):
            code, _ = self.call("GET", "/api/places", qs={k: [v] for k, v in qs.items()})
            self.assertEqual(code, 400, qs)


# ---------------------------------------------------------------- URL resolver


MAPS_PLACE = ("https://www.google.com/maps/place/Toit/@12.9791,77.6407,17z/data=!3m1!4b1!4m6!3m5"
              "!1s0x3bae16a5:0x14e2e1e0!8m2!3d12.9790896!4d77.6408012!16s%2Fg%2F1tf0mr3l?entry=ttu")


class ResolverParsingTests(unittest.TestCase):
    def test_extract_url_from_share_text(self):
        text = "Toit Brewpub\n298, 100 Feet Rd, Indiranagar, Bengaluru\nhttps://maps.app.goo.gl/AbCd1234."
        url, hints = places.extract_url(text)
        self.assertEqual(url, "https://maps.app.goo.gl/AbCd1234")
        self.assertEqual(hints[0], "Toit Brewpub")
        url, _ = places.extract_url("check this out!! instagram.com/reel/C9xYz12/?igsh=MTc4 so good")
        self.assertEqual(url, "https://instagram.com/reel/C9xYz12/?igsh=MTc4")
        url, _ = places.extract_url("see https://example.com/a and https://www.instagram.com/p/Abc123/")
        self.assertEqual(url, "https://www.instagram.com/p/Abc123/")
        self.assertEqual(places.extract_url("just a name")[0], None)

    def test_classify(self):
        for u in ("https://maps.app.goo.gl/x", "https://goo.gl/maps/abc", "https://www.google.com/maps/place/X",
                  "https://maps.google.com/?q=Toit", "https://www.google.co.in/maps/search/toit"):
            self.assertEqual(places.classify_url(u), "google_maps", u)
        for u in ("https://www.instagram.com/reel/abc/", "https://instagr.am/p/abc", "https://m.instagram.com/p/x/"):
            self.assertEqual(places.classify_url(u), "instagram", u)
        for u in ("https://goo.gl/abc", "https://www.google.com/search?q=toit", "https://zomato.com/x"):
            self.assertEqual(places.classify_url(u), "web", u)

    def test_parse_maps_urls(self):
        p = places.parse_maps_url(MAPS_PLACE)
        self.assertEqual(p["name"], "Toit")
        self.assertEqual((p["lat"], p["lng"]), (12.9790896, 77.6408012))  # pin beats viewport
        p = places.parse_maps_url("https://www.google.com/maps/place/Third+Wave+Coffee/@12.93,77.62,15z")
        self.assertEqual((p["name"], p["lat"], p["lng"]), ("Third Wave Coffee", 12.93, 77.62))
        p = places.parse_maps_url(
            "https://maps.google.com/?q=Toit+Brewpub,+298,+100+Feet+Rd,+Indiranagar,+Bengaluru,+Karnataka+560038&ftid=0x1:0x2&g_st=ic")
        self.assertEqual(p["name"], "Toit Brewpub")
        self.assertIn("Indiranagar", p["address"])
        p = places.parse_maps_url("https://maps.google.com/?q=12.9716,77.5946")
        self.assertEqual((p.get("name"), p["lat"], p["lng"]), (None, 12.9716, 77.5946))

    def test_area_city_and_category_guesses(self):
        self.assertEqual(places.guess_area_city("298, 100 Feet Rd, Indiranagar, Bengaluru, Karnataka 560038"),
                         ("Indiranagar", "Bengaluru"))
        self.assertEqual(places.guess_area_city("27th Main Rd, HSR Layout, Bangalore"), ("HSR", "Bengaluru"))
        self.assertEqual(places.guess_area_city("Vagator Beach Rd, Goa 403509"), ("Vagator", "Goa"))
        self.assertEqual(places.guess_area_city("12, 4th Cross, Sanjaynagar Main, Bengaluru, Karnataka"),
                         ("Sanjaynagar Main", "Bengaluru"))
        self.assertEqual(places.guess_category("★★★★☆ · Brewpub"), "bar")
        self.assertEqual(places.guess_category("Best cakes in town"), "dessert")
        self.assertEqual(places.guess_category("Barbeque Nation restaurant"), "restaurant")  # "bar" needs a word
        self.assertIsNone(places.guess_category("nothing here"))

    def test_clean_instagram_url(self):
        self.assertEqual(places.clean_instagram_url("https://www.instagram.com/reel/C9x/?igsh=abc"),
                         "https://www.instagram.com/reel/C9x/")
        self.assertEqual(places.clean_instagram_url("https://instagram.com/reels/C9x"),
                         "https://www.instagram.com/reel/C9x/")
        self.assertEqual(places.clean_instagram_url("https://www.instagram.com/foodie/reel/C9x/?x=1"),
                         "https://www.instagram.com/reel/C9x/")
        self.assertEqual(places.clean_instagram_url("https://instagr.am/p/Abc"), "https://www.instagram.com/p/Abc/")

    def test_spa_and_thumbnail_paths(self):
        for p in ("/places", "/places/", "/pc/places", "/pc/places/", "/places/12", "/pc/places/12/"):
            self.assertTrue(places.is_spa_path(p), p)
        for p in ("/places/abc", "/pc/places/1/2", "/placesx", "/pc/api/places"):
            self.assertFalse(places.is_spa_path(p), p)
        self.assertEqual(places.match_thumbnail_path("/api/places/7/thumbnail"), 7)
        self.assertIsNone(places.match_thumbnail_path("/api/places/7/thumbnail/x"))


class ResolverFetchTests(_Base):
    def resolve(self, url_or_text, key="url"):
        return self.call("POST", "/api/places/resolve-url", {key: url_or_text})

    def test_maps_short_link_follows_redirects(self):
        self.web.add_redirect("https://maps.app.goo.gl/AbCd1234?g_st=ic", MAPS_PLACE)
        self.web.add_html(MAPS_PLACE, og_html(
            title="Toit · 298, 100 Feet Rd, Indiranagar, Bengaluru, Karnataka 560038",
            desc="★★★★☆ · Brewpub",
            image="https://lh5.googleusercontent.com/p/AF1Qip=w900",
        ))
        code, res = self.resolve("Toit\nhttps://maps.app.goo.gl/AbCd1234?g_st=ic")
        self.assertEqual(code, 200, res)
        self.assertEqual(res["source"], "google_maps")
        self.assertTrue(res["fetched"])
        s = res["suggestion"]
        self.assertEqual(s["name"], "Toit")
        self.assertEqual((s["area"], s["city"]), ("Indiranagar", "Bengaluru"))
        self.assertEqual(s["category"], "bar")
        self.assertEqual((s["lat"], s["lng"]), (12.9790896, 77.6408012))
        self.assertEqual(s["maps_url"], "https://maps.app.goo.gl/AbCd1234")
        self.assertEqual(s["thumbnail_url"], "https://lh5.googleusercontent.com/p/AF1Qip=w900")
        self.assertEqual(res["resolved_url"], MAPS_PLACE)
        self.assertEqual(self.web.calls[0][1], PUBLIC_IP)

    def test_maps_generic_page_falls_back_to_url_and_share_text(self):
        long_q = ("https://maps.google.com/?q=Glen%27s+Bakehouse,+297,+100+Feet+Rd,+Indiranagar,+Bengaluru"
                  "&ftid=0x1:0x2&entry=gps&g_st=ic")
        self.web.add_redirect("https://maps.app.goo.gl/Glen", long_q)
        self.web.add_html(long_q, og_html(
            title="Google Maps",
            desc="Find local businesses, view maps and get driving directions in Google Maps.",
            image="https://maps.google.com/maps/api/staticmap?center=12.97%2C77.64&amp;zoom=17&amp;size=900x900",
        ))
        code, res = self.resolve("https://maps.app.goo.gl/Glen")
        s = res["suggestion"]
        self.assertEqual(s["name"], "Glen's Bakehouse")
        self.assertEqual(s["area"], "Indiranagar")
        self.assertNotIn("thumbnail_url", s)  # static map tiles are not place photos
        self.assertEqual((s["lat"], s["lng"]), (12.97, 77.64))
        self.assertEqual(s["category"], "dessert")
        # Google's boilerplate is dropped in favour of the address from the link
        self.assertEqual(res["preview"]["description"], "297, 100 Feet Rd, Indiranagar, Bengaluru")

    def test_maps_search_page_viewport_is_not_a_pin(self):
        url = "https://www.google.com/maps/search/?api=1&query=Toit+Indiranagar"
        self.web.add_html(url, og_html(
            title="Google Maps",
            image="https://maps.google.com/maps/api/staticmap?center=12.93%2C77.64&amp;zoom=14&amp;size=900x900",
        ))
        code, res = self.resolve(url)
        self.assertEqual(res["suggestion"]["name"], "Toit Indiranagar")
        self.assertNotIn("lat", res["suggestion"])

    def test_maps_fetch_failure_still_returns_link(self):
        self.web.routes["https://maps.app.goo.gl/Down"] = OSError("network down")
        code, res = self.resolve("Corner House\nLavelle Road, Bengaluru\nhttps://maps.app.goo.gl/Down")
        self.assertEqual(code, 200)
        self.assertFalse(res["fetched"])
        self.assertTrue(res["warnings"])
        s = res["suggestion"]
        self.assertEqual(s["maps_url"], "https://maps.app.goo.gl/Down")
        self.assertEqual(s["name"], "Corner House")
        self.assertEqual(s["area"], "Lavelle Road")

    def test_instagram_reel_og_tags(self):
        clean = "https://www.instagram.com/reel/C9xYz12/"
        self.web.add_html(clean, og_html(
            title="Bangalore Foodie on Instagram: &quot;Hidden gem 🤍 📍 Lakeview Milk Bar, MG Road&quot;",
            desc="12K likes, 230 comments - blrfoodie on March 3, 2026: &quot;Hidden gem 🤍 📍 Lakeview Milk Bar, MG Road "
                 "Try the sundae #bangalore&quot;",
            image="https://scontent.cdninstagram.com/v/t51/abc.jpg?oe=6B3848A7",
        ))
        code, res = self.resolve("https://www.instagram.com/reel/C9xYz12/?igsh=MTc4bW&utm_source=ig_web")
        self.assertEqual(code, 200)
        self.assertEqual(res["source"], "instagram")
        self.assertTrue(res["fetched"])
        s = res["suggestion"]
        self.assertEqual(s["instagram_url"], clean)
        self.assertEqual(s["name"], "Lakeview Milk Bar")
        self.assertEqual(s["area"], "MG Road")
        self.assertEqual(s["thumbnail_url"], "https://scontent.cdninstagram.com/v/t51/abc.jpg?oe=6B3848A7")
        self.assertEqual(res["preview"]["handle"], "blrfoodie")
        self.assertIn("sundae", res["preview"]["description"])
        self.assertTrue(self.web.calls[0][2].startswith("facebookexternalhit"))

    def test_instagram_blocked_degrades_gracefully(self):
        clean = "https://www.instagram.com/p/AbC123/"
        self.web.add_redirect(clean, "https://www.instagram.com/accounts/login/?next=/p/AbC123/")
        code, res = self.resolve("https://instagr.am/p/AbC123")
        self.assertEqual(code, 200)
        self.assertFalse(res["fetched"])
        self.assertEqual(res["suggestion"]["instagram_url"], clean)
        self.assertEqual(res["suggestion"]["city"], "Bengaluru")
        self.assertTrue(res["warnings"])
        # Only the post was requested; the login page was never fetched
        self.assertEqual([c[0] for c in self.web.calls], [clean])

        self.web.routes[clean] = places.FetchResult(429, None, "text/html", b"")
        code, res = self.resolve("https://www.instagram.com/foodie/p/AbC123/")
        self.assertEqual(code, 200)
        self.assertEqual(res["preview"]["handle"], "foodie")
        self.assertEqual(res["suggestion"]["instagram_url"], clean)

    def test_input_validation(self):
        self.assertEqual(self.resolve("")[0], 400)
        self.assertEqual(self.resolve("Toit Indiranagar")[0], 400)
        self.assertEqual(self.call("POST", "/api/places/resolve-url", {})[0], 400)
        self.assertEqual(self.resolve("ftp://example.com/x")[0], 400)
        code, res = self.call("POST", "/api/places/resolve-url", {"text": "go here https://maps.app.goo.gl/T"})
        self.assertEqual(code, 200)

    def test_ssrf_blocks_private_and_loopback_targets(self):
        for bad in ("http://127.0.0.1:1990/pc/api/whoami", "http://localhost/", "http://10.0.0.5/",
                    "http://192.168.1.1/admin", "http://169.254.169.254/latest/meta-data/", "http://[::1]/",
                    "http://100.64.0.2/", "http://user:pw@example.com/", "http://printer.local/"):
            code, res = self.resolve(bad)
            self.assertEqual(code, 400, (bad, res))
        self.assertEqual(self.web.calls, [])

    def test_ssrf_dns_rebinding_to_private_ip_is_blocked(self):
        self.fetcher.resolver = fake_resolver({"evil.example": "10.1.2.3"})
        code, _ = self.resolve("https://evil.example/maps")
        self.assertEqual(code, 400)
        self.assertEqual(self.web.calls, [])

    def test_ssrf_redirect_into_private_network_is_not_followed(self):
        self.web.add_redirect("https://maps.app.goo.gl/Evil", "http://127.0.0.1:1990/pc/api/whoami")
        code, res = self.resolve("https://maps.app.goo.gl/Evil")
        self.assertEqual(code, 200)
        self.assertFalse(res["fetched"])
        self.assertTrue(any("blocked" in w for w in res["warnings"]))
        self.assertEqual([c[0] for c in self.web.calls], ["https://maps.app.goo.gl/Evil"])

    def test_redirect_loop_is_capped(self):
        self.web.add_redirect("https://maps.app.goo.gl/Loop", "https://maps.app.goo.gl/Loop")
        code, res = self.resolve("https://maps.app.goo.gl/Loop")
        self.assertEqual(code, 200)
        self.assertLessEqual(len(self.web.calls), places.MAX_REDIRECTS + 1)

    def test_generic_redirector_to_maps(self):
        self.web.add_redirect("https://bit.ly/toit", MAPS_PLACE)
        self.web.add_html(MAPS_PLACE, og_html(title="Toit · Indiranagar, Bengaluru"))
        code, res = self.resolve("https://bit.ly/toit")
        self.assertEqual(res["source"], "google_maps")
        self.assertEqual(res["suggestion"]["name"], "Toit")


# ---------------------------------------------------------------- thumbnails


class ThumbnailTests(_Base):
    def test_thumbnail_downloaded_served_and_cleaned_up(self):
        img = "https://scontent.cdninstagram.com/v/t51/abc.jpg?oe=1"
        self.web.add_bytes(img, JPEG, "image/jpeg")
        code, res = self.call("POST", "/api/places", {"name": "Lakeview", "thumbnail_url": img,
                                                      "instagram_url": "https://www.instagram.com/reel/X/"})
        self.assertEqual(code, 201)
        p = res["place"]
        self.assertTrue(p["thumbnail"].startswith(f"/pc/api/places/{p['id']}/thumbnail?v="))
        self.assertEqual(p["thumbnail_url"], img)
        code, (data, ctype) = self.svc.thumbnail_file(p["id"])
        self.assertEqual((code, data, ctype), (200, JPEG, "image/jpeg"))
        thumbs = os.listdir(self.store.thumbs_dir)
        self.assertEqual(len(thumbs), 1)
        self.assertEqual(stat.S_IMODE(os.stat(os.path.join(self.store.thumbs_dir, thumbs[0])).st_mode), 0o600)

        # Clearing the URL removes the cached file
        code, res = self.call("PATCH", f"/api/places/{p['id']}", {"thumbnail_url": None})
        self.assertIsNone(res["place"]["thumbnail"])
        self.assertEqual(os.listdir(self.store.thumbs_dir), [])
        self.assertEqual(self.svc.thumbnail_file(p["id"])[0], 404)

        self.call("PATCH", f"/api/places/{p['id']}", {"thumbnail_url": img})
        self.assertEqual(len(os.listdir(self.store.thumbs_dir)), 1)
        self.call("DELETE", f"/api/places/{p['id']}")
        self.assertEqual(os.listdir(self.store.thumbs_dir), [])

    def test_non_image_or_private_thumbnail_keeps_remote_url_only(self):
        self.web.add_html("https://example.com/not-image.jpg", "<html></html>")
        _, res = self.call("POST", "/api/places", {"name": "A", "thumbnail_url": "https://example.com/not-image.jpg"})
        self.assertIsNone(res["place"]["thumbnail"])
        self.assertEqual(res["place"]["thumbnail_url"], "https://example.com/not-image.jpg")
        self.web.add_bytes("https://example.com/fake.png", b"<svg/>", "image/png")
        _, res = self.call("POST", "/api/places", {"name": "B", "thumbnail_url": "https://example.com/fake.png"})
        self.assertIsNone(res["place"]["thumbnail"])
        calls_before = len(self.web.calls)
        _, res = self.call("POST", "/api/places", {"name": "C", "thumbnail_url": "http://127.0.0.1/x.jpg"})
        self.assertIsNone(res["place"]["thumbnail"])
        self.assertEqual(len(self.web.calls), calls_before)

    def test_thumbnail_name_confinement(self):
        self.assertFalse(places._safe_thumb_name("../../etc/passwd"))
        self.assertFalse(places._safe_thumb_name("1-abc.jpg"))
        self.assertTrue(places._safe_thumb_name("12-0123456789abcdef.jpg"))
        _, res = self.call("POST", "/api/places", {"name": "A"})
        self.store.update(res["place"]["id"], {"thumb_file": "../places.db"})
        self.assertEqual(self.svc.thumbnail_file(res["place"]["id"])[0], 404)


# ---------------------------------------------------------------- RBAC + HTTP surface


class RbacUnitTests(unittest.TestCase):
    def test_member_allowlist_covers_places(self):
        for m in ("GET", "POST", "PATCH", "DELETE"):
            self.assertTrue(auth_users.is_member_allowed_request(m, "/api/places"), m)
            self.assertTrue(auth_users.is_member_allowed_request(m, "/api/places/3/items/9"), m)
        self.assertTrue(auth_users.is_member_allowed_request("POST", "/api/places/resolve-url"))
        self.assertFalse(auth_users.is_member_allowed_request("PUT", "/api/places/3"))
        self.assertFalse(auth_users.is_member_allowed_request("GET", "/api/placesx"))
        self.assertTrue(auth_users.check_rbac(AMRITA, "PATCH", "/api/places/1")[0])
        self.assertTrue(auth_users.capabilities_for_role("member")["places"])
        self.assertTrue(auth_users.capabilities_for_role("admin")["places"])


class HttpPlacesTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.web_dist = os.path.join(self.tmp.name, "web_dist")
        os.makedirs(self.web_dist)
        with open(os.path.join(self.web_dist, "index.html"), "w", encoding="utf-8") as f:
            f.write("<!doctype html><html><body><div id=root></div></body></html>")
        self.api_tok_file = os.path.join(self.tmp.name, "api-token")
        with open(self.api_tok_file, "w", encoding="utf-8") as f:
            f.write("admin-api-token-" + "x" * 24 + "\n")

        self.auth_store = auth_users.AuthStore(
            users_path=os.path.join(self.tmp.name, "users.json"),
            sessions_path=os.path.join(self.tmp.name, "sessions.json"),
        )
        self.auth_store.ensure_initialized()
        _, inv = self.auth_store.create_invite("amrita")
        code, red, token = self.auth_store.redeem_invite(inv["code"], "AmritaPassword!42", device_label="Phone")
        self.assertEqual(code, 200, red)
        self.amrita = {"X-Forwarded-For": "203.0.113.77", "Authorization": f"Bearer {token}"}
        self.ayush = {"X-Forwarded-For": "100.64.0.1", "Tailscale-User-Login": "ayushneekhar@github"}

        self.web = FakeWeb()
        self.places_store = places.PlacesStore(os.path.join(self.tmp.name, "places.db"))
        self.addCleanup(self.places_store.close)
        self.places_svc = places.PlacesService(
            store=self.places_store,
            fetcher=places.SafeFetcher(resolver=fake_resolver(), requester=self.web),
        )

        self.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        self.base = f"http://127.0.0.1:{self.srv.server_address[1]}"
        for p in (
            mock.patch.object(pcapi, "AUTH_USERS", self.auth_store),
            mock.patch.object(pcapi, "PLACES", self.places_svc),
            mock.patch.object(pcapi, "API_TOKEN_FILE", self.api_tok_file),
            mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayushneekhar@github"}),
            mock.patch.object(pcapi, "_watch_web_dist_dir", return_value=self.web_dist),
            mock.patch.dict(os.environ, {}, clear=False),
        ):
            p.start()
            self.addCleanup(p.stop)
        os.environ.pop("PCAPI_API_TOKEN", None)

    def req(self, method, path, body=None, headers=None):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        hdrs = dict(headers or {})
        if data is not None:
            hdrs["Content-Type"] = "application/json"
        r = urllib.request.Request(self.base + path, data=data, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(r, timeout=8) as resp:
                raw = resp.read()
                ctype = resp.headers.get("Content-Type", "")
                return resp.status, (json.loads(raw) if "json" in ctype else raw), resp.headers
        except urllib.error.HTTPError as e:
            raw = e.read()
            ctype = e.headers.get("Content-Type", "") if e.headers else ""
            e.close()
            return e.code, (json.loads(raw) if "json" in ctype and raw else raw), e.headers

    def raw_get(self, path, headers):
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.srv.server_address[1], timeout=8)
        self.addCleanup(conn.close)
        conn.request("GET", path, headers=headers)
        resp = conn.getresponse()
        resp.read()
        return resp.status, resp.getheader("Location")

    def test_places_host_root_redirects_to_board(self):
        for hdrs in ({"Host": "places.neekhar.dev"}, {"Host": "localhost", "X-Forwarded-Host": "Places.Neekhar.Dev:443"}):
            self.assertEqual(self.raw_get("/", hdrs), (302, "/places"), hdrs)
        self.assertEqual(self.raw_get("/?from=qr", {"Host": "places.neekhar.dev"}), (302, "/places?from=qr"))
        # Only the bare root on that host; other hosts and paths are untouched.
        status, loc = self.raw_get("/", {"Host": "api.neekhar.dev"})
        self.assertNotEqual((status, loc), (302, "/places"))
        status, loc = self.raw_get("/places", {"Host": "places.neekhar.dev"})
        self.assertEqual((status, loc), (200, None))
        status, loc = self.raw_get("/", {"Host": "evil.example", "X-Forwarded-Host": "places.neekhar.dev.evil.example"})
        self.assertNotEqual(loc, "/places")

    def test_link_previews_and_public_og_images(self):
        with open(os.path.join(self.web_dist, "index.html"), "w", encoding="utf-8") as f:
            f.write("<!doctype html><html><head><title>Watch · PC Control</title></head><body></body></html>")
        with open(os.path.join(self.web_dist, "og-places.jpg"), "wb") as f:
            f.write(b"\xff\xd8\xff\xe0" + b"\x00" * 32)
        fwd = {"X-Forwarded-Proto": "https", "X-Forwarded-Host": "places.neekhar.dev"}
        code, body, _ = self.req("GET", "/places", headers=fwd)
        self.assertEqual(code, 200)
        page = body.decode("utf-8")
        self.assertIn('<meta property="og:image" content="https://places.neekhar.dev/pc/watch/og-places.jpg" />', page)
        self.assertIn("<title>Table for Two · Ayush &amp; Amrita</title>", page)
        self.assertIn('<meta name="twitter:card" content="summary_large_image" />', page)
        self.assertIn('<meta property="og:image:width" content="1200" />', page)
        self.assertEqual(page.count("<title>"), 1)
        # Same shell on other routes gets its own card; a junk Host never lands in the markup.
        code, body, _ = self.req("GET", "/pc/watch/", headers={"Host": "pc.example:8443"})
        self.assertIn("og-watch.jpg", body.decode("utf-8"))
        code, body, _ = self.req("GET", "/pc/watch/jobs", headers={"X-Forwarded-Host": "a\"><script>"})
        self.assertIn('content="/pc/watch/og-jobs.jpg"', body.decode("utf-8"))
        self.assertNotIn("<script>", body.decode("utf-8"))
        # The image itself is public (no auth headers at all): crawlers must be able to fetch it.
        code, body, hdrs = self.req("GET", "/pc/watch/og-places.jpg")
        self.assertEqual((code, hdrs.get("Content-Type")), (200, "image/jpeg"))
        self.assertTrue(body.startswith(b"\xff\xd8\xff"))

    def test_shared_logbook_for_both_users(self):
        code, res, _ = self.req("POST", "/pc/api/places", {"name": "Toit", "category": "bar"}, self.ayush)
        self.assertEqual(code, 201, res)
        self.assertEqual(res["place"]["added_by"], "ayush")
        pid = res["place"]["id"]

        code, res, _ = self.req("POST", "/pc/api/places", {"name": "Glen's", "category": "dessert"}, self.amrita)
        self.assertEqual(code, 201, res)
        self.assertEqual(res["place"]["added_by"], "amrita")
        self.assertEqual(res["place"]["added_by_name"], "Amrita")

        for hdrs in (self.ayush, self.amrita):
            code, res, _ = self.req("GET", "/pc/api/places", headers=hdrs)
            self.assertEqual(code, 200)
            self.assertEqual(sorted(p["name"] for p in res["places"]), ["Glen's", "Toit"])
        code, res, _ = self.req("GET", "/pc/api/places?added_by=amrita", headers=self.ayush)
        self.assertEqual([p["name"] for p in res["places"]], ["Glen's"])

        # Amrita edits Ayush's place, rates it, toggles visited, logs a dish
        code, res, _ = self.req("PATCH", f"/pc/api/places/{pid}", {"status": "visited", "notes": "Great beer"}, self.amrita)
        self.assertEqual(code, 200, res)
        self.assertEqual(res["place"]["status"], "visited")
        self.assertTrue(res["place"]["visited_at"])
        self.assertEqual(res["place"]["added_by"], "ayush")
        code, res, _ = self.req("POST", f"/pc/api/places/{pid}/rate", {"rating": 4}, self.amrita)
        self.assertEqual((code, res["place"]["rating_amrita"]), (200, 4))
        code, res, _ = self.req("POST", f"/pc/api/places/{pid}/rate", {"rating": 5}, self.ayush)
        self.assertEqual((res["place"]["rating_ayush"], res["place"]["rating_amrita"], res["place"]["rating_avg"]), (5, 4, 4.5))
        code, res, _ = self.req("POST", f"/pc/api/places/{pid}/rate", {"rating": 1, "who": "ayush"}, self.amrita)
        self.assertEqual(code, 403)
        self.assertTrue(res["error"].startswith("Forbidden"))

        code, res, _ = self.req("POST", f"/pc/api/places/{pid}/items", {"name": "Tintin Toit", "verdict": "loved"}, self.amrita)
        self.assertEqual(code, 201)
        iid = res["item"]["id"]
        code, res, _ = self.req("PATCH", f"/pc/api/places/{pid}/items/{iid}", {"verdict": "good"}, self.ayush)
        self.assertEqual((code, res["item"]["verdict"]), (200, "good"))
        code, res, _ = self.req("DELETE", f"/pc/api/places/{pid}/items/{iid}", headers=self.amrita)
        self.assertEqual(code, 200)

        code, res, _ = self.req("GET", f"/pc/api/places/{pid}", headers=self.amrita)
        self.assertEqual((code, res["place"]["notes"]), (200, "Great beer"))
        code, res, _ = self.req("DELETE", f"/pc/api/places/{pid}", headers=self.amrita)
        self.assertEqual(code, 200)

    def test_resolve_url_over_http(self):
        self.web.add_redirect("https://maps.app.goo.gl/T", MAPS_PLACE)
        code, res, _ = self.req("POST", "/pc/api/places/resolve-url", {"url": "https://maps.app.goo.gl/T"}, self.amrita)
        self.assertEqual(code, 200, res)
        self.assertEqual(res["suggestion"]["name"], "Toit")
        code, res, _ = self.req("POST", "/pc/api/places/resolve-url", {"url": "http://127.0.0.1:1990/pc/api/info"}, self.ayush)
        self.assertEqual(code, 400)

    def test_unauthenticated_requests_are_rejected(self):
        for method, path, body in (
            ("GET", "/pc/api/places", None),
            ("POST", "/pc/api/places", {"name": "x"}),
            ("PATCH", "/pc/api/places/1", {"name": "x"}),
            ("DELETE", "/pc/api/places/1", None),
            ("POST", "/pc/api/places/resolve-url", {"url": "https://maps.app.goo.gl/x"}),
        ):
            for hdrs in ({}, {"X-Forwarded-For": "203.0.113.9", "Authorization": "Bearer pcc_u_bogus-token-value"}):
                code, _, _ = self.req(method, path, body, hdrs)
                self.assertIn(code, (401, 403), (method, path, hdrs))
        self.assertEqual(self.places_store.list_all(), [])

    def test_thumbnail_route(self):
        img = "https://scontent.cdninstagram.com/v/a.jpg"
        self.web.add_bytes(img, JPEG, "image/jpeg")
        code, res, _ = self.req("POST", "/pc/api/places", {"name": "A", "thumbnail_url": img}, self.amrita)
        thumb = res["place"]["thumbnail"]
        code, body, hdrs = self.req("GET", thumb, headers=self.amrita)
        self.assertEqual((code, body), (200, JPEG))
        self.assertEqual(hdrs.get("Content-Type"), "image/jpeg")
        self.assertEqual(hdrs.get("X-Content-Type-Options"), "nosniff")
        code, _, _ = self.req("GET", thumb)
        self.assertIn(code, (401, 403))

    def test_spa_shell_routes(self):
        for path in ("/places", "/places/", "/pc/places", "/pc/places/", "/places/12", "/pc/places/12", "/pc/watch/places"):
            code, body, hdrs = self.req("GET", path)
            self.assertEqual(code, 200, path)
            self.assertIn("text/html", hdrs.get("Content-Type", ""))
            self.assertIn(b"id=root", body)
        code, _, _ = self.req("GET", "/places/../etc/passwd")
        self.assertNotEqual(code, 200)


# ---------------------------------------------------------------- photos, pinned, order again

try:
    from PIL import Image as PILImage
except ImportError:  # pragma: no cover
    PILImage = None

import io  # noqa: E402
import sqlite3  # noqa: E402


def make_image(fmt="JPEG", size=(400, 200), color=(200, 80, 40), *, orientation=None, taken=None, gps=False, mode="RGB"):
    img = PILImage.new(mode, size, color if mode == "RGB" else color + (128,))
    exif = PILImage.Exif()
    if orientation:
        exif[0x0112] = orientation
    if taken:
        exif.get_ifd(0x8769)[36867] = taken
    if gps:
        exif.get_ifd(0x8825)[2] = (12.0, 58.0, 0.0)  # GPSLatitude
    buf = io.BytesIO()
    kw = {"exif": exif.tobytes()} if (orientation or taken or gps) else {}
    img.save(buf, format=fmt, **kw)
    return buf.getvalue()


def multipart(files, fields=None, boundary="----tablefortwo7MA4YWxkTrZu0gW"):
    out = io.BytesIO()
    for k, v in (fields or {}).items():
        out.write(f"--{boundary}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n".encode())
    for name, data, ctype in files:
        out.write(
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{name}\"\r\n"
            f"Content-Type: {ctype}\r\n\r\n".encode()
        )
        out.write(data)
        out.write(b"\r\n")
    out.write(f"--{boundary}--\r\n".encode())
    return out.getvalue(), f"multipart/form-data; boundary={boundary}"


def parts_for(*images, **fields):
    body, ctype = multipart([(f"p{i}.jpg", d, "image/jpeg") for i, d in enumerate(images)], fields)
    return places.parse_multipart(ctype, body)


@unittest.skipIf(PILImage is None, "Pillow is not installed")
class PhotoPipelineTests(unittest.TestCase):
    def test_exif_is_read_then_stripped_and_orientation_applied(self):
        raw = make_image(size=(400, 200), orientation=6, taken="2025:12:28 20:15:00", gps=True)
        self.assertIn(b"Exif", raw)
        out = places.process_photo(raw)
        self.assertEqual((out["width"], out["height"]), (200, 400))  # rotated 90° by Orientation=6
        self.assertEqual(out["taken_at"], int(__import__("time").mktime((2025, 12, 28, 20, 15, 0, 0, 0, -1))))
        for blob in (out["full"], out["thumb"]):
            self.assertEqual(blob[:4], b"RIFF")
            self.assertEqual(blob[8:12], b"WEBP")
            self.assertNotIn(b"Exif", blob)
            with PILImage.open(io.BytesIO(blob)) as im:
                self.assertEqual(im.format, "WEBP")
                self.assertEqual(len(im.getexif()), 0)
                self.assertNotIn("exif", im.info)

    def test_offset_time_original_is_honoured(self):
        img = PILImage.new("RGB", (10, 10))
        exif = PILImage.Exif()
        exif.get_ifd(0x8769)[36867] = "2025:01:01 05:30:00"
        exif.get_ifd(0x8769)[36881] = "+05:30"
        buf = io.BytesIO()
        img.save(buf, format="JPEG", exif=exif.tobytes())
        self.assertEqual(places.process_photo(buf.getvalue())["taken_at"], 1735689600)  # 2025-01-01T00:00Z

    def test_downscales_full_and_thumb(self):
        out = places.process_photo(make_image(fmt="PNG", size=(3000, 1500)))
        self.assertEqual((out["width"], out["height"]), (1920, 960))
        with PILImage.open(io.BytesIO(out["thumb"])) as im:
            self.assertEqual(im.size, (600, 300))
        self.assertIsNone(out["taken_at"])
        small = places.process_photo(make_image(fmt="WEBP", size=(300, 200)))
        self.assertEqual((small["width"], small["height"]), (300, 200))  # never upscaled

    def test_png_alpha_survives(self):
        out = places.process_photo(make_image(fmt="PNG", size=(50, 50), mode="RGBA"))
        with PILImage.open(io.BytesIO(out["full"])) as im:
            self.assertEqual(im.mode, "RGBA")

    def test_rejects_non_images_corrupt_and_oversize(self):
        for data, status in (
            (b"", 400),
            (b"<?php echo 1; ?>", 415),
            (b"GIF89a" + b"\x00" * 40, 415),
            (b"\xff\xd8\xff\xe0" + b"\x00" * 64, 400),  # JPEG magic, garbage body
            (b"\x89PNG\r\n\x1a\n" + b"\x00" * 30, 400),
            (b"\xff\xd8\xff" + b"\x00" * (places.MAX_PHOTO_BYTES), 413),
        ):
            with self.assertRaises(places.PlacesError) as cm:
                places.process_photo(data)
            self.assertEqual(cm.exception.status, status, data[:12])

    def test_heic_without_decoder_is_a_clear_415(self):
        heic = b"\x00\x00\x00\x18ftypheic\x00\x00\x00\x00mif1heic" + b"\x00" * 64
        self.assertEqual(places.sniff_image(heic), "heic")
        with mock.patch.object(places, "_heif_ready", return_value=False):
            with self.assertRaises(places.PlacesError) as cm:
                places.process_photo(heic)
        self.assertEqual(cm.exception.status, 415)
        self.assertIn("HEIC", cm.exception.message)


class MultipartTests(unittest.TestCase):
    def test_parses_files_and_fields(self):
        body, ctype = multipart([("a.jpg", b"\xff\xd8\xffAAA\r\n--not-the-boundary", "image/jpeg"), ("b.png", b"BBB", "image/png")],
                                {"caption": "Tasting menu ✨", "item_id": "7"})
        parts = places.parse_multipart(ctype, body)
        self.assertEqual([(p.name, p.filename) for p in parts],
                         [("caption", None), ("item_id", None), ("file", "a.jpg"), ("file", "b.png")])
        self.assertEqual(parts[0].text(), "Tasting menu ✨")
        self.assertEqual(parts[2].data, b"\xff\xd8\xffAAA\r\n--not-the-boundary")
        self.assertEqual(parts[3].content_type, "image/png")
        quoted = places.parse_multipart(ctype.replace("boundary=", 'boundary="') + '"', body)
        self.assertEqual(len(quoted), 4)

    def test_rejects_bad_bodies(self):
        body, ctype = multipart([("a.jpg", b"x", "image/jpeg")])
        for c, b in (("application/json", body), ("multipart/form-data", body), (ctype, b"junk"),
                     (ctype, body[: len(body) // 2])):
            with self.assertRaises(places.PlacesError):
                places.parse_multipart(c, b)


@unittest.skipIf(PILImage is None, "Pillow is not installed")
class PhotoServiceTests(_Base):
    def setUp(self):
        super().setUp()
        self.photos_dir = self.store.photos_dir
        _, res = self.call("POST", "/api/places", {"name": "Toit", "status": "visited",
                                                     "items": [{"name": "Tintin Toit", "verdict": "loved"}, "Fries"]})
        self.place = res["place"]
        self.pid = self.place["id"]
        self.dish = self.place["items"][0]["id"]

    def upload(self, *images, **fields):
        return self.svc.upload_photos(self.pid, parts_for(*images, **fields))

    def test_photos_dir_defaults_next_to_db_and_env_override(self):
        self.assertEqual(self.photos_dir, os.path.join(os.path.dirname(self.db_path), "places_photos"))
        with mock.patch.dict(os.environ, {"PCAPI_PLACES_PHOTOS_DIR": "/tmp/pp-test"}):
            self.assertEqual(places.default_photos_dir(self.db_path), "/tmp/pp-test")
        self.assertEqual(places.default_photos_dir(places.DEFAULT_DB_PATH),
                         os.path.join(os.path.expanduser("~"), ".local", "state", "pc-control", "places_photos"))

    def test_upload_first_is_cover_files_private_and_attribution(self):
        code, res = self.upload(make_image(), make_image(color=(1, 2, 3)), caption="Our table")
        self.assertEqual(code, 201, res)
        photos = res["photos"]
        self.assertEqual([p["is_cover"] for p in photos], [True, False])
        self.assertEqual({p["uploaded_by"] for p in photos}, {"ayush"})
        self.assertEqual(photos[0]["uploaded_by_name"], "Ayush")
        self.assertEqual(photos[0]["caption"], "Our table")
        self.assertEqual(photos[0]["url"], f"/pc/api/places/{self.pid}/photos/{photos[0]['id']}")
        self.assertEqual(photos[0]["thumb_url"], photos[0]["url"] + "?thumb=1")
        self.assertEqual((photos[0]["width"], photos[0]["height"]), (400, 200))
        place = res["place"]
        self.assertEqual(place["photo_count"], 2)
        self.assertEqual(place["cover_photo_id"], photos[0]["id"])
        self.assertEqual(place["cover_source"], "photo")
        self.assertEqual(stat.S_IMODE(os.stat(self.photos_dir).st_mode), 0o700)
        names = sorted(os.listdir(self.photos_dir))
        self.assertEqual(len(names), 4)
        for n in names:
            self.assertEqual(stat.S_IMODE(os.stat(os.path.join(self.photos_dir, n)).st_mode), 0o600)
        # A later upload by Amrita doesn't steal the cover.
        self.as_("amrita")
        code, res = self.upload(make_image())
        self.assertEqual(code, 201)
        self.assertFalse(res["photos"][0]["is_cover"])
        self.assertEqual(res["photos"][0]["uploaded_by"], "amrita")
        self.assertEqual(res["photos"][0]["position"], 2)

    def test_photo_list_matches_detail_without_loading_comments_or_other_dishes(self):
        self.upload(make_image(), item_id=str(self.dish))
        self.upload(make_image())
        expected = self.svc.get_place(self.pid)[1]["place"]["photos"]
        statements = []
        self.store._conn.set_trace_callback(statements.append)
        self.addCleanup(self.store._conn.set_trace_callback, None)
        self.assertEqual(self.svc.list_photos(self.pid)[1]["photos"], expected)
        self.assertEqual(len(statements), 2)
        self.assertNotIn("place_comments", " ".join(statements))

    def test_user_photo_beats_scraped_thumbnail(self):
        img = "https://scontent.cdninstagram.com/v/c.jpg"
        self.web.add_bytes(img, JPEG, "image/jpeg")
        _, res = self.call("PATCH", f"/api/places/{self.pid}", {"thumbnail_url": img})
        self.assertTrue(res["place"]["cover_url"].startswith(f"/pc/api/places/{self.pid}/thumbnail"))
        self.assertEqual(res["place"]["cover_source"], "thumbnail")
        _, res = self.upload(make_image())
        self.assertEqual(res["place"]["cover_url"], res["photos"][0]["url"])
        self.assertEqual(res["place"]["cover_thumb_url"], res["photos"][0]["thumb_url"])
        self.assertTrue(res["place"]["thumbnail"])  # scraped copy is still kept

    def test_upload_validation_is_all_or_nothing(self):
        with self.assertRaises(places.PlacesError) as cm:
            self.upload(make_image(), b"not an image")
        self.assertEqual(cm.exception.status, 415)
        self.assertIn("p1.jpg", cm.exception.message)
        self.assertFalse(os.path.exists(self.photos_dir) and os.listdir(self.photos_dir))
        with self.assertRaises(places.PlacesError) as cm:
            self.upload(*[make_image(size=(8, 8))] * 11)
        self.assertEqual(cm.exception.status, 400)
        with self.assertRaises(places.PlacesError) as cm:
            self.svc.upload_photos(self.pid, places.parse_multipart(*reversed(multipart([], {"caption": "x"}))))
        self.assertEqual(cm.exception.status, 400)
        with self.assertRaises(places.PlacesError) as cm:
            self.svc.upload_photos(999, parts_for(make_image()))
        self.assertEqual(cm.exception.status, 404)
        with self.assertRaises(places.PlacesError) as cm:
            self.upload(make_image(), item_id="99999")
        self.assertEqual(cm.exception.status, 400)
        self.assertEqual(self.store.get(self.pid)["photos"], [])

    def test_upload_with_dish_tag_and_patch_fields(self):
        code, res = self.upload(make_image(), item_id=str(self.dish))
        self.assertEqual(res["photos"][0]["item_id"], self.dish)
        self.assertEqual(res["photos"][0]["item_name"], "Tintin Toit")
        phid = res["photos"][0]["id"]
        fries = self.place["items"][1]["id"]
        code, res = self.call("PATCH", f"/api/places/{self.pid}/photos/{phid}",
                              {"caption": "  so good  ", "item_id": fries, "position": 5})
        self.assertEqual(code, 200, res)
        self.assertEqual((res["photo"]["caption"], res["photo"]["item_id"], res["photo"]["position"]), ("so good", fries, 5))
        code, res = self.call("PATCH", f"/api/places/{self.pid}/photos/{phid}", {"item_id": None, "caption": ""})
        self.assertEqual((res["photo"]["item_id"], res["photo"]["caption"]), (None, None))
        # A dish from another place can't be tagged.
        _, other = self.call("POST", "/api/places", {"name": "Glen's", "items": ["Carrot cake"]})
        code, res = self.call("PATCH", f"/api/places/{self.pid}/photos/{phid}", {"item_id": other["place"]["items"][0]["id"]})
        self.assertEqual(code, 400)
        for bad in ({"position": -1}, {"position": True}, {"is_cover": "maybe"}, {"caption": "x" * 301}):
            code, _ = self.call("PATCH", f"/api/places/{self.pid}/photos/{phid}", bad)
            self.assertEqual(code, 400, bad)
        code, _ = self.call("PATCH", f"/api/places/{self.pid}/photos/999", {"caption": "x"})
        self.assertEqual(code, 404)
        code, _ = self.call("PATCH", f"/api/places/{other['place']['id']}/photos/{phid}", {"caption": "x"})
        self.assertEqual(code, 404)

    def test_deleting_a_tagged_dish_untags_the_photo(self):
        _, res = self.upload(make_image(), item_id=str(self.dish))
        phid = res["photos"][0]["id"]
        code, _ = self.call("DELETE", f"/api/places/{self.pid}/items/{self.dish}")
        self.assertEqual(code, 200)
        self.assertIsNone(self.store.get_photo(self.pid, phid)["item_id"])

    def test_set_cover_clears_siblings_and_unstar_promotes(self):
        _, res = self.upload(make_image(), make_image(), make_image())
        a, b, c = (p["id"] for p in res["photos"])
        code, res = self.call("PATCH", f"/api/places/{self.pid}/photos/{c}", {"is_cover": True})
        self.assertEqual(code, 200)
        self.assertEqual({p["id"]: p["is_cover"] for p in res["place"]["photos"]}, {a: False, b: False, c: True})
        self.assertEqual(res["place"]["cover_photo_id"], c)
        _, res = self.call("PATCH", f"/api/places/{self.pid}/photos/{c}", {"is_cover": False})
        self.assertEqual(res["place"]["cover_photo_id"], a)
        self.assertEqual(sum(p["is_cover"] for p in res["place"]["photos"]), 1)

    def test_delete_cover_promotes_next_and_removes_files(self):
        _, res = self.upload(make_image(), make_image())
        a, b = (p["id"] for p in res["photos"])
        self.assertEqual(len(os.listdir(self.photos_dir)), 4)
        self.as_("amrita")
        code, res = self.call("DELETE", f"/api/places/{self.pid}/photos/{a}")
        self.assertEqual(code, 200, res)
        self.assertEqual(res["place"]["cover_photo_id"], b)
        self.assertTrue(res["place"]["photos"][0]["is_cover"])
        self.assertEqual(len(os.listdir(self.photos_dir)), 2)
        code, res = self.call("DELETE", f"/api/places/{self.pid}/photos/{b}")
        self.assertEqual((res["place"]["photo_count"], res["place"]["cover_photo_id"], res["place"]["cover_url"]), (0, None, None))
        self.assertEqual(os.listdir(self.photos_dir), [])
        code, _ = self.call("DELETE", f"/api/places/{self.pid}/photos/{b}")
        self.assertEqual(code, 404)

    def test_deleting_place_removes_photo_rows_and_files(self):
        self.upload(make_image(), make_image())
        code, _ = self.call("DELETE", f"/api/places/{self.pid}")
        self.assertEqual(code, 200)
        self.assertEqual(os.listdir(self.photos_dir), [])
        with self.store.tx() as c:
            self.assertEqual(c.execute("SELECT COUNT(*) FROM place_photos").fetchone()[0], 0)

    def test_photo_file_and_confinement(self):
        _, res = self.upload(make_image(size=(2400, 1200)))
        phid = res["photos"][0]["id"]
        code, (data, ctype, etag) = self.svc.photo_file(self.pid, phid)
        self.assertEqual((code, ctype), (200, "image/webp"))
        code, (tdata, _, tetag) = self.svc.photo_file(self.pid, phid, thumb=True)
        self.assertLess(len(tdata), len(data))
        self.assertNotEqual(etag, tetag)
        self.assertEqual(self.svc.photo_file(self.pid + 1, phid)[0], 404)
        with self.store.tx() as c:
            c.execute("UPDATE place_photos SET filename='../places.db' WHERE id=?", (phid,))
        self.assertEqual(self.svc.photo_file(self.pid, phid)[0], 404)
        self.assertFalse(places._safe_photo_name("../x.webp"))
        self.assertTrue(places._safe_photo_name("12-0123456789abcdef-t.webp"))

    def test_routes(self):
        self.assertEqual(places.match_photo_path("/api/places/3/photos/9"), (3, 9))
        self.assertIsNone(places.match_photo_path("/api/places/3/photos"))
        self.assertEqual(places.match_photos_upload_path("/api/places/3/photos"), 3)
        code, _ = self.call("POST", f"/api/places/{self.pid}/photos", {"file": "x"})
        self.assertEqual(code, 415)
        code, res = self.call("GET", f"/api/places/{self.pid}/photos")
        self.assertEqual((code, res["photos"]), (200, []))
        code, _ = self.call("PUT", f"/api/places/{self.pid}/photos/1", {})
        self.assertEqual(code, 405)


class PinnedAndMigrationTests(_Base):
    def test_pinned_flag_and_sort(self):
        ids = [self.call("POST", "/api/places", {"name": n})[1]["place"]["id"] for n in ("A", "B", "C")]
        self.now[0] += 1
        _, res = self.call("GET", "/api/places")
        self.assertEqual([p["name"] for p in res["places"]], ["C", "B", "A"])
        self.assertFalse(res["places"][0]["pinned"])
        self.as_("amrita")
        code, res = self.call("PATCH", f"/api/places/{ids[0]}", {"pinned": True})
        self.assertEqual((code, res["place"]["pinned"]), (200, True))
        for sort in ("recent", "name", "rating", "visited"):
            _, res = self.call("GET", "/api/places", qs={"sort": [sort]})
            self.assertEqual(res["places"][0]["name"], "A", sort)
        self.assertEqual(res["meta"]["counts"]["pinned"], 1)
        _, res = self.call("PATCH", f"/api/places/{ids[0]}", {"pinned": False})
        self.assertFalse(res["place"]["pinned"])
        code, _ = self.call("PATCH", f"/api/places/{ids[0]}", {"pinned": "sometimes"})
        self.assertEqual(code, 400)

    def test_best_dish_is_first_loved_item(self):
        _, res = self.call("POST", "/api/places", {"name": "X", "items": [
            {"name": "Okay noodles", "verdict": "good"}, {"name": "Pork belly", "verdict": "loved"},
            {"name": "Bao", "verdict": "loved"}]})
        self.assertEqual(res["place"]["best_dish"], "Pork belly")
        _, res = self.call("POST", "/api/places", {"name": "Y"})
        self.assertIsNone(res["place"]["best_dish"])
        self.assertEqual((res["place"]["photos"], res["place"]["photo_count"]), ([], 0))

    def test_old_database_is_migrated_idempotently(self):
        path = os.path.join(self.tmp.name, "old", "places.db")
        os.makedirs(os.path.dirname(path))
        conn = sqlite3.connect(path)
        conn.executescript(places.SCHEMA.split("CREATE TABLE IF NOT EXISTS place_photos")[0])
        conn.execute("INSERT INTO places (name, added_by, created_at, updated_at) VALUES ('Legacy', 'amrita', 1, 1)")
        conn.commit()
        self.assertNotIn("pinned", [r[1] for r in conn.execute("PRAGMA table_info(places)")])
        conn.close()
        for _ in range(2):
            st = places.PlacesStore(path)
            cols = [r["name"] for r in st._conn.execute("PRAGMA table_info(places)")]
            tables = {r[0] for r in st._conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            rows = st.list_all()
            st.close()
            self.assertIn("pinned", cols)
            self.assertIn("place_photos", tables)
            self.assertEqual(rows[0]["pinned"], 0)
            self.assertEqual(rows[0]["photos"], [])


@unittest.skipIf(PILImage is None, "Pillow is not installed")
class OrderAgainTests(_Base):
    def test_loved_items_with_best_photo_for_both_people(self):
        _, a = self.call("POST", "/api/places", {"name": "Toit", "area": "Indiranagar", "status": "visited",
                                                  "visited_at": "2025-12-28", "maps_url": "https://maps.app.goo.gl/T",
                                                  "items": [{"name": "Tintin Toit", "verdict": "loved"},
                                                            {"name": "Fries", "verdict": "meh"},
                                                            {"name": "Pizza", "verdict": "loved"}]})
        a = a["place"]
        self.as_("amrita")
        _, b = self.call("POST", "/api/places", {"name": "Glen's", "status": "visited", "visited_at": "2026-01-03",
                                                  "items": [{"name": "Carrot cake", "verdict": "loved"}]})
        b = b["place"]
        _, c = self.call("POST", "/api/places", {"name": "Empty", "items": [{"name": "Water", "verdict": "good"}]})
        tintin, pizza = a["items"][0]["id"], a["items"][2]["id"]
        # Cover photo on Toit, a dish photo tagged to the pizza.
        self.svc.upload_photos(a["id"], parts_for(make_image()))
        _, up = self.svc.upload_photos(a["id"], parts_for(make_image(), item_id=str(pizza)))
        pizza_photo = up["photos"][0]["id"]
        for who in ("ayush", "amrita"):
            self.as_(who)
            code, res = self.call("GET", "/api/places/order-again")
            self.assertEqual(code, 200, res)
            self.assertEqual(res["count"], 3)
            self.assertEqual([i["name"] for i in res["items"]], ["Carrot cake", "Tintin Toit", "Pizza"])
            cake, tt, pz = res["items"]
            self.assertEqual((cake["place_name"], cake["loved_by"], cake["loved_by_name"]), ("Glen's", "amrita", "Amrita"))
            self.assertIsNone(cake["photo_url"])
            self.assertIsNone(cake["photo_source"])
            self.assertEqual((tt["place_id"], tt["area"], tt["visited_at"], tt["maps_url"]),
                             (a["id"], "Indiranagar", "2025-12-28", "https://maps.app.goo.gl/T"))
            self.assertEqual(tt["photo_source"], "cover")
            self.assertEqual(tt["item"]["id"], tintin)
            self.assertEqual(pz["photo_source"], "dish")
            self.assertEqual(pz["photo_url"], f"/pc/api/places/{a['id']}/photos/{pizza_photo}")
            self.assertEqual(pz["photo_thumb_url"], pz["photo_url"] + "?thumb=1")
        code, _ = self.call("POST", "/api/places/order-again", {})
        self.assertEqual(code, 405)

    def test_thumbnail_fallback(self):
        img = "https://scontent.cdninstagram.com/v/d.jpg"
        self.web.add_bytes(img, JPEG, "image/jpeg")
        self.call("POST", "/api/places", {"name": "Reel spot", "thumbnail_url": img,
                                          "items": [{"name": "Bun maska", "verdict": "loved"}]})
        _, res = self.call("GET", "/api/places/order-again")
        self.assertEqual(res["items"][0]["photo_source"], "thumbnail")
        self.assertIn("/thumbnail?v=", res["items"][0]["photo_url"])


@unittest.skipIf(PILImage is None, "Pillow is not installed")
class HttpPhotoTests(HttpPlacesTests):
    """Runs the photo + order-again surface over real HTTP for both people (inherits the server fixture)."""

    def upload(self, pid, files, headers, fields=None):
        body, ctype = multipart(files, fields)
        hdrs = dict(headers)
        hdrs["Content-Type"] = ctype
        r = urllib.request.Request(self.base + f"/pc/api/places/{pid}/photos", data=body, headers=hdrs, method="POST")
        try:
            with urllib.request.urlopen(r, timeout=15) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            raw = e.read()
            e.close()
            return e.code, (json.loads(raw) if raw else None)

    def test_photo_lifecycle_over_http(self):
        code, res, _ = self.req("POST", "/pc/api/places", {"name": "Toit", "status": "visited",
                                                           "items": [{"name": "Tintin Toit", "verdict": "loved"}]}, self.ayush)
        pid = res["place"]["id"]
        dish = res["place"]["items"][0]["id"]
        jpeg = make_image(size=(800, 600), orientation=3, taken="2025:12:28 21:00:00", gps=True)
        code, res = self.upload(pid, [("a.jpg", jpeg, "image/jpeg"), ("b.png", make_image(fmt="PNG"), "image/png")],
                                self.amrita, {"caption": "date night", "item_id": str(dish)})
        self.assertEqual(code, 201, res)
        self.assertEqual([p["uploaded_by"] for p in res["photos"]], ["amrita", "amrita"])
        self.assertTrue(res["photos"][0]["is_cover"])
        self.assertEqual(res["photos"][0]["item_id"], dish)
        ph = res["photos"][0]
        code, res = self.upload(pid, [("c.webp", make_image(fmt="WEBP"), "image/webp")], self.ayush)
        self.assertEqual((code, res["photos"][0]["uploaded_by"]), (201, "ayush"))

        for hdrs in (self.ayush, self.amrita):
            code, body, h = self.req("GET", ph["url"], headers=hdrs)
            self.assertEqual(code, 200)
            self.assertEqual(h.get("Content-Type"), "image/webp")
            self.assertEqual(h.get("Cache-Control"), "private, max-age=86400")
            self.assertEqual(h.get("X-Content-Type-Options"), "nosniff")
            self.assertNotIn(b"Exif", body)
            etag = h.get("ETag")
            self.assertTrue(etag)
            code, _, h2 = self.req("GET", ph["url"], headers={**hdrs, "If-None-Match": etag})
            self.assertEqual(code, 304)
            code, tbody, _ = self.req("GET", ph["thumb_url"], headers=hdrs)
            self.assertEqual(code, 200)
            self.assertLess(len(tbody), len(body) + 1)
        code, _, _ = self.req("GET", ph["url"])
        self.assertIn(code, (401, 403))

        code, res, _ = self.req("PATCH", ph["url"], {"caption": "anniversary"}, self.ayush)
        self.assertEqual((code, res["photo"]["caption"]), (200, "anniversary"))
        second = res["place"]["photos"][1]["id"]
        code, res, _ = self.req("PATCH", f"/pc/api/places/{pid}/photos/{second}", {"is_cover": True}, self.amrita)
        self.assertEqual(res["place"]["cover_photo_id"], second)

        for hdrs in (self.ayush, self.amrita):
            code, res, _ = self.req("GET", "/pc/api/places/order-again", headers=hdrs)
            self.assertEqual(code, 200, res)
            self.assertEqual([(i["name"], i["photo_source"], i["photo_id"]) for i in res["items"]],
                             [("Tintin Toit", "dish", second)])  # both are tagged; the cover wins

        code, res, _ = self.req("DELETE", f"/pc/api/places/{pid}/photos/{second}", headers=self.amrita)
        self.assertEqual(code, 200)
        self.assertEqual(res["place"]["cover_photo_id"], ph["id"])
        code, res, _ = self.req("GET", f"/pc/api/places/{pid}", headers=self.amrita)
        self.assertEqual(res["place"]["photo_count"], 2)
        code, res, _ = self.req("PATCH", f"/pc/api/places/{pid}", {"pinned": True}, self.amrita)
        self.assertTrue(res["place"]["pinned"])

    def test_upload_errors_over_http(self):
        code, res, _ = self.req("POST", "/pc/api/places", {"name": "A"}, self.ayush)
        pid = res["place"]["id"]
        code, res = self.upload(pid, [("x.txt", b"hello", "text/plain")], self.amrita)
        self.assertEqual(code, 415, res)
        code, res, _ = self.req("POST", f"/pc/api/places/{pid}/photos", {"file": "x"}, self.amrita)
        self.assertEqual(code, 415)
        code, res = self.upload(pid + 50, [("a.jpg", make_image(), "image/jpeg")], self.amrita)
        self.assertEqual(code, 404)
        code, res = self.upload(pid, [("a.jpg", make_image(), "image/jpeg")], {})
        self.assertIn(code, (401, 403))
        # Declared body beyond the cap is refused before it is read.
        with mock.patch.object(places, "MAX_UPLOAD_BODY", 1000):
            code, res = self.upload(pid, [("a.jpg", make_image(size=(300, 300)), "image/jpeg")], self.amrita)
        self.assertEqual(code, 413)
        self.assertEqual(self.places_store.get(pid)["photos"], [])

    # Inherited HTTP tests already ran in HttpPlacesTests.
    test_shared_logbook_for_both_users = None
    test_resolve_url_over_http = None
    test_unauthenticated_requests_are_rejected = None
    test_thumbnail_route = None
    test_spa_shell_routes = None


if __name__ == "__main__":
    unittest.main()
