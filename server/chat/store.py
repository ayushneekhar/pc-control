"""Persistent JSONL chat history store with in-memory indexes and search cache."""

from __future__ import annotations

import json
import os
import threading
from collections.abc import Callable
from typing import Any

from .constants import (
    _ATT_ID_RE,
    CHAT_HISTORY_FILE,
    DEFAULT_KEEP_MESSAGES,
    DEFAULT_LIMIT,
    DEFAULT_MAX_BYTES,
    DEFAULT_MAX_LINES,
    MAX_LIMIT,
    MAX_REACTIONS_PER_MSG,
    REACTION_SYNC_LIMIT,
)

# ---------------------------------------------------------------- persistent JSONL store


class ChatHistoryStore:
    """Thread-safe persistent JSONL message log with atomic append, compaction, and crash recovery."""

    def __init__(
        self,
        path: str | None = None,
        *,
        max_lines: int = DEFAULT_MAX_LINES,
        max_bytes: int = DEFAULT_MAX_BYTES,
        keep_messages: int = DEFAULT_KEEP_MESSAGES,
    ) -> None:
        self.path = os.path.abspath(os.path.expanduser(path or CHAT_HISTORY_FILE))
        self.max_lines = max(10, int(max_lines))
        self.max_bytes = max(4096, int(max_bytes))
        self.keep_messages = max(10, int(keep_messages))
        self._lock = threading.Lock()
        self._messages: list[dict[str, Any]] = []
        self._by_id: dict[str, dict[str, Any]] = {}
        self._index_by_id: dict[str, int] = {}
        self._by_client_id: dict[str, str] = {}
        self._assistant_by_reply_to: dict[str, str] = {}
        self._pending_ids: set[str] = set()
        self._max_ts: float = 0.0
        self._search_cache: dict[str, tuple[tuple[str, str], ...]] = {}
        self._deletions: dict[str, list[str]] = {}
        # Messages whose reactions were ever set (in touch order), so delta syncs can carry
        # reaction changes on messages older than the client's cursor.
        self._reacted: dict[str, None] = {}
        self._rev = 0
        self._line_count = 0
        self._file_size = 0
        self._parent_ensured = False
        self._load()

    def _rebuild_indexes_locked(self) -> None:
        by_id: dict[str, dict[str, Any]] = {}
        index_by_id: dict[str, int] = {}
        by_client_id: dict[str, str] = {}
        assistant_by_reply_to: dict[str, str] = {}
        pending_ids: set[str] = set()
        reacted: dict[str, None] = {}
        max_ts = 0.0
        for idx, m in enumerate(self._messages):
            mid = m["id"]
            by_id[mid] = m
            index_by_id[mid] = idx
            role = m.get("role")
            cid = m.get("client_id")
            if isinstance(cid, str) and cid and role == "user":
                by_client_id[cid] = mid
            rt = m.get("reply_to")
            if role == "assistant" and isinstance(rt, str) and rt:
                assistant_by_reply_to[rt] = mid
            if m.get("status") == "pending":
                pending_ids.add(mid)
            if "reactions" in m and mid not in self._reacted:
                reacted[mid] = None
            raw_ts = m.get("created_at")
            if isinstance(raw_ts, (int, float)):
                f_ts = float(raw_ts)
                if f_ts > max_ts:
                    max_ts = f_ts
        # Untouched reacted messages keep timeline order; ones touched this run stay most recent.
        reacted.update((mid, None) for mid in self._reacted if mid in by_id)
        self._by_id = by_id
        self._reacted = reacted
        self._index_by_id = index_by_id
        self._by_client_id = by_client_id
        self._assistant_by_reply_to = assistant_by_reply_to
        self._pending_ids = pending_ids
        self._max_ts = max_ts
        self._search_cache.clear()
        self._rev += 1

    def _recompute_max_ts_locked(self) -> None:
        max_ts = 0.0
        for m in self._messages:
            raw_ts = m.get("created_at")
            if isinstance(raw_ts, (int, float)):
                f_ts = float(raw_ts)
                if f_ts > max_ts:
                    max_ts = f_ts
        self._max_ts = max_ts

    def _load(self) -> None:
        if not os.path.exists(self.path):
            return
        by_id: dict[str, dict[str, Any]] = {}
        line_count = 0
        try:
            with open(self.path, encoding="utf-8", errors="replace") as f:
                for raw in f:
                    line = raw.strip()
                    if not line:
                        continue
                    line_count += 1
                    try:
                        rec = json.loads(line)
                    except ValueError:
                        continue
                    if not isinstance(rec, dict):
                        continue
                    if isinstance(rec.get("_deletions"), dict):
                        self._deletions = {
                            key: [a for a in ids if isinstance(a, str) and _ATT_ID_RE.fullmatch(a)]
                            for key, ids in rec["_deletions"].items() if isinstance(ids, list)
                        }
                        continue
                    mid = rec.get("id")
                    if not isinstance(mid, str) or not mid:
                        continue
                    if rec.get("_deleted"):
                        by_id.pop(mid, None)
                        self._deletions[mid] = []
                        continue
                    repositioned = bool(rec.pop("_repositioned", False))
                    if mid not in by_id:
                        by_id[mid] = rec
                    else:
                        merged = dict(by_id[mid])
                        merged.update(rec)
                        if repositioned:
                            del by_id[mid]
                        by_id[mid] = merged
        except OSError:
            return

        self._messages = [self._without_deleted_reply(m, self._deletions) for m in by_id.values()]
        self._line_count = line_count
        try:
            self._file_size = os.path.getsize(self.path)
        except OSError:
            self._file_size = 0
        self._parent_ensured = True

        # Recover any leftover pending assistant messages or queued user messages from an earlier crash/restart.
        recovered: list[dict[str, Any]] = []
        for m in self._messages:
            if m.get("role") == "assistant" and m.get("status") == "pending":
                m["status"] = "error"
                m["error"] = "Interrupted by server restart"
                recovered.append(dict(m))
            elif m.get("role") == "user" and m.get("queued"):
                m["queued"] = False
                recovered.append(dict(m))
        self._rebuild_indexes_locked()
        if recovered:
            for rec in recovered:
                self._append_raw_locked(rec)

    def _append_raw_locked(self, record: dict[str, Any]) -> None:
        if not self._parent_ensured:
            parent = os.path.dirname(self.path)
            if parent:
                os.makedirs(parent, mode=0o700, exist_ok=True)
            self._parent_ensured = True
        line = (json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8", errors="replace")
        fd = os.open(self.path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
        try:
            view = memoryview(line)
            written = 0
            total = len(line)
            while written < total:
                n = os.write(fd, view[written:])
                if n <= 0:
                    raise OSError("short write appending chat history")
                written += n
        finally:
            os.close(fd)
        self._line_count += 1
        self._file_size += len(line)
        self._maybe_compact_locked()

    def _maybe_compact_locked(self) -> None:
        if self._line_count <= self.max_lines and self._file_size <= self.max_bytes:
            return
        try:
            size = os.path.getsize(self.path)
        except OSError:
            size = self._file_size
        self._file_size = size
        if self._line_count <= self.max_lines and size <= self.max_bytes:
            return
        self._rewrite_locked(self._messages[-self.keep_messages :], self._deletions)

    def _rewrite_locked(self, kept: list[dict[str, Any]], deletions: dict[str, list[str]]) -> None:
        # The ID-only sync record and messages commit together, even when deleting the last row.
        if not self._parent_ensured:
            os.makedirs(os.path.dirname(self.path), mode=0o700, exist_ok=True)
            self._parent_ensured = True
        tmp = f"{self.path}.{os.getpid()}.{threading.get_ident()}.tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        written_bytes = 0
        try:
            with os.fdopen(fd, "wb") as f:
                if deletions:
                    raw = (json.dumps({"_deletions": deletions}, separators=(",", ":")) + "\n").encode()
                    f.write(raw)
                    written_bytes += len(raw)
                for m in kept:
                    raw = (json.dumps(m, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8", errors="replace")
                    f.write(raw)
                    written_bytes += len(raw)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, self.path)
        except Exception:
            try:
                os.remove(tmp)
            except OSError:
                pass
            raise
        self._messages = kept
        self._deletions = deletions
        self._rebuild_indexes_locked()
        self._line_count = len(kept) + bool(deletions)
        self._file_size = written_bytes

    @staticmethod
    def _without_deleted_reply(rec: dict[str, Any], deleted: dict[str, list[str]]) -> dict[str, Any]:
        ref = rec.get("reply_to")
        target = ref.get("id") if isinstance(ref, dict) else ref
        if isinstance(target, str) and target in deleted:
            rec = dict(rec, reply_deleted=True)
            rec.pop("reply_to")
        return rec

    def _append_memory_locked(self, rec: dict[str, Any]) -> None:
        mid = rec["id"]
        self._index_by_id[mid] = len(self._messages)
        self._messages.append(rec)
        self._by_id[mid] = rec
        role = rec.get("role")
        cid = rec.get("client_id")
        if isinstance(cid, str) and cid and role == "user":
            self._by_client_id[cid] = mid
        rt = rec.get("reply_to")
        if role == "assistant" and isinstance(rt, str) and rt:
            self._assistant_by_reply_to[rt] = mid
        if rec.get("status") == "pending":
            self._pending_ids.add(mid)
        raw_ts = rec.get("created_at")
        if isinstance(raw_ts, (int, float)) and float(raw_ts) > self._max_ts:
            self._max_ts = float(raw_ts)
        self._search_cache.pop(mid, None)
        self._rev += 1

    def append_memory(self, message: dict[str, Any]) -> dict[str, Any]:
        """Append message to in-memory state immediately without blocking on disk I/O."""
        rec = dict(message)
        with self._lock:
            rec = self._without_deleted_reply(rec, self._deletions)
            self._append_memory_locked(rec)
            return dict(rec)

    def persist_record(self, record: dict[str, Any]) -> None:
        """Persist a previously appended record to JSONL on disk (using latest in-memory state)."""
        mid = record.get("id") if isinstance(record, dict) else None
        with self._lock:
            if isinstance(mid, str) and mid:
                cur = self._by_id.get(mid)
                if cur is None:
                    return
                self._append_raw_locked(dict(cur))
            else:
                self._append_raw_locked(dict(record))

    def append(self, message: dict[str, Any]) -> dict[str, Any]:
        rec = dict(message)
        with self._lock:
            rec = self._without_deleted_reply(rec, self._deletions)
            self._append_memory_locked(rec)
            self._append_raw_locked(rec)
            return dict(rec)

    def update(self, msg_id: str, **fields: Any) -> dict[str, Any] | None:
        with self._lock:
            existing = self._by_id.get(msg_id)
            if existing is None:
                return None
            prev_ts = existing.get("created_at")
            existing.update(fields)
            rt = existing.get("reply_to")
            if existing.get("role") == "assistant" and isinstance(rt, str) and rt:
                self._assistant_by_reply_to[rt] = msg_id
            if existing.get("status") == "pending":
                self._pending_ids.add(msg_id)
            else:
                self._pending_ids.discard(msg_id)
            if "created_at" in fields:
                new_ts = existing.get("created_at")
                if isinstance(new_ts, (int, float)) and float(new_ts) >= self._max_ts:
                    self._max_ts = float(new_ts)
                elif isinstance(prev_ts, (int, float)) and float(prev_ts) >= self._max_ts:
                    self._recompute_max_ts_locked()
            self._search_cache.pop(msg_id, None)
            self._rev += 1
            snap = dict(existing)
            self._append_raw_locked(snap)
            return snap

    def latest_timestamp(self) -> float:
        with self._lock:
            return self._max_ts

    def reposition_to_end(
        self,
        msg_id: str,
        *,
        created_at: float | None = None,
        **fields: Any,
    ) -> dict[str, Any] | None:
        """Update fields and move an existing message to the end of the timeline with a monotonic timestamp."""
        if not msg_id:
            return None
        with self._lock:
            idx = self._index_by_id.get(msg_id)
            if idx is None or idx >= len(self._messages) or self._messages[idx].get("id") != msg_id:
                idx = next((i for i, m in enumerate(self._messages) if m.get("id") == msg_id), None)
            if idx is None:
                return None
            existing = self._messages.pop(idx)
            raw_cur_ts = existing.get("created_at")
            cur_ts = float(raw_cur_ts) if isinstance(raw_cur_ts, (int, float)) else 0.0
            if not self._messages:
                last_ts = 0.0
            elif cur_ts < self._max_ts:
                last_ts = self._max_ts
            else:
                self._recompute_max_ts_locked()
                last_ts = self._max_ts
            base_ts = float(created_at) if created_at is not None else cur_ts
            new_ts = max(base_ts, last_ts + 0.001) if self._messages else base_ts
            existing.update(fields)
            existing["created_at"] = new_ts
            self._messages.append(existing)
            for i in range(idx, len(self._messages)):
                self._index_by_id[self._messages[i]["id"]] = i
            if existing.get("status") == "pending":
                self._pending_ids.add(msg_id)
            else:
                self._pending_ids.discard(msg_id)
            self._max_ts = max(last_ts, new_ts)
            self._search_cache.pop(msg_id, None)
            self._rev += 1
            snap = dict(existing)
            disk_rec = dict(snap)
            disk_rec["_repositioned"] = True
            self._append_raw_locked(disk_rec)
            return snap

    def get_by_id(self, msg_id: str) -> dict[str, Any] | None:
        if not msg_id:
            return None
        with self._lock:
            found = self._by_id.get(msg_id)
            return dict(found) if found is not None else None

    def find_by_client_id(self, client_id: str) -> tuple[dict[str, Any], dict[str, Any] | None] | None:
        if not client_id:
            return None
        with self._lock:
            uid = self._by_client_id.get(client_id)
            if not uid:
                return None
            user_msg = self._by_id.get(uid)
            if not user_msg:
                return None
            aid = self._assistant_by_reply_to.get(uid)
            asst_raw = self._by_id.get(aid) if aid else None
            asst_msg = dict(asst_raw) if asst_raw is not None else None
            return dict(user_msg), asst_msg

    def get_messages(
        self,
        *,
        before: str | None = None,
        limit: int = DEFAULT_LIMIT,
        include_id: str | None = None,
    ) -> tuple[list[dict[str, Any]], bool]:
        """Return a page ending just before `before`.

        `include_id` widens the page, beyond `limit` if needed, so it reaches that message in one
        request. It wins over a `before` cursor that is unknown or older than the target.
        """
        lim = max(1, min(MAX_LIMIT, int(limit)))
        with self._lock:
            n_total = len(self._messages)
            target_idx = self._index_by_id.get(include_id) if include_id else None
            if before:
                idx = self._index_by_id.get(before)
                if target_idx is not None and (idx is None or idx <= target_idx):
                    idx = n_total
                if idx is None:
                    return [], False
                win_len = idx
            else:
                win_len = n_total
            if target_idx is not None:
                start = max(0, min(win_len - lim, target_idx - 10))
                return [dict(m) for m in self._messages[start:win_len]], start > 0
            has_more = win_len > lim
            start = max(0, win_len - lim)
            chunk = self._messages[start:win_len]
            return [dict(m) for m in chunk], has_more

    def get_messages_after(
        self,
        after_id: str,
        *,
        limit: int = DEFAULT_LIMIT,
    ) -> tuple[list[dict[str, Any]], bool, bool]:
        """Return (messages, has_more, after_found) for delta sync after `after_id`."""
        lim = max(1, min(MAX_LIMIT, int(limit)))
        with self._lock:
            idx = self._index_by_id.get(after_id)
            if idx is None:
                has_more = len(self._messages) > lim
                return [dict(m) for m in self._messages[-lim:]], has_more, False
            tail_start = idx + 1
            tail_len = len(self._messages) - tail_start
            if tail_len == 0:
                return [], idx > 0, True
            if tail_len > lim:
                return [dict(m) for m in self._messages[-lim:]], True, True
            return [dict(m) for m in self._messages[tail_start:]], idx > 0, True

    @staticmethod
    def _build_search_haystack(
        text: Any,
        err: Any,
        atts: Any,
        job_atts: Any,
    ) -> tuple[tuple[str, str], ...]:
        h_list: list[tuple[str, str]] = []
        if text:
            ts = str(text)
            h_list.append((ts, ts.lower()))
        if err:
            es = str(err)
            h_list.append((es, es.lower()))
        if atts:
            att_names = [str(a["name"]) for a in atts if isinstance(a, dict) and a.get("name")]
            if att_names:
                joined_att = " ".join(att_names)
                h_list.append((joined_att, joined_att.lower()))
        if job_atts:
            job_parts: list[str] = []
            for j in job_atts:
                if not isinstance(j, dict):
                    continue
                for jk in ("company", "title", "location"):
                    jv = str(j.get(jk) or "").strip()
                    if jv:
                        job_parts.append(jv)
            if job_parts:
                joined_jobs = " ".join(job_parts)
                h_list.append((joined_jobs, joined_jobs.lower()))
        return tuple(h_list)

    def search(
        self,
        query: str,
        *,
        limit: int = 50,
    ) -> tuple[list[dict[str, Any]], int]:
        """Case-insensitive substring search over persisted non-system messages (chronological order)."""
        q = (query or "").strip()
        if not q:
            return [], 0
        q_low = q.lower()
        q_len = len(q)
        lim = max(1, min(MAX_LIMIT, int(limit)))
        all_matches: list[dict[str, Any]] = []
        raw_entries: list[tuple[str, str, str, float, tuple[tuple[str, str], ...] | None, Any, Any, Any, Any]] = []
        with self._lock:
            snap_rev = self._rev
            cache = self._search_cache
            for m in self._messages:
                role = m.get("role")
                if role == "system" or m.get("status") == "pending":
                    continue
                mid = str(m["id"])
                cached_h = cache.get(mid)
                if cached_h is not None:
                    if cached_h:
                        raw_entries.append(
                            (
                                mid,
                                str(role or "assistant"),
                                str(m.get("engine") or "claude"),
                                float(m.get("created_at") or 0.0),
                                cached_h,
                                None,
                                None,
                                None,
                                None,
                            )
                        )
                else:
                    atts_raw = m.get("attachments")
                    job_atts_raw = m.get("job_attachments")
                    raw_entries.append(
                        (
                            mid,
                            str(role or "assistant"),
                            str(m.get("engine") or "claude"),
                            float(m.get("created_at") or 0.0),
                            None,
                            m.get("text"),
                            m.get("error"),
                            list(atts_raw) if isinstance(atts_raw, list) else None,
                            list(job_atts_raw) if isinstance(job_atts_raw, list) else None,
                        )
                    )

        computed_cache: dict[str, tuple[tuple[str, str], ...]] = {}
        entries: list[tuple[str, str, str, float, tuple[tuple[str, str], ...]]] = []
        for mid, role, eng, created_at, cached_h, text, err, atts, job_atts in raw_entries:
            if cached_h is None:
                cached_h = self._build_search_haystack(text, err, atts, job_atts)
                computed_cache[mid] = cached_h
            if cached_h:
                entries.append((mid, role, eng, created_at, cached_h))

        if computed_cache:
            with self._lock:
                if self._rev == snap_rev:
                    self._search_cache.update(computed_cache)

        for mid, role, eng, created_at, haystacks in entries:
            combined_count = 0
            snippet = ""
            for h, h_low in haystacks:
                if q_low not in h_low:
                    continue
                c = h_low.count(q_low)
                if c > 0:
                    combined_count += c
                    if not snippet:
                        pos = h_low.find(q_low)
                        start = max(0, pos - 48)
                        end = min(len(h), pos + q_len + 72)
                        raw_snip = " ".join(h[start:end].split())
                        if start > 0:
                            raw_snip = "…" + raw_snip
                        if end < len(h):
                            raw_snip = raw_snip + "…"
                        snippet = raw_snip
            if combined_count > 0:
                all_matches.append(
                    {
                        "id": mid,
                        "role": role,
                        "engine": eng,
                        "created_at": created_at,
                        "snippet": snippet,
                        "match_count": combined_count,
                    }
                )
        total = len(all_matches)
        return all_matches[-lim:], total

    def has_pending(self) -> bool:
        with self._lock:
            return bool(self._pending_ids)

    def deleted_attachments(self, msg_id: str) -> list[str]:
        with self._lock:
            return list(self._deletions.get(msg_id, []))

    def deletion_sync(self) -> dict[str, list[str]]:
        with self._lock:
            return {
                "deleted_ids": list(self._deletions),
                "deleted_attachment_ids": [aid for ids in self._deletions.values() for aid in ids],
            }

    def set_reaction(self, msg_id: str, emoji: str, active: bool | None = None) -> tuple[list[str], bool] | None:
        """Add, remove or toggle (`active=None`) one emoji. Returns (reactions, changed), or None if unknown."""
        with self._lock:
            existing = self._by_id.get(msg_id)
            if existing is None:
                return None
            raw = existing.get("reactions")
            current = [r for r in raw if isinstance(r, str)] if isinstance(raw, list) else []
            want = (emoji not in current) if active is None else active
            if want == (emoji in current):
                return current, False
            if want:
                # A full list drops the oldest reaction so the newest choice always lands.
                nxt = (current + [emoji])[-MAX_REACTIONS_PER_MSG:]
            else:
                nxt = [r for r in current if r != emoji]
            had_key = "reactions" in existing
            existing["reactions"] = nxt
            try:
                self._append_raw_locked(dict(existing))
            except OSError:
                # Keep memory matching disk so a failed save never shows as a synced reaction.
                if had_key:
                    existing["reactions"] = raw
                else:
                    existing.pop("reactions", None)
                raise
            self._reacted.pop(msg_id, None)
            self._reacted[msg_id] = None
            self._rev += 1
            return list(nxt), True

    def reaction_sync(self) -> dict[str, dict[str, list[str]]]:
        """Latest reactions of recently reacted messages, including cleared ones, for cursor-based syncs."""
        with self._lock:
            ids = [mid for mid in self._reacted if mid in self._by_id][-REACTION_SYNC_LIMIT:]
            return {"message_reactions": {
                mid: [r for r in self._by_id[mid].get("reactions") or [] if isinstance(r, str)] for mid in ids
            }}

    @staticmethod
    def _attachment_ids(msg: dict[str, Any]) -> set[str]:
        return {
            a["id"] for a in msg.get("attachments") or []
            if isinstance(a, dict) and isinstance(a.get("id"), str) and _ATT_ID_RE.fullmatch(a["id"])
        }

    def _delete_locked(
        self, ids: set[str], remove_uploads: Callable[[set[str]], None] | None = None,
    ) -> None:
        kept = [m for m in self._messages if m["id"] not in ids]
        deleted = self._deletions.copy()
        deleted.update({mid: [] for mid in ids})
        orphaned: set[str] = set()
        if remove_uploads:
            for mid in ids:
                orphaned.update(self._attachment_ids(self._by_id[mid]))
            for m in kept:
                if not orphaned:
                    break
                orphaned.difference_update(self._attachment_ids(m))
            for mid in ids:
                deleted[mid] = sorted(orphaned & self._attachment_ids(self._by_id[mid]))
        self._rewrite_locked([self._without_deleted_reply(m, deleted) for m in kept], deleted)
        # Keep writers excluded through unlink. Never remove files if the atomic replace failed.
        if orphaned and remove_uploads:
            remove_uploads(orphaned)

    def remove_pending_assistant_for(self, user_id: str) -> str | None:
        """Remove a paired pending assistant placeholder for a steered user message, if any."""
        if not user_id:
            return None
        with self._lock:
            if not self._pending_ids:
                return None
            target_idx: int | None = None
            for pid in self._pending_ids:
                m = self._by_id.get(pid)
                if m is not None and m.get("role") == "assistant" and m.get("reply_to") == user_id:
                    cand_idx = self._index_by_id.get(pid)
                    if cand_idx is not None and (target_idx is None or cand_idx > target_idx):
                        target_idx = cand_idx
            if target_idx is None:
                return None
            mid = self._messages[target_idx]["id"]
            self._delete_locked({mid})
            return mid

    def delete_message(
        self, msg_id: str, *, remove_uploads: Callable[[set[str]], None] | None = None,
        include_pending: bool = False,
    ) -> dict[str, Any] | None:
        """Erase all versions of a message, optionally including a cancelled queue placeholder."""
        with self._lock:
            removed = self._by_id.get(msg_id)
            if removed is None:
                return None
            ids = {msg_id}
            if include_pending:
                ids.update(
                    pid for pid in self._pending_ids
                    if self._by_id[pid].get("role") == "assistant" and self._by_id[pid].get("reply_to") == msg_id
                )
            self._delete_locked(ids, remove_uploads)
            return dict(removed)
