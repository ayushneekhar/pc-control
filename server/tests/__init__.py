"""Test package initialization for pc-control server tests.

1. Patches socketserver.BaseServer.serve_forever default poll_interval from 0.5s
   to 0.005s so test HTTPServer.shutdown() calls complete in milliseconds.
2. Isolates per-process PCAPI_* state paths into a temporary directory so parallel
   workers never contend on or read live ~/.local/share/pc-control/ state files.
"""

import atexit
import os
import shutil
import socketserver
import tempfile

_FAST_POLL_INTERVAL = 0.005


def _patch_fast_serve_forever() -> None:
    orig = socketserver.BaseServer.serve_forever
    if getattr(orig, "_pc_control_fast_poll_patched", False):
        return

    def _fast_serve_forever(self, poll_interval=_FAST_POLL_INTERVAL):
        return orig(self, poll_interval)

    _fast_serve_forever._pc_control_fast_poll_patched = True
    _fast_serve_forever._pc_control_orig = orig
    socketserver.BaseServer.serve_forever = _fast_serve_forever


def _isolate_worker_state_paths() -> None:
    if os.environ.get("_PC_CONTROL_TEST_ISOLATED") == "1":
        return
    base = tempfile.mkdtemp(prefix=f"pc-control-test-{os.getpid()}-")
    atexit.register(shutil.rmtree, base, True)
    os.environ["_PC_CONTROL_TEST_ISOLATED"] = "1"
    os.environ.setdefault("PCAPI_DATA", os.path.join(base, "data"))
    os.environ.setdefault("PCAPI_CHAT_THREADS_FILE", os.path.join(base, "chat-threads.json"))
    os.environ.setdefault("PCAPI_CHAT_HISTORY", os.path.join(base, "chat-history.jsonl"))
    os.environ.setdefault("PCAPI_CHAT_DELIVERY_STATE", os.path.join(base, "chat-t3-delivery.json"))
    os.environ.setdefault("PCAPI_CHAT_UPLOADS", os.path.join(base, "chat-uploads"))
    os.environ.setdefault("PCAPI_T3_THREAD_FILE", os.path.join(base, "t3-thread.json"))
    os.environ.setdefault("PCAPI_CLAUDE_T3_THREAD_FILE", os.path.join(base, "claude-t3-thread.json"))
    os.environ.setdefault("PCAPI_LAST_CHANNEL_FILE", os.path.join(base, "last-channel.json"))
    os.environ.setdefault("PCAPI_WAKE_PENDING_FILE", os.path.join(base, "wake-pending.jsonl"))
    os.environ.setdefault("PCAPI_EXPENSES_DB", os.path.join(base, "expenses.db"))
    os.environ.setdefault("PCAPI_EXPENSES_CONFIG", os.path.join(base, "expenses.json"))
    os.environ.setdefault("PCAPI_SPLITWISE_CONFIG", os.path.join(base, "splitwise.json"))
    os.environ.setdefault("PCAPI_CASHEW_SEED_DB", os.path.join(base, "no-cashew-seed.db"))
    os.environ.setdefault("PCAPI_EXPENSES_POLLER", "0")
    os.environ.setdefault("PCAPI_PLACES_DB", os.path.join(base, "places.db"))
    os.environ.setdefault("PCAPI_MOVIES_DB", os.path.join(base, "movies.db"))
    os.environ.setdefault("PCAPI_ACTIVITIES_DB", os.path.join(base, "activities.db"))
    os.environ.setdefault("PCAPI_SMS_DB", os.path.join(base, "sms.db"))
    # pcnotify.py must never reach the live pc-api (and the phone) from a test process.
    os.environ["PCNOTIFY_URL"] = "http://127.0.0.1:9/pc/api/notify"


_patch_fast_serve_forever()
_isolate_worker_state_paths()
