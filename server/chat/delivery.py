"""T3 delivery deduplication store and active send-run coordinator."""

from __future__ import annotations

import collections
import dataclasses
import json
import os
import sys
import threading
import time
from pathlib import Path
from typing import Any, Iterable

from .constants import (
    _DELIVERED_MSG_ID_LIMIT,
    _DELIVERED_RUN_ID_LIMIT,
    _T3_IN_PROGRESS_STATUSES,
    CHAT_DELIVERY_STATE_FILE,
)

# ---------------------------------------------------------------- T3 delivery dedup & run coordination


def _t3_item_message_id(item: dict[str, Any]) -> str | None:
    """Return the stable T3 message identifier for an assistant_message item."""
    all_ids = _t3_item_all_message_ids(item)
    return all_ids[0] if all_ids else None


def _t3_item_all_message_ids(item: dict[str, Any]) -> list[str]:
    """Return all stable T3 identifiers (messageId & itemId, or pos fallback) for dedup."""
    out: list[str] = []
    for key in ("messageId", "itemId"):
        val = item.get(key)
        if isinstance(val, str) and val.strip():
            s = val.strip()
            if s not in out:
                out.append(s)
    if not out:
        pos = item.get("position")
        run_id = item.get("runId")
        if isinstance(pos, int):
            out.append(f"pos:{run_id or ''}:{pos}")
    return out


def _is_t3_assistant_message_finalized(
    item: dict[str, Any],
    *,
    has_subsequent_item: bool = False,
) -> bool:
    """Return True when a T3 `assistant_message` item is finalized and safe to commit as its own bubble."""
    if not isinstance(item, dict):
        return False
    status = str(item.get("status") or "").strip().lower()
    streaming = item.get("streaming")
    if status in ("completed", "done") and streaming is not True:
        return True
    if has_subsequent_item:
        return True
    if streaming is True or status in _T3_IN_PROGRESS_STATUSES:
        return False
    if streaming is False:
        return True
    return False


# How long an unfinalized reply must stay unchanged, with background work still open, before it
# counts as finished.
ASSISTANT_QUIET_S = 6.0


class _QuietTextTracker:
    """Detects replies whose text is finished although T3 still reports the item as running.

    Antigravity keeps a turn (and its last assistant_message) open while a timer or background
    command it started is still live. Such a reply is delivered once its text goes quiet; `early`
    remembers what was delivered so later text revises the same bubble instead of being dropped.
    """

    def __init__(self) -> None:
        self._seen: dict[str, tuple[str, float]] = {}
        self.early: dict[str, str] = {}

    def is_quiet(self, key: str, text: str) -> bool:
        now = time.monotonic()
        prev = self._seen.get(key)
        if prev is None or prev[0] != text:
            self._seen[key] = (text, now)
            return False
        return bool(text.strip()) and now - prev[1] >= ASSISTANT_QUIET_S

    def should_revise(self, key: str, item: dict[str, Any], *, final: bool) -> bool:
        """True when an early-delivered item has new text that is itself final or quiet."""
        text = str(item.get("text") or "")
        if not text.strip():
            return False
        quiet = self.is_quiet(key, text)
        changed = self.early.get(key) != text or (final and bool(item.get("textTruncated")))
        return changed and (final or quiet)


def _bounded_append_unique(
    items: collections.deque[str] | list[str],
    seen: set[str],
    value: str,
    limit: int,
) -> bool:
    if not value or value in seen:
        return False
    items.append(value)
    seen.add(value)
    while len(items) > limit:
        dropped = items.popleft() if isinstance(items, collections.deque) else items.pop(0)
        seen.discard(dropped)
    return True


class T3DeliveryStateStore:
    """Thread-safe persistent dedup state for delivered T3 messageIds, runIds, and positions."""

    def __init__(
        self,
        path: str | None = None,
        *,
        max_message_ids: int = _DELIVERED_MSG_ID_LIMIT,
        max_run_ids: int = _DELIVERED_RUN_ID_LIMIT,
        max_threads: int = 32,
        cursor_save_interval_s: float = 2.0,
    ) -> None:
        self.path = os.path.abspath(os.path.expanduser(path or CHAT_DELIVERY_STATE_FILE))
        self.max_message_ids = max(16, int(max_message_ids))
        self.max_run_ids = max(16, int(max_run_ids))
        self.max_threads = max(8, int(max_threads))
        self._cursor_save_interval_s = max(0.0, float(cursor_save_interval_s))
        self._lock = threading.RLock()
        self._io_lock = threading.Lock()
        self._save_version = 0
        self._written_version = 0
        self._pending_save: tuple[int, dict[str, Any]] | None = None
        self._threads: collections.OrderedDict[str, dict[str, Any]] = collections.OrderedDict()
        self._external_watches: dict[str, dict[str, Any]] = {}
        self._stream_cursor: str | None = None
        self._stream_thread_ids: list[str] = []
        self._cursor_dirty = False
        self._last_cursor_save_mono = 0.0
        self._parent_ensured = False
        self._load()

    def _empty_entry(self) -> dict[str, Any]:
        return {
            "last_position": None,
            "delivered_message_ids": collections.deque(),
            "_msg_set": set(),
            "delivered_run_ids": collections.deque(),
            "_run_set": set(),
            "submitted_runs": {},
        }

    def _prune_threads_locked(self, *, keep_thread_id: str | None = None) -> None:
        """Evict oldest inactive historical threads so chat-t3-delivery.json stays bounded."""
        if len(self._threads) <= self.max_threads:
            return
        protected = set(self._external_watches.keys()) | set(self._stream_thread_ids)
        if keep_thread_id:
            protected.add(keep_thread_id)
        # Pass 1: evict oldest non-protected threads with no pending submitted_runs.
        for tid in list(self._threads.keys()):
            if len(self._threads) <= self.max_threads:
                return
            if tid in protected:
                continue
            entry = self._threads.get(tid)
            if entry and not entry.get("submitted_runs"):
                self._threads.pop(tid, None)
        # Pass 2: if still well above limit, evict oldest non-protected threads even with stale submitted_runs.
        hard_cap = self.max_threads * 2
        if len(self._threads) > hard_cap:
            for tid in list(self._threads.keys()):
                if len(self._threads) <= hard_cap:
                    return
                if tid not in protected:
                    self._threads.pop(tid, None)

    def _entry_locked(self, thread_id: str) -> dict[str, Any]:
        entry = self._threads.get(thread_id)
        if entry is None:
            entry = self._empty_entry()
            self._threads[thread_id] = entry
            self._prune_threads_locked(keep_thread_id=thread_id)
        else:
            self._threads.move_to_end(thread_id)
        return entry

    def _load(self) -> None:
        if not os.path.exists(self.path):
            return
        try:
            raw = json.loads(Path(self.path).read_text(encoding="utf-8"))
        except Exception as exc:
            print(f"chat delivery state load failed ({self.path}): {exc}", file=sys.stderr, flush=True)
            return
        if not isinstance(raw, dict):
            return
        cur = raw.get("stream_cursor")
        if isinstance(cur, str) and cur.strip():
            self._stream_cursor = cur.strip()
        raw_tids = raw.get("stream_thread_ids")
        if isinstance(raw_tids, list):
            self._stream_thread_ids = sorted(
                str(t).strip() for t in raw_tids if isinstance(t, str) and t.strip()
            )
        raw_ext = raw.get("external_watches")
        if isinstance(raw_ext, dict):
            for tid, meta in raw_ext.items():
                if isinstance(tid, str) and tid.strip() and isinstance(meta, dict):
                    self._external_watches[tid.strip()] = dict(meta)
        threads = raw.get("threads")
        if not isinstance(threads, dict):
            return
        for tid, info in threads.items():
            if not isinstance(tid, str) or not tid.strip() or not isinstance(info, dict):
                continue
            entry = self._empty_entry()
            lp = info.get("last_position")
            if isinstance(lp, int) and not isinstance(lp, bool):
                entry["last_position"] = lp
            for mid in info.get("delivered_message_ids") or []:
                if isinstance(mid, str) and mid.strip():
                    _bounded_append_unique(
                        entry["delivered_message_ids"],
                        entry["_msg_set"],
                        mid.strip(),
                        self.max_message_ids,
                    )
            for rid in info.get("delivered_run_ids") or []:
                if isinstance(rid, str) and rid.strip():
                    _bounded_append_unique(
                        entry["delivered_run_ids"],
                        entry["_run_set"],
                        rid.strip(),
                        self.max_run_ids,
                    )
            raw_sub = info.get("submitted_runs")
            if isinstance(raw_sub, dict):
                for rid, uid in raw_sub.items():
                    if isinstance(rid, str) and rid.strip():
                        rid_s = rid.strip()
                        if rid_s not in entry["_run_set"]:
                            entry["submitted_runs"][rid_s] = (
                                uid.strip() if isinstance(uid, str) and uid.strip() else ""
                            )
                while len(entry["submitted_runs"]) > self.max_run_ids:
                    oldest = next(iter(entry["submitted_runs"]))
                    entry["submitted_runs"].pop(oldest, None)
            self._threads[tid.strip()] = entry
        self._prune_threads_locked()

    def _queue_save_locked(self) -> None:
        self._save_version += 1
        payload = {
            "stream_cursor": self._stream_cursor,
            "stream_thread_ids": list(self._stream_thread_ids),
            "external_watches": {tid: dict(meta) for tid, meta in self._external_watches.items()},
            "threads": {
                tid: {
                    "last_position": entry["last_position"],
                    "delivered_message_ids": list(entry["delivered_message_ids"]),
                    "delivered_run_ids": list(entry["delivered_run_ids"]),
                    "submitted_runs": dict(entry["submitted_runs"]),
                }
                for tid, entry in self._threads.items()
            },
        }
        self._cursor_dirty = False
        self._last_cursor_save_mono = time.monotonic()
        self._pending_save = (self._save_version, payload)

    def _save_locked(self) -> None:
        """Persist the latest queued snapshot atomically on disk under `_io_lock` (lock-free for readers)."""
        with self._io_lock:
            with self._lock:
                pending = self._pending_save
                if pending is None:
                    self._queue_save_locked()
                    pending = self._pending_save
                self._pending_save = None
            assert pending is not None
            version, payload = pending
            if version <= self._written_version:
                return
            try:
                if not self._parent_ensured:
                    parent = os.path.dirname(self.path)
                    if parent:
                        os.makedirs(parent, mode=0o700, exist_ok=True)
                    self._parent_ensured = True
                raw = (json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8", errors="replace")
                tmp = f"{self.path}.{os.getpid()}.{threading.get_ident()}.tmp"
                fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                try:
                    try:
                        view = memoryview(raw)
                        written = 0
                        total = len(raw)
                        while written < total:
                            n = os.write(fd, view[written:])
                            if n <= 0:
                                raise OSError("short write saving delivery state")
                            written += n
                    finally:
                        os.close(fd)
                    os.replace(tmp, self.path)
                except Exception:
                    try:
                        os.remove(tmp)
                    except OSError:
                        pass
                    raise
                self._written_version = version
            except OSError as exc:
                with self._lock:
                    self._cursor_dirty = True
                print(f"chat delivery state save failed ({self.path}): {exc}", file=sys.stderr, flush=True)

    def get_external_watches(self) -> dict[str, dict[str, Any]]:
        with self._lock:
            return {tid: dict(meta) for tid, meta in self._external_watches.items()}

    def set_external_watch(self, thread_id: str, meta: dict[str, Any]) -> None:
        tid = (thread_id or "").strip()
        if not tid or not isinstance(meta, dict):
            return
        with self._lock:
            self._external_watches[tid] = dict(meta)
            self._queue_save_locked()
        self._save_locked()

    def set_external_watches(self, watches: dict[str, dict[str, Any]]) -> None:
        """Persist multiple external watches in a single atomic disk write."""
        cleaned = {
            tid.strip(): dict(meta)
            for tid, meta in watches.items()
            if isinstance(tid, str) and tid.strip() and isinstance(meta, dict)
        }
        if not cleaned:
            return
        with self._lock:
            self._external_watches.update(cleaned)
            self._queue_save_locked()
        self._save_locked()

    def pop_external_watch(
        self,
        thread_id: str,
        *,
        expected_watch_id: str | None = None,
    ) -> dict[str, Any] | None:
        tid = (thread_id or "").strip()
        if not tid:
            return None
        need_save = False
        with self._lock:
            cur = self._external_watches.get(tid)
            if cur is None:
                return None
            if expected_watch_id and cur.get("_watch_id") and cur.get("_watch_id") != expected_watch_id:
                return None
            meta = self._external_watches.pop(tid, None)
            if meta is not None:
                self._queue_save_locked()
                need_save = True
        if need_save:
            self._save_locked()
        return dict(meta) if meta is not None else None

    def pop_external_watches(self, thread_ids: Iterable[str]) -> dict[str, dict[str, Any]]:
        """Remove multiple external watches in a single atomic disk write."""
        cleaned = [t.strip() for t in thread_ids if isinstance(t, str) and t.strip()]
        if not cleaned:
            return {}
        removed: dict[str, dict[str, Any]] = {}
        with self._lock:
            for tid in cleaned:
                meta = self._external_watches.pop(tid, None)
                if meta is not None:
                    removed[tid] = dict(meta)
            if removed:
                self._queue_save_locked()
        if removed:
            self._save_locked()
        return removed

    def has_message(self, thread_id: str, message_id: str) -> bool:
        if not thread_id or not message_id:
            return False
        with self._lock:
            entry = self._threads.get(thread_id)
            return bool(entry and message_id in entry["_msg_set"])

    def has_any_message(self, thread_id: str, message_ids: Iterable[str]) -> bool:
        if not thread_id:
            return False
        cleaned = [m.strip() for m in message_ids if isinstance(m, str) and m.strip()]
        if not cleaned:
            return False
        with self._lock:
            entry = self._threads.get(thread_id)
            if not entry:
                return False
            msg_set = entry["_msg_set"]
            return any(m in msg_set for m in cleaned)

    def claim_message(
        self,
        thread_id: str,
        message_ids: Iterable[str],
        *,
        max_position: int | None = None,
    ) -> bool:
        """Atomically check and persist delivery of a single finalized T3 message (without closing its run).

        Returns True if newly claimed (caller should deliver), False if any ID was already delivered.
        """
        if not thread_id:
            return False
        cleaned: list[str] = []
        for mid in message_ids:
            if isinstance(mid, str) and mid.strip():
                s = mid.strip()
                if s not in cleaned:
                    cleaned.append(s)
        if not cleaned:
            return False
        with self._lock:
            entry = self._entry_locked(thread_id)
            msg_set = entry["_msg_set"]
            if any(m in msg_set for m in cleaned):
                return False
            for m in cleaned:
                _bounded_append_unique(
                    entry["delivered_message_ids"],
                    msg_set,
                    m,
                    self.max_message_ids,
                )
            if isinstance(max_position, int):
                prev = entry["last_position"]
                if prev is None or max_position > prev:
                    entry["last_position"] = max_position
            self._queue_save_locked()
        self._save_locked()
        return True

    def has_run(self, thread_id: str, run_id: str) -> bool:
        if not thread_id or not run_id:
            return False
        with self._lock:
            entry = self._threads.get(thread_id)
            return bool(entry and run_id in entry["_run_set"])

    def last_position(self, thread_id: str) -> int | None:
        if not thread_id:
            return None
        with self._lock:
            entry = self._threads.get(thread_id)
            if not entry:
                return None
            lp = entry["last_position"]
            return int(lp) if isinstance(lp, int) else None

    def last_delivered_run_id(self, thread_id: str) -> str | None:
        if not thread_id:
            return None
        with self._lock:
            entry = self._threads.get(thread_id)
            if not entry or not entry["delivered_run_ids"]:
                return None
            rid = entry["delivered_run_ids"][-1]
            return str(rid) if isinstance(rid, str) and rid else None

    def record_submitted(
        self,
        thread_id: str,
        run_id: str,
        *,
        user_id: str | None = None,
    ) -> None:
        """Persist that pc-api originated `run_id` on `thread_id` (optionally paired with `user_id`)."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        uid = (user_id or "").strip()
        if not tid or not rid:
            return
        with self._lock:
            entry = self._entry_locked(tid)
            if rid in entry["_run_set"]:
                return
            existing = entry["submitted_runs"].get(rid)
            if rid in entry["submitted_runs"] and (existing == uid or (not uid and existing)):
                return
            entry["submitted_runs"][rid] = uid
            while len(entry["submitted_runs"]) > self.max_run_ids:
                oldest = next(iter(entry["submitted_runs"]))
                entry["submitted_runs"].pop(oldest, None)
            self._queue_save_locked()
        self._save_locked()

    def clear_submitted(self, thread_id: str, run_id: str) -> None:
        """Remove a run from pending submitted runs (e.g. after cancellation/interrupt/reassignment)."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return
        with self._lock:
            entry = self._threads.get(tid)
            if not entry or rid not in entry["submitted_runs"]:
                return
            entry["submitted_runs"].pop(rid, None)
            self._queue_save_locked()
        self._save_locked()

    def get_submitted_user_id(self, thread_id: str, run_id: str) -> tuple[bool, str | None]:
        """Return (is_submitted_by_pcapi, user_id_or_none) for (thread_id, run_id)."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return False, None
        with self._lock:
            entry = self._threads.get(tid)
            if not entry or rid not in entry["submitted_runs"]:
                return False, None
            uid = entry["submitted_runs"].get(rid) or ""
            return True, (uid if uid else None)

    def is_submitted_for_other_user(
        self,
        thread_id: str,
        run_id: str,
        user_id: str | None,
    ) -> bool:
        """Return True if `run_id` was submitted by pc-api for a different user message."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        cur_uid = (user_id or "").strip()
        if not tid or not rid:
            return False
        with self._lock:
            entry = self._threads.get(tid)
            if not entry or rid not in entry["submitted_runs"]:
                return False
            stored_uid = entry["submitted_runs"].get(rid) or ""
            return bool(stored_uid and cur_uid and stored_uid != cur_uid)

    def list_pending_submitted_runs(self, thread_id: str) -> list[str]:
        """Return pc-api-submitted runIds on `thread_id` that have not been marked delivered yet."""
        tid = (thread_id or "").strip()
        if not tid:
            return []
        with self._lock:
            entry = self._threads.get(tid)
            if not entry:
                return []
            return [rid for rid in entry["submitted_runs"] if rid not in entry["_run_set"]]

    def record_consumed(
        self,
        thread_id: str,
        *,
        run_ids: Iterable[str] = (),
        message_ids: Iterable[str] = (),
        max_position: int | None = None,
    ) -> None:
        """Persist runs and messageIds already handled by pc-api (or intentionally skipped)."""
        if not thread_id:
            return
        with self._lock:
            entry = self._entry_locked(thread_id)
            changed = False
            for rid in run_ids:
                if isinstance(rid, str) and rid.strip():
                    rid_s = rid.strip()
                    if _bounded_append_unique(
                        entry["delivered_run_ids"],
                        entry["_run_set"],
                        rid_s,
                        self.max_run_ids,
                    ):
                        changed = True
                    if entry["submitted_runs"].pop(rid_s, None) is not None:
                        changed = True
            for mid in message_ids:
                if isinstance(mid, str) and mid.strip():
                    if _bounded_append_unique(
                        entry["delivered_message_ids"],
                        entry["_msg_set"],
                        mid.strip(),
                        self.max_message_ids,
                    ):
                        changed = True
            if isinstance(max_position, int):
                prev = entry["last_position"]
                if prev is None or max_position > prev:
                    entry["last_position"] = max_position
                    changed = True
            if changed:
                self._queue_save_locked()
        if changed:
            self._save_locked()

    def claim_messages_and_consume(
        self,
        thread_id: str,
        message_id_groups: list[list[str]],
        *,
        run_ids: Iterable[str] = (),
        all_message_ids: Iterable[str] = (),
        max_position: int | None = None,
    ) -> list[int]:
        """Atomically claim multiple message-ID groups and record run consumption in a single disk save.

        Returns the list of indices into `message_id_groups` that were newly claimed.
        """
        if not thread_id:
            return []
        claimed_indices: list[int] = []
        need_save = False
        with self._lock:
            entry = self._entry_locked(thread_id)
            msg_set = entry["_msg_set"]
            changed = False
            for idx, mids in enumerate(message_id_groups):
                cleaned: list[str] = []
                for mid in mids:
                    if isinstance(mid, str) and mid.strip():
                        s = mid.strip()
                        if s not in cleaned:
                            cleaned.append(s)
                if not cleaned:
                    claimed_indices.append(idx)
                    continue
                if any(m in msg_set for m in cleaned):
                    continue
                for m in cleaned:
                    if _bounded_append_unique(
                        entry["delivered_message_ids"],
                        msg_set,
                        m,
                        self.max_message_ids,
                    ):
                        changed = True
                claimed_indices.append(idx)
            for rid in run_ids:
                if isinstance(rid, str) and rid.strip():
                    rid_s = rid.strip()
                    if _bounded_append_unique(
                        entry["delivered_run_ids"],
                        entry["_run_set"],
                        rid_s,
                        self.max_run_ids,
                    ):
                        changed = True
                    if entry["submitted_runs"].pop(rid_s, None) is not None:
                        changed = True
            for mid in all_message_ids:
                if isinstance(mid, str) and mid.strip():
                    if _bounded_append_unique(
                        entry["delivered_message_ids"],
                        msg_set,
                        mid.strip(),
                        self.max_message_ids,
                    ):
                        changed = True
            if isinstance(max_position, int):
                prev = entry["last_position"]
                if prev is None or max_position > prev:
                    entry["last_position"] = max_position
                    changed = True
            if changed or self._cursor_dirty:
                self._queue_save_locked()
                need_save = True
        if need_save:
            self._save_locked()
        return claimed_indices

    def get_stream_cursor(self, thread_ids: list[str]) -> str | None:
        norm = sorted(t.strip() for t in thread_ids if isinstance(t, str) and t.strip())
        with self._lock:
            if self._stream_cursor and self._stream_thread_ids == norm:
                return self._stream_cursor
            return None

    def set_stream_cursor(
        self,
        thread_ids: list[str],
        cursor: str | None,
        *,
        immediate: bool = False,
    ) -> None:
        norm = sorted(t.strip() for t in thread_ids if isinstance(t, str) and t.strip())
        cur_clean = cursor.strip() if isinstance(cursor, str) and cursor.strip() else None
        need_save = False
        with self._lock:
            if self._stream_cursor == cur_clean and self._stream_thread_ids == norm:
                return
            self._stream_cursor = cur_clean
            self._stream_thread_ids = norm
            now_mono = time.monotonic()
            should_save = (
                immediate
                or cur_clean is None
                or self._cursor_save_interval_s <= 0.0
                or self._last_cursor_save_mono <= 0.0
                or (now_mono - self._last_cursor_save_mono) >= self._cursor_save_interval_s
            )
            if should_save:
                self._queue_save_locked()
                need_save = True
            else:
                self._cursor_dirty = True
        if need_save:
            self._save_locked()

    def flush(self) -> None:
        """Persist any coalesced stream cursor updates to disk immediately."""
        with self._lock:
            if not self._cursor_dirty:
                return
            self._queue_save_locked()
        self._save_locked()


@dataclasses.dataclass
class _ActiveSendSession:
    thread_id: str
    phase: str = "submitting"  # "submitting" | "waiting_primary" | "checking_continuation"
    primary_run_id: str | None = None
    owned_run_ids: set[str] = dataclasses.field(default_factory=set)
    deferred_settled: list[dict[str, Any]] = dataclasses.field(default_factory=list)
    wake_event: threading.Event = dataclasses.field(default_factory=threading.Event)


class T3RunCoordinator:
    """Coordinates active pc-api user sends with incoming T3 thread.run_settled events."""

    def __init__(self, delivery_store: T3DeliveryStateStore) -> None:
        self.delivery_store = delivery_store
        self._lock = threading.Lock()
        self._active_by_thread: dict[str, _ActiveSendSession] = {}

    def begin_send(self, thread_id: str) -> _ActiveSendSession:
        session = _ActiveSendSession(thread_id=thread_id)
        with self._lock:
            prev = self._active_by_thread.get(thread_id)
            if prev is not None and prev.deferred_settled:
                # Preserve any deferred settled runs from an overlapping/interrupted session.
                session.deferred_settled.extend(dict(ev) for ev in prev.deferred_settled)
                prev.deferred_settled.clear()
            self._active_by_thread[thread_id] = session
        return session

    def register_run(
        self,
        session: _ActiveSendSession,
        run_id: str,
        *,
        is_primary: bool = False,
    ) -> list[dict[str, Any]]:
        """Mark run_id as owned by session. Returns any deferred pre-primary runs != run_id."""
        rid = run_id.strip()
        if not rid:
            return []
        released: list[dict[str, Any]] = []
        with self._lock:
            session.owned_run_ids.add(rid)
            if is_primary:
                session.primary_run_id = rid
                primary_already_settled = False
                remaining: list[dict[str, Any]] = []
                for ev in session.deferred_settled:
                    if ev.get("run_id") == rid:
                        primary_already_settled = True
                        continue
                    released.append(ev)
                session.deferred_settled = remaining
                if session.phase == "submitting":
                    session.phase = "checking_continuation" if primary_already_settled else "waiting_primary"
            else:
                session.deferred_settled = [
                    ev for ev in session.deferred_settled if ev.get("run_id") != rid
                ]
        return released

    def release_run(self, session: _ActiveSendSession, run_id: str) -> None:
        rid = run_id.strip()
        if not rid:
            return
        with self._lock:
            session.owned_run_ids.discard(rid)
            if session.primary_run_id == rid:
                session.primary_run_id = None

    def set_checking_continuation(self, session: _ActiveSendSession) -> None:
        with self._lock:
            session.phase = "checking_continuation"
            if not session.deferred_settled:
                session.wake_event.clear()

    def wake_thread(self, thread_id: str) -> None:
        with self._lock:
            session = self._active_by_thread.get(thread_id)
            if session is not None:
                session.wake_event.set()

    def wake_all(self) -> None:
        with self._lock:
            for session in self._active_by_thread.values():
                session.wake_event.set()

    def peek_deferred_runs(self, session: _ActiveSendSession) -> list[dict[str, Any]]:
        with self._lock:
            return [dict(ev) for ev in session.deferred_settled]

    def consume_deferred_run(self, session: _ActiveSendSession, run_id: str) -> None:
        rid = run_id.strip()
        if not rid:
            return
        with self._lock:
            session.owned_run_ids.add(rid)
            session.deferred_settled = [
                ev for ev in session.deferred_settled if ev.get("run_id") != rid
            ]

    def end_send(
        self,
        session: _ActiveSendSession,
        *,
        consumed_run_ids: Iterable[str] = (),
        consumed_message_ids: Iterable[str] = (),
        max_position: int | None = None,
        release_unsolicited_runs: Iterable[str] = (),
    ) -> list[dict[str, Any]]:
        consumed_set = {
            r.strip() for r in consumed_run_ids if isinstance(r, str) and r.strip()
        }
        self.delivery_store.record_consumed(
            session.thread_id,
            run_ids=consumed_set,
            message_ids=consumed_message_ids,
            max_position=max_position,
        )
        leftover: list[dict[str, Any]] = []
        seen_leftover: set[str] = set()
        with self._lock:
            if self._active_by_thread.get(session.thread_id) is session:
                del self._active_by_thread[session.thread_id]
            for ev in session.deferred_settled:
                rid = str(ev.get("run_id") or "").strip()
                if rid and rid not in consumed_set and rid not in seen_leftover:
                    seen_leftover.add(rid)
                    leftover.append(dict(ev))
            for raw_rid in release_unsolicited_runs:
                rid = raw_rid.strip() if isinstance(raw_rid, str) else ""
                if rid and rid not in consumed_set and rid not in seen_leftover:
                    seen_leftover.add(rid)
                    leftover.append(
                        {"thread_id": session.thread_id, "run_id": rid, "outcome": "completed"}
                    )
        return leftover

    def on_run_settled(self, thread_id: str, run_id: str, outcome: str) -> bool:
        """Process an incoming thread.run_settled event.

        Returns True if the watcher should immediately deliver run_id as unsolicited;
        False if owned by or deferred to an active pc-api send, or already delivered.
        """
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return False
        with self._lock:
            session = self._active_by_thread.get(tid)
            if session is not None:
                if rid in session.owned_run_ids:
                    if rid == session.primary_run_id and session.phase == "waiting_primary":
                        session.phase = "checking_continuation"
                    session.wake_event.set()
                    return False
                if (
                    session.phase == "waiting_primary"
                    and session.primary_run_id
                    and rid != session.primary_run_id
                ):
                    # A different run (e.g., an already-running background task) settled
                    # while our queued primary run has not settled yet: deliver immediately.
                    pass
                else:
                    # Phase is submitting or checking_continuation (or primary run not yet resolved):
                    # defer until the active send inspects it as a potential continuation or releases it.
                    if not any(ev.get("run_id") == rid for ev in session.deferred_settled):
                        session.deferred_settled.append(
                            {"thread_id": tid, "run_id": rid, "outcome": outcome}
                        )
                    session.wake_event.set()
                    return False
        return not self.delivery_store.has_run(tid, rid)

    def is_run_owned(self, thread_id: str, run_id: str) -> bool:
        """Return True if an active pc-api send session currently owns `run_id` on `thread_id`."""
        tid = (thread_id or "").strip()
        rid = (run_id or "").strip()
        if not tid or not rid:
            return False
        with self._lock:
            session = self._active_by_thread.get(tid)
            if session is None:
                return False
            if session.phase == "submitting":
                return True
            return rid in session.owned_run_ids

