"""Early-loaded unittest bootstrap and regression test for fast HTTPServer shutdown.

`python3 -m unittest discover -s server/tests` does not import `server/tests/__init__.py`
when `start_dir == top_level_dir`, because Python's TestLoader only imports test modules
in sorted filename order. Naming this module `test_00_fast_poll.py` guarantees the 5ms
`socketserver.BaseServer.serve_forever` default `poll_interval` patch and isolated
per-process `PCAPI_*` state paths are active before any other test module runs.
"""

import atexit
import inspect
import os
import shutil
import socketserver
import tempfile
import unittest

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


_patch_fast_serve_forever()
_isolate_worker_state_paths()


class FastServeForeverPatchTests(unittest.TestCase):
    def test_serve_forever_default_poll_interval_is_fast_and_explicit_override_works(self):
        patched = socketserver.BaseServer.serve_forever
        self.assertTrue(getattr(patched, "_pc_control_fast_poll_patched", False))
        sig = inspect.signature(patched)
        self.assertEqual(sig.parameters["poll_interval"].default, _FAST_POLL_INTERVAL)
        self.assertIsNot(patched, getattr(patched, "_pc_control_orig", None))
