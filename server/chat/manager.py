"""Top-level ChatManager composing SSE, files, external watchers, interactive cards, worker, and handlers."""

from __future__ import annotations

import collections
import json
import os
import queue
import secrets
import threading
import time
from typing import Any, Callable

from t3client import get_shared_client
from t3rpc import get_shared_native_client

from .adapter import T3ThreadAdapter, T3ClaudeAdapter, T3CodexAdapter, T3GeminiAdapter, T3KiroAdapter
from .captain import CaptainError, CaptainMode
from .constants import (
    CHAT_DELIVERY_STATE_FILE,
    CHAT_UPLOADS_DIR,
    DEFAULT_EXTERNAL_ACTIVITY_POLL_INTERVAL_S,
    DEFAULT_EXTERNAL_IDLE_PROBE_INTERVAL_S,
    LAST_CHANNEL_FILE,
    PROGRESS_MIN_INTERVAL,
    SSE_EVENT_RING_SIZE,
    VALID_CHANNELS,
    VALID_ENGINES,
)
from .delivery import T3DeliveryStateStore, T3RunCoordinator
from .external import ChatExternalMixin
from .files import ChatFilesMixin
from .handlers import ChatHandlersMixin
from .interactive import ChatInteractiveMixin
from .sse import ChatSseMixin
from .state import active_engine
from .store import ChatHistoryStore
from .watcher import T3RunEventWatcher
from .threads import ChatThreadsMixin
from .worker import ChatWorkerMixin

class ChatManager(
    ChatSseMixin,
    ChatThreadsMixin,
    ChatFilesMixin,
    ChatExternalMixin,
    ChatInteractiveMixin,
    ChatWorkerMixin,
    ChatHandlersMixin,
):
    """Single-worker chat queue, history store, uploads, and SSE fan-out."""

    def __init__(
        self,
        *,
        store: ChatHistoryStore | None = None,
        engine_fn: Callable[[], str] | None = None,
        gemini_adapter: Any | None = None,
        claude_adapter: Any | None = None,
        kiro_adapter: Any | None = None,
        codex_adapter: Any | None = None,
        notify: Any | None = None,
        clock: Callable[[], float] | None = None,
        uploads_dir: str | None = None,
        last_channel_file: str | None = None,
        delivery_state_file: str | None = None,
        wake_pending_file: str | None = None,
        progress_min_interval: float = PROGRESS_MIN_INTERVAL,
        watch_t3_events: bool = False,
        t3_busy_cache_ttl: float = 2.0,
        external_activity_poll_interval: float = DEFAULT_EXTERNAL_ACTIVITY_POLL_INTERVAL_S,
        external_idle_probe_interval: float = DEFAULT_EXTERNAL_IDLE_PROBE_INTERVAL_S,
        wake_coalesce_window_s: float = 0.20,
        wake_coalesce_max_s: float = 0.60,
        native_client_factory: Callable[[], Any] | None = None,
        jobs_fn: Callable[[], Any] | None = None,
        browser_handoffs_fn: Callable[[], list[dict[str, Any]]] | None = None,
    ) -> None:
        self.store = store or ChatHistoryStore()
        self.jobs_fn = jobs_fn
        self.browser_handoffs_fn = browser_handoffs_fn
        self.engine_fn = engine_fn or active_engine
        shared_client = (
            get_shared_client()
            if (gemini_adapter is None or claude_adapter is None or kiro_adapter is None or codex_adapter is None)
            else None
        )
        self.gemini_adapter = gemini_adapter or T3GeminiAdapter(client=shared_client)
        self.claude_adapter = claude_adapter or T3ClaudeAdapter(client=shared_client)
        self.kiro_adapter = kiro_adapter or T3KiroAdapter(client=shared_client)
        self.codex_adapter = codex_adapter or T3CodexAdapter(client=shared_client)
        self.notify = notify
        self.clock = clock or time.time
        self.uploads_dir = os.path.abspath(os.path.expanduser(uploads_dir or CHAT_UPLOADS_DIR))
        self.last_channel_file = last_channel_file
        self.wake_pending_file = wake_pending_file
        if delivery_state_file is not None:
            resolved_delivery_path = delivery_state_file
        elif store is not None:
            resolved_delivery_path = os.path.join(os.path.dirname(self.store.path), "chat-t3-delivery.json")
        else:
            resolved_delivery_path = CHAT_DELIVERY_STATE_FILE
        self.delivery_store = T3DeliveryStateStore(resolved_delivery_path)
        self.run_coordinator = T3RunCoordinator(self.delivery_store)
        self.progress_min_interval = max(0.0, float(progress_min_interval))
        self._lock = threading.Lock()
        self._delivery_lock = threading.Lock()
        # Orders each reaction write with its event, so clients never apply an older list last.
        self._reaction_lock = threading.Lock()
        self._cond = threading.Condition(self._lock)
        self._fresh_next: dict[str, bool] = {"claude": False, "gemini": False, "kiro": False, "codex": False}
        self._in_flight = 0
        self._active_job: dict[str, Any] | None = None
        self._steering_ids: set[str] = set()
        self._inflight_steer_cids: set[str] = set()
        self._delivery_inflight_runs: set[tuple[str, str]] = set()
        self._active_progress: dict[str, Any] | None = None
        self._active_stream: dict[str, Any] | None = None
        self._queue: collections.deque[dict[str, Any]] = collections.deque()
        self._stop = False
        self._subscribers: set[queue.Queue[tuple[str, dict[str, Any]] | None]] = set()
        self._seq_subscribers: set[queue.Queue[tuple[int, str, dict[str, Any]] | None]] = set()
        self._boot_id: str = secrets.token_hex(4)
        self._event_seq: int = 0
        self._event_ring: collections.deque[tuple[int, str, dict[str, Any]]] = collections.deque(
            maxlen=SSE_EVENT_RING_SIZE
        )
        self._frame_cache: collections.OrderedDict[int, bytes] = collections.OrderedDict()
        self._frame_cache_max = SSE_EVENT_RING_SIZE * 2
        self._delta_frame_cache: collections.OrderedDict[int, bytes] = collections.OrderedDict()
        self._delta_frame_cache_max = 64
        self._last_prewarm: dict[str, float] = {}
        self._t3_busy_cache_ttl = max(0.0, float(t3_busy_cache_ttl))
        self._t3_busy_cache: dict[str, dict[str, Any]] = {}
        self._t3_busy_inflight: dict[tuple[str, str], threading.Event] = {}
        self._upload_index_lock = threading.Lock()
        self._upload_index: collections.OrderedDict[str, tuple[str, str]] = collections.OrderedDict()
        self._video_meta_lock = threading.Lock()
        self._video_meta_cache: collections.OrderedDict[str, dict[str, Any]] = collections.OrderedDict()
        self._video_meta_inflight: dict[str, threading.Event] = {}
        self._ext_activity_poll_interval = max(0.02, float(external_activity_poll_interval))
        self._ext_idle_probe_interval = max(0.05, float(external_idle_probe_interval))
        self._ext_progress: dict[str, dict[str, Any]] = {}
        self._ext_stream: dict[str, dict[str, Any]] = {}
        # Background work holding a turn open after its reply was already delivered, per engine.
        self._held_background: dict[str, list[dict[str, Any]]] = {}
        # (thread_id, run_id) -> (latest run when checked, whether that run's commands are orphaned).
        self._orphaned_runs: dict[tuple[str, str], tuple[str, bool]] = {}
        self._ext_tail_state: dict[str, dict[str, Any]] = {}
        self._ext_tail_stop = threading.Event()
        self._ext_tail_wake = threading.Event()
        self._ext_tail_thread: threading.Thread | None = None
        self._event_watcher: T3RunEventWatcher | None = None
        self._wake_coalesce_window_s = max(0.0, float(wake_coalesce_window_s))
        self._wake_coalesce_max_s = max(self._wake_coalesce_window_s, float(wake_coalesce_max_s))
        self._seen_wake_ids: collections.OrderedDict[str, float] = collections.OrderedDict()
        self._seen_wake_ids_max = 512
        self._reconcile_lock = threading.Lock()
        self._reconcile_running = False
        self._reconcile_needed = False
        # Pending T3 input cards (questions / secret requests) for the active thread + child agents.
        self.native_client_factory: Callable[[], Any] = native_client_factory or get_shared_native_client
        self.captains = CaptainMode(os.path.splitext(resolved_delivery_path)[0] + ".captains.json", self.native_client_factory)
        for adapter in (self.gemini_adapter, self.claude_adapter, self.kiro_adapter, self.codex_adapter):
            if isinstance(adapter, T3ThreadAdapter):
                adapter.captains = self.captains
        self._init_threads()
        self._pending_lock = threading.Lock()
        self._pending_inputs: list[dict[str, Any]] = []
        self._pending_inputs_tid: str | None = None
        self._pending_bg_tasks: list[dict[str, Any]] = []
        self._last_queue_items: list[dict[str, Any]] = []
        self._last_queue_sse_sig: Any = None
        self._pending_checked_at = 0.0
        self._pending_scan_ttl = 1.5
        self._pending_notified: collections.OrderedDict[str, float] = collections.OrderedDict()
        self._question_cache: dict[tuple[str, str], dict[str, Any] | None] = {}
        self._projection_cache: dict[str, tuple[float, list[dict[str, Any]]]] = {}
        self._child_cache: dict[str, tuple[float, dict[str, Any]]] = {}
        self._pending_poll_wake = threading.Event()
        self._pending_poll_stop = threading.Event()
        self._pending_poll_thread: threading.Thread | None = None
        self._worker = threading.Thread(target=self._worker_loop, name="pcapi-chat-worker", daemon=True)
        self._worker.start()
        if watch_t3_events:
            self.start_event_watcher()
            self.drain_pending_wakes()

    def set_captains(self, enabled: bool) -> None:
        engine = self._current_engine()
        if self.is_running(include_t3=False):
            raise CaptainError("Wait for the current chat turn to finish before switching modes.")
        self.captains.configure(engine, self._adapter_for(engine), enabled)
        with self._lock:
            self._t3_busy_cache.clear()
            self._ext_progress.clear()
            self._ext_stream.clear()
            self._ext_tail_state.clear()
        with self._pending_lock:
            self._pending_checked_at = 0.0
        if self._event_watcher:
            self._event_watcher.refresh_threads()
        self._pending_poll_wake.set()
        self._wake_external_tailer()
        self.emit_state_change(engine)

    def _adapter_for(self, engine: str) -> Any:
        if engine == "gemini":
            return self.gemini_adapter
        if engine == "kiro":
            return self.kiro_adapter
        if engine == "codex":
            return self.codex_adapter
        return self.claude_adapter

    def _watched_t3_threads(self) -> dict[str, tuple[str, Any]]:
        out: dict[str, tuple[str, Any]] = {}
        for eng, adapter in (
            ("claude", self.claude_adapter),
            ("gemini", self.gemini_adapter),
            ("kiro", self.kiro_adapter),
            ("codex", self.codex_adapter),
        ):
            if adapter is None or not hasattr(adapter, "active_thread_id"):
                continue
            client = getattr(adapter, "client", None)
            if client is None or not hasattr(client, "stream_events"):
                continue
            try:
                tid = adapter.active_thread_id()
            except Exception:
                tid = None
            if isinstance(tid, str) and tid.strip():
                out[tid.strip()] = (eng, adapter)
        return out

    def _default_t3_client(self) -> Any:
        for adapter in (self.gemini_adapter, self.claude_adapter, self.kiro_adapter, self.codex_adapter):
            client = getattr(adapter, "client", None)
            if client is not None and hasattr(client, "stream_events"):
                return client
        return get_shared_client()

    def stop(self) -> None:
        """Stop background worker, external activity tailer, pending poller, and T3 event watcher cleanly."""
        self._ext_tail_stop.set()
        self._ext_tail_wake.set()
        self._pending_poll_stop.set()
        self._pending_poll_wake.set()
        with self._lock:
            self._stop = True
            self._cond.notify_all()
            subs = list(self._subscribers)
            seq_subs = list(self._seq_subscribers)
            watcher = self._event_watcher
            ext_t = self._ext_tail_thread
            pend_t = self._pending_poll_thread
            worker_t = self._worker
        for q in (*subs, *seq_subs):
            try:
                q.put_nowait(None)
            except queue.Full:
                try:
                    q.get_nowait()
                    q.put_nowait(None)
                except Exception:
                    pass
        self.run_coordinator.wake_all()
        if watcher is not None:
            watcher.stop()
        cur_t = threading.current_thread()
        for t in (ext_t, pend_t, worker_t):
            if t is not None and t.is_alive() and t is not cur_t:
                t.join(timeout=2.0)
        self.delivery_store.flush()

    def _read_last_channel(self) -> str:
        # Telegram retired; app is the sole supported channel.
        return "app"

    def _monotonic_now(self) -> float:
        now = float(self.clock())
        latest = self.store.latest_timestamp()
        return max(now, latest + 0.001) if latest > 0.0 else now

    def _record_last_channel(self, ts: float, *, channel: str = "app") -> None:
        ch = channel if channel in VALID_CHANNELS else "app"
        path = self.last_channel_file or os.environ.get("PCAPI_LAST_CHANNEL_FILE") or LAST_CHANNEL_FILE
        if not path:
            return
        try:
            target = os.path.abspath(os.path.expanduser(path))
            parent = os.path.dirname(target)
            if parent:
                os.makedirs(parent, mode=0o700, exist_ok=True)
            tmp = f"{target}.{os.getpid()}.{threading.get_ident()}.tmp"
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            try:
                with os.fdopen(fd, "w", encoding="utf-8") as f:
                    json.dump({"channel": ch, "ts": float(ts)}, f, separators=(",", ":"))
                    f.write("\n")
                    f.flush()
                os.replace(tmp, target)
            except Exception:
                try:
                    os.remove(tmp)
                except OSError:
                    pass
                raise
        except Exception:
            # Best-effort: never break chat send.
            pass

    def _current_engine(self) -> str:
        eng = self.engine_fn()
        return eng if eng in VALID_ENGINES else "claude"

    def is_running(self, *, include_t3: bool = True) -> bool:
        with self._lock:
            if self._local_running_locked():
                return True
        if not include_t3:
            return False
        return bool(self._probe_t3_thread_busy(self._current_engine(), emit_on_change=False)["busy"])

    def _new_id(self) -> str:
        return secrets.token_hex(8)
