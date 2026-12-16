"""Webhook-driven & exact-deadline media lifecycle managers replacing high-frequency systemd timers:

1. `WebhookAutoSubsync` (replaces `auto-subsync.timer` 15m full HDD tree walk)
   - Triggered directly by Jellyfin `subtitledownload`/`itemadded`/`itemupdated` and
     Radarr/Sonarr `Download` webhooks.
   - Syncs only newly downloaded external `.srt` files in the affected item's folder,
     preserving 100% parity with `auto_subsync.py` state/locking/refresh behavior.
   - Blocks indefinitely (`Condition.wait()`) when idle -> 0 HDD walks/day.

2. `SeedingLifecycleManager` (replaces `qwen-seeding.timer` 10m qBittorrent poll)
   - Triggered by torrent completion / Radarr/Sonarr `Download` webhooks / startup check.
   - Preserves 100% parity with `~/tools/localagent/seed_check.py` & `agent.release_finished()`:
     * `qwen` torrents stopped complete -> removed from qBittorrent + `organize.release(content_path)`.
     * `radarr`/`tv-sonarr` torrents stopped complete at ratio >= 1.0 or seeding_time >= 24h AND
       verified imported (hardlink `st_nlink > 1` -> `deleteFiles="true"`, else Arr history
       `downloadFolderImported` -> `deleteFiles="false"`).
   - Computes exact earliest wakeup deadline (`24h - seeding_time` or estimated ratio-1.0 time)
     and sleeps indefinitely (`Event.wait()`) when 0 seeding torrents exist!

3. `ArrStalledCleaner` (replaces `arr-stalled-cleaner.timer` 15m Sonarr/Radarr poll)
   - Armed strictly by Radarr/Sonarr `Grab` webhooks (or non-empty queue at startup).
   - Disarmed immediately on `Download` webhook or when queues empty -> sleeps indefinitely
     with 0 API calls when nothing is downloading!
   - Preserves 100% parity with `~/remote-pc/bin/arr-stalled-cleaner.py` (`GRACE_SECONDS=1800`,
     `sizeleft` progress tracking, `is_stalled()`, `STATE_FILE` persistence, blocklist + re-search).
"""

from __future__ import annotations

import heapq
import json
import os
import stat
import sys
import threading
import time
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any, Callable

_SERVER_DIR = os.path.dirname(os.path.realpath(__file__))
if _SERVER_DIR not in sys.path:
    sys.path.insert(0, _SERVER_DIR)

import auto_subsync  # noqa: E402
import subsync  # noqa: E402

HOME = os.path.expanduser("~")

# ---- Auto-Subsync constants & helpers ----

DEFAULT_MEDIA_DIR = auto_subsync.DEFAULT_MEDIA_DIR
DEFAULT_SUBSYNC_STATE_FILE = auto_subsync.DEFAULT_STATE_FILE

# ---- Seeding lifecycle constants ----

QWEN_CATEGORY = "qwen"
RADARR_CATEGORY = "radarr"
SONARR_CATEGORY = "tv-sonarr"
ARR_CATEGORIES = (SONARR_CATEGORY, RADARR_CATEGORY)
ARR_RATIO_LIMIT = 1.0
ARR_SEED_SECONDS = 24 * 3600
STOPPED_COMPLETE = frozenset(("stoppedUP", "pausedUP"))
ACTIVE_SEEDING_STATES = frozenset(("uploading", "stalledUP", "forcedUP", "queuedUP"))
VIDEO_EXTS = frozenset((".mkv", ".mp4", ".avi", ".m4v", ".mov", ".ts", ".webm", ".wmv", ".mpg", ".mpeg"))

# ---- Stalled cleaner constants ----

STALLED_GRACE_SECONDS = int(os.environ.get("ARR_STALLED_GRACE_SEC", str(30 * 60)))
STALLED_STATE_FILE = Path(
    os.environ.get(
        "PCAPI_ARR_STALLED_STATE",
        str(Path.home() / ".local/state/arr-stalled-cleaner/state.json"),
    )
)
DEFAULT_ARR_APPS: list[tuple[str, int, Path]] = [
    ("sonarr", 8989, Path.home() / ".config/Sonarr/config.xml"),
    ("radarr", 7878, Path.home() / ".config/Radarr/config.xml"),
]


def _load_arr_api_key(cfg: Path) -> str:
    try:
        if not cfg.exists():
            return ""
        el = ET.parse(cfg).getroot().find("ApiKey")
        return (el.text or "").strip() if el is not None else ""
    except Exception:
        return ""


def _default_arr_request(method: str, url: str, key: str, timeout: float = 15.0) -> Any:
    req = urllib.request.Request(url, method=method, headers={"X-Api-Key": key})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        body = resp.read()
        return json.loads(body) if body else None


def _default_qwen_release_path(path: str) -> bool:
    """Invoke `~/tools/localagent/organize.py:release(path)` if available."""
    localagent_dir = os.path.join(HOME, "tools", "localagent")
    if not os.path.isdir(localagent_dir):
        return False
    if localagent_dir not in sys.path:
        sys.path.insert(0, localagent_dir)
    try:
        import organize  # type: ignore[import-not-found]

        return bool(organize.release(path))
    except Exception:
        return False


# ================================================================ 1. WebhookAutoSubsync


class WebhookAutoSubsync:
    """Event-driven external `.srt` auto-sync queue triggered by Jellyfin & Arr webhooks."""

    def __init__(
        self,
        *,
        media_dir: str = DEFAULT_MEDIA_DIR,
        state_file: str = DEFAULT_SUBSYNC_STATE_FILE,
        min_age_seconds: float = 10.0,
        resolve_item_path_fn: Callable[[str], str | None] | None = None,
        sync_fn: Callable[[str, str], dict[str, Any]] | None = None,
        refresh_fn: Callable[[], Any] | None = None,
        readonly_roots: list[str] | None = None,
        now_fn: Callable[[], float] | None = None,
        mono_fn: Callable[[], float] | None = None,
    ) -> None:
        self.media_dir = media_dir
        self.state_file = state_file
        self.min_age_seconds = max(0.0, float(min_age_seconds))
        self.resolve_item_path_fn = resolve_item_path_fn
        self.sync_fn = sync_fn
        self.refresh_fn = refresh_fn
        self.readonly_roots = readonly_roots
        self.now_fn = now_fn or time.time
        self.mono_fn = mono_fn or time.monotonic

        self._lock = threading.Lock()
        self._cond = threading.Condition(self._lock)
        self._stop = False
        self._thread: threading.Thread | None = None
        # Min-heap of `(due_mono, seq, target_path, item_id)`
        self._heap: list[tuple[float, int, str | None, str | None]] = []
        self._pending_keys: set[str] = set()
        self._seq = 0

    def start(self) -> "WebhookAutoSubsync":
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return self
            self._stop = False
            self._thread = threading.Thread(target=self._worker_loop, name="webhook-auto-subsync", daemon=True)
            self._thread.start()
        return self

    def stop(self, timeout: float = 2.0) -> None:
        with self._lock:
            self._stop = True
            self._cond.notify_all()
            t = self._thread
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=timeout)

    def enqueue(
        self,
        *,
        path: str | None = None,
        item_id: str | None = None,
        delay_seconds: float | None = None,
    ) -> bool:
        """Schedule a single file or item directory for auto-subsync after `delay_seconds`."""
        clean_path = path.strip() if isinstance(path, str) and path.strip() else None
        clean_id = item_id.strip() if isinstance(item_id, str) and item_id.strip() else None
        if not clean_path and not clean_id:
            return False

        # Reject known read-only paths immediately (e.g. gdrive-media)
        if clean_path:
            ro_roots = subsync.get_readonly_roots(self.readonly_roots)
            real_cand = os.path.realpath(clean_path)
            if any(subsync._is_within_root(real_cand, r) for r in ro_roots):
                return False

        key = f"p:{clean_path}" if clean_path else f"id:{clean_id}"
        delay = self.min_age_seconds if delay_seconds is None else max(0.0, float(delay_seconds))
        due = self.mono_fn() + delay

        self.start()
        with self._lock:
            if key in self._pending_keys:
                return False
            self._pending_keys.add(key)
            self._seq += 1
            heapq.heappush(self._heap, (due, self._seq, clean_path, clean_id))
            self._cond.notify_all()
        return True

    def enqueue_from_arr_webhook(self, source: str, payload: dict[str, Any]) -> bool:
        """Extract local media path from a Radarr/Sonarr `Download` webhook and enqueue."""
        if not isinstance(payload, dict):
            return False
        candidates: list[str] = []
        if source == "radarr":
            mf = payload.get("movieFile")
            if isinstance(mf, dict) and isinstance(mf.get("path"), str):
                candidates.append(mf["path"])
            m = payload.get("movie")
            if isinstance(m, dict) and isinstance(m.get("folderPath"), str):
                candidates.append(m["folderPath"])
        elif source == "sonarr":
            ef = payload.get("episodeFile")
            if isinstance(ef, dict) and isinstance(ef.get("path"), str):
                candidates.append(ef["path"])
            efs = payload.get("episodeFiles")
            if isinstance(efs, list):
                for item in efs:
                    if isinstance(item, dict) and isinstance(item.get("path"), str):
                        candidates.append(item["path"])
            s = payload.get("series")
            if isinstance(s, dict) and isinstance(s.get("path"), str):
                candidates.append(s["path"])

        enqueued = False
        for c in candidates:
            if c.strip():
                if self.enqueue(path=c.strip()):
                    enqueued = True
                    break
        return enqueued

    def _candidate_srts_for_path(self, target_path: str) -> list[str]:
        if not target_path or not self.media_dir or not os.path.isdir(self.media_dir):
            return []
        real_root = os.path.realpath(self.media_dir)
        ro_roots = subsync.get_readonly_roots(self.readonly_roots)
        if any(subsync._is_within_root(real_root, r) for r in ro_roots):
            return []

        real_target = os.path.realpath(target_path)
        if any(subsync._is_within_root(real_target, r) for r in ro_roots):
            return []
        if not subsync._is_within_root(real_target, real_root):
            return []

        if os.path.isfile(real_target):
            if auto_subsync.is_eligible_srt(os.path.basename(real_target)):
                return [real_target]
            scan_dir = os.path.dirname(real_target)
        elif os.path.isdir(real_target):
            scan_dir = real_target
        else:
            # File may have been deleted/renamed; inspect parent dir if still inside media_dir
            parent = os.path.dirname(real_target)
            if os.path.isdir(parent) and subsync._is_within_root(parent, real_root):
                scan_dir = parent
            else:
                return []

        out: list[str] = []
        try:
            entries = sorted(os.listdir(scan_dir))
        except OSError:
            return []
        for fname in entries:
            if not auto_subsync.is_eligible_srt(fname):
                continue
            full = os.path.join(scan_dir, fname)
            if os.path.isfile(full):
                out.append(os.path.realpath(full))
        return out

    def sync_target_now(self, *, path: str | None = None, item_id: str | None = None) -> dict[str, int]:
        """Synchronously check and auto-sync eligible new `.srt` files for one target path/item_id."""
        summary = {"scanned": 0, "synced": 0, "skipped": 0, "failed": 0}
        resolved_path = path
        if not resolved_path and item_id and self.resolve_item_path_fn is not None:
            try:
                resolved_path = self.resolve_item_path_fn(item_id)
            except Exception:
                resolved_path = None
        if not resolved_path:
            return summary

        srts = self._candidate_srts_for_path(resolved_path)
        summary["scanned"] = len(srts)
        if not srts:
            return summary

        real_media_root = os.path.realpath(self.media_dir)
        do_sync = self.sync_fn or (
            lambda video, srt: subsync.auto_sync_subtitle(
                video_path=video,
                sub_path=srt,
                media_roots=[real_media_root],
                readonly_roots=self.readonly_roots,
                state_file=self.state_file,
            )
        )
        clock = self.now_fn

        for srt_path in srts:
            try:
                mtime, size = auto_subsync._stat_signature(srt_path)
            except OSError:
                continue

            state = auto_subsync.load_state(self.state_file)
            files_state = state.setdefault("files", {})
            if auto_subsync._matches_state(files_state.get(srt_path), mtime, size):
                summary["skipped"] += 1
                continue

            if self.min_age_seconds > 0 and (clock() - mtime) < self.min_age_seconds:
                # Re-enqueue with remaining settle time so brand-new writes still get synced!
                rem = max(0.25, self.min_age_seconds - (clock() - mtime) + 0.5)
                self.enqueue(path=srt_path, delay_seconds=rem)
                summary["skipped"] += 1
                continue

            video_path = auto_subsync.find_matching_video(srt_path)
            if not video_path:
                summary["skipped"] += 1
                continue

            with subsync.path_lock(srt_path):
                try:
                    cur_mtime, cur_size = auto_subsync._stat_signature(srt_path)
                except OSError:
                    continue
                latest_state = auto_subsync.load_state(self.state_file)
                latest_files = latest_state.setdefault("files", {})
                if auto_subsync._matches_state(latest_files.get(srt_path), cur_mtime, cur_size):
                    summary["skipped"] += 1
                    continue
                if self.min_age_seconds > 0 and (clock() - cur_mtime) < self.min_age_seconds:
                    summary["skipped"] += 1
                    continue

                try:
                    res = do_sync(video_path, srt_path)
                    new_mtime, new_size = auto_subsync._stat_signature(srt_path)
                    entry = {
                        "mtime": new_mtime,
                        "size": new_size,
                        "status": "synced",
                        "offsetMs": res.get("offsetMs", 0) if isinstance(res, dict) else 0,
                        "framerateScale": res.get("framerateScale") if isinstance(res, dict) else None,
                        "updatedAt": int(clock()),
                    }
                    with subsync.path_lock(self.state_file):
                        st = auto_subsync.load_state(self.state_file)
                        st.setdefault("files", {})[srt_path] = entry
                        auto_subsync.save_state(self.state_file, st)
                    summary["synced"] += 1
                    print(
                        f"[auto-subsync] synced {os.path.basename(srt_path)} "
                        f"(offset={entry['offsetMs']}ms, scale={entry['framerateScale']})",
                        flush=True,
                    )
                except Exception as exc:
                    entry = {
                        "mtime": cur_mtime,
                        "size": cur_size,
                        "status": "failed",
                        "error": str(exc)[:240],
                        "updatedAt": int(clock()),
                    }
                    with subsync.path_lock(self.state_file):
                        st = auto_subsync.load_state(self.state_file)
                        st.setdefault("files", {})[srt_path] = entry
                        auto_subsync.save_state(self.state_file, st)
                    summary["failed"] += 1
                    print(f"[auto-subsync] failed {os.path.basename(srt_path)}: {exc}", file=sys.stderr, flush=True)

        if summary["synced"] > 0:
            ref = self.refresh_fn or auto_subsync.trigger_jellyfin_library_refresh
            try:
                ref()
            except Exception:
                pass
        return summary

    def _worker_loop(self) -> None:
        while True:
            with self._lock:
                while not self._stop and not self._heap:
                    self._cond.wait()
                if self._stop:
                    return
                due, _seq, path, item_id = self._heap[0]
                wait_s = due - self.mono_fn()
                if wait_s > 0:
                    self._cond.wait(timeout=wait_s)
                    continue
                heapq.heappop(self._heap)
                key = f"p:{path}" if path else f"id:{item_id}"
                self._pending_keys.discard(key)

            try:
                self.sync_target_now(path=path, item_id=item_id)
            except Exception as exc:
                print(f"webhook-auto-subsync error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)


# ================================================================ 2. SeedingLifecycleManager


def arr_met_share_limit(t: dict[str, Any]) -> bool:
    """Exact parity with `seed_check.py:_arr_met_limit`."""
    return (
        t.get("state") in STOPPED_COMPLETE
        and float(t.get("progress") or 0) >= 1.0
        and (
            float(t.get("ratio") or 0) >= ARR_RATIO_LIMIT
            or float(t.get("seeding_time") or 0) >= ARR_SEED_SECONDS
        )
    )


def compute_next_seeding_wakeup_s(torrents: list[dict[str, Any]]) -> float | None:
    """Compute exact seconds until the earliest seeding torrent could meet its share limit.

    Returns `None` when no `qwen`/`radarr`/`tv-sonarr` torrents need future checking (0 idle wakeups!).
    """
    relevant_cats = {QWEN_CATEGORY, RADARR_CATEGORY, SONARR_CATEGORY}
    earliest: float | None = None

    def _consider(sec: float) -> None:
        nonlocal earliest
        s = max(5.0, float(sec))
        if earliest is None or s < earliest:
            earliest = s

    for t in torrents:
        if not isinstance(t, dict):
            continue
        cat = str(t.get("category") or "")
        if cat not in relevant_cats:
            continue
        state = str(t.get("state") or "")
        progress = float(t.get("progress") or 0.0)
        if state in STOPPED_COMPLETE and progress >= 1.0:
            # Stopped & complete but still present (e.g. waiting for Arr import): recheck in 2m.
            _consider(120.0)
            continue
        if state in ACTIVE_SEEDING_STATES or progress >= 1.0:
            seed_time = float(t.get("seeding_time") or 0.0)
            rem_time = max(5.0, ARR_SEED_SECONDS - seed_time)
            _consider(rem_time)
            upspeed = float(t.get("upspeed") or 0.0)
            ratio = float(t.get("ratio") or 0.0)
            size = float(t.get("size") or t.get("completed") or 0.0)
            if upspeed > 0 and size > 0 and ratio < ARR_RATIO_LIMIT:
                rem_bytes = max(0.0, (ARR_RATIO_LIMIT - ratio) * size)
                est_ratio_s = min(3600.0, max(30.0, rem_bytes / upspeed))
                _consider(est_ratio_s)
    return earliest


class SeedingLifecycleManager:
    """Event-driven & exact-deadline torrent seed cleanup replacing `qwen-seeding.timer`."""

    def __init__(
        self,
        *,
        qbt_fn: Callable[..., Any],
        is_hdd_mounted_fn: Callable[[], bool] | None = None,
        arr_apps: list[tuple[str, int, Path]] | None = None,
        arr_req_fn: Callable[[str, str, str], Any] | None = None,
        release_qwen_path_fn: Callable[[str], bool] | None = None,
        hdd_mount_path: str | None = None,
    ) -> None:
        self.qbt_fn = qbt_fn
        self.hdd_mount_path = hdd_mount_path or os.environ.get("PCAPI_HDD_MNT", "/run/media/ayushlive/New Volume")
        self.is_hdd_mounted_fn = is_hdd_mounted_fn or (lambda: os.path.ismount(self.hdd_mount_path))
        self.arr_apps = {name: (port, cfg) for name, port, cfg in (arr_apps or DEFAULT_ARR_APPS)}
        self.arr_req_fn = arr_req_fn or _default_arr_request
        self.release_qwen_path_fn = release_qwen_path_fn or _default_qwen_release_path

        self._lock = threading.Lock()
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._next_wait_s: float | None = None

    def start(self) -> "SeedingLifecycleManager":
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return self
            self._stop.clear()
            self._thread = threading.Thread(target=self._loop, name="seeding-lifecycle", daemon=True)
            self._thread.start()
        return self

    def stop(self, timeout: float = 2.0) -> None:
        self._stop.set()
        self._wake.set()
        t = self._thread
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=timeout)

    def notify_event(self) -> None:
        """Wake immediately on Radarr/Sonarr Download webhook or torrent completion delta."""
        self.start()
        self._wake.set()

    def on_torrents_delta(self, torrents_map: dict[str, dict[str, Any]]) -> None:
        """Called by DownloadsEventPublisher on maindata updates; wakes only if a torrent finished/met limit."""
        for t in torrents_map.values():
            if not isinstance(t, dict):
                continue
            cat = str(t.get("category") or "")
            if cat == QWEN_CATEGORY and t.get("state") in STOPPED_COMPLETE and float(t.get("progress") or 0) >= 1.0:
                self.notify_event()
                return
            if cat in ARR_CATEGORIES and arr_met_share_limit(t):
                self.notify_event()
                return

    def _torrent_files(self, t: dict[str, Any]) -> list[str]:
        try:
            files = self.qbt_fn("torrents/files", hash=t["hash"])
            if files and t.get("save_path"):
                return [os.path.normpath(os.path.join(t["save_path"], f["name"])) for f in files if isinstance(f, dict) and f.get("name")]
        except Exception:
            pass
        cp = t.get("content_path")
        if not cp:
            return []
        p = Path(cp)
        if p.is_file():
            return [str(p)]
        if p.is_dir():
            return [str(x) for x in p.rglob("*") if x.is_file()]
        return []

    def _has_hardlink_copy(self, t: dict[str, Any]) -> bool:
        paths = self._torrent_files(t)
        if not paths:
            return False
        videos = [
            p
            for p in paths
            if Path(p).suffix.lower() in VIDEO_EXTS and "sample" not in Path(p).name.lower()
        ]
        targets = videos or paths
        checked = 0
        for p in targets:
            try:
                st = os.lstat(p)
            except OSError:
                return False
            if not stat.S_ISREG(st.st_mode) or st.st_nlink <= 1:
                return False
            checked += 1
        return checked > 0

    def _arr_api_imported(self, t: dict[str, Any]) -> bool:
        h = str(t.get("hash") or "").upper()
        if not h:
            return False
        cat = str(t.get("category") or "")
        app_name = "radarr" if cat == RADARR_CATEGORY else "sonarr" if cat == SONARR_CATEGORY else None
        if not app_name or app_name not in self.arr_apps:
            return False
        port, cfg = self.arr_apps[app_name]
        key = _load_arr_api_key(cfg)
        if not key:
            return False
        try:
            data = self.arr_req_fn("GET", f"http://127.0.0.1:{port}/api/v3/history?downloadId={h}&pageSize=50", key)
        except Exception:
            return False
        records = data.get("records") if isinstance(data, dict) else []
        return any(
            isinstance(r, dict)
            and r.get("eventType") == "downloadFolderImported"
            and (not r.get("downloadId") or str(r["downloadId"]).upper() == h)
            for r in (records or [])
        )

    def check_once(self) -> dict[str, Any]:
        """Run one seeding cleanup pass and compute exact next wakeup delay."""
        released_qwen: list[str] = []
        released_arr: list[str] = []
        if not self.is_hdd_mounted_fn():
            return {"qwen": released_qwen, "arr": released_arr, "next_wait_s": None}

        try:
            all_torrents = self.qbt_fn("torrents/info", filter="all")
        except Exception:
            return {"qwen": released_qwen, "arr": released_arr, "next_wait_s": 300.0}
        if not isinstance(all_torrents, list):
            all_torrents = []

        remaining: list[dict[str, Any]] = []
        for t in all_torrents:
            if not isinstance(t, dict):
                continue
            cat = str(t.get("category") or "")
            if cat == QWEN_CATEGORY:
                if t.get("state") in STOPPED_COMPLETE and float(t.get("progress") or 0) >= 1.0:
                    try:
                        self.qbt_fn("torrents/delete", hashes=t["hash"], deleteFiles="false")
                        cp = t.get("content_path")
                        if cp:
                            self.release_qwen_path_fn(str(cp))
                        released_qwen.append(str(t.get("name") or t.get("hash") or ""))
                        continue
                    except Exception:
                        pass
                remaining.append(t)
            elif cat in ARR_CATEGORIES:
                if arr_met_share_limit(t):
                    hardlinked = self._has_hardlink_copy(t)
                    if hardlinked or self._arr_api_imported(t):
                        try:
                            self.qbt_fn(
                                "torrents/delete",
                                hashes=t["hash"],
                                deleteFiles="true" if hardlinked else "false",
                            )
                            released_arr.append(str(t.get("name") or t.get("hash") or ""))
                            continue
                        except Exception:
                            pass
                remaining.append(t)

        next_wait_s = compute_next_seeding_wakeup_s(remaining)
        with self._lock:
            self._next_wait_s = next_wait_s
        return {"qwen": released_qwen, "arr": released_arr, "next_wait_s": next_wait_s}

    def _loop(self) -> None:
        while not self._stop.is_set():
            self._wake.clear()
            try:
                res = self.check_once()
                wait_s = res.get("next_wait_s")
            except Exception as exc:
                print(f"seeding-lifecycle error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
                wait_s = 300.0
            if self._stop.is_set():
                return
            if wait_s is None:
                # Zero seeding torrents -> sleep indefinitely with 0 wakeups!
                self._wake.wait()
            else:
                self._wake.wait(timeout=max(5.0, float(wait_s)))


# ================================================================ 3. ArrStalledCleaner


def is_arr_queue_record_stalled(rec: dict[str, Any]) -> bool:
    """Exact parity with `arr-stalled-cleaner.py:is_stalled`."""
    err = str(rec.get("errorMessage") or "").lower()
    if "stalled" in err or "no connections" in err:
        return True
    for msg in rec.get("statusMessages") or []:
        if not isinstance(msg, dict):
            continue
        text = " ".join([str(msg.get("title") or ""), *(str(m) for m in (msg.get("messages") or []))]).lower()
        if "stalled" in text or "no connections" in text:
            return True
    return False


class ArrStalledCleaner:
    """Webhook-armed stalled download cleaner replacing `arr-stalled-cleaner.timer`.

    Sleeps indefinitely (0 wakeups, 0 API calls) when Sonarr/Radarr queues are empty.
    Armed on Radarr/Sonarr `Grab` webhooks; sleeps exact remaining grace time for
    stalled items or `active_check_s` while non-stalled downloads are in progress;
    disarms immediately on `Download` webhook or when queues empty.
    """

    def __init__(
        self,
        *,
        apps: list[tuple[str, int, Path]] | None = None,
        state_file: Path | str = STALLED_STATE_FILE,
        grace_seconds: float = STALLED_GRACE_SECONDS,
        active_check_s: float = 300.0,
        api_req_fn: Callable[[str, str, str], Any] | None = None,
        key_loader_fn: Callable[[Path], str] | None = None,
        clock_fn: Callable[[], float] | None = None,
    ) -> None:
        self.apps = list(apps) if apps is not None else list(DEFAULT_ARR_APPS)
        self.state_file = Path(state_file)
        self.grace_seconds = max(1.0, float(grace_seconds))
        self.active_check_s = max(5.0, float(active_check_s))
        self.api_req_fn = api_req_fn or _default_arr_request
        self.key_loader_fn = key_loader_fn or _load_arr_api_key
        self.clock_fn = clock_fn or time.time

        self._lock = threading.Lock()
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._armed = False

    def start(self) -> "ArrStalledCleaner":
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return self
            self._stop.clear()
            self._thread = threading.Thread(target=self._loop, name="arr-stalled-cleaner", daemon=True)
            self._thread.start()
        return self

    def stop(self, timeout: float = 2.0) -> None:
        self._stop.set()
        self._wake.set()
        t = self._thread
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=timeout)

    def on_grab(self) -> None:
        """Arm stalled-download monitoring when Radarr/Sonarr grabs a release."""
        with self._lock:
            self._armed = True
        self.start()
        self._wake.set()

    def on_download(self) -> None:
        """Recheck queue immediately on Radarr/Sonarr import (disarms if queue is now empty)."""
        self.start()
        self._wake.set()

    def _load_state(self) -> dict[str, Any]:
        try:
            raw = json.loads(self.state_file.read_text(encoding="utf-8"))
            return raw if isinstance(raw, dict) else {}
        except Exception:
            return {}

    def _save_state(self, state: dict[str, Any]) -> None:
        try:
            self.state_file.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.state_file.with_suffix(".tmp")
            tmp.write_text(json.dumps(state, indent=2) + "\n", encoding="utf-8")
            os.replace(tmp, self.state_file)
        except OSError:
            pass

    def check_once(self) -> dict[str, Any]:
        """Run one queue check with exact parity to `arr-stalled-cleaner.py`.

        Returns `{removed: [...], stalled_count: int, queue_count: int, next_wait_s: float | None}`.
        """
        state = self._load_state()
        now = float(self.clock_fn())
        seen_keys: set[str] = set()
        removed: list[str] = []
        total_queue = 0
        earliest_grace_rem: float | None = None

        for name, port, cfg in self.apps:
            key = self.key_loader_fn(cfg)
            if not key:
                continue
            try:
                q = self.api_req_fn("GET", f"http://127.0.0.1:{port}/api/v3/queue?pageSize=100", key) or {}
            except Exception as exc:
                print(f"arr-stalled-cleaner ({name}): queue fetch failed: {exc}", file=sys.stderr, flush=True)
                continue

            records = q.get("records") if isinstance(q, dict) else []
            if not isinstance(records, list):
                records = []
            total_queue += len(records)

            for rec in records:
                if not isinstance(rec, dict):
                    continue
                qid = rec.get("id")
                if qid is None or not is_arr_queue_record_stalled(rec):
                    continue
                dl_id = rec.get("downloadId") or str(qid)
                skey = f"{name}:{dl_id}"
                seen_keys.add(skey)
                sizeleft = rec.get("sizeleft")
                prev = state.get(skey)

                if isinstance(prev, dict) and prev.get("sizeleft") == sizeleft:
                    since = float(prev.get("since", now))
                    stalled_for = now - since
                else:
                    since = now
                    state[skey] = {"since": since, "sizeleft": sizeleft, "title": rec.get("title", "")}
                    stalled_for = 0.0

                if stalled_for >= self.grace_seconds:
                    title = str(rec.get("title") or f"queue#{qid}")
                    url = (
                        f"http://127.0.0.1:{port}/api/v3/queue/{qid}"
                        "?removeFromClient=true&blocklist=true&skipRedownload=false"
                    )
                    try:
                        self.api_req_fn("DELETE", url, key)
                        print(
                            f"arr-stalled-cleaner: {name} blocklisted & re-searching stalled "
                            f"({int(stalled_for / 60)}m): {title}",
                            flush=True,
                        )
                        state.pop(skey, None)
                        seen_keys.discard(skey)
                        removed.append(f"{name}:{title}")
                    except Exception as exc:
                        print(
                            f"arr-stalled-cleaner: {name} failed to remove queue {qid}: {exc}",
                            file=sys.stderr,
                            flush=True,
                        )
                        rem = 60.0
                        if earliest_grace_rem is None or rem < earliest_grace_rem:
                            earliest_grace_rem = rem
                else:
                    rem = max(1.0, self.grace_seconds - stalled_for)
                    if earliest_grace_rem is None or rem < earliest_grace_rem:
                        earliest_grace_rem = rem

        state = {k: v for k, v in state.items() if k in seen_keys}
        self._save_state(state)

        if earliest_grace_rem is not None:
            next_wait_s: float | None = min(earliest_grace_rem, self.active_check_s)
        elif total_queue > 0:
            next_wait_s = self.active_check_s
        else:
            next_wait_s = None

        with self._lock:
            self._armed = next_wait_s is not None

        return {
            "removed": removed,
            "stalled_count": len(state),
            "queue_count": total_queue,
            "next_wait_s": next_wait_s,
        }

    def _loop(self) -> None:
        # Perform one startup check so any downloads already in flight across pc-api restart are picked up,
        # then sleep indefinitely when queues are empty!
        while not self._stop.is_set():
            self._wake.clear()
            try:
                res = self.check_once()
                wait_s = res.get("next_wait_s")
            except Exception as exc:
                print(f"arr-stalled-cleaner error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)
                wait_s = self.active_check_s
            if self._stop.is_set():
                return
            if wait_s is None:
                self._wake.wait()
            else:
                self._wake.wait(timeout=max(1.0, float(wait_s)))
