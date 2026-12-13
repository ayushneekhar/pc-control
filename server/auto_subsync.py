#!/usr/bin/env python3
"""Background auto-sync for newly downloaded external `.srt` subtitles on local HDD Jellyfin media.

Tracks synced/bootstrapped `(path, mtime, size)` in `~/.local/state/auto-subsync/state.json`.
- `--bootstrap` records all pre-existing `.srt` files without running `ffsubsync`, so existing
  library subtitles are untouched and only newly downloaded subtitles going forward are auto-synced.
- Never scans or writes to read-only `gdrive-media` mounts.
- Runs `ffsubsync` via `subsync.auto_sync_subtitle()` (nice -n 19, atomic replace, `.orig` backup).
"""

import argparse
import json
import os
import sys
import tempfile
import time
import urllib.request

_SCRIPT_REAL_DIR = os.path.dirname(os.path.realpath(__file__))
if _SCRIPT_REAL_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_REAL_DIR)

import subsync  # noqa: E402

HOME = os.path.expanduser("~")
DEFAULT_MEDIA_DIR = os.path.join(
    os.environ.get("PCAPI_HDD_MNT", "/run/media/ayushlive/New Volume"),
    "Media",
)
DEFAULT_STATE_FILE = os.path.join(
    os.environ.get("XDG_STATE_HOME", os.path.join(HOME, ".local", "state")),
    "auto-subsync",
    "state.json",
)
DEFAULT_JELLYFIN_URL = os.environ.get("PCAPI_JELLYFIN_URL", "http://127.0.0.1:8096").rstrip("/")
DEFAULT_JELLYFIN_KEY_FILE = os.environ.get(
    "PCAPI_JELLYFIN_KEY_FILE",
    os.path.join(HOME, "tools", "localagent", ".jellyfin-key"),
)

VIDEO_EXTS = {".mkv", ".mp4", ".avi", ".m4v", ".mov", ".ts", ".webm", ".wmv", ".mpg", ".mpeg"}
IGNORED_SRT_SUFFIXES = (".offset.srt",)


def load_state(state_file):
    """Load persisted state dict `{version, files: {path: {mtime, size, status, ...}}}`."""
    return subsync.load_auto_subsync_state(state_file)


def save_state(state_file, state):
    """Atomically save state JSON to `state_file`."""
    subsync.save_auto_subsync_state(state_file, state)


def _stat_signature(path):
    st = os.stat(path)
    return round(float(st.st_mtime), 3), int(st.st_size)


def _matches_state(entry, mtime, size):
    if not isinstance(entry, dict):
        return False
    prev_mtime = entry.get("mtime")
    prev_size = entry.get("size")
    if prev_mtime is None or prev_size is None:
        return False
    return abs(float(prev_mtime) - float(mtime)) < 0.01 and int(prev_size) == int(size)


def is_eligible_srt(filename):
    """Return True if `filename` is a regular external `.srt` (not `.offset.srt`, `.orig`, or dotfile)."""
    if not filename or filename.startswith("."):
        return False
    low = filename.lower()
    if not low.endswith(".srt"):
        return False
    if any(low.endswith(suf) for suf in IGNORED_SRT_SUFFIXES):
        return False
    return True


def find_matching_video(srt_path):
    """Find the companion video file for `srt_path` in the same directory."""
    directory = os.path.dirname(srt_path)
    srt_base = os.path.basename(srt_path)
    srt_stem = os.path.splitext(srt_base)[0].lower()

    try:
        entries = sorted(os.listdir(directory))
    except OSError:
        return None

    videos = []
    for name in entries:
        if name.startswith("."):
            continue
        full = os.path.join(directory, name)
        ext = os.path.splitext(name)[1].lower()
        if ext in VIDEO_EXTS and os.path.isfile(full):
            videos.append((os.path.splitext(name)[0].lower(), full))

    if not videos:
        return None

    # Exact stem match first, then longest prefix match (e.g. `Movie.2024.en.sdh.srt` -> `Movie.2024.mkv`)
    best_match = None
    best_len = -1
    for v_stem, v_path in videos:
        if srt_stem == v_stem:
            return v_path
        if srt_stem.startswith(v_stem + ".") or srt_stem.startswith(v_stem + "_") or srt_stem.startswith(v_stem + "-"):
            if len(v_stem) > best_len:
                best_len = len(v_stem)
                best_match = v_path

    if best_match is not None:
        return best_match

    # Single video in folder (common for Movies/Title (Year)/...)
    if len(videos) == 1:
        return videos[0][1]
    return None


def scan_srt_files(media_dir, readonly_roots=None):
    """Recursively yield canonical paths of eligible `.srt` files under `media_dir` (skipping readonly roots)."""
    if not media_dir or not os.path.isdir(media_dir):
        return []
    real_root = os.path.realpath(media_dir)
    ro_roots = subsync.get_readonly_roots(readonly_roots)
    if any(subsync._is_within_root(real_root, r) for r in ro_roots):
        return []

    found = []
    for dirpath, dirnames, filenames in os.walk(real_root):
        dirnames[:] = sorted(d for d in dirnames if not d.startswith("."))
        real_dir = os.path.realpath(dirpath)
        if any(subsync._is_within_root(real_dir, r) for r in ro_roots):
            dirnames[:] = []
            continue
        for fname in sorted(filenames):
            if not is_eligible_srt(fname):
                continue
            full = os.path.join(real_dir, fname)
            if os.path.isfile(full):
                found.append(full)
    return found


def trigger_jellyfin_library_refresh(jellyfin_url=DEFAULT_JELLYFIN_URL, key_file=DEFAULT_JELLYFIN_KEY_FILE):
    """Best-effort Jellyfin library refresh after background subtitle sync."""
    try:
        with open(key_file, "r", encoding="utf-8") as f:
            key = f.read().strip()
    except OSError:
        return False
    if not key:
        return False
    req = urllib.request.Request(
        f"{jellyfin_url.rstrip('/')}/Library/Refresh",
        data=b"",
        method="POST",
        headers={"Authorization": f'MediaBrowser Token="{key}"'},
    )
    try:
        with urllib.request.urlopen(req, timeout=8) as r:
            r.read()
        return True
    except Exception:
        return False


def run_sync(
    media_dir=DEFAULT_MEDIA_DIR,
    state_file=DEFAULT_STATE_FILE,
    bootstrap=False,
    max_files=10,
    min_age_seconds=10.0,
    dry_run=False,
    sync_fn=None,
    refresh_fn=None,
    readonly_roots=None,
    now_fn=None,
):
    """Run either `--bootstrap` seeding or incremental auto-sync for newly added `.srt` files.

    Returns a summary dict `{scanned, bootstrapped, synced, skipped, failed, unmounted}`.
    """
    clock = now_fn or time.time
    summary = {
        "scanned": 0,
        "bootstrapped": 0,
        "synced": 0,
        "skipped": 0,
        "failed": 0,
        "unmounted": False,
    }

    if not media_dir or not os.path.isdir(media_dir):
        summary["unmounted"] = True
        return summary
    try:
        if not os.listdir(media_dir):
            summary["unmounted"] = True
            return summary
    except OSError:
        summary["unmounted"] = True
        return summary

    real_media_root = os.path.realpath(media_dir)
    state = load_state(state_file)
    files_state = state.setdefault("files", {})
    srt_files = scan_srt_files(real_media_root, readonly_roots=readonly_roots)
    summary["scanned"] = len(srt_files)

    now_ts = int(clock())

    if bootstrap:
        with subsync.path_lock(state_file):
            state = load_state(state_file)
            files_state = state.setdefault("files", {})
            for srt_path in srt_files:
                try:
                    mtime, size = _stat_signature(srt_path)
                except OSError:
                    continue
                existing = files_state.get(srt_path)
                if _matches_state(existing, mtime, size):
                    summary["skipped"] += 1
                    continue
                files_state[srt_path] = {
                    "mtime": mtime,
                    "size": size,
                    "status": "bootstrapped",
                    "updatedAt": now_ts,
                }
                summary["bootstrapped"] += 1
            if not dry_run:
                save_state(state_file, state)
        return summary

    do_sync = sync_fn or (
        lambda video, srt: subsync.auto_sync_subtitle(
            video_path=video,
            sub_path=srt,
            media_roots=[real_media_root],
            readonly_roots=readonly_roots,
            state_file=state_file,
        )
    )

    processed = 0
    for srt_path in srt_files:
        try:
            mtime, size = _stat_signature(srt_path)
        except OSError:
            continue

        if _matches_state(files_state.get(srt_path), mtime, size):
            summary["skipped"] += 1
            continue

        # Skip files modified very recently so we never race with an active download
        if min_age_seconds > 0 and (clock() - mtime) < min_age_seconds:
            summary["skipped"] += 1
            continue

        video_path = find_matching_video(srt_path)
        if not video_path:
            summary["skipped"] += 1
            continue

        if processed >= max_files:
            break

        if dry_run:
            print(f"[dry-run] would sync: {srt_path} -> {video_path}")
            summary["synced"] += 1
            processed += 1
            continue

        with subsync.path_lock(srt_path):
            # Re-verify under cross-process lock so concurrent manual Save/Undo/Restore is never clobbered
            try:
                cur_mtime, cur_size = _stat_signature(srt_path)
            except OSError:
                continue
            latest_state = load_state(state_file)
            latest_files = latest_state.setdefault("files", {})
            if _matches_state(latest_files.get(srt_path), cur_mtime, cur_size):
                files_state[srt_path] = latest_files[srt_path]
                summary["skipped"] += 1
                continue
            if min_age_seconds > 0 and (clock() - cur_mtime) < min_age_seconds:
                summary["skipped"] += 1
                continue

            try:
                res = do_sync(video_path, srt_path)
                new_mtime, new_size = _stat_signature(srt_path)
                entry = {
                    "mtime": new_mtime,
                    "size": new_size,
                    "status": "synced",
                    "offsetMs": res.get("offsetMs", 0) if isinstance(res, dict) else 0,
                    "framerateScale": res.get("framerateScale") if isinstance(res, dict) else None,
                    "updatedAt": int(clock()),
                }
                with subsync.path_lock(state_file):
                    latest_state = load_state(state_file)
                    latest_state.setdefault("files", {})[srt_path] = entry
                    save_state(state_file, latest_state)
                files_state[srt_path] = entry
                summary["synced"] += 1
                processed += 1
                print(
                    f"[auto-subsync] synced {os.path.basename(srt_path)} "
                    f"(offset={entry['offsetMs']}ms, scale={entry['framerateScale']})"
                )
            except Exception as e:
                entry = {
                    "mtime": cur_mtime,
                    "size": cur_size,
                    "status": "failed",
                    "error": str(e)[:240],
                    "updatedAt": int(clock()),
                }
                with subsync.path_lock(state_file):
                    latest_state = load_state(state_file)
                    latest_state.setdefault("files", {})[srt_path] = entry
                    save_state(state_file, latest_state)
                files_state[srt_path] = entry
                summary["failed"] += 1
                processed += 1
                print(f"[auto-subsync] failed {os.path.basename(srt_path)}: {e}", file=sys.stderr)

    if summary["synced"] > 0 and not dry_run:
        ref = refresh_fn or trigger_jellyfin_library_refresh
        try:
            ref()
        except Exception:
            pass

    return summary


def main(argv=None):
    parser = argparse.ArgumentParser(description="Auto-sync newly downloaded Jellyfin .srt subtitles via ffsubsync")
    parser.add_argument("--media-dir", default=DEFAULT_MEDIA_DIR, help="Local HDD Jellyfin Media directory")
    parser.add_argument("--state-file", default=DEFAULT_STATE_FILE, help="State JSON file path")
    parser.add_argument("--bootstrap", action="store_true", help="Record all existing .srt files as synced without running ffsubsync")
    parser.add_argument("--max-files", type=int, default=10, help="Max new .srt files to sync per run")
    parser.add_argument("--min-age", type=float, default=10.0, help="Skip .srt files modified fewer than N seconds ago")
    parser.add_argument("--dry-run", action="store_true", help="Print actions without modifying files or state")
    args = parser.parse_args(argv)

    summary = run_sync(
        media_dir=args.media_dir,
        state_file=args.state_file,
        bootstrap=args.bootstrap,
        max_files=args.max_files,
        min_age_seconds=args.min_age,
        dry_run=args.dry_run,
    )
    print(json.dumps(summary))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
