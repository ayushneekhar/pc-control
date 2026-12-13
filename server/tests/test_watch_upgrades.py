import http.server
import json
import os
import socketserver
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from unittest import mock

SERVER_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
if SERVER_DIR not in sys.path:
    sys.path.insert(0, SERVER_DIR)

import gdrive_offload as gdrive_mod
import pcapi
import subtitle_offset as sub_off_mod
import watch as watch_mod


class _StubTranscoderHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    state = {}

    def log_message(self, fmt, *a):
        pass

    def _send_json(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_GET(self):
        if self.path == "/api/health":
            return self._send_json(200, {
                "ok": True,
                "nvenc": True,
                "cacheBytes": 1024,
                "maxCacheBytes": 20 * 1024 ** 3,
                "activeJobs": 0,
            })
        tok = self.headers.get("X-Emby-Token")
        self.state.setdefault("tokens", []).append(tok)
        if tok != "valid-user-token":
            return self._send_json(401, {"error": "Invalid Jellyfin token"})
        if self.path == "/api/transcode":
            return self._send_json(200, {
                "jobs": list(self.state.get("jobs", {}).values()),
                "cacheBytes": 1024,
                "maxCacheBytes": 20 * 1024 ** 3,
            })
        if self.path == "/api/transcode/job123":
            job = self.state.get("jobs", {}).get("job123")
            if not job:
                return self._send_json(404, {"error": "Job not found"})
            return self._send_json(200, job)
        if self.path == "/api/transcode/job123/file":
            payload = self.state.get("file_bytes", b"0123456789ABCDEF")
            rng = self.headers.get("Range")
            if rng and rng.startswith("bytes="):
                start_s, end_s = rng[len("bytes="):].split("-", 1)
                start = int(start_s)
                end = int(end_s) if end_s else len(payload) - 1
                chunk = payload[start:end + 1]
                self.send_response(206)
                self.send_header("Content-Type", "video/x-matroska")
                self.send_header("Content-Length", str(len(chunk)))
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("ETag", '"job123-16"')
                self.end_headers()
                self.wfile.write(chunk)
                return
            self.send_response(200)
            self.send_header("Content-Type", "video/x-matroska")
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Accept-Ranges", "bytes")
            self.end_headers()
            self.wfile.write(payload)
            return
        return self._send_json(404, {"error": "not found"})

    def do_HEAD(self):
        if self.path == "/api/transcode/job123/file":
            tok = self.headers.get("X-Emby-Token")
            if tok != "valid-user-token":
                return self._send_json(401, {"error": "Invalid Jellyfin token"})
            payload = self.state.get("file_bytes", b"0123456789ABCDEF")
            self.send_response(200)
            self.send_header("Content-Type", "video/x-matroska")
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Accept-Ranges", "bytes")
            self.end_headers()
            return
        return self._send_json(404, {"error": "not found"})

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw_body = self.rfile.read(n) if n > 0 else b"{}"
        tok = self.headers.get("X-Emby-Token")
        self.state.setdefault("tokens", []).append(tok)
        if tok != "valid-user-token":
            return self._send_json(401, {"error": "Invalid Jellyfin token"})
        body = json.loads(raw_body or b"{}")
        if self.path == "/api/transcode":
            job = {
                "id": "job123",
                "itemId": body.get("itemId"),
                "profile": body.get("profile"),
                "status": "ready",
                "progress": 1.0,
                "sizeBytes": len(self.state.get("file_bytes", b"0123456789ABCDEF")),
                "durationSeconds": 3600,
                "fileName": "Test.1080p.mkv",
                "encoder": "h264_nvenc",
            }
            self.state.setdefault("jobs", {})["job123"] = job
            return self._send_json(200, job)
        return self._send_json(404, {"error": "not found"})

    def do_DELETE(self):
        tok = self.headers.get("X-Emby-Token")
        if tok != "valid-user-token":
            return self._send_json(401, {"error": "Invalid Jellyfin token"})
        if self.path == "/api/transcode/job123":
            existed = self.state.get("jobs", {}).pop("job123", None) is not None
            return self._send_json(200 if existed else 404, {"deleted": existed})
        return self._send_json(404, {"error": "not found"})


class _FakeUrlResp:
    def __init__(self, body=b"{}", status=200):
        self._body = body
        self.status = status

    def read(self):
        return self._body

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


class WatchUpgradesServerTests(unittest.TestCase):
    def test_play_on_tv_with_start_syncplay_and_join_group(self):
        sent_requests = []

        def fake_urlopen(req, timeout=10):
            sent_requests.append((req.full_url, req.get_method(), req.data))
            return _FakeUrlResp(b"{}")

        sessions = [{
            "Id": "sess-proj",
            "DeviceName": "Lumio Arc 7",
            "Client": "Projector Jellyfin TV",
            "SupportsRemoteControl": True,
            "LastActivityDate": "2026-12-04T10:00:00Z",
        }]
        item_id = "a" * 32

        with mock.patch.object(pcapi, "_jellyfin_api_key", return_value="jf-key"), \
             mock.patch.object(pcapi, "_jellyfin_get_sessions", return_value=sessions), \
             mock.patch.object(pcapi.urllib.request, "urlopen", side_effect=fake_urlopen):
            code, res = pcapi.jellyfin_play_on_tv({
                "jellyfinItemId": item_id,
                "mediaType": "movie",
                "title": "Dune",
                "startPositionTicks": 120_000_000,
                "startSyncPlay": True,
            })
            self.assertEqual(code, 200)
            self.assertTrue(res["ok"])
            self.assertEqual(res["action"], "play")
            self.assertTrue(res["syncPlay"]["dispatched"])
            self.assertEqual(res["syncPlay"]["action"], "create")

            self.assertEqual(len(sent_requests), 2)
            self.assertIn("/Sessions/sess-proj/Playing?", sent_requests[0][0])
            self.assertIn("/Sessions/sess-proj/Command", sent_requests[1][0])
            cmd_payload = json.loads(sent_requests[1][2].decode("utf-8"))
            self.assertEqual(cmd_payload["Name"], "SendString")
            self.assertEqual(cmd_payload["Arguments"]["String"], "syncplay:create")
            self.assertEqual(cmd_payload["Arguments"]["SyncPlayAction"], "create")
            self.assertEqual(cmd_payload["Arguments"]["ItemId"], item_id)
            self.assertEqual(cmd_payload["Arguments"]["StartPositionTicks"], "120000000")

            # Now test joining an explicit groupId
            sent_requests.clear()
            code2, res2 = pcapi.jellyfin_play_on_tv({
                "jellyfinItemId": item_id,
                "mediaType": "movie",
                "syncPlayGroupId": "grp-99a8",
            })
            self.assertEqual(code2, 200)
            self.assertEqual(res2["syncPlay"]["action"], "join")
            self.assertEqual(res2["syncPlay"]["groupId"], "grp-99a8")
            cmd_payload2 = json.loads(sent_requests[1][2].decode("utf-8"))
            self.assertEqual(cmd_payload2["Arguments"]["String"], "syncplay:join:grp-99a8")
            self.assertEqual(cmd_payload2["Arguments"]["SyncPlayGroupId"], "grp-99a8")

        # Invalid syncPlayGroupId rejected with 400
        bad_code, bad_res = pcapi.jellyfin_play_on_tv({
            "jellyfinItemId": item_id,
            "syncPlayGroupId": "../bad",
        })
        self.assertEqual(bad_code, 400)
        self.assertFalse(bad_res["ok"])

    def test_transcoder_proxy_routes_range_streaming_and_tailscale_only_guard(self):
        _StubTranscoderHandler.state = {
            "jobs": {},
            "tokens": [],
            "file_bytes": b"0123456789ABCDEF",
        }
        trans_srv = socketserver.ThreadingTCPServer(("127.0.0.1", 0), _StubTranscoderHandler)
        trans_srv.daemon_threads = True
        trans_port = trans_srv.server_address[1]
        trans_thread = threading.Thread(target=trans_srv.serve_forever, daemon=True)
        trans_thread.start()

        ws = watch_mod.WatchService(
            seerr_client_fn=lambda: None,
            jellyfin_url_fn=lambda: "http://127.0.0.1:8096",
            jellyfin_key_fn=lambda: "jf-key",
            arr_config_fn=lambda: {},
            transcoder_url_fn=lambda: f"http://127.0.0.1:{trans_port}",
        )

        # Simulate token refresh on first 401
        tok_calls = [0]

        def fake_token(force_refresh=False):
            tok_calls[0] += 1
            return "valid-user-token" if force_refresh or tok_calls[0] > 1 else "stale-token"

        ws.get_user_access_token = fake_token

        pc_srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        pc_port = pc_srv.server_address[1]
        pc_thread = threading.Thread(target=pc_srv.serve_forever, daemon=True)
        pc_thread.start()

        try:
            with mock.patch.object(pcapi, "_watch_service", return_value=ws), \
                 mock.patch.object(pcapi, "ALLOWED_LOGINS", {"ayush@example.com"}), \
                 mock.patch.object(pcapi, "api_token_authorized", return_value=True):
                ts_hdrs = {"Tailscale-User-Login": "ayush@example.com"}

                # 1. Cloudflare/Public API request to /pc/api/watch/transcode must be rejected with 403
                cf_req = urllib.request.Request(
                    f"http://127.0.0.1:{pc_port}/pc/api/watch/transcode/health",
                    headers={"Authorization": "Bearer pub-tok", "CF-Ray": "abc"},
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(cf_req, timeout=5)
                self.assertEqual(ctx.exception.code, 403)
                err_body = json.loads(ctx.exception.read().decode("utf-8"))
                self.assertTrue(err_body.get("tailscaleRequired"))

                # 2. Tailscale health check succeeds
                req_h = urllib.request.Request(
                    f"http://127.0.0.1:{pc_port}/pc/api/watch/transcode/health",
                    headers=ts_hdrs,
                )
                with urllib.request.urlopen(req_h, timeout=5) as r:
                    health = json.loads(r.read().decode("utf-8"))
                self.assertTrue(health["ok"])
                self.assertTrue(health["nvenc"])

                # 3. POST /pc/api/watch/transcode starts job (and auto-retries on 401 stale token)
                item_id = "b" * 32
                req_start = urllib.request.Request(
                    f"http://127.0.0.1:{pc_port}/pc/api/watch/transcode",
                    data=json.dumps({"jellyfinItemId": item_id, "profile": "1080p"}).encode("utf-8"),
                    method="POST",
                    headers={**ts_hdrs, "Content-Type": "application/json"},
                )
                with urllib.request.urlopen(req_start, timeout=5) as r:
                    job = json.loads(r.read().decode("utf-8"))
                self.assertEqual(job["id"], "job123")
                self.assertEqual(job["downloadUrl"], "/pc/api/watch/transcode/job123/file")

                # 4. GET /pc/api/watch/transcode/job123/file with Range header streams 206 bytes
                req_rng = urllib.request.Request(
                    f"http://127.0.0.1:{pc_port}/pc/api/watch/transcode/job123/file",
                    headers={**ts_hdrs, "Range": "bytes=4-9"},
                )
                with urllib.request.urlopen(req_rng, timeout=5) as r:
                    self.assertEqual(r.status, 206)
                    self.assertEqual(r.headers.get("Content-Range"), "bytes 4-9/16")
                    self.assertEqual(r.read(), b"456789")

                # 5. HEAD /pc/api/watch/transcode/job123/file works
                req_head = urllib.request.Request(
                    f"http://127.0.0.1:{pc_port}/pc/api/watch/transcode/job123/file",
                    method="HEAD",
                    headers=ts_hdrs,
                )
                with urllib.request.urlopen(req_head, timeout=5) as r:
                    self.assertEqual(r.status, 200)
                    self.assertEqual(r.headers.get("Content-Length"), "16")

                # 6. DELETE /pc/api/watch/transcode/job123 works
                req_del = urllib.request.Request(
                    f"http://127.0.0.1:{pc_port}/pc/api/watch/transcode/job123",
                    method="DELETE",
                    headers=ts_hdrs,
                )
                with urllib.request.urlopen(req_del, timeout=5) as r:
                    del_res = json.loads(r.read().decode("utf-8"))
                self.assertTrue(del_res["deleted"])
        finally:
            pc_srv.shutdown()
            pc_srv.server_close()
            trans_srv.shutdown()
            trans_srv.server_close()

    def test_multi_version_media_sources_and_subtitle_offset_in_playback_info(self):
        item_id = "c" * 32
        ms_4k = {
            "Id": "ms_4k",
            "Name": "Movie 2160p Remux",
            "Container": "mkv",
            "Size": 40 * 1024 ** 3,
            "RunTimeTicks": 7200 * 10_000_000,
            "MediaStreams": [
                {"Type": "Video", "Width": 3840, "Height": 2160, "Codec": "hevc", "VideoRange": "HDR", "VideoRangeType": "HDR10"},
                {"Type": "Audio", "Index": 1, "Codec": "aac", "Language": "eng", "IsDefault": True, "Channels": 6},
            ],
        }
        ms_1080 = {
            "Id": "ms_1080",
            "Name": "Movie 1080p WEB-DL",
            "Container": "mp4",
            "Size": 6 * 1024 ** 3,
            "RunTimeTicks": 7200 * 10_000_000,
            "MediaStreams": [
                {"Type": "Video", "Width": 1920, "Height": 1080, "Codec": "h264"},
                {"Type": "Audio", "Index": 1, "Codec": "aac", "Language": "eng", "IsDefault": True, "Channels": 2},
            ],
        }
        fake_item = {
            "Id": item_id,
            "Name": "Interstellar",
            "Type": "Movie",
            "RunTimeTicks": 7200 * 10_000_000,
            "MediaSources": [ms_4k, ms_1080],
            "UserData": {"PlaybackPositionTicks": 0},
        }
        ws = watch_mod.WatchService(
            seerr_client_fn=lambda: None,
            jellyfin_url_fn=lambda: "http://127.0.0.1:8096",
            jellyfin_key_fn=lambda: "jf-key",
            arr_config_fn=lambda: {},
            subtitle_offset_fn=lambda iid: 1.5 if iid == item_id else 0.0,
        )
        ws._jf_user_id = lambda timeout=5: "uid-1"
        ws._jf_get = lambda path, timeout=8: fake_item
        ws._jf_request = lambda method, path, body=None, timeout=10, include_client_meta=False: {
            "MediaSources": [ms_1080],
            "PlaySessionId": "ps-1",
        }
        ws.get_media_segments = lambda iid, uid=None, use_cache=True: []

        code, res = ws.playback_info({"jellyfinItemId": item_id, "mediaSourceId": "ms_1080"})
        self.assertEqual(code, 200)
        self.assertEqual(res["mediaSourceId"], "ms_1080")
        self.assertEqual(len(res["mediaSources"]), 2)
        self.assertEqual([s["id"] for s in res["mediaSources"]], ["ms_4k", "ms_1080"])
        # X-3: playback-info must NOT inject baked `.offset.srt` offsets into live subtitleOffsetSeconds
        self.assertEqual(res["subtitleOffsetSeconds"], 0.0)

    def test_watch_player_subtitle_offset_writes_and_resets(self):
        item_id = "d" * 32
        with tempfile.TemporaryDirectory() as tmp:
            media_path = os.path.join(tmp, "Inception.2010.mkv")
            srt_path = os.path.join(tmp, "Inception.2010.en.srt")
            with open(media_path, "wb") as f:
                f.write(b"fake")
            with open(srt_path, "w", encoding="utf-8") as f:
                f.write("1\n00:00:05,000 --> 00:00:07,000\nHello world\n")

            offset_path = sub_off_mod.build_offset_subtitle_path(media_path, "eng")
            store = sub_off_mod.SubtitleOffsetStore(tmp)

            base_item = {
                "Id": item_id,
                "Name": "Inception",
                "Type": "Movie",
                "Path": media_path,
                "MediaSources": [{
                    "Id": item_id,
                    "Path": media_path,
                    "MediaStreams": [
                        {"Type": "Subtitle", "Index": 2, "Language": "eng", "Codec": "subrip", "IsExternal": True, "Path": srt_path, "DisplayTitle": "English"},
                    ],
                }],
                "MediaStreams": [
                    {"Type": "Subtitle", "Index": 2, "Language": "eng", "Codec": "subrip", "IsExternal": True, "Path": srt_path, "DisplayTitle": "English"},
                ],
            }

            def fake_refresh(iid, uid=None, predicate=None, timeout=6.0, fields=None):
                streams = [
                    {"Type": "Subtitle", "Index": 2, "Language": "eng", "Codec": "subrip", "IsExternal": True, "Path": srt_path, "DisplayTitle": "English"},
                ]
                if os.path.isfile(offset_path):
                    streams.append({
                        "Type": "Subtitle", "Index": 3, "Language": "eng", "Codec": "subrip",
                        "IsExternal": True, "Path": offset_path, "DisplayTitle": "English (Offset)",
                    })
                return {
                    **base_item,
                    "MediaStreams": streams,
                    "MediaSources": [{**base_item["MediaSources"][0], "MediaStreams": streams}],
                }

            ws = watch_mod.WatchService(
                seerr_client_fn=lambda: None,
                jellyfin_url_fn=lambda: "http://127.0.0.1:8096",
                jellyfin_key_fn=lambda: "jf-key",
                arr_config_fn=lambda: {},
            )
            ws._jf_user_id = lambda timeout=5: "uid-1"
            ws._jf_get = lambda path, timeout=8: fake_refresh(item_id)
            ws.refresh_item_and_wait = fake_refresh

            with mock.patch.object(pcapi, "_jellyfin_api_key", return_value="jf-key"), \
                 mock.patch.object(pcapi, "_watch_service", return_value=ws), \
                 mock.patch.object(pcapi, "_subtitle_offset_store", return_value=store), \
                 mock.patch.dict(os.environ, {"PCAPI_SUBSYNC_MEDIA_ROOTS": tmp}):
                code, res = pcapi.watch_player_subtitle_offset({
                    "jellyfinItemId": item_id,
                    "subtitleStreamIndex": 2,
                    "offsetSeconds": 1.2,
                })
                self.assertEqual(code, 200)
                self.assertTrue(res["ok"])
                self.assertEqual(res["offsetSeconds"], 1.2)
                self.assertEqual(res["subtitleStreamIndex"], 3)
                self.assertTrue(os.path.isfile(offset_path))
                with open(offset_path, "r", encoding="utf-8") as f:
                    shifted_text = f.read()
                self.assertIn("00:00:06,200 --> 00:00:08,200", shifted_text)

                code2, res2 = pcapi.watch_player_subtitle_offset({
                    "jellyfinItemId": item_id,
                    "offsetSeconds": 0.0,
                })
                self.assertEqual(code2, 200)
                self.assertEqual(res2["offsetSeconds"], 0.0)
                self.assertFalse(os.path.exists(offset_path))

    def test_seerr_details_extracts_trailers_and_gdrive_archive(self):
        with tempfile.TemporaryDirectory() as tmp:
            meta_file = os.path.join(tmp, "metadata.json")
            with open(meta_file, "w", encoding="utf-8") as f:
                json.dump({
                    "Movies/Inception (2010)": {
                        "kind": "movie",
                        "title": "Inception",
                        "year": 2010,
                        "tmdb_id": 27205,
                        "size_bytes": 15 * 1024 ** 3,
                        "offloaded_at": 1732400000,
                    }
                }, f)

            mgr = gdrive_mod.GDriveOffloadManager(metadata_file=meta_file, start_worker=False)
            seerr = pcapi.SeerrClient()
            raw_detail = {
                "id": 27205,
                "title": "Inception",
                "releaseDate": "2010-07-16",
                "overview": "Dream heist.",
                "relatedVideos": [
                    {"site": "Vimeo", "key": "1234567", "type": "Trailer", "name": "Ignore Vimeo"},
                    {"site": "YouTube", "key": "abcDEF12345", "type": "Clip", "name": "Spinning Top Clip"},
                    {"site": "YouTube", "key": "YoHD9XEInc0", "type": "Trailer", "name": "Official Trailer"},
                    {"site": "YouTube", "key": "8hP9D6kZseM", "type": "Teaser", "name": "Teaser"},
                ],
            }

            with mock.patch.object(seerr, "_req", return_value=raw_detail), \
                 mock.patch.object(seerr, "_fetch_remote_ratings", return_value={}), \
                 mock.patch.object(seerr, "_fetch_recommendations", return_value=[]), \
                 mock.patch.object(pcapi, "_watch_service") as mock_ws, \
                 mock.patch.object(pcapi, "_gdrive_offload_manager", return_value=mgr):
                mock_ws.return_value.get_resume_state.return_value = None
                mock_ws.return_value.watchlist.contains.return_value = False

                code, item = seerr.details("movie", 27205)
                self.assertEqual(code, 200)
                self.assertEqual(item["trailerUrl"], "https://www.youtube.com/watch?v=YoHD9XEInc0")
                self.assertEqual([t["type"] for t in item["trailers"]], ["Trailer", "Teaser", "Clip"])
                self.assertIn("gdriveArchive", item)
                self.assertTrue(item["gdriveArchive"]["archived"])
                self.assertEqual(item["gdriveArchive"]["totalSizeBytes"], 15 * 1024 ** 3)
                self.assertEqual(item["gdriveArchive"]["items"][0]["relPath"], "Movies/Inception (2010)")

                # Second call hits static cache and still attaches live gdriveArchive
                code2, item2 = seerr.details("movie", 27205)
                self.assertEqual(code2, 200)
                self.assertTrue(item2["gdriveArchive"]["archived"])


if __name__ == "__main__":
    unittest.main()
