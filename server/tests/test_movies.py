"""Shared Movies scrapbook: store, duplicate guard, per-person rules, Seerr search / resolve / request, posters,
and the HTTP surface for both `ayush` (admin) and `amrita` (member)."""

from __future__ import annotations

import json
import os
import stat
import sys
import tempfile
import threading
import unittest
import urllib.parse
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import auth_users  # noqa: E402
import movies  # noqa: E402
import pcapi  # noqa: E402
import places  # noqa: E402
import test_places as tp  # noqa: E402

LIVES = {"id": 666277, "mediaType": "movie", "title": "Past Lives", "year": 2023, "status": "none",
         "poster": "https://image.tmdb.org/t/p/w300/k3waqVXSnvCZWfJYNtdamTgTtTA.jpg", "overview": "Two friends."}
DUNE2 = {"id": 693134, "mediaType": "movie", "title": "Dune: Part Two", "year": 2024, "status": "available",
         "poster": "https://image.tmdb.org/t/p/w300/1pdfLvkbY9ohJlCjQH2CZjjYVvJ.jpg", "overview": ""}
SEVERANCE = {"id": 95396, "mediaType": "tv", "title": "Severance", "year": 2022, "status": "partial",
             "poster": None, "overview": ""}
DETAILS = {
    ("movie", 666277): {**LIVES, "runtime": 106, "genres": ["Drama", "Romance"], "imdbId": "tt13238346",
                        "trailerUrl": "https://www.youtube.com/watch?v=kA244xewjcI",
                        "crew": [{"name": "Celine Song", "job": "Director, Writer"},
                                 {"name": "Shabier Kirchner", "job": "Director of Photography"}]},
    ("movie", 693134): {**DUNE2, "runtime": 167, "genres": ["Science Fiction"], "imdbId": "tt15239678", "crew": []},
    ("tv", 95396): {**SEVERANCE, "runtime": None, "genres": ["Drama"], "imdbId": None,
                    "crew": [{"name": "Dan Erickson", "job": "Creator, Executive Producer"},
                             {"name": "Ben Stiller", "job": "Executive Producer"}]},
}


class FakeSeerr:
    def __init__(self):
        self.down = False
        self.searches: list[str] = []
        self.requests: list[dict] = []
        self.bulk_calls = 0
        self.statuses = {("movie", 693134): "available", ("tv", 95396): "partial"}
        self.request_reply = (200, {"ok": True, "id": 9, "status": 2})
        self.urls = {"https://www.imdb.com/title/tt13238346/": ("movie", 666277),
                     "https://letterboxd.com/film/past-lives/": ("movie", 666277),
                     "https://www.themoviedb.org/tv/95396": ("tv", 95396)}

    def media_statuses(self, timeout=5):
        self.bulk_calls += 1
        if self.down:
            raise OSError("refused")
        return dict(self.statuses)

    def search(self, q, with_collections=True):
        assert not with_collections  # the picker has no use for them and they cost extra calls
        self.searches.append(q)
        if self.down:
            return 502, {"error": "down"}
        words = q.lower().split()
        hits = [d for d in (LIVES, DUNE2, SEVERANCE) if all(w.strip(":") in d["title"].lower() for w in words)]
        return 200, {"results": [{"id": 5, "mediaType": "collection", "title": q}, *hits]}

    def details(self, kind, tid):
        if self.down:
            return 502, {"error": "down"}
        d = DETAILS.get((kind, int(tid)))
        return (200, dict(d)) if d else (404, {"error": "not found"})

    def resolve_url(self, body):
        if self.down:
            raise OSError("refused")
        ref = self.urls.get(body["url"])
        return self.details(*ref) if ref else (404, {"error": "Could not resolve"})

    def create_request(self, body):
        self.requests.append(body)
        return self.request_reply


class _Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "state", "movies.db")
        self.now = [1_760_000_000.0]
        self.store = movies.MoviesStore(self.db_path, clock=lambda: self.now[0])
        self.addCleanup(self.store.close)
        self.web = tp.FakeWeb()
        self.seerr = FakeSeerr()
        self.principal = [tp.AYUSH]
        self.svc = movies.MoviesService(
            store=self.store, fetcher=places.SafeFetcher(resolver=tp.fake_resolver(), requester=self.web),
            clock=lambda: self.now[0], principal_fn=lambda: self.principal[0], seerr_fn=lambda: self.seerr,
        )

    def as_(self, who):
        self.principal[0] = tp.AYUSH if who == "ayush" else tp.AMRITA

    def call(self, method, path, body=None, **qs):
        return self.svc.route(method, "/api/movies" + path, body, {k: [str(v)] for k, v in qs.items()})

    def add(self, title="Past Lives", **kw):
        code, res = self.call("POST", "", {"title": title, **kw})
        self.assertIn(code, (200, 201), res)
        return res["movie"]


class StoreTests(_Base):
    def test_private_wal_file_and_env_override(self):
        self.assertEqual(stat.S_IMODE(os.stat(self.db_path).st_mode), 0o600)
        with self.store.tx() as c:
            self.assertEqual(c.execute("PRAGMA journal_mode").fetchone()[0].lower(), "wal")
        with mock.patch.dict(os.environ, {"PCAPI_MOVIES_DB": "/tmp/x/m.db"}):
            self.assertEqual(movies.default_db_path(), "/tmp/x/m.db")
        with mock.patch.dict(os.environ, {"PCAPI_MOVIES_DB": ""}):
            self.assertTrue(movies.default_db_path().endswith("/.local/state/pc-control/movies.db"))

    def test_create_defaults_and_every_field_round_trips(self):
        m = self.add("  Past   Lives ")
        self.assertEqual((m["title"], m["status"], m["media_type"]), ("Past Lives", "want_to_watch", "movie"))
        self.assertEqual((m["added_by"], m["added_by_name"]), ("ayush", "Ayush"))
        self.assertEqual((m["genres"], m["moments"], m["comments"]), ([], [], []))
        self.assertIsNone(m["poster"])
        self.assertIsNone(m["seerr_status"])
        self.assertFalse(m["pinned"] or m["jellyfin_available"])

        full = {
            "title": "Dune: Part Two", "media_type": "movie", "status": "watched", "tmdb_id": 693134, "year": 2024,
            "runtime_min": 167, "genres": ["Sci-Fi", "sci-fi", "Drama"], "director_or_creator": "Denis Villeneuve",
            "poster_url": DUNE2["poster"], "imdb_url": "https://www.imdb.com/title/tt15239678/",
            "letterboxd_url": "letterboxd.com/film/dune-part-two/", "trailer_url": "https://youtu.be/Way9Dexny3w",
            "where_watched": "theatre", "watched_at": "2026-03-01", "notes": "IMAX\nrow H", "pinned": True,
            "board_x": 12.34, "board_y": -5, "rating": 5,
        }
        m = self.add(**full)
        self.assertEqual(m["genres"], ["Sci-Fi", "Drama"])
        self.assertEqual(m["poster_url"], "https://image.tmdb.org/t/p/w500/1pdfLvkbY9ohJlCjQH2CZjjYVvJ.jpg")
        self.assertEqual(m["poster"], "/pc/api/movies/poster?path=%2F1pdfLvkbY9ohJlCjQH2CZjjYVvJ.jpg")
        self.assertEqual(m["letterboxd_url"], "https://letterboxd.com/film/dune-part-two/")
        self.assertEqual((m["where_watched"], m["where_watched_label"], m["watched_at"]), ("theatre", "Theatre", "2026-03-01"))
        self.assertEqual((m["board_x"], m["board_y"], m["rating_ayush"], m["rating_avg"]), (12.3, -5.0, 5, None))
        self.assertTrue(m["pinned"] and m["jellyfin_available"])
        self.assertEqual(self.call("GET", f"/{m['id']}"), (200, {"movie": m}))

    def test_validation(self):
        for bad in ({}, {"title": " "}, {"title": "x" * 161}, {"title": "A", "media_type": "book"},
                    {"title": "A", "status": "visited"}, {"title": "A", "where_watched": "plane", "status": "watched"},
                    {"title": "A", "rating": 4.5}, {"title": "A", "rating": 6}, {"title": "A", "year": 1492},
                    {"title": "A", "year": "soon"}, {"title": "A", "year": True}, {"title": "A", "tmdb_id": -4},
                    {"title": "A", "runtime_min": 1.5}, {"title": "A", "genres": "Drama"},
                    {"title": "A", "genres": [str(i) for i in range(11)]}, {"title": "A", "watched_at": "2026-02-31"},
                    {"title": "A", "poster_url": "https://evil.example/t/p/w500/abcd.jpg"},
                    {"title": "A", "poster_url": "http://image.tmdb.org/t/p/w500/abcd.jpg"},
                    {"title": "A", "trailer_url": "javascript:alert(1)"}, {"title": "A", "board_x": 1},
                    {"title": "A", "pinned": "maybe"}):
            code, res = self.call("POST", "", bad)
            self.assertEqual(code, 400, (bad, res))
        self.assertEqual(self.store.list_all(), [])

    def test_patch_delete_and_unknown_ids(self):
        m = self.add(year=2023, runtime_min=106)
        self.now[0] += 60
        code, res = self.call("PATCH", f"/{m['id']}", {"notes": "tissues", "year": 0, "genres": ["Drama"]})
        self.assertEqual(code, 200, res)
        self.assertEqual((res["movie"]["notes"], res["movie"]["year"], res["movie"]["runtime_min"]), ("tissues", None, 106))
        self.assertEqual(res["movie"]["updated_at"], m["updated_at"] + 60)
        # Moving a card is layout, not an edit.
        self.now[0] += 60
        code, res = self.call("PATCH", f"/{m['id']}", {"board_x": 1, "board_y": 2})
        self.assertEqual(res["movie"]["updated_at"], m["updated_at"] + 60)
        code, res = self.call("PATCH", f"/{m['id']}", {"board_x": None, "board_y": None})
        self.assertIsNone(res["movie"]["board_x"])
        self.assertEqual(self.call("DELETE", f"/{m['id']}"), (200, {"ok": True, "deleted": m["id"]}))
        for method, path in (("GET", "/1"), ("PATCH", "/1"), ("DELETE", "/1"), ("POST", "/1/moments"),
                             ("DELETE", "/1/moments/1"), ("POST", "/1/comments"), ("DELETE", "/1/comments/1"),
                             ("POST", "/1/request-seerr"), ("GET", "/nope"), ("GET", "/0")):
            code, res = self.call(method, path, {"text": "x", "body": "x"})
            self.assertEqual(code, 404, (method, path, res))
        for method, path in (("PUT", ""), ("GET", "/resolve"), ("POST", "/search"), ("GET", "/1/moments"),
                             ("GET", "/1/request-seerr"), ("PATCH", "/1/comments/1")):
            self.assertEqual(self.call(method, path)[0], 405, (method, path))
        self.assertIsNone(self.svc.route("GET", "/api/moviesx", None, {}))

    def test_watched_stamps_today_and_unwatching_clears_date_and_venue(self):
        m = self.add()
        code, res = self.call("PATCH", f"/{m['id']}", {"where_watched": "laptop"})
        self.assertIsNone(res["movie"]["where_watched"])  # not watched yet
        code, res = self.call("PATCH", f"/{m['id']}", {"status": "watched", "where_watched": "projector"})
        self.assertEqual(res["movie"]["watched_at"], places._today(lambda: self.now[0]))
        self.assertEqual(res["movie"]["where_watched_label"], "Projector")
        code, res = self.call("PATCH", f"/{m['id']}", {"watched_at": "2026-01-02"})
        self.assertEqual((res["movie"]["watched_at"], res["movie"]["where_watched"]), ("2026-01-02", "projector"))
        code, res = self.call("PATCH", f"/{m['id']}", {"where_watched": ""})
        self.assertEqual((res["movie"]["watched_at"], res["movie"]["where_watched"]), ("2026-01-02", None))
        code, res = self.call("PATCH", f"/{m['id']}", {"status": "want_to_watch"})
        self.assertIsNone(res["movie"]["watched_at"])


class DuplicateTests(_Base):
    def test_double_tap_returns_the_saved_entry(self):
        first = self.add(tmdb_id=666277, year=2023)
        self.as_("amrita")
        code, res = self.call("POST", "", {"title": "Past Lives", "tmdb_id": 666277, "year": 2023})
        self.assertEqual((code, res["duplicate"], res["movie"]["id"]), (200, True, first["id"]))
        self.assertEqual(res["movie"]["added_by"], "ayush")
        # Hand-typed without an id: same title and year, whatever the punctuation.
        code, res = self.call("POST", "", {"title": "past-lives!", "year": 2023})
        self.assertEqual((code, res["movie"]["id"]), (200, first["id"]))
        self.assertEqual(len(self.store.list_all()), 1)

    def test_remakes_shows_and_shared_ids_stay_separate(self):
        self.add("Dune", year=1984, tmdb_id=841)
        self.add("Dune", year=2021, tmdb_id=438631)
        self.add("Dune", year=2021, tmdb_id=99)              # two real films may share title and year
        self.add("Fargo", media_type="movie", tmdb_id=60622)
        self.add("Fargo", media_type="tv", tmdb_id=60622)    # TMDB numbers movies and shows separately
        self.add("ドライブ・マイ・カー")
        self.add("기생충")
        self.assertEqual(len(self.store.list_all()), 7)

    def test_concurrent_taps_create_one_row(self):
        barrier = threading.Barrier(8)
        codes = []

        def tap():
            barrier.wait()
            codes.append(self.call("POST", "", {"title": "Past Lives", "tmdb_id": 666277})[0])

        threads = [threading.Thread(target=tap) for _ in range(8)]
        [t.start() for t in threads]
        [t.join() for t in threads]
        self.assertEqual(sorted(codes), [200] * 7 + [201])

    def test_patch_cannot_turn_one_entry_into_another(self):
        self.add(tmdb_id=666277)
        other = self.add("Typo", year=2023)
        code, res = self.call("PATCH", f"/{other['id']}", {"tmdb_id": 666277})
        self.assertEqual(code, 409, res)
        code, res = self.call("PATCH", f"/{other['id']}", {"title": "Typos", "year": 2023})
        self.assertEqual(code, 200)

    def test_title_key(self):
        self.assertEqual(movies.title_key("K.G.F: Chapter 2"), movies.title_key("KGF Chapter 2"))
        self.assertEqual(movies.title_key("Amélie"), "amelie")
        self.assertEqual(movies.title_key("Me & You"), movies.title_key("me and you"))
        self.assertNotEqual(movies.title_key("दिल"), movies.title_key("दाल"))


class PeopleTests(_Base):
    def test_ratings_and_attribution_follow_the_places_rules(self):
        m = self.add()
        path = f"/{m['id']}"
        self.assertEqual(self.call("PATCH", path, {"rating": 4})[1]["movie"]["rating_ayush"], 4)
        self.as_("amrita")
        code, res = self.call("PATCH", path, {"rating": 5})
        self.assertEqual((res["movie"]["rating_ayush"], res["movie"]["rating_amrita"], res["movie"]["rating_avg"]), (4, 5, 4.5))
        self.assertEqual(self.call("PATCH", path, {"rating_ayush": 1})[0], 403)
        self.assertEqual(self.call("PATCH", path, {"rating_ayush": 4, "rating_amrita": 3})[0], 200)
        self.assertEqual(self.call("PATCH", path, {"added_by": "amrita"})[0], 403)
        self.assertIsNone(self.call("PATCH", path, {"rating": 0})[1]["movie"]["rating_amrita"])
        self.assertEqual(self.add("Severance", media_type="tv")["added_by"], "amrita")
        self.as_("ayush")
        self.assertEqual(self.call("PATCH", path, {"added_by": "amrita"})[1]["movie"]["added_by_name"], "Amrita")

    def test_strangers_are_refused(self):
        self.principal[0] = auth_users.Principal(
            user_id="guest", username="guest", display_name="G", role="member", job_profile="guest",
            jellyfin_user="guest", auth_mode="user_session")
        self.assertEqual(self.call("POST", "", {"title": "A"})[0], 403)
        self.assertEqual(self.call("GET", "/search", q="past")[0], 403)

    def test_moments(self):
        m = self.add()
        path = f"/{m['id']}/moments"
        code, res = self.call("POST", path, {"kind": "quote", "text": " You make my life bigger ", "timestamp_hint": "01:12:40"})
        self.assertEqual(code, 201, res)
        self.assertEqual((res["moment"]["text"], res["moment"]["timestamp_hint"]), ("You make my life bigger", "01:12:40"))
        self.as_("amrita")
        code, res = self.call("POST", path, {"text": "We missed the last metro"})
        self.assertEqual((res["moment"]["kind"], res["moment"]["added_by"]), ("memory", "amrita"))
        self.assertEqual([x["kind"] for x in res["movie"]["moments"]], ["quote", "memory"])
        for bad in ({}, {"text": " "}, {"text": "x", "kind": "joke"}, {"text": "x" * 1001}, {"text": "x", "timestamp_hint": "1" * 41}):
            self.assertEqual(self.call("POST", path, bad)[0], 400, bad)
        other = self.add("Other")
        self.assertEqual(self.call("DELETE", f"/{other['id']}/moments/1")[0], 404)
        code, res = self.call("DELETE", f"{path}/1")
        self.assertEqual((code, len(res["movie"]["moments"])), (200, 1))

    def test_comments(self):
        m = self.add()
        path = f"/{m['id']}/comments"
        self.now[0] += 5
        code, res = self.call("POST", path, {"body": "  cried twice\n\nno regrets "})
        self.assertEqual(code, 201, res)
        self.assertEqual(res["comment"], {"id": 1, "body": "cried twice\n\nno regrets", "added_by": "ayush",
                                          "added_by_name": "Ayush", "created_at": int(self.now[0])})
        self.assertEqual(res["movie"]["comments"], [res["comment"]])
        self.assertEqual(res["movie"]["updated_at"], int(self.now[0]))
        self.as_("amrita")
        self.assertEqual(self.call("DELETE", f"{path}/1")[0], 403)
        self.assertEqual(self.call("POST", path, {"body": "three times"})[1]["comment"]["added_by"], "amrita")
        for bad in ({}, {"body": "\n "}, {"body": "x" * 1001}, {"body": ["x"]}):
            self.assertEqual(self.call("POST", path, bad)[0], 400, bad)
        self.assertEqual([x["title"] for x in self.call("GET", "", q="three TIMES")[1]["movies"]], ["Past Lives"])
        code, res = self.call("DELETE", f"{path}/2")
        self.assertEqual((code, len(res["movie"]["comments"])), (200, 1))
        self.as_("ayush")
        self.call("POST", f"/{m['id']}/moments", {"text": "x"})
        self.call("DELETE", f"/{m['id']}")
        with self.store.tx() as c:
            for table in ("movie_comments", "movie_moments"):
                self.assertEqual(c.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0], 0)

    def test_child_limits(self):
        m = self.add()
        with mock.patch.object(places, "MAX_COMMENTS", 1), mock.patch.object(movies, "MAX_MOMENTS", 1):
            for kind, body in (("comments", {"body": "x"}), ("moments", {"text": "x"})):
                self.assertEqual(self.call("POST", f"/{m['id']}/{kind}", body)[0], 201)
                self.assertEqual(self.call("POST", f"/{m['id']}/{kind}", body)[0], 409)


class ListTests(_Base):
    def setUp(self):
        super().setUp()
        self.add("Past Lives", tmdb_id=666277, runtime_min=106, genres=["Drama", "Romance"], director_or_creator="Celine Song")
        self.now[0] += 1
        self.add("Dune: Part Two", tmdb_id=693134, runtime_min=167, genres=["Drama"], status="watched",
                 where_watched="theatre", watched_at="2026-03-01", rating=5)
        self.now[0] += 1
        self.as_("amrita")
        self.add("Severance", media_type="tv", tmdb_id=95396, rating=4)

    def titles(self, **qs):
        code, res = self.call("GET", "", **qs)
        self.assertEqual(code, 200, res)
        return [m["title"][:4] for m in res["movies"]]

    def test_filters_sorts_and_pins(self):
        self.assertEqual(self.titles(), ["Seve", "Dune", "Past"])
        self.assertEqual(self.titles(status="watched"), ["Dune"])
        self.assertEqual(self.titles(media_type="tv"), ["Seve"])
        self.assertEqual(self.titles(added_by="ayush", genre="drama"), ["Dune", "Past"])
        self.assertEqual(self.titles(where_watched="theatre"), ["Dune"])
        self.assertEqual(self.titles(q="celine"), ["Past"])
        self.assertEqual(self.titles(sort="title"), ["Dune", "Past", "Seve"])
        self.assertEqual(self.titles(sort="rating"), ["Dune", "Seve", "Past"])
        self.assertEqual(self.titles(sort="watched")[0], "Dune")
        self.assertEqual(self.titles(sort="runtime"), ["Past", "Dune", "Seve"])
        self.call("PATCH", "/1", {"pinned": True})
        self.assertEqual(self.titles(), ["Past", "Seve", "Dune"])
        for bad in ({"status": "x"}, {"sort": "x"}, {"media_type": "book"}, {"where_watched": "x"}, {"added_by": "x"}):
            self.assertEqual(self.call("GET", "", **bad)[0], 400, bad)

    def test_meta(self):
        meta = self.call("GET", "", status="watched")[1]["meta"]
        self.assertEqual(meta["genres"], [{"id": "Drama", "label": "Drama", "count": 1}])
        self.assertEqual([w["id"] for w in meta["where_watched"]], ["theatre", "projector", "watch_together", "laptop", "tv"])
        self.assertEqual(meta["counts"], {"all": 3, "want_to_watch": 2, "watched": 1, "ayush": 1, "amrita": 0,
                                          "total": 3, "pinned": 0, "on_jellyfin": 2})
        self.assertTrue(meta["seerr_online"])


class SeerrStatusTests(_Base):
    def test_one_bulk_call_is_shared_and_refreshed_in_the_background(self):
        clock = [0.0]
        cache = movies.SeerrStatuses(lambda: self.seerr, clock=lambda: clock[0])
        row = {"media_type": "movie", "tmdb_id": 693134}
        for _ in range(3):
            self.assertEqual(cache.of(row, cache.snapshot()), "available")
        self.assertEqual(cache.of({"media_type": "tv", "tmdb_id": 693134}, cache.snapshot()), "none")
        self.assertIsNone(cache.of({"media_type": "movie", "tmdb_id": None}, cache.snapshot()))
        self.assertEqual(self.seerr.bulk_calls, 1)
        clock[0] = 61
        self.seerr.statuses[("movie", 693134)] = "deleted"
        self.assertEqual(cache.of(row, cache.snapshot()), "available")  # stale answer, no waiting
        for t in threading.enumerate():
            if t.name == "movies-seerr-status":
                t.join(5)
        self.assertEqual(cache.of(row, cache.snapshot()), "deleted")
        self.assertEqual(self.seerr.bulk_calls, 2)

    def test_offline_seerr_never_breaks_the_list(self):
        self.seerr.down = True
        self.add(tmdb_id=693134)
        code, res = self.call("GET", "")
        self.assertEqual((code, res["movies"][0]["seerr_status"], res["movies"][0]["jellyfin_available"]), (200, None, False))
        self.assertFalse(res["meta"]["seerr_online"])
        self.assertEqual(self.seerr.bulk_calls, 1)  # one failure is not retried on every read

    def test_request_from_either_of_us(self):
        m = self.add(tmdb_id=666277)
        self.assertEqual(m["seerr_status"], "none")
        self.as_("amrita")
        code, res = self.call("POST", f"/{m['id']}/request-seerr")
        self.assertEqual((code, res["already"], res["movie"]["seerr_status"]), (200, False, "requested"))
        self.assertEqual(self.seerr.requests, [{"mediaType": "movie", "mediaId": 666277}])
        self.seerr.request_reply = (409, {"error": "Request for this media already exists."})
        self.assertTrue(self.call("POST", f"/{m['id']}/request-seerr")[1]["already"])

    def test_request_edge_cases(self):
        ready = self.add("Dune: Part Two", tmdb_id=693134)
        code, res = self.call("POST", f"/{ready['id']}/request-seerr")
        self.assertEqual((code, res["already"], self.seerr.requests), (200, True, []))
        manual = self.add("Home video")
        self.assertEqual(self.call("POST", f"/{manual['id']}/request-seerr")[0], 400)
        show = self.add("Severance", media_type="tv", tmdb_id=95396)
        self.seerr.request_reply = (200, {"ok": True, "id": None, "status": None})
        code, res = self.call("POST", f"/{show['id']}/request-seerr")
        self.assertEqual((code, res["already"], res["movie"]["seerr_status"]), (200, True, "partial"))
        self.seerr.request_reply = (502, {"error": "Seerr request failed: refused"})
        self.assertEqual(self.call("POST", f"/{show['id']}/request-seerr")[0], 502)
        self.seerr.request_reply = (403, {"error": "Movie Quota exceeded."})
        self.assertEqual(self.call("POST", f"/{show['id']}/request-seerr"), (403, {"error": "Movie Quota exceeded."}))

    def test_client_reads_seerr_media_rows(self):
        client = pcapi.SeerrClient("http://127.0.0.1:1", "/nonexistent")
        rows = [{"mediaType": "movie", "tmdbId": 1, "status": 5}, {"mediaType": "tv", "tmdbId": 2, "status": 4},
                {"mediaType": "movie", "tmdbId": 3, "status": 3, "downloadStatus": [{"x": 1}]}, {"mediaType": "movie", "status": 5}]
        with mock.patch.object(client, "_req", return_value={"results": rows}) as req:
            self.assertEqual(client.media_statuses(timeout=2),
                             {("movie", 1): "available", ("tv", 2): "partial", ("movie", 3): "grabbing"})
            self.assertEqual(req.call_args.kwargs["timeout"], 2)
        found = {"results": [{"id": 1, "mediaType": "movie", "title": "A"}]}
        with mock.patch.object(client, "_req", return_value=found), mock.patch.object(client, "_discover_collections") as cols:
            self.assertEqual(client.search("a", with_collections=False)[1]["results"][0]["id"], 1)
            cols.assert_not_called()


class ResolveTests(_Base):
    def resolve(self, text=None, **body):
        code, res = self.call("POST", "/resolve", body or {"url": text})
        self.assertEqual(code, 200, res)
        return res

    def video(self, title, vid="kA244xewjcI"):
        watch = urllib.parse.quote(f"https://www.youtube.com/watch?v={vid}", safe="")
        self.web.add_bytes(f"https://www.youtube.com/oembed?format=json&url={watch}",
                           json.dumps({"title": title}).encode(), "application/json")

    def test_search_marks_what_is_saved_and_hides_collections(self):
        m = self.add(tmdb_id=666277)
        with mock.patch.object(self.store, "list_all", side_effect=AssertionError):
            code, res = self.call("GET", "/search", q=" past  lives ")
        self.assertEqual(self.seerr.searches, ["past lives"])
        hit, = res["results"]
        self.assertEqual((hit["movie_id"], hit["title"], hit["year"], hit["media_type"]), (m["id"], "Past Lives", 2023, "movie"))
        self.assertEqual(hit["poster"], "/pc/api/movies/poster?path=%2Fk3waqVXSnvCZWfJYNtdamTgTtTA.jpg&size=w154")
        self.assertEqual(self.call("GET", "/search", q=" ")[1], {"results": [], "warnings": []})
        self.seerr.down = True
        self.assertEqual(self.call("GET", "/search", q="past")[1], {"results": [], "warnings": [movies.SEERR_DOWN]})

    def test_picked_result_fills_everything_and_saves(self):
        res = self.resolve(tmdb_id=666277, media_type="movie")
        self.assertTrue(res["matched"])
        self.assertEqual(res["suggestion"], {
            "title": "Past Lives", "media_type": "movie", "tmdb_id": 666277, "year": 2023, "runtime_min": 106,
            "genres": ["Drama", "Romance"], "director_or_creator": "Celine Song",
            "poster_url": "https://image.tmdb.org/t/p/w500/k3waqVXSnvCZWfJYNtdamTgTtTA.jpg",
            "imdb_url": "https://www.imdb.com/title/tt13238346/", "letterboxd_url": "https://letterboxd.com/tmdb/666277/",
            "trailer_url": "https://www.youtube.com/watch?v=kA244xewjcI",
        })
        self.assertEqual(self.call("POST", "", res["suggestion"])[0], 201)
        show = self.resolve(tmdb_id=95396, media_type="tv")
        self.assertEqual(show["suggestion"]["director_or_creator"], "Dan Erickson")
        self.assertNotIn("letterboxd_url", show["suggestion"])
        self.assertTrue(show["jellyfin_available"])
        self.assertEqual(self.call("POST", "/resolve", {"tmdb_id": 1, "media_type": "movie"})[0], 404)
        self.assertEqual(self.call("POST", "/resolve", {"tmdb_id": 1})[0], 400)

    def test_catalogue_links(self):
        for text, source, key, link in (
            ("tt13238346", "imdb", "imdb_url", "https://www.imdb.com/title/tt13238346/"),
            ("Look! https://m.imdb.com/title/tt13238346/?ref_=ext_shr_lnk.", "imdb", "imdb_url", "https://www.imdb.com/title/tt13238346/"),
            ("letterboxd.com/celine/film/past-lives/1/", "letterboxd", "letterboxd_url", "https://letterboxd.com/film/past-lives/"),
        ):
            res = self.resolve(text)
            self.assertEqual((res["source"], res["matched"], res["suggestion"]["title"]), (source, True, "Past Lives"), text)
            self.assertEqual(res["suggestion"][key], link)
        self.assertEqual(self.resolve("https://www.themoviedb.org/tv/95396")["suggestion"]["media_type"], "tv")
        self.assertEqual(self.web.calls, [])  # these go through Seerr, never through a page fetch

    def test_offline_links_keep_what_the_url_says(self):
        self.seerr.down = True
        res = self.resolve("https://letterboxd.com/film/past-lives/")
        self.assertEqual(res["suggestion"], {"title": "past lives", "letterboxd_url": "https://letterboxd.com/film/past-lives/"})
        self.assertEqual((res["matched"], res["warnings"]), (False, [movies.SEERR_DOWN]))
        res = self.resolve("Aftersun")
        self.assertEqual((res["source"], res["suggestion"], res["warnings"]), ("text", {"title": "Aftersun"}, [movies.SEERR_DOWN]))
        self.assertEqual(self.resolve(tmdb_id=5, media_type="movie")["suggestion"], {"tmdb_id": 5, "media_type": "movie"})

    def test_trailers_match_only_on_an_exact_title(self):
        self.video("DUNE: PART TWO | Official Trailer 3 HD", "Way9Dexny3w")
        res = self.resolve("https://youtu.be/Way9Dexny3w?si=abc")
        self.assertEqual((res["matched"], res["suggestion"]["tmdb_id"]), (True, 693134))
        self.assertEqual(res["suggestion"]["trailer_url"], "https://www.youtube.com/watch?v=Way9Dexny3w")
        self.assertTrue(res["jellyfin_available"])
        self.video("Dune trailer reaction", "Way9Dexny3w")
        self.video("Dune - Teaser", "aaaaaaaaaaa")
        res = self.resolve("https://www.youtube.com/shorts/aaaaaaaaaaa")
        self.assertEqual((res["matched"], res["suggestion"]["title"]), (False, "Dune"))
        self.assertEqual([h["title"] for h in res["results"]], ["Dune: Part Two"])
        self.assertIn("Pick it below", res["warnings"][0])
        res = self.resolve("https://www.youtube.com/watch?v=bbbbbbbbbbb")  # video is gone
        self.assertEqual(res["suggestion"], {"trailer_url": "https://www.youtube.com/watch?v=bbbbbbbbbbb"})

    def test_reels(self):
        url = "https://www.instagram.com/reel/ABC/"
        self.web.add_html(url, tp.og_html(title="cinephile on Instagram: Movies that broke me 🎬 Past Lives (2023) #film"))
        res = self.resolve(url + "?igsh=zzz")
        self.assertEqual((res["source"], res["matched"], res["suggestion"]["tmdb_id"]), ("instagram", True, 666277))
        self.assertEqual(res["suggestion"]["trailer_url"], url)
        self.web.add_redirect(url, "https://www.instagram.com/accounts/login/")
        res = self.resolve(url)
        self.assertEqual(res["suggestion"], {"trailer_url": url})
        self.assertTrue(res["warnings"])

    def test_other_pages_and_shorteners(self):
        self.web.add_html("https://blog.example/x", tp.og_html(title="Severance – Season 2 | Blog"))
        res = self.resolve("https://blog.example/x")
        self.assertEqual((res["source"], res["suggestion"]["tmdb_id"], res["suggestion"]["notes"]), ("web", 95396, "https://blog.example/x"))
        self.web.add_redirect("https://sho.rt/a", "https://www.imdb.com/title/tt13238346/")
        self.web.add_html("https://www.imdb.com/title/tt13238346/", "<html></html>")
        self.assertEqual(self.resolve("https://sho.rt/a")["source"], "imdb")

    def test_private_and_empty_input(self):
        for bad in ("http://127.0.0.1:1990/pc/api/info", "http://localhost/x", "https://user:pw@example.com/", "", "   "):
            self.assertEqual(self.call("POST", "/resolve", {"url": bad})[0], 400, bad)
        self.assertEqual(self.call("POST", "/resolve", {})[0], 400)
        self.assertEqual(self.web.calls, [])

    def test_title_parsing(self):
        for text, want in (
            ("Past Lives | Official Trailer HD | A24", "Past Lives"),
            ("Interstellar – Trailer 4 – Official Warner Bros.", "Interstellar"),
            ("Official Trailer: Sinners", "Sinners"),
            ("KGF Chapter 2 Trailer|Hindi|Yash", "KGF Chapter 2"),
            ("Severance — Season 2 Official Teaser Trailer | Apple TV+", "Severance"),
            ("Spider-Man: Brand New Day (2026)", "Spider-Man: Brand New Day"),
        ):
            self.assertEqual(movies.title_candidates(text)[0], want, text)
        self.assertEqual(movies.title_candidates("Official Trailer | YouTube"), [])
        self.assertEqual(movies.caption_candidates('watch “Aftersun” tonight'), ["Aftersun"])
        res = self.resolve("(500) Days of Summer (2009)")
        self.assertEqual(res["suggestion"], {"title": "(500) Days of Summer", "year": 2009})


class PosterTests(_Base):
    URL = "https://image.tmdb.org/t/p/w500/abcd1234.jpg"

    def get(self, **qs):
        return self.svc.poster_file({k: [v] for k, v in qs.items()})

    def test_poster_is_fetched_once_and_kept_private(self):
        self.web.add_bytes(self.URL, tp.JPEG, "image/jpeg")
        for _ in range(2):
            self.assertEqual(self.get(path="/abcd1234.jpg"), (200, (tp.JPEG, "image/jpeg")))
        self.assertEqual(len(self.web.calls), 1)
        name, = os.listdir(self.store.posters_dir)
        self.assertEqual(stat.S_IMODE(os.stat(os.path.join(self.store.posters_dir, name)).st_mode), 0o600)

    def test_concurrent_poster_misses_share_download(self):
        self.web.add_bytes(self.URL, tp.JPEG, "image/jpeg")
        waiting = threading.Event()
        started = threading.Event()

        class ObservedFuture(movies.Future):
            def result(self, *args, **kwargs):
                waiting.set()
                return super().result(*args, **kwargs)

        def fetch(*args, **kwargs):
            started.set()
            self.assertTrue(waiting.wait(3))
            return original(*args, **kwargs)

        original = self.svc.fetcher.fetch
        results = []
        with mock.patch.object(movies, "Future", ObservedFuture), mock.patch.object(self.svc.fetcher, "fetch", fetch):
            worker = threading.Thread(target=lambda: results.append(self.get(path="/abcd1234.jpg")))
            worker.start()
            self.assertTrue(started.wait(3))
            results.append(self.get(path="/abcd1234.jpg"))
            worker.join(3)
        self.assertEqual(results, [(200, (tp.JPEG, "image/jpeg"))] * 2)
        self.assertEqual(len(self.web.calls), 1)

    def test_only_tmdb_files_in_known_sizes(self):
        for qs in ({}, {"path": ""}, {"path": "abcd1234.jpg"}, {"path": "/../../etc/passwd"}, {"path": "/a/b.jpg"},
                   {"path": "/abcd1234.svg"}, {"path": "/abcd1234.jpg?x=1"}, {"path": "https://evil.example/abcd.jpg"},
                   {"path": self.URL}, {"path": "/abcd1234.jpg", "size": "original"}, {"path": "/abcd1234.jpg", "size": "../w500"}):
            self.assertEqual(self.get(**qs)[0], 400, qs)
        self.assertEqual(self.web.calls, [])

    def test_bad_upstream_answers_are_not_cached(self):
        self.assertEqual(self.get(path="/abcd1234.jpg")[0], 404)
        self.web.add_bytes(self.URL, b"<html>blocked</html>", "image/jpeg")
        self.assertEqual(self.get(path="/abcd1234.jpg")[0], 502)
        self.assertFalse(os.path.exists(self.store.posters_dir))

    def test_cache_is_pruned_oldest_first(self):
        with mock.patch.object(movies, "POSTER_CACHE_FILES", 10):
            for i in range(11):
                self.web.add_bytes(f"https://image.tmdb.org/t/p/w500/poster{i:02}.jpg", tp.JPEG, "image/jpeg")
                self.assertEqual(self.get(path=f"/poster{i:02}.jpg")[0], 200)
                for e in os.scandir(self.store.posters_dir):
                    st = e.stat()
                    os.utime(e.path, (st.st_atime - 10, st.st_mtime - 10))
            self.assertEqual(len(os.listdir(self.store.posters_dir)), 9)
            before = len(self.web.calls)
            self.get(path="/poster10.jpg")
            self.assertEqual(len(self.web.calls), before)


class HttpMoviesTests(tp.HttpPlacesTests):
    """Runs on the Places HTTP harness: real server, real sessions for both people."""

    def setUp(self):
        super().setUp()
        self.seerr = FakeSeerr()
        self.movies_store = movies.MoviesStore(os.path.join(self.tmp.name, "movies.db"))
        self.addCleanup(self.movies_store.close)
        svc = movies.MoviesService(
            store=self.movies_store, seerr_fn=lambda: self.seerr,
            fetcher=places.SafeFetcher(resolver=tp.fake_resolver(), requester=self.web))
        p = mock.patch.object(pcapi, "MOVIES", svc)
        p.start()
        self.addCleanup(p.stop)

    def test_both_of_us_over_http(self):
        code, res, _ = self.req("GET", "/pc/api/movies/search?q=past+lives", headers=self.amrita)
        self.assertEqual((code, res["results"][0]["tmdb_id"]), (200, 666277))
        code, res, _ = self.req("POST", "/pc/api/movies/resolve", {"tmdb_id": 666277, "media_type": "movie"}, self.amrita)
        code, res, _ = self.req("POST", "/pc/api/movies", res["suggestion"], self.amrita)
        self.assertEqual((code, res["movie"]["added_by"]), (201, "amrita"))
        path = f"/pc/api/movies/{res['movie']['id']}"
        self.assertEqual(self.req("POST", path + "/request-seerr", {}, self.amrita)[0], 200)
        code, res, _ = self.req("PATCH", path, {"status": "watched", "where_watched": "projector", "rating": 5}, self.ayush)
        self.assertEqual((code, res["movie"]["rating_ayush"]), (200, 5))
        self.assertEqual(self.req("PATCH", path, {"rating_ayush": 1}, self.amrita)[0], 403)
        self.assertEqual(self.req("POST", path + "/moments", {"kind": "scene", "text": "the bar"}, self.amrita)[0], 201)
        self.assertEqual(self.req("POST", path + "/comments", {"body": "again?"}, self.ayush)[0], 201)
        self.assertEqual(self.req("DELETE", path + "/comments/1", headers=self.amrita)[0], 403)
        self.assertEqual(self.req("DELETE", path + "/comments/1", headers=self.ayush)[0], 200)
        self.assertEqual(self.req("DELETE", path + "/moments/1", headers=self.ayush)[0], 200)
        code, res, _ = self.req("GET", "/pc/api/movies?status=watched", headers=self.amrita)
        self.assertEqual([m["title"] for m in res["movies"]], ["Past Lives"])
        self.assertEqual(self.req("DELETE", path, headers=self.amrita)[0], 200)

    def test_poster_route(self):
        self.web.add_bytes("https://image.tmdb.org/t/p/w154/abcd1234.jpg", tp.JPEG, "image/jpeg")
        path = "/pc/api/movies/poster?path=%2Fabcd1234.jpg&size=w154"
        code, body, hdrs = self.req("GET", path, headers=self.amrita)
        self.assertEqual((code, body, hdrs["Content-Type"]), (200, tp.JPEG, "image/jpeg"))
        self.assertIn("immutable", hdrs["Cache-Control"])
        self.assertEqual(hdrs["X-Content-Type-Options"], "nosniff")
        self.assertIn(self.req("GET", path)[0], (401, 403))

    def test_movies_need_a_session(self):
        for method, path in (("GET", ""), ("POST", ""), ("PATCH", "/1"), ("DELETE", "/1"), ("GET", "/search?q=a"),
                             ("POST", "/resolve"), ("POST", "/1/request-seerr"), ("POST", "/1/comments")):
            code, _, _ = self.req(method, "/pc/api/movies" + path, {} if method in ("POST", "PATCH") else None)
            self.assertIn(code, (401, 403), (method, path))
        self.assertEqual(self.movies_store.list_all(), [])
        for m in ("GET", "POST", "PATCH", "DELETE"):
            self.assertTrue(auth_users.is_member_allowed_request(m, "/api/movies/3/comments/1"), m)
        self.assertFalse(auth_users.is_member_allowed_request("PUT", "/api/movies/3"))
        self.assertFalse(auth_users.is_member_allowed_request("GET", "/api/moviesx"))


# Inherited Places tests already run in test_places.py.
for _name in dir(tp.HttpPlacesTests):
    if _name.startswith("test_"):
        setattr(HttpMoviesTests, _name, None)
del _name


if __name__ == "__main__":
    unittest.main()
