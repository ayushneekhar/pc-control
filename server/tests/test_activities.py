"""Shared Activities scrapbook: store, per-person rules, photos, resolver, the one-time move out of Places, the
all-boards summary, and the HTTP surface for both `ayush` (admin) and `amrita` (member)."""

from __future__ import annotations

import os
import stat
import sys
import tempfile
import unittest
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import activities  # noqa: E402
import auth_users  # noqa: E402
import movies  # noqa: E402
import pcapi  # noqa: E402
import places  # noqa: E402
import test_places as tp  # noqa: E402


class _Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "share", "activities.db")
        self.now = [1_760_000_000.0]
        self.web = tp.FakeWeb()
        self.principal = [tp.AYUSH]
        self.svc = self.open()
        self.store = self.svc.store

    def open(self):
        store = activities.ActivitiesStore(self.db_path, clock=lambda: self.now[0])
        self.addCleanup(store.close)
        return activities.ActivitiesService(
            store=store, fetcher=places.SafeFetcher(resolver=tp.fake_resolver(), requester=self.web),
            clock=lambda: self.now[0], principal_fn=lambda: self.principal[0])

    def as_(self, who):
        self.principal[0] = tp.AYUSH if who == "ayush" else tp.AMRITA

    def call(self, method, path="", body=None, **qs):
        return self.svc.route(method, "/api/activities" + path, body, {k: [str(v)] for k, v in qs.items()})

    def add(self, title="Pottery", **kw):
        code, res = self.call("POST", "", {"title": title, **kw})
        self.assertEqual(code, 201, res)
        return res["activity"]

    def patch(self, aid, **body):
        code, res = self.call("PATCH", f"/{aid}", body)
        self.assertEqual(code, 200, res)
        return res["activity"]


class StoreTests(_Base):
    def test_private_file_and_paths(self):
        self.assertEqual(stat.S_IMODE(os.stat(self.db_path).st_mode), 0o600)
        with mock.patch.dict(os.environ, {"PCAPI_ACTIVITIES_DB": ""}):
            self.assertEqual(activities.default_db_path(),
                             os.path.expanduser("~/.local/share/pc-control/activities.db"))
        self.assertEqual(self.store.photos_dir, os.path.join(os.path.dirname(self.db_path), "activities_photos"))

    def test_create_defaults(self):
        self.as_("amrita")
        a = self.add("  Board   game night ")
        self.assertEqual(a["title"], "Board game night")
        self.assertEqual((a["status"], a["kind"], a["effort"], a["setting"]), ("idea", "out", "easy", "either"))
        for key in ("duration", "budget", "venue", "area", "done_at", "do_again", "rating_ayush", "cover_url", "board_x"):
            self.assertIsNone(a[key], key)
        self.assertEqual((a["added_by"], a["added_by_name"]), ("amrita", "Amrita"))

    def test_full_entry_round_trips(self):
        want = {"kind": "class", "effort": "planning", "duration": "half_day", "setting": "indoor", "budget": "mid",
                "venue": "Clay Station", "area": "HSR Layout", "maps_url": "https://maps.app.goo.gl/abc",
                "link_url": "https://example.com/book", "notes": "two\nlines", "pinned": True}
        a = self.add("Pottery", **want)
        got = self.call("GET", f"/{a['id']}")[1]["activity"]
        self.assertEqual({k: got[k] for k in want}, want)
        cleared = self.patch(a["id"], duration=None, budget=None, venue="", notes=None)
        self.assertEqual([cleared[k] for k in ("duration", "budget", "venue", "notes")], [None] * 4)

    def test_validation(self):
        for body in ({}, {"title": " "}, {"title": "x", "kind": "space"}, {"title": "x", "effort": "none"},
                     {"title": "x", "duration": "9h"}, {"title": "x", "budget": "lots"}, {"title": "x", "status": "maybe"},
                     {"title": "x", "do_again": "perhaps"}, {"title": "x", "maps_url": "javascript:1"},
                     {"title": "x", "done_at": "soon"}, {"title": "x", "board_x": 4}, {"title": "x" * 161}):
            self.assertEqual(self.call("POST", "", body)[0], 400, body)
        self.assertEqual(self.store.list_all(), [])

    def test_done_stamps_today_and_going_back_clears_it(self):
        a = self.add()
        self.assertIsNone(self.patch(a["id"], do_again=True)["do_again"])  # only something done can be repeated
        done = self.patch(a["id"], status="done")
        self.assertEqual(done["done_at"], places._today(lambda: self.now[0]))
        self.assertEqual(self.patch(a["id"], done_at="2026-01-02")["done_at"], "2026-01-02")
        self.assertIs(self.patch(a["id"], do_again=False)["do_again"], False)
        self.assertEqual(self.patch(a["id"], status="done", title="Pots")["done_at"], "2026-01-02")
        self.assertIsNone(self.patch(a["id"], do_again=None)["do_again"])
        self.patch(a["id"], do_again=True, rating=5)
        back = self.patch(a["id"], status="idea")
        self.assertEqual((back["done_at"], back["do_again"], back["rating_ayush"]), (None, None, 5))

    def test_people_only_change_their_own_rating_and_name(self):
        a = self.add()
        self.as_("amrita")
        self.assertEqual(self.patch(a["id"], rating=4)["rating_amrita"], 4)
        self.assertEqual(self.call("PATCH", f"/{a['id']}", {"rating_ayush": 1})[0], 403)
        self.assertEqual(self.call("PATCH", f"/{a['id']}", {"added_by": "amrita"})[0], 403)
        self.as_("ayush")
        self.assertEqual(self.patch(a["id"], rating_ayush=5)["rating_avg"], 4.5)

    def test_moving_a_card_is_not_an_edit(self):
        a = self.add()
        self.now[0] += 60
        moved = self.patch(a["id"], board_x=12.5, board_y=-40)
        self.assertEqual((moved["board_x"], moved["board_y"], moved["updated_at"]), (12.5, -40.0, a["updated_at"]))
        self.assertGreater(self.patch(a["id"], pinned=True)["updated_at"], a["updated_at"])

    def test_comments(self):
        aid = self.add()["id"]
        self.assertEqual(self.call("POST", f"/{aid}/comments", {"body": "let's go"})[0], 201)
        self.as_("amrita")
        code, res = self.call("POST", f"/{aid}/comments", {"body": "yes!"})
        self.assertEqual([c["body"] for c in res["activity"]["comments"]], ["let's go", "yes!"])
        self.assertEqual(self.call("DELETE", f"/{aid}/comments/1")[0], 403)
        self.assertEqual(self.call("DELETE", f"/{aid}/comments/2")[0], 200)
        self.assertEqual(self.call("POST", "/99/comments", {"body": "?"})[0], 404)

    def test_list_filters_sorts_and_counts(self):
        a = self.add("Cubbon walk", setting="outdoor", duration="short")
        self.now[0] += 1
        b = self.add("Puzzle", kind="home", notes="the big one")
        self.now[0] += 1
        c = self.add("Museum", status="done", done_at="2026-02-02", rating=4)
        titles = lambda **q: [x["title"] for x in self.call("GET", "", None, **q)[1]["activities"]]  # noqa: E731
        self.assertEqual(titles(), ["Museum", "Puzzle", "Cubbon walk"])
        self.assertEqual(titles(sort="title"), ["Cubbon walk", "Museum", "Puzzle"])
        self.assertEqual(titles(sort="done")[0], "Museum")
        self.assertEqual(titles(kind="home"), ["Puzzle"])
        self.assertEqual(titles(q="BIG ONE"), ["Puzzle"])
        self.assertEqual(titles(duration="short", status="idea"), ["Cubbon walk"])
        self.patch(a["id"], pinned=True)
        self.assertEqual(titles()[0], "Cubbon walk")
        meta = self.call("GET", "", None, status="done")[1]["meta"]
        self.assertEqual({k: meta["counts"][k] for k in ("all", "idea", "done", "total")},
                         {"all": 3, "idea": 2, "done": 1, "total": 3})
        self.assertEqual({k["id"]: k["count"] for k in meta["kinds"]}, {"out": 1, "home": 0, "class": 0, "trip": 0})
        self.assertEqual(self.call("GET", "", None, kind="moon")[0], 400)
        self.assertEqual({b["id"], c["id"]} & {a["id"]}, set())

    def test_method_and_path_errors(self):
        for method, path, code in (("PUT", "", 405), ("GET", "/resolve", 405), ("GET", "/7", 404), ("DELETE", "/7", 404),
                                   ("PATCH", "/7", 404), ("POST", "/7", 405), ("GET", "/x", 404),
                                   ("POST", "/7/photos", 415), ("DELETE", "/7/photos/1", 404)):
            self.assertEqual(self.call(method, path, {})[0], code, (method, path))
        self.assertIsNone(self.svc.route("GET", "/api/activitiesx", None, None))


@unittest.skipIf(tp.PILImage is None, "Pillow not installed")
class PhotoTests(_Base):
    def test_photo_lifecycle(self):
        aid = self.add()["id"]
        code, res = self.svc.upload_photos(aid, tp.parts_for(tp.make_image(), tp.make_image(color=(9, 9, 9)), caption="us"))
        self.assertEqual(code, 201, res)
        first, second = res["photos"]
        self.assertEqual(first["url"], f"/pc/api/activities/{aid}/photos/{first['id']}")
        self.assertEqual((first["is_cover"], second["is_cover"], first["activity_id"]), (True, False, aid))
        self.assertNotIn("item_id", first)
        self.assertEqual(res["activity"]["cover_thumb_url"], first["thumb_url"])
        for name in os.listdir(self.store.photos_dir):
            self.assertEqual(stat.S_IMODE(os.stat(os.path.join(self.store.photos_dir, name)).st_mode), 0o600)
        code, (data, ctype, _etag) = self.svc.photo_file(aid, first["id"], thumb=True)
        self.assertEqual((code, ctype, data[:4]), (200, "image/webp", b"RIFF"))
        code, res = self.call("PATCH", f"/{aid}/photos/{second['id']}", {"is_cover": True, "caption": "clay"})
        self.assertEqual((res["photo"]["caption"], res["activity"]["cover_photo_id"]), ("clay", second["id"]))
        code, res = self.call("DELETE", f"/{aid}/photos/{second['id']}")
        self.assertEqual((code, res["activity"]["cover_photo_id"]), (200, first["id"]))
        self.assertEqual(self.call("DELETE", f"/{aid}")[0], 200)
        self.assertEqual(os.listdir(self.store.photos_dir), [])


class ResolveTests(_Base):
    def resolve(self, text):
        code, res = self.call("POST", "/resolve", {"url": text})
        self.assertEqual(code, 200, res)
        return res

    def test_plain_text(self):
        res = self.resolve("Pottery workshop\nask Riya")
        self.assertEqual(res["suggestion"], {"title": "Pottery workshop", "notes": "ask Riya", "kind": "class",
                                             "setting": "indoor"})
        self.assertEqual(self.resolve("bake bread at home")["suggestion"]["kind"], "home")
        self.assertEqual(self.resolve("Do nothing")["suggestion"], {"title": "Do nothing"})

    def test_web_link(self):
        url = "https://example.com/pottery"
        self.web.add_html(url, tp.og_html(title="Pottery for two | Clay Station", desc="A workshop in Indiranagar, Bengaluru"))
        s = self.resolve(url)["suggestion"]
        self.assertEqual((s["title"], s["kind"], s["link_url"], s["area"]),
                         ("Pottery for two", "class", url, "Indiranagar"))
        self.assertNotIn("notes", s)

    def test_reel_caption_becomes_the_title(self):
        url = "https://www.instagram.com/reel/ABC123/"
        self.web.add_html(url, tp.og_html(title="Someone on Instagram: &quot;Sunrise trek near the city #trek&quot;"))
        s = self.resolve(url + "?igsh=zz")["suggestion"]
        self.assertEqual((s["title"], s["link_url"]), ("Sunrise trek near the city", url))
        self.assertEqual((s["kind"], s["setting"]), ("out", "outdoor"))

    def test_rejects_nothing_and_private_links(self):
        self.assertEqual(self.call("POST", "/resolve", {"url": " "})[0], 400)
        self.assertEqual(self.call("POST", "/resolve", {"url": "http://127.0.0.1/x"})[0], 400)


class MigrationTests(_Base):
    def setUp(self):
        super().setUp()
        self.places = places.PlacesService(
            store=places.PlacesStore(os.path.join(self.tmp.name, "places.db"), clock=lambda: self.now[0]),
            clock=lambda: self.now[0], principal_fn=lambda: None)
        self.addCleanup(self.places.store.close)
        rows = (
            {"name": "NIMHANS Brain Museum", "category": "activity", "area": "Wilson Garden", "status": "visited",
             "visited_at": "2026-12-29", "rating_ayush": 3, "rating_amrita": 5, "added_by": "ayush", "pinned": 1},
            {"name": "Jawaharlal Nehru Planetarium", "category": "activity", "status": "visited",
             "visited_at": "2026-12-28", "added_by": "ayush"},
            {"name": "Lokaranjan Aqua World Underwater Zoo", "category": "other", "area": "Indiranagar", "city": "Mysuru",
             "status": "visited", "visited_at": "2026-11-01", "added_by": "amrita"},
            {"name": "Cubbon Park", "category": "activity", "status": "want_to_go", "added_by": "ayush",
             "board_x": -65.0, "board_y": -325.0, "maps_url": "https://maps.app.goo.gl/x"},
            {"name": "Toit", "category": "bar", "status": "visited", "added_by": "ayush"},
        )
        self.pids = [self.places.store.create({"city": "Bengaluru", **r})["id"] for r in rows]

    def titles(self):
        return sorted(r["title"] for r in self.store.list_all())

    def test_moves_the_four_outings_once(self):
        self.places.add_comment(self.pids[0], {"body": "brains!"})
        self.now[0] += 500
        moved = activities.migrate_from_places(self.places, self.svc)
        self.assertEqual(len(moved), 4)
        self.assertEqual([p["name"] for p in self.places.store.list_all()], ["Toit"])
        by = {a["title"]: activities.present_activity(a) for a in self.store.list_all()}
        brain = by["NIMHANS Brain Museum"]
        self.assertEqual((brain["status"], brain["done_at"], brain["area"]), ("done", "2026-12-29", "Wilson Garden"))
        self.assertEqual((brain["rating_ayush"], brain["rating_amrita"], brain["pinned"]), (3, 5, True))
        self.assertEqual((brain["kind"], brain["setting"], brain["created_at"]), ("out", "indoor", 1_760_000_000))
        self.assertEqual([c["body"] for c in brain["comments"]], ["brains!"])
        zoo = by["Lokaranjan Aqua World Underwater Zoo"]
        self.assertEqual((zoo["kind"], zoo["area"], zoo["added_by"]), ("trip", "Indiranagar, Mysuru", "amrita"))
        park = by["Cubbon Park"]
        self.assertEqual((park["status"], park["setting"], park["done_at"], park["board_x"]), ("idea", "outdoor", None, None))
        self.assertEqual(park["maps_url"], "https://maps.app.goo.gl/x")
        # Never again: a restart leaves both boards alone, even if someone re-adds the place.
        self.places.store.create({"name": "Cubbon Park", "category": "other", "added_by": "ayush"})
        self.assertEqual(activities.migrate_from_places(self.places, self.open()), [])
        self.assertEqual((len(self.titles()), len(self.places.store.list_all())), (4, 2))

    def test_interrupted_move_finishes_without_duplicates(self):
        with mock.patch.object(self.places, "delete_place", side_effect=OSError("disk")):
            with self.assertRaises(OSError):
                activities.migrate_from_places(self.places, self.svc)
        self.assertEqual((len(self.titles()), len(self.places.store.list_all())), (1, 5))
        self.assertEqual(len(activities.migrate_from_places(self.places, self.open())), 4)
        self.assertEqual((len(self.titles()), len(self.places.store.list_all())), (4, 1))

    @unittest.skipIf(tp.PILImage is None, "Pillow not installed")
    def test_photos_and_dishes_come_along(self):
        self.places.upload_photos(self.pids[0], tp.parts_for(tp.make_image(), caption="inside"))
        self.places.add_item(self.pids[0], {"name": "Filter coffee"})
        activities.migrate_from_places(self.places, self.svc)
        a = next(activities.present_activity(r) for r in self.store.list_all() if r["title"].startswith("NIMHANS"))
        self.assertEqual((a["photo_count"], a["photos"][0]["caption"], a["notes"]), (1, "inside", "Filter coffee"))
        self.assertEqual(self.svc.photo_file(a["id"], a["photos"][0]["id"])[0], 200)
        self.assertEqual(os.listdir(self.places.store.photos_dir), [])

    def test_a_broken_logbook_never_stops_the_server(self):
        with mock.patch.object(pcapi, "PLACES", self.places), mock.patch.object(pcapi, "ACTIVITIES", self.svc), \
                mock.patch.object(activities, "migrate_from_places", side_effect=RuntimeError("bad")):
            pcapi._move_outings_to_activities()


class SummaryTests(_Base):
    def setUp(self):
        super().setUp()
        who = lambda: self.principal[0]  # noqa: E731
        clock = lambda: self.now[0]  # noqa: E731
        self.places = places.PlacesService(
            store=places.PlacesStore(os.path.join(self.tmp.name, "places.db"), clock=clock), clock=clock, principal_fn=who)
        self.movies = movies.MoviesService(
            store=movies.MoviesStore(os.path.join(self.tmp.name, "movies.db"), clock=clock), clock=clock, principal_fn=who)
        self.addCleanup(self.places.store.close)
        self.addCleanup(self.movies.store.close)

    def summary(self):
        code, res = activities.scrapbook_summary(self.places, self.movies, self.svc)
        self.assertEqual(code, 200, res)
        return res

    def test_empty(self):
        zero = {"wanted": 0, "done": 0}
        self.assertEqual(self.summary(), {"places": zero, "movies": zero, "activities": zero, "latest": None})

    def test_lists_and_summary_have_bounded_query_counts(self):
        for i in range(12):
            self.places.create_place({"name": str(i), "items": ["Fries"]})
            self.movies.create_movie({"title": str(i), "status": "watched", "poster_url": "/poster123.jpg"})
            self.add(str(i))
        for service, count in ((self.places, 4), (self.movies, 3), (self.svc, 3)):
            store = service.store
            queries = []
            store._conn.set_trace_callback(queries.append)
            self.addCleanup(store._conn.set_trace_callback, None)
            self.assertEqual(len(store.list_all()), 12)
            self.assertEqual(len(queries), count)
            self.assertFalse(any(" IN (" in sql for sql in queries))
        statements = []
        for service in (self.places, self.movies, self.svc):
            service.store._conn.set_trace_callback(statements.append)
        with mock.patch.object(self.movies.statuses, "snapshot", side_effect=AssertionError):
            latest = self.summary()["latest"]
        self.assertEqual(len(statements), 3)
        self.assertEqual(latest["title"], "11")
        self.assertEqual(latest["thumb_url"], movies.poster_proxy_url("/poster123.jpg"))

    def test_summary_uses_current_cover_and_last_comment(self):
        _, res = self.places.create_place({"name": "Toit", "status": "visited"})
        pid = res["place"]["id"]
        photos = self.places.store.add_photos(pid, [
            {"filename": str(i), "thumb_filename": str(i), "uploaded_by": "ayush"} for i in range(2)])
        self.places.store.update_photo(pid, photos[1]["id"], {"is_cover": True})
        self.places.store.add_comment(pid, "first", "ayush")
        self.places.store.add_comment(pid, "second", "amrita")
        latest = self.summary()["latest"]
        self.assertEqual(latest["thumb_url"], places.photo_urls(pid, photos[1]["id"])[1])
        self.assertEqual(latest["comment"], {"body": "second", "by_name": "Amrita"})

    def test_counts_and_latest_across_boards(self):
        self.places.create_place({"name": "Toit", "status": "visited", "visited_at": "2026-03-01", "area": "Indiranagar"})
        self.places.create_place({"name": "Glen's"})
        self.movies.create_movie({"title": "Past Lives", "year": 2023, "status": "watched", "watched_at": "2026-03-05"})
        self.add("Museum", status="done", done_at="2026-03-02")
        self.add("Trek")
        res = self.summary()
        self.assertEqual([res[b] for b in ("places", "movies", "activities")],
                         [{"wanted": 1, "done": 1}, {"wanted": 0, "done": 1}, {"wanted": 1, "done": 1}])
        latest = res["latest"]
        self.assertEqual((latest["board"], latest["title"], latest["subtitle"], latest["date"]),
                         ("movies", "Past Lives", "Watched · 2023", "2026-03-05"))
        self.as_("amrita")
        self.now[0] += 5
        a = self.add("Pottery", status="done", done_at="2026-03-05", area="HSR Layout")  # same day: the later edit wins
        self.call("POST", f"/{a['id']}/comments", {"body": "wonky bowls"})
        latest = self.summary()["latest"]
        self.assertEqual({k: latest[k] for k in ("board", "id", "title", "subtitle", "thumb_url", "by", "at", "comment")},
                         {"board": "activities", "id": a["id"], "title": "Pottery", "subtitle": "Did it · HSR Layout",
                          "thumb_url": None, "by": "amrita", "at": int(self.now[0]),
                          "comment": {"body": "wonky bowls", "by_name": "Amrita"}})


class HttpActivitiesTests(tp.HttpPlacesTests):
    """Runs on the Places HTTP harness: real server, real sessions for both people."""

    def setUp(self):
        super().setUp()
        self.activities_store = activities.ActivitiesStore(os.path.join(self.tmp.name, "activities.db"))
        self.movies_store = movies.MoviesStore(os.path.join(self.tmp.name, "movies.db"))
        fetcher = places.SafeFetcher(resolver=tp.fake_resolver(), requester=self.web)
        for name, svc in (("ACTIVITIES", activities.ActivitiesService(store=self.activities_store, fetcher=fetcher)),
                          ("MOVIES", movies.MoviesService(store=self.movies_store, fetcher=fetcher))):
            self.addCleanup(svc.store.close)
            p = mock.patch.object(pcapi, name, svc)
            p.start()
            self.addCleanup(p.stop)

    def test_both_of_us_over_http(self):
        code, res, _ = self.req("POST", "/pc/api/activities/resolve", {"text": "Pottery class"}, self.amrita)
        self.assertEqual(code, 200, res)
        code, res, _ = self.req("POST", "/pc/api/activities", res["suggestion"], self.amrita)
        self.assertEqual((code, res["activity"]["added_by"]), (201, "amrita"))
        path = f"/pc/api/activities/{res['activity']['id']}"
        code, res, _ = self.req("PATCH", path, {"status": "done", "rating": 5, "do_again": True}, self.ayush)
        self.assertEqual((code, res["activity"]["rating_ayush"], res["activity"]["do_again"]), (200, 5, True))
        self.assertEqual(self.req("PATCH", path, {"rating_ayush": 1}, self.amrita)[0], 403)
        self.assertEqual(self.req("POST", path + "/comments", {"body": "again?"}, self.ayush)[0], 201)
        self.assertEqual(self.req("DELETE", path + "/comments/1", headers=self.amrita)[0], 403)
        for who in (self.ayush, self.amrita):
            code, res, _ = self.req("GET", "/pc/api/scrapbook/summary", headers=who)
            self.assertEqual((code, res["activities"], res["latest"]["title"]), (200, {"wanted": 0, "done": 1}, "Pottery class"))
        self.assertEqual(self.req("DELETE", path + "/comments/1", headers=self.ayush)[0], 200)
        code, res, _ = self.req("GET", "/pc/api/activities?status=done", headers=self.amrita)
        self.assertEqual([a["title"] for a in res["activities"]], ["Pottery class"])
        self.assertEqual(self.req("DELETE", path, headers=self.amrita)[0], 200)

    @unittest.skipIf(tp.PILImage is None, "Pillow not installed")
    def test_photo_upload_and_download(self):
        _, res, _ = self.req("POST", "/pc/api/activities", {"title": "Trek"}, self.amrita)
        path = f"/pc/api/activities/{res['activity']['id']}/photos"
        body, ctype = tp.multipart([("a.jpg", tp.make_image(), "image/jpeg")])
        r = urllib.request.Request(self.base + path, data=body, headers={**self.amrita, "Content-Type": ctype}, method="POST")
        with urllib.request.urlopen(r, timeout=8) as resp:
            self.assertEqual(resp.status, 201)
        code, data, hdrs = self.req("GET", path + "/1?thumb=1", headers=self.ayush)
        self.assertEqual((code, data[:4], hdrs["Content-Type"]), (200, b"RIFF", "image/webp"))
        self.assertTrue(hdrs["Cache-Control"].startswith("private"))
        self.assertIn(self.req("GET", path + "/1")[0], (401, 403))
        self.assertEqual(self.req("DELETE", path + "/1", headers=self.ayush)[0], 200)

    def test_activities_need_a_session(self):
        for method, path in (("GET", ""), ("POST", ""), ("PATCH", "/1"), ("DELETE", "/1"), ("POST", "/resolve"),
                             ("POST", "/1/comments"), ("POST", "/1/photos")):
            code, _, _ = self.req(method, "/pc/api/activities" + path, {} if method in ("POST", "PATCH") else None)
            self.assertIn(code, (401, 403), (method, path))
        self.assertIn(self.req("GET", "/pc/api/scrapbook/summary")[0], (401, 403))
        self.assertEqual(self.activities_store.list_all(), [])

    def test_member_allowlist(self):
        allowed = auth_users.is_member_allowed_request
        for m in ("GET", "POST", "PATCH", "DELETE"):
            self.assertTrue(allowed(m, "/api/activities/3/comments/1"), m)
        self.assertFalse(allowed("PUT", "/api/activities/3"))
        self.assertFalse(allowed("GET", "/api/activitiesx"))
        self.assertTrue(allowed("GET", "/api/scrapbook/summary"))
        self.assertFalse(allowed("POST", "/api/scrapbook/summary"))
        # Amrita's in-app updater may read the mirrored public release, and nothing else under /api/ota.
        self.assertTrue(allowed("GET", "/api/ota/apk/version.json"))
        self.assertTrue(allowed("GET", "/api/ota/apk/pc-control.apk"))
        self.assertFalse(allowed("GET", "/api/ota/bundle.zip"))
        self.assertFalse(allowed("POST", "/api/ota/trigger"))


# Inherited Places tests already run in test_places.py.
for _name in dir(tp.HttpPlacesTests):
    if _name.startswith("test_"):
        setattr(HttpActivitiesTests, _name, None)
del _name


if __name__ == "__main__":
    unittest.main()
