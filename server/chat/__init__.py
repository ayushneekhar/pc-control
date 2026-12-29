"""PC Control Chat — modular package with 100% backwards-compatible `chat` module facade.

Re-exports all public and test-facing symbols from submodules and forwards
attribute assignments (e.g. `chat.CHAT_TOKEN_FILE = ...`, `mock.patch.object(chat, ...)`)
to submodules that hold the same symbol so monkeypatching works identically to
the original monolithic `server/chat.py`.
"""

from __future__ import annotations

import sys
import types

import chat_video as _chat_video  # noqa: F401
from t3client import T3Client, get_shared_client  # noqa: F401
from t3rpc import T3RpcError, get_shared_native_client  # noqa: F401

from . import (
    activity as _activity,
    adapter as _adapter,
    constants as _constants,
    delivery as _delivery,
    external as _external,
    files as _files,
    handlers as _handlers,
    interactive as _interactive,
    manager as _manager,
    media as _media,
    member as _member,
    pending as _pending,
    sse as _sse,
    state as _state,
    store as _store,
    watcher as _watcher,
    worker as _worker,
)

# Re-export every symbol from submodules onto the package namespace.
_SUBMODULES = (
    _constants,
    _media,
    _state,
    _store,
    _delivery,
    _activity,
    _pending,
    _adapter,
    _watcher,
    _sse,
    _files,
    _external,
    _interactive,
    _worker,
    _handlers,
    _manager,
    _member,
)
_SUBMODULE_NAMES = frozenset(
    {
        "constants",
        "media",
        "state",
        "store",
        "delivery",
        "activity",
        "pending",
        "adapter",
        "watcher",
        "sse",
        "files",
        "external",
        "interactive",
        "worker",
        "handlers",
        "manager",
        "member",
    }
)

_g = globals()
for _mod in _SUBMODULES:
    for _k, _v in _mod.__dict__.items():
        if _k.startswith("__") and _k.endswith("__"):
            continue
        if isinstance(_v, types.ModuleType) and _k != "_chat_video" and not _k.startswith("_auth_users") and not _k.startswith("_jobs_"):
            continue
        _g[_k] = _v


class _ChatFacadeModule(types.ModuleType):
    """Propagates attribute patches on `chat` down to owning submodules."""

    def __setattr__(self, name: str, value: object) -> None:
        super().__setattr__(name, value)
        if name in _SUBMODULE_NAMES or (name.startswith("__") and name.endswith("__")):
            return
        for mod in _SUBMODULES:
            if name in mod.__dict__:
                setattr(mod, name, value)


sys.modules[__name__].__class__ = _ChatFacadeModule
