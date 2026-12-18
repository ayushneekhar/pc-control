import json
import os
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

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import pcapi  # noqa: E402
import watch as watch_mod  # noqa: E402


USER_AYUSH_ID = "9ea4a2cdbf034020a25e837e94e5cfd9"
MOVIE_JF_ID = "0fd194d4f3daad5ab66d833872876366"
MOVIE2_JF_ID = "44728f0a78e7650cac43cca04b1eb84a"
SERIES_JF_ID = "8edc05958b8d815dbf6d194b7c060eca"
SERIES2_JF_ID = "6f5a9cb9cd240155b896c4092b11c7e5"
EP1_JF_ID = "a9458badd27aa583bce4e40a62c31aeb"
EP2_JF_ID = "ae2571f29ffe9c1b45d257a56baa9878"
EP_NEXT_SERIES2_ID = "79ddcac2948204b7f0fd860ec6d930d5"


class FakeUpstreamServer:
    """Multi-purpose local mock HTTP server for Jellyfin, Seerr, Radarr, and Sonarr."""

    def __init__(self):
        # (method, path) -> (code, payload) OR callable(qs, headers, body) -> (code, payload)
        # OR raw tuple ("raw", code, bytes, content_type, extra_headers)
        self.routes = {}
        self.requests = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def _handle(self, method):
                parsed = urllib.parse.urlsplit(self.path)
                qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
                n = int(self.headers.get("Content-Length") or 0)
                raw_body = self.rfile.read(n) if n > 0 else b""
                outer.requests.append((method, parsed.path, qs, dict(self.headers), raw_body))
                entry = outer.routes.get((method, parsed.path))
                if entry is None:
                    code, payload = 404, {"error": f"not mocked: {method} {parsed.path}"}
                elif callable(entry):
                    try:
                        res = entry(qs, self.headers, raw_body)
                    except TypeError:
                        res = entry(qs)
                    if isinstance(res, tuple) and res and res[0] == "raw":
                        _, code, data, ctype, extra = res
                        self.send_response(code)
                        self.send_header("Content-Type", ctype)
                        self.send_header("Content-Length", str(len(data)))
                        for k, v in (extra or {}).items():
                            self.send_header(k, v)
                        self.end_headers()
                        if method != "HEAD":
                            self.wfile.write(data)
                        return
                    code, payload = res
                elif isinstance(entry, tuple) and entry and entry[0] == "raw":
                    _, code, data, ctype, extra = entry
                    self.send_response(code)
                    self.send_header("Content-Type", ctype)
                    self.send_header("Content-Length", str(len(data)))
                    for k, v in (extra or {}).items():
                        self.send_header(k, v)
                    self.end_headers()
                    if method != "HEAD":
                        self.wfile.write(data)
                    return
                else:
                    code, payload = entry
                body = json.dumps(payload).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if method != "HEAD":
                    self.wfile.write(body)

            def do_GET(self):
                self._handle("GET")

            def do_HEAD(self):
                self._handle("HEAD")

            def do_POST(self):
                self._handle("POST")

            def do_DELETE(self):
                self._handle("DELETE")

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.base_url = f"http://127.0.0.1:{self.httpd.server_port}"
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class WatchEndpointsTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

        self.jf_srv = FakeUpstreamServer()
        self.addCleanup(self.jf_srv.close)
        self.seerr_srv = FakeUpstreamServer()
        self.addCleanup(self.seerr_srv.close)
        self.radarr_srv = FakeUpstreamServer()
        self.addCleanup(self.radarr_srv.close)
        self.sonarr_srv = FakeUpstreamServer()
        self.addCleanup(self.sonarr_srv.close)

        self.jf_key_file = os.path.join(self.tmp.name, ".jellyfin-key")
        with open(self.jf_key_file, "w") as f:
            f.write("jf-test-token\n")

        self.seerr_settings = os.path.join(self.tmp.name, "seerr-settings.json")
        with open(self.seerr_settings, "w") as f:
            json.dump({"main": {"apiKey": "seerr-test-key"}}, f)

        self.radarr_conf = os.path.join(self.tmp.name, "radarr.xml")
        with open(self.radarr_conf, "w") as f:
            f.write("<Config><ApiKey>radarrkey123</ApiKey></Config>")

        self.sonarr_conf = os.path.join(self.tmp.name, "sonarr.xml")
        with open(self.sonarr_conf, "w") as f:
            f.write("<Config><ApiKey>sonarrkey456</ApiKey></Config>")

        self.watchlist_file = os.path.join(self.tmp.name, "watchlist.json")

        self.seerr_client = pcapi.SeerrClient(
            url=self.seerr_srv.base_url,
            settings_file=self.seerr_settings,
        )
        self.arr_cfg = {
            "radarr": ("radarr", self.radarr_srv.base_url, self.radarr_conf),
            "tv-sonarr": ("sonarr", self.sonarr_srv.base_url, self.sonarr_conf),
        }
        self.service = watch_mod.WatchService(
            seerr_client_fn=lambda: self.seerr_client,
            jellyfin_url_fn=lambda: self.jf_srv.base_url,
            jellyfin_key_fn=lambda: "jf-test-token",
            arr_config_fn=lambda: self.arr_cfg,
            preferred_user_fn=lambda: "ayush",
            watchlist_store=watch_mod.WatchlistStore(path=self.watchlist_file),
        )

        self._install_default_mocks()

    def _install_default_mocks(self):
        # Jellyfin routes
        self.jf_srv.routes[("GET", "/Users")] = (200, [
            {"Name": "amrita", "Id": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
            {"Name": "ayush", "Id": USER_AYUSH_ID},
        ])
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items")] = (200, {
            "TotalRecordCount": 4,
            "Items": [
                {
                    "Id": MOVIE_JF_ID,
                    "Name": "Once Upon a Time in... Hollywood",
                    "Type": "Movie",
                    "ProductionYear": 2019,
                    "CommunityRating": 7.6,
                    "Overview": "A faded television actor and his stunt double.",
                    "Genres": ["Comedy", "Drama"],
                    "ProviderIds": {"Tmdb": "466272"},
                    "BackdropImageTags": ["bd1"],
                },
                {
                    "Id": MOVIE2_JF_ID,
                    "Name": "Primetime",
                    "Type": "Movie",
                    "ProductionYear": 2026,
                    "CommunityRating": 6.7,
                    "Overview": "An investigative thriller.",
                    "Genres": ["Thriller"],
                    "ProviderIds": {"Tmdb": "1375441"},
                    "BackdropImageTags": ["bd2"],
                },
                {
                    "Id": SERIES_JF_ID,
                    "Name": "Slow Horses",
                    "Type": "Series",
                    "ProductionYear": 2022,
                    "CommunityRating": 8.2,
                    "Overview": "A team of British intelligence agents.",
                    "Genres": ["Drama", "Thriller"],
                    "ProviderIds": {"Tmdb": "95480"},
                    "BackdropImageTags": ["bd3"],
                },
                {
                    "Id": SERIES2_JF_ID,
                    "Name": "Insomniacs After School",
                    "Type": "Series",
                    "ProductionYear": 2023,
                    "CommunityRating": 8.0,
                    "Overview": "Two insomniac teens meet in an observatory.",
                    "Genres": ["Animation"],
                    "ProviderIds": {"Tmdb": "155440"},
                    "BackdropImageTags": ["bd4"],
                },
            ],
        })
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/Resume")] = (200, {
            "Items": [
                {
                    "Id": MOVIE_JF_ID,
                    "Name": "Once Upon a Time in... Hollywood",
                    "Type": "Movie",
                    "ProductionYear": 2019,
                    "RunTimeTicks": 96_000_000_000,
                    "ProviderIds": {"Tmdb": "466272"},
                    "BackdropImageTags": ["bd1"],
                    "UserData": {"PlaybackPositionTicks": 36_000_000_000, "PlayedPercentage": 37.5},
                },
                {
                    "Id": EP1_JF_ID,
                    "Name": "Failure's Contagious",
                    "Type": "Episode",
                    "SeriesName": "Slow Horses",
                    "SeriesId": SERIES_JF_ID,
                    "ParentIndexNumber": 1,
                    "IndexNumber": 1,
                    "ProductionYear": 2022,
                    "RunTimeTicks": 30_000_000_000,
                    "ProviderIds": {"Tmdb": "1984483"},  # Episode TMDB ID (must map to Series TMDB 95480!)
                    "ImageTags": {"Primary": "ep1img"},
                    "UserData": {"PlaybackPositionTicks": 15_000_000_000, "PlayedPercentage": 50.0},
                },
            ],
        })
        self.jf_srv.routes[("GET", "/Shows/NextUp")] = (200, {
            "Items": [
                # Duplicate series (Slow Horses) should be deduped against Resume!
                {
                    "Id": EP2_JF_ID,
                    "Name": "Work Drinks",
                    "Type": "Episode",
                    "SeriesName": "Slow Horses",
                    "SeriesId": SERIES_JF_ID,
                    "ParentIndexNumber": 1,
                    "IndexNumber": 2,
                    "RunTimeTicks": 28_000_000_000,
                    "UserData": {"PlaybackPositionTicks": 0},
                },
                # Different series (Insomniacs) should be included as Next Up!
                {
                    "Id": EP_NEXT_SERIES2_ID,
                    "Name": "Canopus",
                    "Type": "Episode",
                    "SeriesName": "Insomniacs After School",
                    "SeriesId": SERIES2_JF_ID,
                    "ParentIndexNumber": 1,
                    "IndexNumber": 5,
                    "RunTimeTicks": 14_400_000_000,
                    "ParentBackdropItemId": SERIES2_JF_ID,
                    "UserData": {"PlaybackPositionTicks": 0},
                },
            ],
        })
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/Latest")] = (200, [
            {
                "Id": MOVIE2_JF_ID,
                "Name": "Primetime",
                "Type": "Movie",
                "ProductionYear": 2026,
                "CommunityRating": 6.7,
                "Overview": "An investigative thriller.",
                "ProviderIds": {"Tmdb": "1375441"},
                "BackdropImageTags": ["bd2"],
            },
        ])
        self.jf_srv.routes[("GET", f"/Shows/{SERIES_JF_ID}/Episodes")] = (200, {
            "Items": [
                {
                    "Id": EP1_JF_ID,
                    "Name": "Failure's Contagious",
                    "ParentIndexNumber": 1,
                    "IndexNumber": 1,
                    "RunTimeTicks": 31_800_000_000,
                    "UserData": {"Played": True, "PlaybackPositionTicks": 0, "PlayedPercentage": 0.0},
                },
                {
                    "Id": EP2_JF_ID,
                    "Name": "Work Drinks",
                    "ParentIndexNumber": 1,
                    "IndexNumber": 2,
                    "RunTimeTicks": 27_000_000_000,
                    "UserData": {"Played": False, "PlaybackPositionTicks": 13_500_000_000, "PlayedPercentage": 50.0},
                },
            ],
        })

        # Seerr routes
        def seerr_list(items):
            return (200, {"page": 1, "totalPages": 3, "totalResults": len(items), "results": items})

        self.seerr_srv.routes[("GET", "/api/v1/discover/trending")] = seerr_list([
            {
                "id": 466272,
                "mediaType": "movie",
                "title": "Once Upon a Time in... Hollywood",
                "releaseDate": "2019-07-24",
                "posterPath": "/hollywood.jpg",
                "backdropPath": "/hollywood-bd.jpg",
                "voteAverage": 7.5,
                "overview": "Hollywood story.",
                "mediaInfo": {"status": 5},
            },
            {
                "id": 696506,
                "mediaType": "movie",
                "title": "Mickey 17",
                "releaseDate": "2025-03-07",
                "posterPath": "/mickey.jpg",
                "backdropPath": "/mickey-bd.jpg",
                "voteAverage": 7.1,
                "overview": "An expendable employee.",
                "mediaInfo": {"status": 3},
            },
        ])
        self.seerr_srv.routes[("GET", "/api/v1/discover/movies")] = seerr_list([
            {
                "id": 696506,
                "mediaType": "movie",
                "title": "Mickey 17",
                "releaseDate": "2025-03-07",
                "posterPath": "/mickey.jpg",
                "voteAverage": 7.1,
            },
        ])
        self.seerr_srv.routes[("GET", "/api/v1/discover/tv")] = seerr_list([
            {
                "id": 95480,
                "mediaType": "tv",
                "name": "Slow Horses",
                "firstAirDate": "2022-04-01",
                "posterPath": "/slow.jpg",
                "voteAverage": 8.2,
            },
        ])
        self.seerr_srv.routes[("GET", "/api/v1/discover/movies/upcoming")] = seerr_list([
            {
                "id": 9991,
                "mediaType": "movie",
                "title": "Future Film",
                "releaseDate": "2027-01-15",
                "posterPath": "/future.jpg",
            },
        ])
        self.seerr_srv.routes[("GET", "/api/v1/discover/movies/genre/878")] = seerr_list([
            {"id": 696506, "mediaType": "movie", "title": "Mickey 17", "posterPath": "/mickey.jpg"},
        ])
        self.seerr_srv.routes[("GET", "/api/v1/discover/movies/genre/35")] = seerr_list([
            {"id": 466272, "mediaType": "movie", "title": "Once Upon a Time in... Hollywood", "posterPath": "/h.jpg"},
        ])
        self.seerr_srv.routes[("GET", "/api/v1/discover/tv/network/213")] = seerr_list([
            {"id": 66732, "mediaType": "tv", "name": "Stranger Things", "posterPath": "/st.jpg"},
        ])
        self.seerr_srv.routes[("GET", "/api/v1/discover/tv/network/49")] = seerr_list([
            {"id": 1399, "mediaType": "tv", "name": "Game of Thrones", "posterPath": "/got.jpg"},
        ])
        self.seerr_srv.routes[("GET", "/api/v1/discover/tv/network/2552")] = seerr_list([
            {"id": 95480, "mediaType": "tv", "name": "Slow Horses", "posterPath": "/slow.jpg"},
        ])
        self.seerr_srv.routes[("GET", "/api/v1/genres/movie")] = (200, [
            {"id": 28, "name": "Action"},
            {"id": 878, "name": "Science Fiction"},
        ])
        self.seerr_srv.routes[("GET", "/api/v1/genres/tv")] = (200, [
            {"id": 18, "name": "Drama"},
            {"id": 16, "name": "Animation"},
        ])
        self.seerr_srv.routes[("GET", "/api/v1/tv/95480/season/1")] = (200, {
            "seasonNumber": 1,
            "name": "Season 1",
            "overview": "First season.",
            "episodes": [
                {
                    "episodeNumber": 1,
                    "seasonNumber": 1,
                    "name": "Failure's Contagious",
                    "overview": "River screws up a training mission.",
                    "airDate": "2022-04-01",
                    "stillPath": "/ep1.jpg",
                    "voteAverage": 8.0,
                },
                {
                    "episodeNumber": 2,
                    "seasonNumber": 1,
                    "name": "Work Drinks",
                    "overview": "Jackson Lamb investigates.",
                    "airDate": "2022-04-01",
                    "stillPath": "/ep2.jpg",
                    "voteAverage": 8.1,
                },
                {
                    "episodeNumber": 3,
                    "seasonNumber": 1,
                    "name": "Bad Tradecraft",
                    "overview": "Not yet in Jellyfin.",
                    "airDate": "2022-04-08",
                    "stillPath": "/ep3.jpg",
                    "voteAverage": 8.4,
                },
            ],
        })

        # Radarr & Sonarr queues
        self.radarr_srv.routes[("GET", "/api/v3/queue")] = (200, {
            "records": [
                {
                    "size": 10_000_000_000,
                    "sizeleft": 7_500_000_000,
                    "status": "downloading",
                    "trackedDownloadState": "downloading",
                    "timeleft": "00:35:00",
                    "movie": {
                        "tmdbId": 696506,
                        "title": "Mickey 17",
                        "year": 2025,
                        "images": [
                            {"coverType": "poster", "remoteUrl": "https://image.tmdb.org/t/p/original/mickey.jpg"},
                        ],
                    },
                },
            ],
        })
        self.sonarr_srv.routes[("GET", "/api/v3/queue")] = (200, {
            "records": [
                {
                    "size": 2_000_000_000,
                    "sizeleft": 1_000_000_000,
                    "status": "downloading",
                    "trackedDownloadState": "downloading",
                    "timeleft": "00:10:00",
                    "series": {"tmdbId": 95480, "title": "Slow Horses", "year": 2022, "images": []},
                    "episode": {"seasonNumber": 2, "episodeNumber": 1},
                },
                {
                    "size": 2_000_000_000,
                    "sizeleft": 500_000_000,
                    "status": "downloading",
                    "trackedDownloadState": "downloading",
                    "timeleft": "00:20:00",
                    "series": {"tmdbId": 95480, "title": "Slow Horses", "year": 2022, "images": []},
                    "episode": {"seasonNumber": 2, "episodeNumber": 2},
                },
            ],
        })

    def test_watch_home_aggregates_all_sections_and_dedupes_continue_watching(self):
        code, data = self.service.home(force_refresh=True)
        self.assertEqual(code, 200)
        self.assertEqual(data["degraded"], [])
        self.assertEqual(data["libraryCount"], 4)

        # Hero prefers available Jellyfin item with backdrop & overview
        self.assertIsNotNone(data["hero"])
        self.assertEqual(data["hero"]["id"], 1375441)
        self.assertEqual(data["hero"]["status"], "available")
        self.assertIn("/pc/api/jellyfin/image/", data["hero"]["backdrop"])

        # Continue Watching merges Resume + NextUp and dedupes Slow Horses by seriesId
        cw = data["continueWatching"]
        self.assertEqual(len(cw), 3)
        self.assertEqual(cw[0]["title"], "Once Upon a Time in... Hollywood")
        self.assertEqual(cw[0]["progressPct"], 37.5)
        self.assertEqual(cw[0]["id"], 466272)

        # Slow Horses resume episode must carry SERIES TMDB ID (95480), not episode TMDB ID!
        self.assertEqual(cw[1]["title"], "Slow Horses")
        self.assertEqual(cw[1]["id"], 95480)
        self.assertEqual(cw[1]["episodeLabel"], "S1 · E1")
        self.assertEqual(cw[1]["jellyfinItemId"], EP1_JF_ID)
        self.assertFalse(cw[1]["isNextUp"])

        # Insomniacs Next Up included
        self.assertEqual(cw[2]["title"], "Insomniacs After School")
        self.assertEqual(cw[2]["id"], 155440)
        self.assertEqual(cw[2]["episodeLabel"], "S1 · E5")
        self.assertTrue(cw[2]["isNextUp"])

        # Active downloads included & Sonarr multi-episode aggregated
        dls = {d["tmdbId"]: d for d in data["downloads"]}
        self.assertIn(696506, dls)
        self.assertEqual(dls[696506]["percent"], 25.0)
        self.assertEqual(dls[696506]["eta"], "35m")
        self.assertEqual(dls[696506]["poster"], "https://image.tmdb.org/t/p/w300/mickey.jpg")
        self.assertIn(95480, dls)
        self.assertEqual(dls[95480]["episodeLabel"], "2 episodes")
        self.assertEqual(dls[95480]["percent"], 62.5)
        self.assertEqual(dls[95480]["eta"], "20m")

        # Rails populated & Slow Horses enriched as available from Jellyfin library index
        rail_ids = [r["id"] for r in data["rails"]]
        self.assertIn("trending", rail_ids)
        self.assertIn("popular_movies", rail_ids)
        self.assertIn("popular_tv", rail_ids)
        self.assertIn("network_netflix", rail_ids)
        tv_rail = next(r for r in data["rails"] if r["id"] == "popular_tv")
        self.assertEqual(tv_rail["items"][0]["status"], "available")
        self.assertEqual(tv_rail["items"][0]["jellyfinItemId"], SERIES_JF_ID)

    def test_watch_home_graceful_degradation_when_jellyfin_down(self):
        self.jf_srv.routes.clear()  # All Jellyfin requests return 404 -> URLError/HTTPError
        code, data = self.service.home(force_refresh=True)
        self.assertEqual(code, 200)
        self.assertIn("jellyfin", data["degraded"])
        self.assertEqual(data["continueWatching"], [])
        self.assertEqual(data["recentlyAdded"], [])
        # Hero falls back cleanly to Trending!
        self.assertIsNotNone(data["hero"])
        self.assertEqual(data["hero"]["id"], 466272)
        self.assertGreater(len(data["rails"]), 0)

    def test_watchlist_toggle_persists_and_enriches_availability(self):
        # Add movie that IS in Jellyfin library
        code, res = self.service.update_watchlist({
            "id": 466272,
            "mediaType": "movie",
            "title": "Once Upon a Time in... Hollywood",
            "year": 2019,
            "poster": "https://image.tmdb.org/t/p/w300/hollywood.jpg",
        })
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertTrue(res["inWatchlist"])
        self.assertEqual(res["count"], 1)
        self.assertIn("movie:466272", res["ids"])

        # Discover watchlist returns enriched available status + jellyfinItemId
        code, disc = self.service.discover(category="watchlist")
        self.assertEqual(code, 200)
        self.assertEqual(len(disc["items"]), 1)
        self.assertEqual(disc["items"][0]["status"], "available")
        self.assertEqual(disc["items"][0]["jellyfinItemId"], MOVIE_JF_ID)
        self.assertTrue(disc["items"][0]["inWatchlist"])

        # Toggle again removes it
        code, res2 = self.service.update_watchlist({"id": 466272, "mediaType": "movie"})
        self.assertEqual(code, 200)
        self.assertFalse(res2["inWatchlist"])
        self.assertEqual(res2["count"], 0)

    def test_discover_library_and_movies_and_invalid_category(self):
        code, lib = self.service.discover(category="library", sort="title")
        self.assertEqual(code, 200)
        self.assertEqual(lib["category"], "library")
        self.assertEqual(len(lib["items"]), 4)
        self.assertTrue(all(x["status"] == "available" for x in lib["items"]))

        code, movies = self.service.discover(category="movies", page=1)
        self.assertEqual(code, 200)
        self.assertEqual(len(movies["items"]), 1)
        self.assertEqual(len(movies["genres"]), 2)

        code, bad = self.service.discover(category="unknown_cat")
        self.assertEqual(code, 400)
        self.assertIn("error", bad)

    def test_episodes_merges_seerr_metadata_with_jellyfin_availability_and_progress(self):
        code, res = self.service.episodes(95480, 1)
        self.assertEqual(code, 200)
        self.assertEqual(res["seriesJellyfinId"], SERIES_JF_ID)
        self.assertEqual(res["availableCount"], 2)
        self.assertEqual(res["totalCount"], 3)

        eps = res["episodes"]
        self.assertEqual(len(eps), 3)
        # Ep 1: available + watched
        self.assertTrue(eps[0]["available"])
        self.assertTrue(eps[0]["played"])
        self.assertEqual(eps[0]["jellyfinItemId"], EP1_JF_ID)
        self.assertEqual(eps[0]["runtimeMinutes"], 53)
        # Ep 2: available + 50% progress
        self.assertTrue(eps[1]["available"])
        self.assertFalse(eps[1]["played"])
        self.assertEqual(eps[1]["progressPct"], 50.0)
        self.assertEqual(eps[1]["positionTicks"], 13_500_000_000)
        # Ep 3: not in Jellyfin yet
        self.assertFalse(eps[2]["available"])
        self.assertIsNone(eps[2]["jellyfinItemId"])

    def test_episodes_validation_errors(self):
        code, _ = self.service.episodes("", "1")
        self.assertEqual(code, 400)
        code, _ = self.service.episodes("95480", "-1")
        self.assertEqual(code, 400)

    def test_downloads_filter_by_tmdb_and_media_type(self):
        code, all_dl = self.service.downloads()
        self.assertEqual(code, 200)
        self.assertEqual(len(all_dl["items"]), 2)

        code, one = self.service.downloads(tmdb_id_raw="696506", media_type_raw="movie")
        self.assertEqual(code, 200)
        self.assertEqual(len(one["items"]), 1)
        self.assertEqual(one["items"][0]["title"], "Mickey 17")

    def test_watch_http_auth_middleware_tailscale_and_api_token(self):
        srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        port = srv.server_port
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)

        with mock.patch.object(pcapi, "_watch_service", return_value=self.service), \
             mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayush@example.com"}), \
             mock.patch.object(pcapi, "ALLOW_UNAUTH_LOCAL", False), \
             mock.patch.object(pcapi, "api_token_authorized", side_effect=lambda h: h.get("Authorization") == "Bearer test-api-tok"):
            # 1. Unauthorized -> 403
            req_unauth = urllib.request.Request(f"http://127.0.0.1:{port}/pc/api/watch/downloads")
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(req_unauth, timeout=5)
            self.assertEqual(ctx.exception.code, 403)

            # 2. Tailscale header -> 200
            req_ts = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/downloads",
                headers={"Tailscale-User-Login": "ayush@example.com"},
            )
            with urllib.request.urlopen(req_ts, timeout=5) as r:
                self.assertEqual(r.status, 200)
                body = json.loads(r.read())
                self.assertEqual(len(body["items"]), 2)

            # 3. Bearer API token -> 200
            req_tok = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/downloads",
                headers={"Authorization": "Bearer test-api-tok"},
            )
            with urllib.request.urlopen(req_tok, timeout=5) as r:
                self.assertEqual(r.status, 200)
                body = json.loads(r.read())
                self.assertEqual(len(body["items"]), 2)

    def _install_phase2_mocks(self):
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{EP1_JF_ID}")] = (200, {
            "Id": EP1_JF_ID,
            "Name": "Failure's Contagious",
            "Type": "Episode",
            "SeriesName": "Slow Horses",
            "SeriesId": SERIES_JF_ID,
            "ParentIndexNumber": 1,
            "IndexNumber": 1,
            "RunTimeTicks": 30_000_000_000,
            "ImageTags": {"Primary": "ep1img"},
            "UserData": {"PlaybackPositionTicks": 12_000_000_000},
            "Chapters": [
                {"Name": "Intro", "StartPositionTicks": 0},
                {"Name": "Main", "StartPositionTicks": 900_000_000},
            ],
            "MediaSources": [
                {
                    "Id": EP1_JF_ID,
                    "Container": "mkv",
                    "Size": 901_057_713,
                    "Path": "/media/Shows/Slow Horses/Slow.Horses.S01E01.mkv",
                    "RunTimeTicks": 30_000_000_000,
                    "MediaStreams": [
                        {"Index": 0, "Type": "Video", "Codec": "hevc", "DisplayTitle": "1080p HEVC"},
                        {"Index": 1, "Type": "Audio", "Codec": "aac", "Language": "eng", "DisplayTitle": "English AAC 5.1", "Channels": 6, "IsDefault": True},
                        {"Index": 2, "Type": "Audio", "Codec": "opus", "Language": "jpn", "DisplayTitle": "Japanese Opus 2.0", "Channels": 2, "IsDefault": False},
                        {"Index": 3, "Type": "Subtitle", "Codec": "subrip", "Language": "eng", "DisplayTitle": "English SRT", "IsExternal": True, "IsDefault": True, "IsTextSubtitleStream": True},
                        {"Index": 4, "Type": "Subtitle", "Codec": "pgssub", "Language": "eng", "DisplayTitle": "PGS Bitmap", "IsExternal": False, "IsTextSubtitleStream": False},
                    ],
                },
            ],
        })
        self.jf_srv.routes[("POST", f"/Items/{EP1_JF_ID}/PlaybackInfo")] = (200, {
            "PlaySessionId": "playsess123",
            "MediaSources": [
                {
                    "Id": EP1_JF_ID,
                    "Container": "mkv",
                    "Size": 901_057_713,
                    "RunTimeTicks": 30_000_000_000,
                    "MediaStreams": [
                        {"Index": 0, "Type": "Video", "Codec": "hevc"},
                        {"Index": 1, "Type": "Audio", "Codec": "aac", "Language": "eng", "DisplayTitle": "English AAC 5.1", "Channels": 6, "IsDefault": True},
                        {"Index": 2, "Type": "Audio", "Codec": "opus", "Language": "jpn", "DisplayTitle": "Japanese Opus 2.0", "Channels": 2, "IsDefault": False},
                        {"Index": 3, "Type": "Subtitle", "Codec": "subrip", "Language": "eng", "DisplayTitle": "English SRT", "IsExternal": True, "IsDefault": True, "IsTextSubtitleStream": True},
                        {"Index": 4, "Type": "Subtitle", "Codec": "pgssub", "Language": "eng", "DisplayTitle": "PGS Bitmap", "IsExternal": False, "IsTextSubtitleStream": False},
                    ],
                },
            ],
        })
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{MOVIE_JF_ID}")] = (200, {
            "Id": MOVIE_JF_ID,
            "Name": "Once Upon a Time in... Hollywood",
            "Type": "Movie",
            "ProductionYear": 2019,
            "RunTimeTicks": 96_000_000_000,
            "BackdropImageTags": ["bd1"],
            "ProviderIds": {"Tmdb": "466272"},
            "UserData": {"PlaybackPositionTicks": 36_000_000_000},
            "MediaSources": [
                {
                    "Id": MOVIE_JF_ID,
                    "Container": "mp4",
                    "Size": 2_500_000_000,
                    "Path": "/media/Movies/Once.Upon.a.Time.mp4",
                    "MediaStreams": [
                        {"Index": 0, "Type": "Video", "Codec": "h264"},
                        {"Index": 1, "Type": "Audio", "Codec": "aac", "Language": "eng", "DisplayTitle": "English Stereo", "Channels": 2, "IsDefault": True},
                    ],
                },
            ],
        })
        self.jf_srv.routes[("POST", f"/Items/{MOVIE_JF_ID}/PlaybackInfo")] = (200, {
            "PlaySessionId": "moviesess456",
            "MediaSources": [
                {
                    "Id": MOVIE_JF_ID,
                    "Container": "mp4",
                    "Size": 2_500_000_000,
                    "MediaStreams": [
                        {"Index": 0, "Type": "Video", "Codec": "h264"},
                        {"Index": 1, "Type": "Audio", "Codec": "aac", "Language": "eng", "DisplayTitle": "English Stereo", "Channels": 2, "IsDefault": True},
                    ],
                },
            ],
        })
        self.jf_srv.routes[("POST", "/Sessions/Playing")] = (200, {})
        self.jf_srv.routes[("POST", "/Sessions/Playing/Progress")] = (200, {})
        self.jf_srv.routes[("POST", "/Sessions/Playing/Stopped")] = (200, {})
        self.jf_srv.routes[("POST", f"/Users/{USER_AYUSH_ID}/Items/{EP1_JF_ID}/UserData")] = (200, {})
        self.jf_srv.routes[("POST", f"/Users/{USER_AYUSH_ID}/PlayedItems/{EP1_JF_ID}")] = (200, {})
        self.jf_srv.routes[("DELETE", "/Videos/ActiveEncodings")] = (200, {})

        # HLS master playlist containing an ApiKey param that must be stripped
        m3u8_body = (
            "#EXTM3U\n"
            "#EXT-X-STREAM-INF:BANDWIDTH=4000000\n"
            "main.m3u8?MediaSourceId=abc&ApiKey=SUPERSECRET123&PlaySessionId=playsess123\n"
            '#EXT-X-IMAGE-STREAM-INF:URI="Trickplay/320/tiles.m3u8?MediaSourceId=abc&ApiKey=SUPERSECRET123"\n'
        ).encode("utf-8")
        self.jf_srv.routes[("GET", f"/videos/{EP1_JF_ID}/master.m3u8")] = (
            "raw", 200, m3u8_body, "application/x-mpegURL", {}
        )

        # Direct stream & download supporting HTTP Range
        sample_video = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"

        def _range_video(qs, headers, body):
            rng = headers.get("Range") or ""
            if rng.startswith("bytes="):
                spec = rng[6:].split(",")[0]
                s_str, _, e_str = spec.partition("-")
                start = int(s_str) if s_str else 0
                end = int(e_str) if e_str else len(sample_video) - 1
                chunk = sample_video[start:end + 1]
                return (
                    "raw",
                    206,
                    chunk,
                    "video/x-matroska",
                    {
                        "Content-Range": f"bytes {start}-{start + len(chunk) - 1}/{len(sample_video)}",
                        "Accept-Ranges": "bytes",
                    },
                )
            return ("raw", 200, sample_video, "video/x-matroska", {"Accept-Ranges": "bytes"})

        self.jf_srv.routes[("GET", f"/Videos/{EP1_JF_ID}/stream")] = _range_video
        self.jf_srv.routes[("HEAD", f"/Videos/{EP1_JF_ID}/stream")] = _range_video
        self.jf_srv.routes[("GET", f"/Videos/{EP1_JF_ID}/{EP1_JF_ID}/Subtitles/3/0/Stream.vtt")] = (
            "raw",
            200,
            b"WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHello world\n",
            "text/vtt",
            {},
        )

    def test_playback_info_episode_returns_tracks_chapters_qualities_and_next_episode(self):
        self._install_phase2_mocks()
        code, data = self.service.playback_info({"jellyfinItemId": EP1_JF_ID, "maxBitrate": 8_000_000})
        self.assertEqual(code, 200)
        self.assertEqual(data["jellyfinItemId"], EP1_JF_ID)
        self.assertEqual(data["mediaSourceId"], EP1_JF_ID)
        self.assertEqual(data["playSessionId"], "playsess123")
        self.assertEqual(data["title"], "Slow Horses")
        self.assertEqual(data["subtitle"], "S1 · E1 · Failure's Contagious")
        self.assertEqual(data["mediaType"], "episode")
        self.assertEqual(data["tmdbId"], 95480)
        self.assertEqual(data["seriesId"], SERIES_JF_ID)
        self.assertEqual(data["resumePositionTicks"], 12_000_000_000)
        self.assertEqual(data["runtimeTicks"], 30_000_000_000)
        self.assertIn("/pc/api/watch/stream/", data["hlsUrl"])
        self.assertIn("/pc/api/watch/stream/", data["directStreamUrl"])
        self.assertNotIn("jf-test-token", json.dumps(data))

        # Quality options
        q_ids = [q["id"] for q in data["qualityOptions"]]
        self.assertEqual(q_ids, ["original", "1080p", "720p", "480p"])
        self.assertFalse(data["qualityOptions"][0]["isHls"])
        self.assertTrue(data["qualityOptions"][1]["isHls"])

        # Audio tracks
        self.assertEqual(len(data["audioTracks"]), 2)
        self.assertEqual(data["audioTracks"][0]["language"], "eng")
        self.assertEqual(data["audioTracks"][1]["language"], "jpn")

        # Subtitle tracks (bitmap PGS filtered out; text SRT exposed as WebVTT proxy)
        self.assertEqual(len(data["subtitleTracks"]), 1)
        self.assertEqual(
            data["subtitleTracks"][0]["deliveryUrl"],
            f"/pc/api/watch/subtitles/{EP1_JF_ID}/{EP1_JF_ID}/3.vtt",
        )

        # Chapters & Next Episode
        self.assertEqual(len(data["chapters"]), 2)
        self.assertIsNotNone(data["nextEpisode"])
        self.assertEqual(data["nextEpisode"]["jellyfinItemId"], EP2_JF_ID)
        self.assertEqual(data["nextEpisode"]["seasonNumber"], 1)
        self.assertEqual(data["nextEpisode"]["episodeNumber"], 2)

    def test_playback_info_resolves_by_tmdb_movie_and_tv(self):
        self._install_phase2_mocks()
        code, mv = self.service.playback_info({"tmdbId": 466272, "mediaType": "movie"})
        self.assertEqual(code, 200)
        self.assertEqual(mv["jellyfinItemId"], MOVIE_JF_ID)
        self.assertEqual(mv["mediaType"], "movie")
        self.assertEqual(mv["recommendedQualityId"], "original")

        code, ep = self.service.playback_info({"tmdbId": 95480, "mediaType": "tv", "season": 1, "episode": 1})
        self.assertEqual(code, 200)
        self.assertEqual(ep["jellyfinItemId"], EP1_JF_ID)

    def test_explicit_end_and_back_in_credits_use_exact_positions(self):
        self._install_phase2_mocks()
        path = f"/UserItems/{EP1_JF_ID}/UserData"
        self.jf_srv.routes[("POST", path)] = (200, {})
        for ended, expected in [(False, 950), (True, 1000)]:
            code, result = self.service.report_progress({
                "event": "stop", "jellyfinItemId": EP1_JF_ID, "completed": ended,
                "positionTicks": 950, "runtimeTicks": 1000,
            })
            self.assertEqual(code, 200)
            self.assertEqual(result["markedPlayed"], ended)
            stopped = [r for r in self.jf_srv.requests if r[1] == "/Sessions/Playing/Stopped"][-1]
            self.assertEqual(json.loads(stopped[-1])["PositionTicks"], expected)
            update = [r for r in self.jf_srv.requests if r[1] == path][-1]
            self.assertEqual(update[2]["userId"], [USER_AYUSH_ID])
            self.assertEqual(json.loads(update[-1]), {
                "Played": ended, "PlaybackPositionTicks": 0 if ended else expected,
            })

    def test_home_in_flight_cannot_repopulate_cache_after_stop(self):
        self._install_phase2_mocks()
        def stop_during_home(*args):
            code, _ = self.service.report_progress({
                "event": "stop", "jellyfinItemId": EP1_JF_ID, "positionTicks": 123,
            })
            self.assertEqual(code, 200)
            return []

        with mock.patch.object(self.service, "_enrich_rails", side_effect=stop_during_home):
            self.assertEqual(self.service.home(force_refresh=True)[0], 200)
        self.assertIsNone(self.service._home_cache[1])

    def test_merge_episode_played_clears_stale_resume_position_and_stop_clears_tv_meta_cache(self):
        merged = self.service._merge_episode(
            season_num=1,
            ep_num=1,
            seerr_ep={"name": "Pilot"},
            jf_ep={
                "Id": EP1_JF_ID,
                "Name": "Pilot",
                "RunTimeTicks": 30_000_000_000,
                "UserData": {
                    "Played": True,
                    "PlaybackPositionTicks": 18_000_000_000,
                    "PlayedPercentage": 60.0,
                },
            },
            series_jf_id=None,
        )
        self.assertTrue(merged["played"])
        self.assertEqual(merged["positionTicks"], 0)
        self.assertEqual(merged["progressPct"], 0.0)

        self._install_phase2_mocks()
        base_key = self.service._jellyfin_url_fn().rstrip("/")
        self.service._tv_meta_cache[(base_key, EP1_JF_ID, "", "")] = (time.time(), {"id": EP1_JF_ID})
        code, _ = self.service.report_progress({
            "event": "stop",
            "jellyfinItemId": EP1_JF_ID,
            "positionTicks": 420_000_000,
            "runtimeTicks": 30_000_000_000,
            "completed": False,
        })
        self.assertEqual(code, 200)
        self.assertEqual(self.service._tv_meta_cache, {})

    def test_progress_forwards_to_jellyfin_marks_played_and_invalidates_cache(self):
        self._install_phase2_mocks()
        # Prime home cache
        c0, _ = self.service.home(force_refresh=True)
        self.assertEqual(c0, 200)
        self.assertIsNotNone(self.service._home_cache[1])

        c1, r1 = self.service.report_progress({
            "jellyfinItemId": EP1_JF_ID,
            "mediaSourceId": EP1_JF_ID,
            "playSessionId": "playsess123",
            "positionTicks": 5_000_000_000,
            "runtimeTicks": 30_000_000_000,
            "event": "start",
            "isPaused": False,
        })
        self.assertEqual(c1, 200)
        self.assertTrue(r1["ok"])
        self.assertFalse(r1["markedPlayed"])

        c2, r2 = self.service.report_progress({
            "jellyfinItemId": EP1_JF_ID,
            "mediaSourceId": EP1_JF_ID,
            "playSessionId": "playsess123",
            "positionTicks": 28_000_000_000,
            "runtimeTicks": 30_000_000_000,
            "event": "stop",
            "isPaused": False,
        })
        self.assertEqual(c2, 200)
        self.assertTrue(r2["markedPlayed"])
        # Home cache invalidated on stop!
        self.assertIsNone(self.service._home_cache[1])

        paths = [(m, p) for m, p, *_ in self.jf_srv.requests]
        self.assertIn(("POST", "/Sessions/Playing"), paths)
        self.assertIn(("POST", "/Sessions/Playing/Stopped"), paths)
        self.assertIn(("POST", f"/Users/{USER_AYUSH_ID}/PlayedItems/{EP1_JF_ID}"), paths)
        self.assertIn(("DELETE", "/Videos/ActiveEncodings"), paths)

    def test_lan_detection(self):
        with mock.patch.object(watch_mod, "_lan_cache", (0, None)), mock.patch.object(watch_mod.socket, "socket") as factory:
            sock = factory.return_value.__enter__.return_value
            for address in ("192.168.1.2", "10.1.2.3", "172.31.4.5", "100.64.0.1", "127.0.0.1", "8.8.8.8"):
                watch_mod._lan_cache = (0, None)
                sock.getsockname.return_value = (address, 1234)
                self.assertEqual(watch_mod.lan_ipv4(), address if address.startswith(("192.", "10.", "172.")) else None)
            sock.getsockname.return_value = ("10.1.1.1", 1)
            self.assertIsNone(watch_mod.lan_ipv4())

    def test_lan_metadata(self):
        self._install_phase2_mocks()
        self.jf_srv.routes[("GET", "/System/Info/Public")] = (200, {"Id": "home"})
        with mock.patch.object(watch_mod, "lan_ipv4", return_value="192.168.1.2"), mock.patch.object(
            self.service, "get_user_access_token", return_value="user-token"):
            for status, info in (self.service.download_info(jellyfin_item_id_raw=EP1_JF_ID),
                                 self.service.playback_info({"jellyfinItemId": EP1_JF_ID})):
                self.assertEqual(status, 200)
                base = self.jf_srv.base_url.replace("127.0.0.1", "192.168.1.2")
                self.assertEqual(info["lanBaseUrl"], base)
                self.assertEqual(info["lanDirectUrl"], f"{base}/Videos/{EP1_JF_ID}/stream?mediaSourceId={EP1_JF_ID}&static=true")
                self.assertEqual(info["lanToken"], "user-token")

    def test_download_info_returns_metadata_url_and_subtitles(self):
        self._install_phase2_mocks()
        code, info = self.service.download_info(jellyfin_item_id_raw=EP1_JF_ID)
        self.assertEqual(code, 200)
        self.assertEqual(info["jellyfinItemId"], EP1_JF_ID)
        self.assertEqual(info["fileName"], "Slow.Horses.S01E01.mkv")
        self.assertEqual(info["sizeBytes"], 901_057_713)
        self.assertEqual(info["mimeType"], "video/x-matroska")
        self.assertEqual(info["downloadUrl"], f"/pc/api/watch/download/{EP1_JF_ID}?mediaSourceId={EP1_JF_ID}")
        self.assertIsNotNone(info["posterUrl"])
        self.assertIsNotNone(info["stillUrl"])
        self.assertEqual(len(info["subtitles"]), 1)
        self.assertEqual(info["subtitles"][0]["format"], "vtt")
        self.assertEqual(
            info["subtitles"][0]["downloadUrl"],
            f"/pc/api/watch/subtitles/{EP1_JF_ID}/{EP1_JF_ID}/3.vtt",
        )

    def test_tailscale_only_403_and_streaming_subtitle_range_proxies(self):
        self._install_phase2_mocks()
        srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        port = srv.server_port
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)

        with mock.patch.object(pcapi, "_watch_service", return_value=self.service), \
             mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayush@example.com"}), \
             mock.patch.object(pcapi, "ALLOW_UNAUTH_LOCAL", False), \
             mock.patch.object(pcapi, "api_token_authorized", side_effect=lambda h: h.get("Authorization") == "Bearer test-api-tok"):

            # 1. Public API Bearer token MUST get 403 tailscaleRequired on all video/download endpoints
            public_headers = {
                "Authorization": "Bearer test-api-tok",
                "CF-Access-Client-Id": "cf-id-123",
                "Host": "api.neekhar.dev",
            }
            for method, path, body in (
                ("POST", "/pc/api/watch/playback-info", json.dumps({"jellyfinItemId": EP1_JF_ID}).encode()),
                ("GET", f"/pc/api/watch/download-info?jellyfinItemId={EP1_JF_ID}", None),
                ("GET", f"/pc/api/watch/stream/{EP1_JF_ID}/direct", None),
                ("GET", f"/pc/api/watch/download/{EP1_JF_ID}", None),
                ("GET", f"/pc/api/watch/subtitles/{EP1_JF_ID}/{EP1_JF_ID}/3.vtt", None),
            ):
                req = urllib.request.Request(
                    f"http://127.0.0.1:{port}{path}",
                    data=body,
                    headers={**public_headers, **({"Content-Type": "application/json"} if body else {})},
                    method=method,
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(req, timeout=5)
                self.assertEqual(ctx.exception.code, 403, f"Expected 403 on {method} {path}")
                err_body = json.loads(ctx.exception.read())
                self.assertTrue(err_body.get("tailscaleRequired"))
                self.assertIn("Tailscale", err_body.get("error", ""))

            # 2. Even if Tailscale-User-Login were spoofed alongside Cloudflare headers -> still 403!
            spoof_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/download-info?jellyfinItemId={EP1_JF_ID}",
                headers={"Tailscale-User-Login": "ayush@example.com", "CF-Access-Client-Id": "cf-id"},
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(spoof_req, timeout=5)
            self.assertEqual(ctx.exception.code, 403)
            self.assertTrue(json.loads(ctx.exception.read()).get("tailscaleRequired"))

            # 3. Progress sync works over Public API Bearer token (for offline resume sync)
            prog_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/progress",
                data=json.dumps({"jellyfinItemId": EP1_JF_ID, "positionTicks": 1000, "event": "progress"}).encode(),
                headers={"Authorization": "Bearer test-api-tok", "Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(prog_req, timeout=5) as r:
                self.assertEqual(r.status, 200)
                self.assertTrue(json.loads(r.read())["ok"])

            # 4. Tailscale request to HLS master.m3u8 succeeds and strips ApiKey
            ts_hdr = {"Tailscale-User-Login": "ayush@example.com"}
            hls_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/stream/{EP1_JF_ID}/master.m3u8?PlaySessionId=playsess123",
                headers=ts_hdr,
            )
            with urllib.request.urlopen(hls_req, timeout=5) as r:
                self.assertEqual(r.status, 200)
                self.assertIn("mpegurl", r.headers.get("Content-Type", "").lower())
                text = r.read().decode("utf-8")
                self.assertIn("#EXTM3U", text)
                self.assertNotIn("SUPERSECRET123", text)
                self.assertNotIn("ApiKey=", text)

            # 5. Tailscale HTTP Range request to direct stream & download returns 206 + exact bytes
            for path in (
                f"/pc/api/watch/stream/{EP1_JF_ID}/direct?mediaSourceId={EP1_JF_ID}",
                f"/pc/api/watch/download/{EP1_JF_ID}?mediaSourceId={EP1_JF_ID}",
            ):
                rng_req = urllib.request.Request(
                    f"http://127.0.0.1:{port}{path}",
                    headers={**ts_hdr, "Range": "bytes=10-19"},
                )
                with urllib.request.urlopen(rng_req, timeout=5) as r:
                    self.assertEqual(r.status, 206)
                    self.assertEqual(r.headers.get("Content-Range"), "bytes 10-19/36")
                    self.assertEqual(r.read(), b"ABCDEFGHIJ")

            # 6. Tailscale subtitle proxy returns WebVTT
            sub_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/subtitles/{EP1_JF_ID}/{EP1_JF_ID}/3.vtt",
                headers=ts_hdr,
            )
            with urllib.request.urlopen(sub_req, timeout=5) as r:
                self.assertEqual(r.status, 200)
                self.assertIn("text/vtt", r.headers.get("Content-Type", ""))
                self.assertIn("WEBVTT", r.read().decode("utf-8"))

            # 7. Path traversal rejected with 400
            trav_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/stream/{EP1_JF_ID}/..%2f..%2fUsers",
                headers=ts_hdr,
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(trav_req, timeout=5)
            self.assertEqual(ctx.exception.code, 400)

    def test_home_returns_deduped_hero_items_with_resume_enrichment(self):
        code, payload = self.service.home(force_refresh=True)
        self.assertEqual(code, 200)
        hero_items = payload.get("heroItems")
        self.assertIsInstance(hero_items, list)
        self.assertGreaterEqual(len(hero_items), 2)
        self.assertLessEqual(len(hero_items), 6)
        self.assertEqual(payload["hero"], hero_items[0])
        # Verify deduplication by (mediaType, id)
        keys = [(h["mediaType"], h["id"]) for h in hero_items if h.get("id", 0) > 0]
        self.assertEqual(len(keys), len(set(keys)))
        # Verify resume ticks enrichment from Continue Watching on matching hero item
        dune_hero = next((h for h in hero_items if h.get("id") == 438631), None)
        if dune_hero is not None:
            self.assertEqual(dune_hero.get("positionTicks"), 36_000_000_000)

    def test_report_progress_hardens_userdata_and_client_auth_header(self):
        self._install_phase2_mocks()
        self.jf_srv.requests.clear()

        # Partial progress (< 90%) must send Played=False and PlaybackPositionTicks to UserData
        c1, r1 = self.service.report_progress({
            "jellyfinItemId": EP1_JF_ID,
            "mediaSourceId": EP1_JF_ID,
            "playSessionId": "playsess-harden",
            "positionTicks": 6_000_000_000,
            "runtimeTicks": 30_000_000_000,
            "event": "progress",
            "isPaused": True,
        })
        self.assertEqual(c1, 200)
        self.assertTrue(r1["userdataPersisted"])
        self.assertFalse(r1["markedPlayed"])

        # Verify UserData POST body had Played=False and exact PlaybackPositionTicks
        ud_reqs = [
            (hdrs, json.loads(body.decode("utf-8")) if isinstance(body, (bytes, bytearray)) else body)
            for m, p, _q, hdrs, body in self.jf_srv.requests
            if m == "POST" and p == f"/Users/{USER_AYUSH_ID}/Items/{EP1_JF_ID}/UserData"
        ]
        self.assertTrue(ud_reqs)
        last_hdrs, last_body = ud_reqs[-1]
        self.assertEqual(last_body.get("Played"), False)
        self.assertEqual(last_body.get("PlaybackPositionTicks"), 6_000_000_000)
        auth_val = last_hdrs.get("Authorization", "")
        self.assertIn('Client="PC Control"', auth_val)
        self.assertIn('DeviceId="pc-control-watch"', auth_val)

        # >= 90% completion must send Played=True and PlaybackPositionTicks=0
        c2, r2 = self.service.report_progress({
            "jellyfinItemId": EP1_JF_ID,
            "mediaSourceId": EP1_JF_ID,
            "playSessionId": "playsess-harden",
            "positionTicks": 28_500_000_000,
            "runtimeTicks": 30_000_000_000,
            "event": "stop",
            "isPaused": False,
        })
        self.assertEqual(c2, 200)
        self.assertTrue(r2["markedPlayed"])
        self.assertEqual(r2["positionTicks"], 0)
        ud_reqs_after = [
            json.loads(body.decode("utf-8")) if isinstance(body, (bytes, bytearray)) else body
            for m, p, _q, _hdrs, body in self.jf_srv.requests
            if m == "POST" and p == f"/Users/{USER_AYUSH_ID}/Items/{EP1_JF_ID}/UserData"
        ]
        self.assertEqual(ud_reqs_after[-1].get("Played"), True)
        self.assertEqual(ud_reqs_after[-1].get("PlaybackPositionTicks"), 0)

    def test_episodes_ignores_unmatched_jellyfin_items_when_filter_ignored(self):
        # Silicon Valley (tmdbId=60573) is NOT in the Jellyfin library.
        # Simulate Jellyfin ignoring AnyProviderIdEquals on /Items and returning all series.
        self.seerr_srv.routes[("GET", "/api/v1/tv/60573/season/1")] = (200, {
            "name": "Season 1",
            "episodes": [
                {"episodeNumber": 1, "name": "Minimum Viable Product", "overview": "Pilot", "airDate": "2014-04-06"},
                {"episodeNumber": 2, "name": "The Cap Table", "overview": "Ep 2", "airDate": "2014-04-13"},
            ],
        })
        self.jf_srv.routes[("GET", "/Items")] = (200, {
            "Items": [
                {"Id": SERIES_JF_ID, "Name": "Insomniacs After School", "ProviderIds": {"Tmdb": "155440"}},
                {"Id": SERIES2_JF_ID, "Name": "Slow Horses", "ProviderIds": {"Tmdb": "95480"}},
            ],
        })

        code, res = self.service.episodes(60573, 1)
        self.assertEqual(code, 200)
        self.assertIsNone(res["seriesJellyfinId"])
        self.assertEqual(res["availableCount"], 0)
        self.assertEqual(res["totalCount"], 2)
        for ep in res["episodes"]:
            self.assertFalse(ep["available"])
            self.assertFalse(ep["played"])
            self.assertIsNone(ep["jellyfinItemId"])

        items_reqs = [
            qs for m, p, qs, _h, _b in self.jf_srv.requests
            if m == "GET" and p == "/Items"
        ]
        self.assertTrue(items_reqs)
        self.assertEqual(items_reqs[-1].get("Fields"), ["ProviderIds"])

    def test_resolve_playable_item_id_ignores_unmatched_jellyfin_items(self):
        # Unrequested TV show and movie are not in the library; Jellyfin returns unrelated items.
        self.jf_srv.routes[("GET", "/Items")] = (200, {
            "Items": [
                {"Id": SERIES_JF_ID, "Name": "Insomniacs After School", "ProviderIds": {"Tmdb": "155440"}},
                {"Id": MOVIE_JF_ID, "Name": "Once Upon a Time", "ProviderIds": {"Tmdb": "466272"}},
            ],
        })

        self.assertIsNone(
            self.service._resolve_playable_item_id(USER_AYUSH_ID, tmdb_id=60573, media_type="tv", season=1, episode=1)
        )
        self.assertIsNone(
            self.service._resolve_playable_item_id(USER_AYUSH_ID, tmdb_id=999999, media_type="movie")
        )

        # When the matching movie appears after an unrelated item (with lowercase tmdb key), it resolves cleanly.
        self.jf_srv.routes[("GET", "/Items")] = (200, {
            "Items": [
                {"Id": MOVIE_JF_ID, "Name": "Wrong Movie", "ProviderIds": {"Tmdb": "466272"}},
                {"Id": MOVIE2_JF_ID, "Name": "Target Movie", "ProviderIds": {"tmdb": "888888"}},
            ],
        })
        self.assertEqual(
            self.service._resolve_playable_item_id(USER_AYUSH_ID, tmdb_id=888888, media_type="movie"),
            MOVIE2_JF_ID,
        )

    def test_playback_info_returns_segments_and_trickplay_with_filtering_and_width_selection(self):
        self._install_phase2_mocks()
        # Add Trickplay with multiple resolutions (should prefer 320) to EP1
        ep_item = dict(self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{EP1_JF_ID}")][1])
        ep_item["Trickplay"] = {
            EP1_JF_ID: {
                "160": {"Width": 160, "Height": 80, "TileWidth": 10, "TileHeight": 10, "ThumbnailCount": 323, "Interval": 10000},
                "320": {"Width": 320, "Height": 160, "TileWidth": 10, "TileHeight": 10, "ThumbnailCount": 323, "Interval": 10000},
                "640": {"Width": 640, "Height": 320, "TileWidth": 5, "TileHeight": 5, "ThumbnailCount": 323, "Interval": 10000},
            }
        }
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{EP1_JF_ID}")] = (200, ep_item)
        self.jf_srv.routes[("GET", f"/MediaSegments/{EP1_JF_ID}")] = (200, {
            "Items": [
                {"Type": "Outro", "StartTicks": 31_700_000_000, "EndTicks": 32_300_000_000},
                {"Type": "Intro", "StartTicks": 5_160_000_000, "EndTicks": 5_610_000_000},
                {"Type": "Recap", "StartTicks": 100_000_000, "EndTicks": 100_000_000},  # invalid: end == start
                {"Type": "Preview", "StartTicks": 500_000_000, "EndTicks": 200_000_000},  # invalid: end < start
                {"Type": "UnknownKind", "StartTicks": 1_000_000, "EndTicks": 2_000_000},  # unsupported type
            ]
        })

        code, data = self.service.playback_info({"jellyfinItemId": EP1_JF_ID, "maxBitrate": 8_000_000})
        self.assertEqual(code, 200)

        # Segments sorted, invalid filtered out
        self.assertEqual(data["segments"], [
            {"type": "Intro", "startTicks": 5_160_000_000, "endTicks": 5_610_000_000},
            {"type": "Outro", "startTicks": 31_700_000_000, "endTicks": 32_300_000_000},
        ])

        # Trickplay picked 320 width
        tp = data["trickplay"]
        self.assertIsNotNone(tp)
        self.assertEqual(tp["width"], 320)
        self.assertEqual(tp["height"], 160)
        self.assertEqual(tp["tileWidth"], 10)
        self.assertEqual(tp["tileHeight"], 10)
        self.assertEqual(tp["thumbnailCount"], 323)
        self.assertEqual(tp["intervalMs"], 10000)
        self.assertEqual(
            tp["tileUrlTemplate"],
            f"/pc/api/watch/trickplay/{EP1_JF_ID}/320/{{tileIndex}}.jpg?mediaSourceId={EP1_JF_ID}",
        )

        # Movie with no trickplay and 404 MediaSegments degrades gracefully
        code2, mv = self.service.playback_info({"jellyfinItemId": MOVIE_JF_ID})
        self.assertEqual(code2, 200)
        self.assertEqual(mv["segments"], [])
        self.assertIsNone(mv["trickplay"])

        # Closest width fallback when 320 is unavailable
        closest = watch_mod.parse_trickplay_info(
            {
                "Trickplay": {
                    MOVIE_JF_ID: {
                        "240": {"Width": 240, "Height": 135, "TileWidth": 8, "TileHeight": 8, "ThumbnailCount": 50, "Interval": 5000},
                        "480": {"Width": 480, "Height": 270, "TileWidth": 5, "TileHeight": 5, "ThumbnailCount": 50, "Interval": 5000},
                    }
                }
            },
            MOVIE_JF_ID,
        )
        self.assertEqual(closest["width"], 240)

    def test_trickplay_tailscale_only_proxy_and_jellyfin_image_cache_control_etag(self):
        self._install_phase2_mocks()
        fake_jpeg = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xd9"
        self.jf_srv.routes[("GET", f"/Videos/{EP1_JF_ID}/Trickplay/320/0.jpg")] = (
            "raw", 200, fake_jpeg, "image/jpeg", {}
        )
        self.jf_srv.routes[("GET", f"/Items/{EP1_JF_ID}/Images/Primary")] = (
            "raw", 200, fake_jpeg, "image/jpeg", {"ETag": '"etag-poster-123"'}
        )

        srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        port = srv.server_port
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)

        with mock.patch.object(pcapi, "_watch_service", return_value=self.service), \
             mock.patch.object(pcapi, "JELLYFIN_URL", self.jf_srv.base_url), \
             mock.patch.object(pcapi, "JELLYFIN_KEY_FILE", self.jf_key_file), \
             mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayush@example.com"}), \
             mock.patch.object(pcapi, "ALLOW_UNAUTH_LOCAL", False), \
             mock.patch.object(pcapi, "api_token_authorized", side_effect=lambda h: h.get("Authorization") == "Bearer test-api-tok"):

            # 1. Public API Bearer token MUST get 403 tailscaleRequired on trickplay tiles
            pub_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/trickplay/{EP1_JF_ID}/320/0.jpg?mediaSourceId={EP1_JF_ID}",
                headers={
                    "Authorization": "Bearer test-api-tok",
                    "CF-Access-Client-Id": "cf-id-123",
                    "Host": "api.neekhar.dev",
                },
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(pub_req, timeout=5)
            self.assertEqual(ctx.exception.code, 403)
            self.assertTrue(json.loads(ctx.exception.read()).get("tailscaleRequired"))

            # 2. Tailscale request to trickplay tile returns 200 image/jpeg + Cache-Control: public, max-age=86400
            ts_hdr = {"Tailscale-User-Login": "ayush@example.com"}
            tp_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/watch/trickplay/{EP1_JF_ID}/320/0.jpg?mediaSourceId={EP1_JF_ID}",
                headers=ts_hdr,
            )
            with urllib.request.urlopen(tp_req, timeout=5) as r:
                self.assertEqual(r.status, 200)
                self.assertEqual(r.headers.get("Content-Type"), "image/jpeg")
                self.assertEqual(r.headers.get("Cache-Control"), "public, max-age=86400")
                self.assertEqual(r.read(), fake_jpeg)

            # 3. Invalid item id or width rejected with 400
            for bad_path in (
                "/pc/api/watch/trickplay/not-hex-id/320/0.jpg",
                f"/pc/api/watch/trickplay/{EP1_JF_ID}/0/0.jpg",
            ):
                bad_req = urllib.request.Request(f"http://127.0.0.1:{port}{bad_path}", headers=ts_hdr)
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(bad_req, timeout=5)
                self.assertEqual(ctx.exception.code, 400)

            # 4. /pc/api/jellyfin/image/{itemId} returns Cache-Control: public, max-age=86400 and forwards ETag
            img_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/pc/api/jellyfin/image/{EP1_JF_ID}?type=Primary&maxWidth=600",
                headers=ts_hdr,
            )
            with urllib.request.urlopen(img_req, timeout=5) as r:
                self.assertEqual(r.status, 200)
                self.assertEqual(r.headers.get("Content-Type"), "image/jpeg")
                self.assertEqual(r.headers.get("Cache-Control"), "public, max-age=86400")
                self.assertEqual(r.headers.get("ETag"), '"etag-poster-123"')
                self.assertEqual(r.read(), fake_jpeg)

    # ------------------------------------------------------------------ Watch v2.5.0 Power Pack tests

    def test_clearlogo_in_home_library_and_details(self):
        # Add Logo ImageTag to Movie 1 and Series 1 in /Items and /Items/Latest
        box_id = "1b34fe696adcb672bdaa8528c8911b58"
        def _items_handler(qs):
            inc = (qs.get("IncludeItemTypes") or [""])[0]
            if inc == "BoxSet":
                return 200, {"Items": [], "TotalRecordCount": 0}
            return 200, {
                "Items": [
                    {
                        "Id": MOVIE_JF_ID,
                        "Type": "Movie",
                        "Name": "Dune: Part Two",
                        "ProductionYear": 2024,
                        "Overview": "Paul Atreides unites with the Fremen.",
                        "CommunityRating": 8.6,
                        "ProviderIds": {"Tmdb": "693134"},
                        "BackdropImageTags": ["bd1"],
                        "ImageTags": {"Primary": "p1", "Logo": "logo123"},
                    },
                    {
                        "Id": MOVIE2_JF_ID,
                        "Type": "Movie",
                        "Name": "No Logo Movie",
                        "ProductionYear": 2023,
                        "Overview": "Plain title movie.",
                        "ProviderIds": {"Tmdb": "999999"},
                        "BackdropImageTags": ["bd2"],
                        "ImageTags": {"Primary": "p2"},
                    },
                ],
                "TotalRecordCount": 2,
            }

        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items")] = _items_handler
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/Latest")] = (200, [
            {
                "Id": MOVIE_JF_ID,
                "Type": "Movie",
                "Name": "Dune: Part Two",
                "ProductionYear": 2024,
                "Overview": "Paul Atreides unites with the Fremen.",
                "CommunityRating": 8.6,
                "ProviderIds": {"Tmdb": "693134"},
                "BackdropImageTags": ["bd1"],
                "ImageTags": {"Primary": "p1", "Logo": "logo123"},
            },
            {
                "Id": MOVIE2_JF_ID,
                "Type": "Movie",
                "Name": "No Logo Movie",
                "ProductionYear": 2023,
                "Overview": "Plain title movie.",
                "ProviderIds": {"Tmdb": "999999"},
                "BackdropImageTags": ["bd2"],
                "ImageTags": {"Primary": "p2"},
            },
        ])
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{MOVIE_JF_ID}")] = (200, {
            "Id": MOVIE_JF_ID,
            "Type": "Movie",
            "Name": "Dune: Part Two",
            "RunTimeTicks": 99_600_000_000,
            "ImageTags": {"Primary": "p1", "Logo": "logo123"},
            "UserData": {"Played": False, "PlaybackPositionTicks": 12_000_000_000},
            "MediaSources": [
                {
                    "Id": MOVIE_JF_ID,
                    "Size": 19_649_475_379,  # ~18.3 GB
                    "MediaStreams": [
                        {
                            "Type": "Video",
                            "Index": 0,
                            "Codec": "hevc",
                            "Width": 3840,
                            "Height": 2160,
                            "VideoRange": "HDR",
                            "VideoRangeType": "DOVIWithHDR10",
                        },
                        {
                            "Type": "Audio",
                            "Index": 1,
                            "Codec": "truehd",
                            "Channels": 8,
                            "ChannelLayout": "7.1",
                            "IsDefault": True,
                        },
                    ],
                }
            ],
        })

        self.service.invalidate_caches()
        code, home = self.service.home(force_refresh=True)
        self.assertEqual(code, 200)
        hero_dune = next((h for h in home["heroItems"] if h.get("jellyfinItemId") == MOVIE_JF_ID), None)
        self.assertIsNotNone(hero_dune)
        self.assertEqual(
            hero_dune["logoUrl"],
            f"/pc/api/jellyfin/image/{MOVIE_JF_ID}?type=Logo&maxWidth=600",
        )
        no_logo = next((x for x in home["recentlyAdded"] if x.get("jellyfinItemId") == MOVIE2_JF_ID), None)
        self.assertIsNotNone(no_logo)
        self.assertIsNone(no_logo["logoUrl"])

        # get_resume_state enriches detail with logoUrl, mediaBadges, jellyfinItemId, played
        enrichment = self.service.get_resume_state("movie", 693134)
        self.assertIsNotNone(enrichment)
        self.assertEqual(enrichment["jellyfinItemId"], MOVIE_JF_ID)
        self.assertFalse(enrichment["played"])
        self.assertEqual(
            enrichment["logoUrl"],
            f"/pc/api/jellyfin/image/{MOVIE_JF_ID}?type=Logo&maxWidth=600",
        )
        badges = enrichment["mediaBadges"]
        self.assertEqual(badges["resolution"], "4K")
        self.assertEqual(badges["videoCodec"], "HEVC")
        self.assertEqual(badges["hdr"], "Dolby Vision")
        self.assertEqual(badges["audioCodec"], "TrueHD 7.1")
        self.assertEqual(badges["sizeLabel"], "18.3 GB")
        self.assertEqual(badges["sizeBytes"], 19_649_475_379)

    def test_extract_media_badges_formats_all_codec_hdr_and_audio_variants(self):
        # 1080p HEVC HDR10+ DTS-HD 5.1
        b1 = watch_mod.extract_media_badges(
            {
                "Size": 8_589_934_592,
                "MediaStreams": [
                    {"Type": "Video", "Codec": "hevc", "Width": 1920, "Height": 804, "VideoRange": "HDR", "VideoRangeType": "HDR10Plus"},
                    {"Type": "Audio", "Codec": "dts", "Profile": "DTS-HD MA", "Channels": 6, "ChannelLayout": "5.1(side)", "IsDefault": True},
                ],
            },
            include_size=True,
        )
        self.assertEqual(b1["resolution"], "1080p")
        self.assertEqual(b1["videoCodec"], "HEVC")
        self.assertEqual(b1["hdr"], "HDR10+")
        self.assertEqual(b1["audioCodec"], "DTS-HD 5.1")
        self.assertEqual(b1["sizeLabel"], "8.0 GB")

        # 720p H.264 SDR EAC3 5.1 (no size for TV)
        b2 = watch_mod.extract_media_badges(
            {
                "Size": 1_500_000_000,
                "MediaStreams": [
                    {"Type": "Video", "Codec": "h264", "Width": 1280, "Height": 720, "VideoRange": "SDR", "VideoRangeType": "SDR"},
                    {"Type": "Audio", "Codec": "eac3", "Channels": 6, "ChannelLayout": "5.1"},
                ],
            },
            include_size=False,
        )
        self.assertEqual(b2["resolution"], "720p")
        self.assertEqual(b2["videoCodec"], "H.264")
        self.assertIsNone(b2["hdr"])
        self.assertEqual(b2["audioCodec"], "EAC3 5.1")
        self.assertIsNone(b2["sizeBytes"])
        self.assertIsNone(b2["sizeLabel"])

        # AV1 + Opus stereo
        b3 = watch_mod.extract_media_badges(
            {
                "MediaStreams": [
                    {"Type": "Video", "Codec": "av1", "Width": 1920, "Height": 1080, "VideoRange": "HDR", "VideoRangeType": "HDR10"},
                    {"Type": "Audio", "Codec": "opus", "Channels": 2, "ChannelLayout": "stereo"},
                ],
            },
            include_size=True,
        )
        self.assertEqual(b3["videoCodec"], "AV1")
        self.assertEqual(b3["hdr"], "HDR10")
        self.assertEqual(b3["audioCodec"], "Opus")

    def test_playback_info_chapter_images_and_chapter_image_proxy(self):
        self._install_phase2_mocks()
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{MOVIE_JF_ID}")] = (200, {
            "Id": MOVIE_JF_ID,
            "Type": "Movie",
            "Name": "Dune: Part Two",
            "ProductionYear": 2024,
            "RunTimeTicks": 99_600_000_000,
            "ProviderIds": {"Tmdb": "693134"},
            "BackdropImageTags": ["bd1"],
            "UserData": {"PlaybackPositionTicks": 0},
            "MediaSources": [
                {
                    "Id": MOVIE_JF_ID,
                    "Container": "mkv",
                    "RunTimeTicks": 99_600_000_000,
                    "MediaStreams": [
                        {"Type": "Video", "Index": 0, "Codec": "h264"},
                        {"Type": "Audio", "Index": 1, "Codec": "aac", "Language": "eng", "IsDefault": True},
                    ],
                }
            ],
            "Chapters": [
                {"Name": "Opening", "StartPositionTicks": 0, "ImageTag": "chtag0"},
                {"Name": "The Desert", "StartPositionTicks": 6_000_000_000},
                {"Name": "Sandworm Ride", "StartPositionTicks": 18_000_000_000, "ImageTag": "chtag2"},
            ],
        })

        code, pb = self.service.playback_info({"jellyfinItemId": MOVIE_JF_ID})
        self.assertEqual(code, 200)
        self.assertEqual(len(pb["chapters"]), 3)
        self.assertEqual(
            pb["chapters"][0]["imageUrl"],
            f"/pc/api/jellyfin/image/{MOVIE_JF_ID}?type=Chapter&imageIndex=0&maxWidth=320",
        )
        self.assertIsNone(pb["chapters"][1]["imageUrl"])
        self.assertEqual(
            pb["chapters"][2]["imageUrl"],
            f"/pc/api/jellyfin/image/{MOVIE_JF_ID}?type=Chapter&imageIndex=2&maxWidth=320",
        )

        # Verify jellyfin_proxy_image serves Logo and Chapter images with Cache-Control: public, max-age=86400
        fake_png = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"
        fake_jpg = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xd9"
        self.jf_srv.routes[("GET", f"/Items/{MOVIE_JF_ID}/Images/Logo")] = ("raw", 200, fake_png, "image/png", {"ETag": '"logo-1"'})
        self.jf_srv.routes[("GET", f"/Items/{MOVIE_JF_ID}/Images/Chapter/2")] = ("raw", 200, fake_jpg, "image/jpeg", {"ETag": '"ch-2"'})

        with mock.patch.object(pcapi, "JELLYFIN_URL", self.jf_srv.base_url), \
             mock.patch.object(pcapi, "JELLYFIN_KEY_FILE", self.jf_key_file):
            c_logo, d_logo, ct_logo, et_logo = pcapi.jellyfin_proxy_image(
                MOVIE_JF_ID, image_type_name="Logo", max_width="600", include_etag=True
            )
            self.assertEqual(c_logo, 200)
            self.assertEqual(d_logo, fake_png)
            self.assertEqual(ct_logo, "image/png")
            self.assertEqual(et_logo, '"logo-1"')

            c_ch, d_ch, ct_ch, et_ch = pcapi.jellyfin_proxy_image(
                MOVIE_JF_ID, image_type_name="Chapter", max_width="320", image_index="2", include_etag=True
            )
            self.assertEqual(c_ch, 200)
            self.assertEqual(d_ch, fake_jpg)
            self.assertEqual(ct_ch, "image/jpeg")
            self.assertEqual(et_ch, '"ch-2"')

            # Missing or negative imageIndex on Chapter returns 400
            c_bad, _, _ = pcapi.jellyfin_proxy_image(MOVIE_JF_ID, image_type_name="Chapter", image_index=None)
            self.assertEqual(c_bad, 400)
            c_neg, _, _ = pcapi.jellyfin_proxy_image(MOVIE_JF_ID, image_type_name="Chapter", image_index="-1")
            self.assertEqual(c_neg, 400)

    def test_set_watched_unwatched_invalidates_cache(self):
        played_calls = []
        self.jf_srv.routes[("POST", f"/Users/{USER_AYUSH_ID}/PlayedItems/{MOVIE_JF_ID}")] = (
            lambda qs, hdrs, body: (played_calls.append("POST"), (200, {"Played": True}))[1]
        )
        self.jf_srv.routes[("DELETE", f"/Users/{USER_AYUSH_ID}/PlayedItems/{MOVIE_JF_ID}")] = (
            lambda qs, hdrs, body: (played_calls.append("DELETE"), (200, {"Played": False}))[1]
        )

        # Seed home cache first
        self.service.home(force_refresh=True)
        self.assertIsNotNone(self.service._home_cache[1])

        code, res = self.service.set_watched({"jellyfinItemId": MOVIE_JF_ID, "played": True})
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertTrue(res["played"])
        self.assertEqual(played_calls, ["POST"])
        self.assertIsNone(self.service._home_cache[1])

        code2, res2 = self.service.set_watched({"jellyfinItemId": MOVIE_JF_ID, "played": False})
        self.assertEqual(code2, 200)
        self.assertTrue(res2["ok"])
        self.assertFalse(res2["played"])
        self.assertEqual(played_calls, ["POST", "DELETE"])

        # Validation
        self.assertEqual(self.service.set_watched({"jellyfinItemId": "bad", "played": True})[0], 400)
        self.assertEqual(self.service.set_watched({"jellyfinItemId": MOVIE_JF_ID, "played": "yes"})[0], 400)

    def test_surprise_me_prefers_unwatched_and_falls_back_when_all_watched(self):
        movies_payload = [
            {
                "Id": MOVIE_JF_ID,
                "Type": "Movie",
                "Name": "Watched Classic",
                "ProductionYear": 1999,
                "ProviderIds": {"Tmdb": "603"},
                "UserData": {"Played": True},
                "ImageTags": {"Primary": "p1"},
            },
            {
                "Id": MOVIE2_JF_ID,
                "Type": "Movie",
                "Name": "Unwatched Gem",
                "ProductionYear": 2024,
                "ProviderIds": {"Tmdb": "693134"},
                "UserData": {"Played": False},
                "ImageTags": {"Primary": "p2", "Logo": "l2"},
            },
        ]
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items")] = (200, {"Items": movies_payload, "TotalRecordCount": 2})

        code, res = self.service.surprise_me()
        self.assertEqual(code, 200)
        self.assertEqual(res["item"]["jellyfinItemId"], MOVIE2_JF_ID)
        self.assertEqual(res["item"]["title"], "Unwatched Gem")
        self.assertEqual(res["unwatchedCount"], 1)
        self.assertEqual(res["totalMovies"], 2)
        self.assertIsNotNone(res["item"]["logoUrl"])

        # When all movies are watched, fallback still returns a library movie
        movies_payload[1]["UserData"]["Played"] = True
        code2, res2 = self.service.surprise_me()
        self.assertEqual(code2, 200)
        self.assertEqual(res2["unwatchedCount"], 0)
        self.assertIn(res2["item"]["jellyfinItemId"], (MOVIE_JF_ID, MOVIE2_JF_ID))

        # Empty library returns 404
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items")] = (200, {"Items": [], "TotalRecordCount": 0})
        self.assertEqual(self.service.surprise_me()[0], 404)

    def test_library_box_sets_list_detail_and_discover_library(self):
        box_id = "1b34fe696adcb672bdaa8528c8911b58"

        def _items_handler(qs):
            inc = (qs.get("IncludeItemTypes") or [""])[0]
            parent = (qs.get("ParentId") or [""])[0]
            if inc == "BoxSet":
                return 200, {
                    "Items": [
                        {
                            "Id": box_id,
                            "Type": "BoxSet",
                            "Name": "Kill Bill Collection",
                            "Overview": "Tarantino revenge saga.",
                            "ChildCount": 2,
                            "ImageTags": {"Primary": "bp1", "Logo": "bl1"},
                            "BackdropImageTags": ["bbd1"],
                        }
                    ],
                    "TotalRecordCount": 1,
                }
            if parent == box_id:
                return 200, {
                    "Items": [
                        {
                            "Id": MOVIE_JF_ID,
                            "Type": "Movie",
                            "Name": "Kill Bill: Vol. 1",
                            "ProductionYear": 2003,
                            "ProviderIds": {"Tmdb": "24"},
                            "UserData": {"Played": True},
                            "ImageTags": {"Primary": "p1"},
                        },
                        {
                            "Id": MOVIE2_JF_ID,
                            "Type": "Movie",
                            "Name": "Kill Bill: Vol. 2",
                            "ProductionYear": 2004,
                            "ProviderIds": {"Tmdb": "393"},
                            "UserData": {"Played": False},
                            "ImageTags": {"Primary": "p2"},
                        },
                    ],
                    "TotalRecordCount": 2,
                }
            return 200, {
                "Items": [
                    {
                        "Id": MOVIE_JF_ID,
                        "Type": "Movie",
                        "Name": "Kill Bill: Vol. 1",
                        "ProductionYear": 2003,
                        "ProviderIds": {"Tmdb": "24"},
                        "ImageTags": {"Primary": "p1"},
                    }
                ],
                "TotalRecordCount": 1,
            }

        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items")] = _items_handler
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{box_id}")] = (200, {
            "Id": box_id,
            "Type": "BoxSet",
            "Name": "Kill Bill Collection",
            "Overview": "Tarantino revenge saga.",
            "ChildCount": 2,
            "ImageTags": {"Primary": "bp1", "Logo": "bl1"},
            "BackdropImageTags": ["bbd1"],
        })

        c_list, r_list = self.service.list_collections()
        self.assertEqual(c_list, 200)
        self.assertEqual(r_list["count"], 1)
        self.assertEqual(r_list["collections"][0]["id"], box_id)
        self.assertEqual(r_list["collections"][0]["name"], "Kill Bill Collection")
        self.assertEqual(r_list["collections"][0]["itemCount"], 2)
        self.assertIn("type=Primary", r_list["collections"][0]["poster"])
        self.assertIn("type=Backdrop", r_list["collections"][0]["backdrop"])

        c_det, r_det = self.service.collection_items(box_id)
        self.assertEqual(c_det, 200)
        self.assertEqual(r_det["collection"]["name"], "Kill Bill Collection")
        self.assertEqual([x["title"] for x in r_det["items"]], ["Kill Bill: Vol. 1", "Kill Bill: Vol. 2"])
        self.assertTrue(r_det["items"][0]["played"])
        self.assertFalse(r_det["items"][1]["played"])

        # discover?category=library also surfaces collections on page 1
        c_disc, r_disc = self.service.discover(category="library", page=1)
        self.assertEqual(c_disc, 200)
        self.assertEqual(len(r_disc["collections"]), 1)
        self.assertEqual(r_disc["collections"][0]["id"], box_id)

        # Invalid boxSetId returns 400
        self.assertEqual(self.service.collection_items("not-valid")[0], 400)

    def test_subtitle_search_and_download_flow_and_routing(self):
        sub_remote_id = "opensub_12345"
        downloaded_calls = []
        self.jf_srv.routes[("GET", f"/Items/{MOVIE_JF_ID}/RemoteSearch/Subtitles/eng")] = (200, [
            {
                "Id": "sub_low",
                "Name": "Movie.2024.WEB-DL.eng",
                "Format": "srt",
                "ThreeLetterISOLanguageName": "eng",
                "DownloadCount": 120,
                "CommunityRating": 7.5,
                "IsHashMatch": False,
                "ProviderName": "OpenSubtitles",
            },
            {
                "Id": sub_remote_id,
                "Name": "Movie.2024.BluRay.x265.HASHMATCH",
                "Format": "srt",
                "ThreeLetterISOLanguageName": "eng",
                "DownloadCount": 42,
                "CommunityRating": 9.0,
                "IsHashMatch": True,
                "ProviderName": "OpenSubtitles",
            },
            {
                "Id": "sub_high",
                "Name": "Movie.2024.REMUX.eng",
                "Format": "ass",
                "ThreeLetterISOLanguageName": "eng",
                "DownloadCount": 5400,
                "CommunityRating": 8.8,
                "IsHashMatch": False,
                "ProviderName": "Subscene",
            },
        ])
        self.jf_srv.routes[("POST", f"/Items/{MOVIE_JF_ID}/RemoteSearch/Subtitles/{sub_remote_id}")] = (
            lambda qs, hdrs, body: (downloaded_calls.append(sub_remote_id), (204, {}))[1]
        )
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{MOVIE_JF_ID}")] = (200, {
            "Id": MOVIE_JF_ID,
            "Type": "Movie",
            "Name": "Dune: Part Two",
            "MediaSources": [
                {
                    "Id": MOVIE_JF_ID,
                    "MediaStreams": [
                        {"Type": "Video", "Index": 0, "Codec": "hevc"},
                        {"Type": "Audio", "Index": 1, "Codec": "aac", "Language": "eng", "IsDefault": True},
                        {
                            "Type": "Subtitle",
                            "Index": 2,
                            "Codec": "subrip",
                            "Language": "eng",
                            "DisplayTitle": "English (External)",
                            "IsTextSubtitleStream": True,
                            "IsExternal": True,
                            "IsDefault": False,
                        },
                    ],
                }
            ],
        })

        c_search, r_search = self.service.search_subtitles(MOVIE_JF_ID, "eng")
        self.assertEqual(c_search, 200)
        # Hash-matched entry MUST sort first, followed by highest downloadCount
        self.assertEqual([x["id"] for x in r_search["results"]], [sub_remote_id, "sub_high", "sub_low"])
        self.assertTrue(r_search["results"][0]["isHashMatch"])

        c_dl, r_dl = self.service.download_subtitle({
            "jellyfinItemId": MOVIE_JF_ID,
            "subtitleId": sub_remote_id,
        })
        self.assertEqual(c_dl, 200)
        self.assertTrue(r_dl["ok"])
        self.assertEqual(downloaded_calls, [sub_remote_id])
        self.assertEqual(len(r_dl["subtitleTracks"]), 1)
        self.assertTrue(r_dl["subtitleTracks"][0]["isExternal"])
        self.assertIn(f"/pc/api/watch/subtitles/{MOVIE_JF_ID}/{MOVIE_JF_ID}/2.vtt", r_dl["subtitleTracks"][0]["deliveryUrl"])

        # Verify _is_watch_tailscale_only_path allows search/download JSON endpoints while keeping .vtt Tailscale-only
        self.assertFalse(pcapi._is_watch_tailscale_only_path("/pc/api/watch/subtitles/search"))
        self.assertFalse(pcapi._is_watch_tailscale_only_path("/pc/api/watch/subtitles/download"))
        self.assertTrue(pcapi._is_watch_tailscale_only_path(f"/pc/api/watch/subtitles/{MOVIE_JF_ID}/{MOVIE_JF_ID}/2.vtt"))

    def _setup_subtitle_download_with_new_track(self, sub_remote_id="opensub_push_1", new_index=5):
        state = {"downloaded": False}

        def _get_item(qs, hdrs, body):
            streams = [
                {"Type": "Video", "Index": 0, "Codec": "hevc"},
                {"Type": "Audio", "Index": 1, "Codec": "aac", "Language": "eng", "IsDefault": True},
                {
                    "Type": "Subtitle",
                    "Index": 2,
                    "Codec": "subrip",
                    "Language": "eng",
                    "DisplayTitle": "English (Embedded)",
                    "IsTextSubtitleStream": True,
                    "IsExternal": False,
                    "IsDefault": False,
                },
            ]
            if state["downloaded"]:
                streams.append({
                    "Type": "Subtitle",
                    "Index": new_index,
                    "Codec": "subrip",
                    "Language": "eng",
                    "DisplayTitle": "English (Downloaded)",
                    "IsTextSubtitleStream": True,
                    "IsExternal": True,
                    "IsDefault": False,
                })
            return (200, {
                "Id": MOVIE_JF_ID,
                "Type": "Movie",
                "Name": "Dune: Part Two",
                "MediaSources": [{"Id": MOVIE_JF_ID, "MediaStreams": streams}],
                "MediaStreams": streams,
            })

        def _on_download(qs, hdrs, body):
            state["downloaded"] = True
            return (204, {})

        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{MOVIE_JF_ID}")] = _get_item
        self.jf_srv.routes[("POST", f"/Items/{MOVIE_JF_ID}/RemoteSearch/Subtitles/{sub_remote_id}")] = _on_download
        self.jf_srv.routes[("POST", f"/Items/{MOVIE_JF_ID}/Refresh")] = (204, {})

    def test_subtitle_download_pushes_to_matching_active_sessions(self):
        self._setup_subtitle_download_with_new_track(sub_remote_id="opensub_push_1", new_index=5)
        hyphenated_upper_id = (
            f"{MOVIE_JF_ID[:8]}-{MOVIE_JF_ID[8:12]}-{MOVIE_JF_ID[12:16]}-"
            f"{MOVIE_JF_ID[16:20]}-{MOVIE_JF_ID[20:]}"
        ).upper()
        other_movie_id = "ffffffffffffffffffffffffffffffff"

        self.jf_srv.routes[("GET", "/Sessions")] = (200, [
            {
                "Id": "sess-lumio",
                "DeviceId": "lumio-arc-7",
                "DeviceName": "Lumio Arc 7",
                "Client": "Android TV",
                "SupportsRemoteControl": True,
                "SupportedCommands": ["VolumeUp", "SetAudioStreamIndex", "SetSubtitleStreamIndex"],
                "NowPlayingItem": {"Id": hyphenated_upper_id, "Name": "Dune: Part Two"},
            },
            {
                "Id": "sess-other-movie",
                "DeviceId": "living-room-tv",
                "DeviceName": "Living Room TV",
                "SupportsRemoteControl": True,
                "SupportedCommands": ["SetSubtitleStreamIndex"],
                "NowPlayingItem": {"Id": other_movie_id, "Name": "Other Movie"},
            },
            {
                "Id": "sess-no-cmd",
                "DeviceId": "phone-1",
                "DeviceName": "Phone",
                "SupportsRemoteControl": True,
                "SupportedCommands": ["VolumeUp"],
                "NowPlayingItem": {"Id": MOVIE_JF_ID, "Name": "Dune: Part Two"},
            },
            {
                "Id": "sess-no-rc",
                "DeviceId": "tablet-1",
                "DeviceName": "Tablet",
                "SupportsRemoteControl": False,
                "SupportedCommands": ["SetSubtitleStreamIndex"],
                "NowPlayingItem": {"Id": MOVIE_JF_ID, "Name": "Dune: Part Two"},
            },
            {
                "Id": "sess-own-watch",
                "DeviceId": watch_mod.PLAYER_DEVICE_ID,
                "DeviceName": "PC Control",
                "SupportsRemoteControl": True,
                "SupportedCommands": ["SetSubtitleStreamIndex"],
                "NowPlayingItem": {"Id": MOVIE_JF_ID, "Name": "Dune: Part Two"},
            },
        ])

        pushed_cmds = []
        for sid in ("sess-lumio", "sess-other-movie", "sess-no-cmd", "sess-no-rc", "sess-own-watch"):
            def _make_handler(session_id):
                def _handler(qs, hdrs, body):
                    pushed_cmds.append((session_id, json.loads(body.decode("utf-8")) if body else None))
                    return (204, {})
                return _handler
            self.jf_srv.routes[("POST", f"/Sessions/{sid}/Command")] = _make_handler(sid)

        code, res = self.service.download_subtitle({
            "jellyfinItemId": MOVIE_JF_ID,
            "subtitleId": "opensub_push_1",
        })
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(res["addedTrackIndex"], 5)
        self.assertEqual(res["pushedSessions"], ["Lumio Arc 7"])
        self.assertEqual(len(pushed_cmds), 1)
        self.assertEqual(pushed_cmds[0][0], "sess-lumio")
        self.assertEqual(pushed_cmds[0][1]["Name"], "SetSubtitleStreamIndex")
        self.assertEqual(pushed_cmds[0][1]["Arguments"]["Index"], "5")
        self.assertEqual(pushed_cmds[0][1]["Arguments"]["Reload"], "true")
        self.assertTrue(bool(pushed_cmds[0][1]["Arguments"].get("Version")))

    def test_subtitle_download_swallows_sessions_query_failure(self):
        self._setup_subtitle_download_with_new_track(sub_remote_id="opensub_push_2", new_index=6)
        self.jf_srv.routes[("GET", "/Sessions")] = (500, {"error": "sessions unavailable"})

        code, res = self.service.download_subtitle({
            "jellyfinItemId": MOVIE_JF_ID,
            "subtitleId": "opensub_push_2",
        })
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(res["addedTrackIndex"], 6)
        self.assertEqual(res["pushedSessions"], [])

    def test_subtitle_download_swallows_command_post_failure(self):
        self._setup_subtitle_download_with_new_track(sub_remote_id="opensub_push_3", new_index=7)
        self.jf_srv.routes[("GET", "/Sessions")] = (200, [
            {
                "Id": "sess-fail",
                "DeviceId": "lumio-1",
                "DeviceName": "Lumio Arc 7",
                "SupportsRemoteControl": True,
                "SupportedCommands": ["SetSubtitleStreamIndex"],
                "NowPlayingItem": {"Id": MOVIE_JF_ID},
            },
            {
                "Id": "sess-ok",
                "DeviceId": "bedroom-tv",
                "DeviceName": "Bedroom TV",
                "SupportsRemoteControl": True,
                "SupportedCommands": ["SetSubtitleStreamIndex"],
                "NowPlayingItem": {"Id": MOVIE_JF_ID},
            },
        ])
        self.jf_srv.routes[("POST", "/Sessions/sess-fail/Command")] = (502, {"error": "device unreachable"})
        ok_bodies = []
        self.jf_srv.routes[("POST", "/Sessions/sess-ok/Command")] = (
            lambda qs, hdrs, body: (ok_bodies.append(json.loads(body.decode("utf-8"))), (204, {}))[1]
        )

        code, res = self.service.download_subtitle({
            "jellyfinItemId": MOVIE_JF_ID,
            "subtitleId": "opensub_push_3",
        })
        self.assertEqual(code, 200)
        self.assertTrue(res["ok"])
        self.assertEqual(res["addedTrackIndex"], 7)
        self.assertEqual(res["pushedSessions"], ["Bedroom TV"])
        self.assertEqual(len(ok_bodies), 1)
        self.assertEqual(ok_bodies[0]["Name"], "SetSubtitleStreamIndex")
        self.assertEqual(ok_bodies[0]["Arguments"]["Index"], "7")
        self.assertEqual(ok_bodies[0]["Arguments"]["Reload"], "true")
        self.assertTrue(bool(ok_bodies[0]["Arguments"].get("Version")))

    def test_download_subtitle_overwrite_at_same_filename_removes_orig_and_pushes(self):
        # PC-S2: Re-downloading subtitle that overwrites existing file at same index/path
        sub_path = os.path.join(self.tmp.name, "Dune.2024.en.srt")
        orig_path = f"{sub_path}.orig"
        with open(sub_path, "w", encoding="utf-8") as f:
            f.write("1\n00:00:01,000 --> 00:00:02,000\nOld subtitle\n")
        with open(orig_path, "w", encoding="utf-8") as f:
            f.write("1\n00:00:01,000 --> 00:00:02,000\nStale orig backup\n")

        item_doc = {
            "Id": MOVIE_JF_ID,
            "Type": "Movie",
            "Name": "Dune: Part Two",
            "MediaSources": [{
                "Id": MOVIE_JF_ID,
                "MediaStreams": [
                    {"Type": "Video", "Index": 0, "Codec": "h264"},
                    {
                        "Type": "Subtitle",
                        "Index": 4,
                        "Language": "eng",
                        "DisplayTitle": "English External",
                        "Codec": "srt",
                        "IsExternal": True,
                        "IsTextSubtitleStream": True,
                        "Path": sub_path,
                    },
                ],
            }],
        }
        self.jf_srv.routes[("GET", f"/Users/{USER_AYUSH_ID}/Items/{MOVIE_JF_ID}")] = (200, item_doc)

        def _overwrite_sub(qs, hdrs, body):
            # Overwrite same file with different size/content
            with open(sub_path, "w", encoding="utf-8") as f:
                f.write("1\n00:00:01,000 --> 00:00:03,500\nFreshly downloaded replacement subtitle!\n")
            return (204, {})

        self.jf_srv.routes[("POST", f"/Items/{MOVIE_JF_ID}/RemoteSearch/Subtitles/opensub_overwrite")] = _overwrite_sub
        self.jf_srv.routes[("POST", f"/Items/{MOVIE_JF_ID}/Refresh")] = (204, {})
        self.jf_srv.routes[("GET", "/Sessions")] = (200, [{
            "Id": "sess-tv",
            "DeviceId": "lumio-1",
            "DeviceName": "Lumio Arc 7",
            "SupportsRemoteControl": True,
            "SupportedCommands": ["SetSubtitleStreamIndex"],
            "NowPlayingItem": {"Id": MOVIE_JF_ID},
        }])
        pushed = []
        self.jf_srv.routes[("POST", "/Sessions/sess-tv/Command")] = (
            lambda qs, hdrs, body: (pushed.append(json.loads(body.decode("utf-8"))), (204, {}))[1]
        )

        t0 = time.monotonic()
        code, res = self.service.download_subtitle({
            "jellyfinItemId": MOVIE_JF_ID,
            "subtitleId": "opensub_overwrite",
        })
        elapsed = time.monotonic() - t0
        self.assertEqual(code, 200)
        self.assertLess(elapsed, 2.0)  # Must NOT stall for full 6s refresh timeout
        self.assertEqual(res["addedTrackIndex"], 4)
        self.assertFalse(os.path.exists(orig_path))  # Stale .orig backup removed
        self.assertEqual(len(pushed), 1)
        self.assertEqual(pushed[0]["Arguments"]["Index"], "4")
        self.assertEqual(pushed[0]["Arguments"]["Reload"], "true")

    def test_download_info_includes_is_external_and_vtt_etag_304_no_cache(self):
        # PC-S7 & X-2: download_info exposes isExternal; VTT proxy uses Cache-Control: no-cache + strong ETag + 304
        self._install_phase2_mocks()
        code_dl, info = self.service.download_info(jellyfin_item_id_raw=EP1_JF_ID)
        self.assertEqual(code_dl, 200)
        self.assertEqual(len(info["subtitles"]), 1)
        self.assertIn("isExternal", info["subtitles"][0])
        self.assertIsInstance(info["subtitles"][0]["isExternal"], bool)

        # Start ephemeral pcapi HTTP server to test VTT ETag / 304 / Cache-Control / HEAD
        vtt_body = b"WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHello VTT\n"
        self.jf_srv.routes[("GET", f"/Videos/{EP1_JF_ID}/{EP1_JF_ID}/Subtitles/3/0/Stream.vtt")] = (
            "raw", 200, vtt_body, "text/vtt; charset=utf-8", {}
        )
        self.jf_srv.routes[("HEAD", f"/Videos/{EP1_JF_ID}/{EP1_JF_ID}/Subtitles/3/0/Stream.vtt")] = (
            "raw", 200, b"", "text/vtt; charset=utf-8", {}
        )
        old_watch = pcapi.WATCH
        pcapi.WATCH = self.service
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), pcapi.H)
        t = threading.Thread(target=httpd.serve_forever, daemon=True)
        t.start()
        try:
            port = httpd.server_address[1]
            url = f"http://127.0.0.1:{port}/pc/api/watch/subtitles/{EP1_JF_ID}/{EP1_JF_ID}/3.vtt"
            req1 = urllib.request.Request(url, headers={"Tailscale-User-Login": "ayush@example.com"})
            with mock.patch.object(pcapi, "get_allowed_logins", return_value={"ayush@example.com"}):
                with urllib.request.urlopen(req1, timeout=5) as r1:
                    self.assertEqual(r1.status, 200)
                    self.assertEqual(r1.headers.get("Cache-Control"), "no-cache")
                    etag = r1.headers.get("ETag")
                    self.assertTrue(etag and etag.startswith('"') and etag.endswith('"'))
                    self.assertIsNone(r1.headers.get("Accept-Ranges"))
                    self.assertEqual(r1.read(), vtt_body)

                # Conditional GET with If-None-Match -> 304 Not Modified
                req2 = urllib.request.Request(
                    url,
                    headers={"Tailscale-User-Login": "ayush@example.com", "If-None-Match": etag},
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx304:
                    urllib.request.urlopen(req2, timeout=5)
                self.assertEqual(ctx304.exception.code, 304)
                self.assertEqual(ctx304.exception.headers.get("Cache-Control"), "no-cache")
                self.assertEqual(ctx304.exception.headers.get("ETag"), etag)
                ctx304.exception.close()

                # HEAD with offsetMs != 0 returns 200 no-cache cleanly without shifting body
                req_head = urllib.request.Request(
                    f"{url}?offsetMs=1500",
                    method="HEAD",
                    headers={"Tailscale-User-Login": "ayush@example.com"},
                )
                with urllib.request.urlopen(req_head, timeout=5) as rh:
                    self.assertEqual(rh.status, 200)
                    self.assertEqual(rh.headers.get("Cache-Control"), "no-cache")
                    self.assertEqual(rh.read(), b"")
        finally:
            httpd.shutdown()
            httpd.server_close()
            pcapi.WATCH = old_watch

    def test_playback_info_never_injects_baked_offset_srt_seconds(self):
        # X-3: playback-info must always return subtitleOffsetSeconds=0.0 even if offset store has an entry
        self._install_phase2_mocks()
        orig_fn = self.service._subtitle_offset_fn
        self.service._subtitle_offset_fn = lambda _item_id: 2.5
        try:
            code, data = self.service.playback_info({"jellyfinItemId": EP1_JF_ID})
            self.assertEqual(code, 200)
            self.assertEqual(data["subtitleOffsetSeconds"], 0.0)
        finally:
            self.service._subtitle_offset_fn = orig_fn


if __name__ == "__main__":
    unittest.main()
