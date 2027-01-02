"""HTTP request handlers for chat messages, search, send, steer, wake, stop, and session reset."""

from __future__ import annotations

import fcntl
import json
import os
import sys
import threading
import time
import unicodedata
from pathlib import Path
from typing import Any

from .activity import _is_not_running_interrupt_error, _is_not_running_steer_error
from .constants import (
    COMPACT_FULL_STEPS_TAIL,
    DEFAULT_LIMIT,
    MAX_ATTACHMENTS_PER_MSG,
    MAX_CLIENT_ID_LEN,
    MAX_JOB_ATTACHMENTS_PER_MSG,
    MAX_REACTION_LEN,
    MAX_TEXT_LEN,
    PREWARM_COOLDOWN_S,
    VALID_CHANNELS,
    VALID_ENGINES,
    WAKE_PENDING_FILE,
    _auth_users_mod,
    _jobs_mod,
)
from .media import (
    _JOB_PROFILE_RE,
    _attachment_kind,
    _build_reply_to,
    _clip,
    _prepend_job_context,
    _prepend_reply_context,
    _public_message,
    _sanitize_filename,
    _sanitize_mime,
)
from .state import _xml_attr, format_wake_block

_REACTION_BAD_CATEGORIES = frozenset({"Cc", "Cs", "Co", "Cn", "Zs", "Zl", "Zp"})


def _valid_reaction(raw: Any) -> str | None:
    """A short emoji: no ASCII, whitespace or control characters (ZWJ and variation selectors pass)."""
    if not isinstance(raw, str) or not raw or len(raw) > MAX_REACTION_LEN:
        return None
    if any(ord(c) < 0x80 or unicodedata.category(c) in _REACTION_BAD_CATEGORIES for c in raw):
        return None
    return raw


class ChatHandlersMixin:
    """Mixin for chat HTTP endpoints (send, steer, messages, search, wake, new, stop)."""

    def handle_get_messages(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        before = (qs.get("before") or [""])[0].strip() or None
        after = (qs.get("after") or [""])[0].strip() or None
        include_id = (qs.get("include_id") or [""])[0].strip() or None
        compact = (qs.get("compact") or [""])[0].strip().lower() in ("1", "true", "yes")
        raw_limit = (qs.get("limit") or [str(DEFAULT_LIMIT)])[0]
        try:
            limit = int(raw_limit)
        except ValueError:
            return 400, {"error": "limit must be an integer"}
        after_found: bool | None = None
        if after and not before and not include_id:
            messages, has_more, after_found = self.store.get_messages_after(after, limit=limit)
        else:
            messages, has_more = self.store.get_messages(before=before, limit=limit, include_id=include_id)
        cur_engine = self._current_engine()
        with self._lock:
            event_seq = self._event_seq
        live = self._compute_live_busy_state(cur_engine, emit_on_change=True)
        if compact and len(messages) > COMPACT_FULL_STEPS_TAIL:
            cutoff = len(messages) - COMPACT_FULL_STEPS_TAIL
            pub_messages = [
                _public_message(m, strip_progress_steps=(idx < cutoff))
                for idx, m in enumerate(messages)
            ]
        else:
            pub_messages = [_public_message(m) for m in messages]
        payload: dict[str, Any] = {
            "messages": pub_messages,
            **self.captains.state(cur_engine),
            **self._live_threads(live),
            **self.store.deletion_sync(),
            **self.store.reaction_sync(),
            "engine": cur_engine,
            "running": live["running"],
            "busy_kind": live["busy_kind"],
            "busy_reason": live["busy_reason"],
            "busy_since": live["busy_since"],
            "background_tasks": live["background_tasks"],
            "browser_handoffs": live["browser_handoffs"],
            "progress": live["progress"],
            "streaming": live["streaming"],
            "queued_ids": live["queued_ids"],
            "has_more": has_more,
            "last_event_id": event_seq,
            "server_id": self._boot_id,
            "ts": int(self.clock()),
        }
        if after_found is not None:
            payload["delta"] = after_found
            payload["after_found"] = after_found
        return 200, payload

    def handle_search(self, qs: dict[str, list[str]]) -> tuple[int, dict[str, Any]]:
        query = (qs.get("q") or [""])[0].strip()
        raw_limit = (qs.get("limit") or ["100"])[0]
        try:
            limit = int(raw_limit)
        except ValueError:
            return 400, {"error": "limit must be an integer"}
        if not query:
            return 200, {
                "query": "",
                "total": 0,
                "matches": [],
                "ts": int(self.clock()),
            }
        matches, total = self.store.search(query, limit=limit)
        return 200, {
            "query": query,
            "total": total,
            "matches": matches,
            "ts": int(self.clock()),
        }

    def _check_chat_rbac(self) -> tuple[int, dict[str, Any]] | None:
        if _auth_users_mod is None:
            return None
        principal = _auth_users_mod.get_current_principal()
        if principal is None or getattr(principal, "is_admin", True):
            return None
        # A member may only use the manager bound to them, never the admin chat.
        if getattr(self, "member_user_id", None) != str(getattr(principal, "user_id", "")).lower():
            return 403, {"error": "Forbidden: insufficient permissions for chat"}
        caps = _auth_users_mod.capabilities_for_principal(principal)
        if not caps.get("chat"):
            return 403, {"error": "Forbidden: insufficient permissions for chat"}
        return None

    def _parse_and_resolve_job_attachments(
        self,
        raw_jobs: Any,
    ) -> tuple[int | None, dict[str, Any] | None, list[dict[str, Any]], list[str]]:
        """Validate `job_attachments`, enforce RBAC, resolve live job details, and build prompt blocks."""
        if raw_jobs is None:
            return None, None, [], []
        if not isinstance(raw_jobs, list):
            return 400, {"error": "job_attachments must be an array"}, [], []
        if len(raw_jobs) > MAX_JOB_ATTACHMENTS_PER_MSG:
            return 400, {"error": f"at most {MAX_JOB_ATTACHMENTS_PER_MSG} job attachments allowed"}, [], []
        if not raw_jobs:
            return None, None, [], []

        denied = self._check_chat_rbac()
        if denied is not None:
            return denied[0], denied[1], [], []

        jobs_svc = self.jobs_fn() if callable(self.jobs_fn) else None
        if jobs_svc is not None and hasattr(jobs_svc, "known_profiles"):
            known_profiles = frozenset(jobs_svc.known_profiles())
        elif jobs_svc is not None and hasattr(jobs_svc, "services"):
            known_profiles = frozenset(jobs_svc.services.keys())
        elif _jobs_mod is not None:
            known_profiles = frozenset(_jobs_mod.PROFILES_BY_ID.keys())
        else:
            known_profiles = frozenset({"ayush", "amrita"})

        principal = _auth_users_mod.get_current_principal() if _auth_users_mod is not None else None
        snapshots: list[dict[str, Any]] = []
        prompt_blocks: list[str] = []
        seen_keys: set[tuple[str, int]] = set()

        for item in raw_jobs:
            if not isinstance(item, dict):
                return 400, {"error": "invalid job attachment entry"}, [], []
            raw_profile = item.get("profile")
            if raw_profile is None:
                profile = _jobs_mod.DEFAULT_PROFILE if _jobs_mod is not None else "ayush"
            elif isinstance(raw_profile, str):
                profile = raw_profile.strip().lower()
            else:
                return 400, {"error": "job profile must be a string"}, [], []
            if not profile or not _JOB_PROFILE_RE.fullmatch(profile) or profile not in known_profiles:
                return 400, {"error": f"unknown job profile: {profile or '(empty)'}"}, [], []

            raw_jid = item.get("job_id")
            if raw_jid is None and "id" in item:
                raw_jid = item.get("id")
            if isinstance(raw_jid, bool):
                return 400, {"error": "job_id must be a positive integer"}, [], []
            try:
                if isinstance(raw_jid, int):
                    job_id = raw_jid
                elif isinstance(raw_jid, str) and raw_jid.strip().isdigit():
                    job_id = int(raw_jid.strip())
                else:
                    raise ValueError("not an int")
            except (TypeError, ValueError):
                return 400, {"error": "job_id must be a positive integer"}, [], []
            if job_id <= 0 or job_id > 10**12:
                return 400, {"error": "job_id must be a positive integer"}, [], []

            if principal is not None and not getattr(principal, "is_admin", True) and _auth_users_mod is not None:
                ok_prof, err_prof = _auth_users_mod.check_jobs_profile_access(
                    principal,
                    body={"profile": profile},
                    known_profiles=known_profiles,
                )
                if not ok_prof:
                    return 403, {"error": err_prof or "forbidden"}, [], []

            key = (profile, job_id)
            if key in seen_keys:
                continue
            seen_keys.add(key)

            detail: dict[str, Any] | None = None
            if jobs_svc is not None and hasattr(jobs_svc, "resolve_job_for_chat"):
                try:
                    detail = jobs_svc.resolve_job_for_chat(profile, job_id)
                except PermissionError as exc:
                    return 403, {"error": str(exc) or "forbidden"}, [], []
                except ValueError as exc:
                    return 400, {"error": str(exc) or "invalid job profile"}, [], []
                except Exception:
                    detail = None

            if _jobs_mod is not None:
                snap = _jobs_mod.job_attachment_snapshot(detail, profile=profile, job_id=job_id, fallback=item)
                block = _jobs_mod.format_attached_job_prompt(snap, detail)
            else:  # pragma: no cover
                snap = {
                    "profile": profile,
                    "job_id": job_id,
                    "title": str(item.get("title") or f"Job #{job_id}")[:240],
                    "company": str(item.get("company") or "")[:160],
                    "location": str(item.get("location") or "")[:160],
                    "salary": str(item.get("salary") or "")[:160],
                    "status": str(item.get("status") or "")[:32],
                    "url": str(item.get("url") or "")[:500],
                }
                block = (
                    f'<attached_job profile="{_xml_attr(profile)}" job_id="{job_id}" source="snapshot">\n'
                    f'Title: {snap["title"]}\nCompany: {snap["company"]}\n</attached_job>'
                )
            snapshots.append(snap)
            prompt_blocks.append(block)

        return None, None, snapshots, prompt_blocks

    def _record_steered_run_submission(
        self,
        steer_res: Any,
        adapter: Any,
        thread_id: str | None,
        active_job: dict[str, Any] | None,
        user_id: str,
    ) -> None:
        if not isinstance(steer_res, dict):
            return
        steer_run_obj = steer_res.get("run") if isinstance(steer_res.get("run"), dict) else {}
        raw_srid = steer_res.get("runId") or steer_res.get("queuedRunId") or steer_run_obj.get("runId")
        steer_tid = thread_id
        if not steer_tid and hasattr(adapter, "active_thread_id"):
            try:
                steer_tid = adapter.active_thread_id()
            except Exception:
                steer_tid = None
        active_rid = active_job.get("t3_run_id") if active_job is not None else None
        if (
            isinstance(steer_tid, str)
            and steer_tid.strip()
            and isinstance(raw_srid, str)
            and raw_srid.strip()
            and raw_srid.strip() != active_rid
        ):
            try:
                self.delivery_store.record_submitted(steer_tid.strip(), raw_srid.strip(), user_id=user_id)
            except OSError:
                pass

    def handle_send(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        denied = self._check_chat_rbac()
        if denied is not None:
            return denied

        raw_text = body.get("text")
        if raw_text is None:
            text = ""
        elif isinstance(raw_text, str):
            text = raw_text.strip()
        else:
            return 400, {"error": "text must be a string"}
        if len(text) > MAX_TEXT_LEN:
            return 400, {"error": f"text exceeds {MAX_TEXT_LEN} characters"}

        raw_atts = body.get("attachments")
        resolved_atts: list[dict[str, Any]] = []
        if raw_atts is not None:
            if not isinstance(raw_atts, list):
                return 400, {"error": "attachments must be an array"}
            if len(raw_atts) > MAX_ATTACHMENTS_PER_MSG:
                return 400, {"error": f"at most {MAX_ATTACHMENTS_PER_MSG} attachments allowed"}
            for item in raw_atts:
                if isinstance(item, str):
                    att_id = item.strip()
                    req_name = None
                    req_mime = None
                elif isinstance(item, dict):
                    att_id = str(item.get("id") or "").strip()
                    req_name = item.get("name")
                    req_mime = item.get("mime_type")
                else:
                    return 400, {"error": "invalid attachment entry"}
                found = self._resolve_uploaded_file(att_id)
                if found is None:
                    return 400, {"error": f"unknown attachment id: {att_id or '(empty)'}"}
                abs_path, stored_name = found
                try:
                    size_bytes = os.path.getsize(abs_path)
                except OSError:
                    return 400, {"error": f"attachment unavailable: {att_id}"}
                display_name = _sanitize_filename(req_name, str(req_mime or "")) if isinstance(req_name, str) and req_name.strip() else stored_name
                mime_type = _sanitize_mime(req_mime, stored_name)
                kind = _attachment_kind(mime_type, stored_name)
                resolved = {
                    "id": att_id,
                    "name": display_name,
                    "mime_type": mime_type,
                    "size_bytes": size_bytes,
                    "kind": kind,
                    "url": f"/pc/api/chat/file/{att_id}",
                    "path": abs_path,
                }
                if kind == "video":
                    resolved.update(self._ensure_video_meta(att_id, abs_path))
                resolved_atts.append(resolved)

        job_err_code, job_err_body, resolved_jobs, job_blocks = self._parse_and_resolve_job_attachments(
            body.get("job_attachments")
        )
        if job_err_code is not None and job_err_body is not None:
            return job_err_code, job_err_body

        if not text and not resolved_atts and not resolved_jobs:
            return 400, {"error": "text, attachments, or job_attachments is required"}

        raw_cid = body.get("client_id")
        client_id: str | None = None
        if raw_cid is not None:
            if not isinstance(raw_cid, str) or len(raw_cid.strip()) > MAX_CLIENT_ID_LEN:
                return 400, {"error": "invalid client_id"}
            client_id = raw_cid.strip() or None

        raw_reply_id = body.get("reply_to_id")
        reply_to_id: str | None = None
        if raw_reply_id is not None:
            if not isinstance(raw_reply_id, str) or len(raw_reply_id.strip()) > MAX_CLIENT_ID_LEN:
                return 400, {"error": "invalid reply_to_id"}
            reply_to_id = raw_reply_id.strip() or None

        raw_origin = body.get("origin")
        if raw_origin is None:
            origin = "app"
        elif isinstance(raw_origin, str) and raw_origin.strip().lower() == "app":
            origin = "app"
        else:
            return 400, {"error": "origin must be 'app'"}
        channel = "app"

        raw_mode = body.get("mode")
        if raw_mode is None or (isinstance(raw_mode, str) and not raw_mode.strip()):
            send_mode = "queue"
        elif isinstance(raw_mode, str) and raw_mode.strip().lower() in ("queue", "steer"):
            send_mode = raw_mode.strip().lower()
        else:
            return 400, {"error": "mode must be 'queue' or 'steer'"}

        if send_mode == "steer":
            steer_active_job: dict[str, Any] | None = None
            steer_t3_thread_id: str | None = None
            steer_ext_busy = False
            steer_engine = ""
            steer_adapter: Any = None
            steer_dispatch_text = text
            steer_reply_to_obj: dict[str, Any] | None = None
            can_attempt_steer = False

            steer_cid_claimed = False
            with self._lock:
                if client_id:
                    existing = self.store.find_by_client_id(client_id)
                    if existing is not None:
                        user_msg, asst_msg = existing
                        return 200, {
                            "ok": True,
                            "deduped": True,
                            "user_message": _public_message(user_msg),
                            "assistant_message": _public_message(asst_msg) if asst_msg is not None else None,
                            "engine": self._current_engine(),
                            "running": self._in_flight > 0 or self.store.has_pending(),
                        }
                    if client_id in self._inflight_steer_cids:
                        return 409, {"error": "Steer request with this client_id is already in progress"}
                steer_engine = self._current_engine()
                steer_adapter = self._adapter_for(steer_engine)
                fresh_pending = self._fresh_next.get(steer_engine, False)
                reply_target = self.store.get_by_id(reply_to_id) if reply_to_id else None
                steer_reply_to_obj = _build_reply_to(reply_target) if reply_target is not None else None
                steer_with_reply = _prepend_reply_context(reply_target, text) if reply_target is not None else text
                steer_dispatch_text = _prepend_job_context(job_blocks, steer_with_reply)
                if not fresh_pending and hasattr(steer_adapter, "steer"):
                    if self._active_job is not None and self._active_job.get("engine") == steer_engine:
                        steer_active_job = self._active_job
                        steer_t3_thread_id = steer_active_job.get("t3_thread_id")
                        can_attempt_steer = True
                        if client_id:
                            self._inflight_steer_cids.add(client_id)
                            steer_cid_claimed = True

            try:
                if not can_attempt_steer and steer_adapter is not None and hasattr(steer_adapter, "steer"):
                    with self._lock:
                        no_local_active = self._active_job is None and not self._fresh_next.get(steer_engine, False)
                    if no_local_active:
                        probed = self._probe_t3_thread_busy(steer_engine, emit_on_change=False)
                        if probed.get("busy") and probed.get("busy_kind") != "waiting_for_children":
                            with self._lock:
                                if client_id and client_id in self._inflight_steer_cids:
                                    return 409, {"error": "Steer request with this client_id is already in progress"}
                                if client_id:
                                    self._inflight_steer_cids.add(client_id)
                                    steer_cid_claimed = True
                            steer_ext_busy = True
                            can_attempt_steer = True

                if can_attempt_steer:
                    steer_succeeded = False
                    steer_res: Any = None
                    try:
                        steer_kwargs: dict[str, Any] = {}
                        if resolved_atts and self._callable_accepts_param(steer_adapter.steer, "attachments"):
                            steer_kwargs["attachments"] = resolved_atts
                        if steer_t3_thread_id and self._callable_accepts_param(steer_adapter.steer, "thread_id"):
                            steer_kwargs["thread_id"] = steer_t3_thread_id
                        steer_res = steer_adapter.steer(steer_dispatch_text, **steer_kwargs)
                        steer_succeeded = True
                    except Exception as exc:
                        if not _is_not_running_steer_error(exc):
                            return 502, {"error": _clip(str(exc) or "Failed to steer message", 240)}

                    if steer_succeeded:
                        with self._lock:
                            if client_id:
                                existing = self.store.find_by_client_id(client_id)
                                if existing is not None:
                                    user_msg, asst_msg = existing
                                    return 200, {
                                        "ok": True,
                                        "deduped": True,
                                        "user_message": _public_message(user_msg),
                                        "assistant_message": _public_message(asst_msg) if asst_msg is not None else None,
                                        "engine": self._current_engine(),
                                        "running": self._in_flight > 0 or self.store.has_pending() or steer_ext_busy,
                                    }
                            now = self._monotonic_now()
                            user_id = self._new_id()
                            user_msg = self.store.append_memory(
                                {
                                    "id": user_id,
                                    "role": "user",
                                    "engine": steer_engine,
                                    "text": text,
                                    "created_at": now,
                                    "status": "done",
                                    "error": None,
                                    "queued": False,
                                    "steered": True,
                                    "origin": origin,
                                    "channel": channel,
                                    **({"client_id": client_id} if client_id else {}),
                                    **({"attachments": resolved_atts} if resolved_atts else {}),
                                    **({"job_attachments": resolved_jobs} if resolved_jobs else {}),
                                    **({"reply_to": steer_reply_to_obj} if steer_reply_to_obj is not None else {}),
                                }
                            )
                            if steer_active_job is not None:
                                steer_active_job.setdefault("steered_user_ids", []).append(user_id)
                            still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending() or steer_ext_busy

                        self.store.persist_record(user_msg)
                        self._record_steered_run_submission(
                            steer_res, steer_adapter, steer_t3_thread_id, steer_active_job, user_id
                        )
                        self._record_last_channel(now, channel=channel)
                        self._pending_poll_wake.set()
                        pub_user = _public_message(user_msg)
                        self._emit(
                            "message",
                            {
                                "message": pub_user,
                                "running": still_running,
                                "engine": steer_engine,
                                "steered": True,
                                "ts": int(now),
                            },
                        )
                        return 202, {
                            "ok": True,
                            "deduped": False,
                            "user_message": pub_user,
                            "assistant_message": None,
                            "engine": steer_engine,
                            "running": still_running,
                        }
            finally:
                if steer_cid_claimed and client_id:
                    with self._lock:
                        self._inflight_steer_cids.discard(client_id)

        with self._lock:
            if client_id:
                existing = self.store.find_by_client_id(client_id)
                if existing is not None:
                    user_msg, asst_msg = existing
                    return 200, {
                        "ok": True,
                        "deduped": True,
                        "user_message": _public_message(user_msg),
                        "assistant_message": _public_message(asst_msg) if asst_msg is not None else None,
                        "engine": self._current_engine(),
                        "running": self._in_flight > 0 or self.store.has_pending(),
                    }

            if any(not os.path.isfile(a["path"]) for a in resolved_atts):
                return 400, {"error": "attachment no longer available"}
            engine = self._current_engine()
            now = self._monotonic_now()
            user_id = self._new_id()

            reply_target = self.store.get_by_id(reply_to_id) if reply_to_id else None
            reply_to_obj = _build_reply_to(reply_target) if reply_target is not None else None
            text_with_reply = _prepend_reply_context(reply_target, text) if reply_target is not None else text
            dispatch_text = _prepend_job_context(job_blocks, text_with_reply)
            is_queued = self._in_flight > 0

            user_msg = self.store.append_memory(
                {
                    "id": user_id,
                    "role": "user",
                    "engine": engine,
                    "text": text,
                    "created_at": now,
                    "status": "done",
                    "error": None,
                    "queued": is_queued,
                    "origin": origin,
                    "channel": channel,
                    **({"client_id": client_id} if client_id else {}),
                    **({"attachments": resolved_atts} if resolved_atts else {}),
                    **({"job_attachments": resolved_jobs} if resolved_jobs else {}),
                    **({"reply_to": reply_to_obj} if reply_to_obj is not None else {}),
                }
            )
            fresh = self._fresh_next.get(engine, False)
            if fresh:
                self._fresh_next[engine] = False
            self._in_flight += 1
            self._queue.append(
                {
                    "engine": engine,
                    "text": dispatch_text,
                    "user_id": user_id,
                    "fresh": fresh,
                    "queued": is_queued,
                    "origin": origin,
                    "channel": channel,
                    **({"attachments": resolved_atts} if resolved_atts else {}),
                    **({"job_attachments": resolved_jobs} if resolved_jobs else {}),
                }
            )

        # Emit the user message BEFORE waking the worker or doing disk I/O so SSE clients
        # always observe the user bubble before any assistant progress/delta/reply events.
        pub_user = _public_message(user_msg)
        self._emit(
            "message",
            {
                "message": pub_user,
                "running": True,
                "engine": engine,
                "ts": int(now),
            },
        )
        with self._lock:
            self._cond.notify_all()

        self.store.persist_record(user_msg)
        self._record_last_channel(now, channel=channel)
        self._pending_poll_wake.set()

        return 202, {
            "ok": True,
            "deduped": False,
            "user_message": pub_user,
            "assistant_message": None,
            "engine": engine,
            "running": True,
        }

    def handle_steer(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """Promote a queued user message to steer the currently active turn immediately."""
        raw_id = body.get("message_id")
        if not isinstance(raw_id, str) or not raw_id.strip():
            return 400, {"error": "message_id is required"}
        msg_id = raw_id.strip()

        msg = self.store.get_by_id(msg_id)
        if msg is None or msg.get("role") != "user":
            return 404, {"error": "message not found"}

        mode = ""
        job: dict[str, Any] | None = None
        active_job: dict[str, Any] | None = None
        t3_thread_id: str | None = None
        t3_queued_run_id: str | None = None
        t3_active_run_id: str | None = None
        updated_msg: dict[str, Any] | None = None
        emit_stale_clear = False

        with self._lock:
            if msg_id in self._steering_ids:
                cur = self.store.get_by_id(msg_id) or msg
                return 200, {
                    "ok": True,
                    "status": "steering",
                    "steered": False,
                    "user_message": _public_message(cur),
                    "running": self._in_flight > 0 or bool(self._queue) or self.store.has_pending(),
                }

            queued_idx = next(
                (i for i, j in enumerate(self._queue) if j.get("user_id") == msg_id),
                None,
            )
            if queued_idx is not None:
                job = self._queue[queued_idx]
                active_job = self._active_job
                if active_job is None:
                    # Race: active turn just completed before steer ran; promote to front of local queue.
                    del self._queue[queued_idx]
                    job["queued"] = False
                    self._queue.appendleft(job)
                    self._cond.notify()
                    updated_msg = (
                        self.store.reposition_to_end(msg_id, created_at=float(self.clock()), queued=False)
                        or msg
                    )
                    mode = "dispatched"
                else:
                    engine = job["engine"]
                    adapter = self._adapter_for(engine)
                    if job.get("fresh") or engine != active_job.get("engine") or not hasattr(adapter, "steer"):
                        return 409, {"error": "Cannot steer this message into the active turn"}
                    del self._queue[queued_idx]
                    self._steering_ids.add(msg_id)
                    t3_thread_id = active_job.get("t3_thread_id")
                    mode = "local_steer"
            elif self._active_job is not None and self._active_job.get("user_id") == msg_id:
                active_job = self._active_job
                t3_queued_run_id = active_job.get("t3_queued_run_id")
                t3_thread_id = active_job.get("t3_thread_id")
                t3_active_run_id = active_job.get("t3_active_run_id")
                engine = active_job["engine"]
                adapter = self._adapter_for(engine)
                if t3_queued_run_id and t3_thread_id and hasattr(adapter, "promote_queued_run"):
                    self._steering_ids.add(msg_id)
                    mode = "t3_promote"
                else:
                    cur = self.store.get_by_id(msg_id) or msg
                    if cur.get("queued"):
                        updated_msg = self.store.update(msg_id, queued=False) or cur
                        emit_stale_clear = True
                    else:
                        updated_msg = cur
                    mode = "already_running"
            else:
                cur = self.store.get_by_id(msg_id) or msg
                if cur.get("queued"):
                    updated_msg = self.store.update(msg_id, queued=False) or cur
                    emit_stale_clear = True
                else:
                    updated_msg = cur
                mode = "already_steered" if updated_msg.get("steered") else "already_completed"

        if mode == "dispatched":
            assert updated_msg is not None
            pub = _public_message(updated_msg)
            running = self.is_running()
            self._emit(
                "message",
                {
                    "message": pub,
                    "running": running,
                    "engine": updated_msg.get("engine") or self._current_engine(),
                    "ts": int(self.clock()),
                },
            )
            return 200, {
                "ok": True,
                "status": "dispatched",
                "steered": False,
                "user_message": pub,
                "running": running,
            }

        if mode in ("already_running", "already_steered", "already_completed"):
            assert updated_msg is not None
            pub = _public_message(updated_msg)
            running = self.is_running()
            if emit_stale_clear:
                self._emit(
                    "message",
                    {
                        "message": pub,
                        "running": running,
                        "engine": updated_msg.get("engine") or self._current_engine(),
                        "ts": int(self.clock()),
                    },
                )
            return 200, {
                "ok": True,
                "status": mode,
                "steered": mode == "already_steered",
                "user_message": pub,
                "running": running,
            }

        if mode == "local_steer":
            assert job is not None
            engine = job["engine"]
            adapter = self._adapter_for(engine)
            in_flight_accounted = False
            try:
                try:
                    steer_kwargs: dict[str, Any] = {}
                    if job.get("attachments") and self._callable_accepts_param(adapter.steer, "attachments"):
                        steer_kwargs["attachments"] = job["attachments"]
                    if t3_thread_id and self._callable_accepts_param(adapter.steer, "thread_id"):
                        steer_kwargs["thread_id"] = t3_thread_id
                    steer_res = adapter.steer(job["text"], **steer_kwargs)
                except Exception as exc:
                    is_race = _is_not_running_steer_error(exc)
                    need_reposition = False
                    need_queued_true = False
                    with self._lock:
                        self._steering_ids.discard(msg_id)
                        active_gone = self._active_job is None
                        if is_race or active_gone:
                            # Active turn finished before steer reached T3: put back at front so worker executes it next.
                            job["queued"] = False if active_gone else True
                            self._queue.appendleft(job)
                            in_flight_accounted = True
                            self._cond.notify()
                            if not job["queued"]:
                                need_reposition = True
                            else:
                                need_queued_true = True
                        else:
                            # Genuine failure while active turn is still running: preserve message in queue.
                            job["queued"] = True
                            self._queue.appendleft(job)
                            in_flight_accounted = True
                            self._cond.notify()
                    if need_reposition:
                        updated = (
                            self.store.reposition_to_end(
                                msg_id,
                                created_at=float(self.clock()),
                                queued=False,
                            )
                            or msg
                        )
                    elif need_queued_true:
                        updated = self.store.update(msg_id, queued=True) or msg
                    else:
                        updated = self.store.get_by_id(msg_id) or msg
                    with self._lock:
                        running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                    pub = _public_message(updated)
                    if is_race or active_gone:
                        self._emit(
                            "message",
                            {
                                "message": pub,
                                "running": running,
                                "engine": engine,
                                "ts": int(self.clock()),
                            },
                        )
                        return 200, {
                            "ok": True,
                            "status": "dispatched",
                            "steered": False,
                            "user_message": pub,
                            "running": running,
                        }
                    return 502, {
                        "error": _clip(str(exc) or "Failed to steer message", 240),
                        "user_message": pub,
                        "running": running,
                    }

                self._record_steered_run_submission(steer_res, adapter, t3_thread_id, active_job, msg_id)

                with self._lock:
                    self._steering_ids.discard(msg_id)
                    if not job.get("in_flight_released"):
                        job["in_flight_released"] = True
                        self._in_flight = max(0, self._in_flight - 1)
                    in_flight_accounted = True
                    if active_job is not None:
                        active_job.setdefault("steered_user_ids", []).append(msg_id)
                updated = (
                    self.store.reposition_to_end(
                        msg_id,
                        created_at=float(self.clock()),
                        queued=False,
                        steered=True,
                    )
                    or msg
                )
                removed_pending_id = self.store.remove_pending_assistant_for(msg_id)
                with self._lock:
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                pub = _public_message(updated)
                self._emit(
                    "message",
                    {
                        "message": pub,
                        "running": still_running,
                        "engine": engine,
                        "steered": True,
                        **({"removed_message_id": removed_pending_id} if removed_pending_id else {}),
                        "ts": int(self.clock()),
                    },
                )
                return 200, {
                    "ok": True,
                    "status": "steered",
                    "steered": True,
                    "user_message": pub,
                    "running": still_running,
                }
            finally:
                with self._lock:
                    self._steering_ids.discard(msg_id)
                    if not in_flight_accounted and not job.get("in_flight_released"):
                        job["in_flight_released"] = True
                        self._in_flight = max(0, self._in_flight - 1)

        # mode == "t3_promote"
        assert active_job is not None and t3_thread_id and t3_queued_run_id
        engine = active_job["engine"]
        adapter = self._adapter_for(engine)
        queue_op_ev = threading.Event()
        with self._lock:
            if self._active_job is active_job:
                active_job["t3_queue_op_event"] = queue_op_ev
        try:
            try:
                promote_res = adapter.promote_queued_run(
                    thread_id=t3_thread_id,
                    queued_run_id=t3_queued_run_id,
                    target_run_id=t3_active_run_id,
                )
            except Exception as exc:
                is_race = _is_not_running_steer_error(exc)
                with self._lock:
                    self._steering_ids.discard(msg_id)
                    if is_race and self._active_job is active_job:
                        active_job["t3_queued_run_id"] = None
                if is_race:
                    updated = (
                        self.store.reposition_to_end(msg_id, created_at=float(self.clock()), queued=False)
                        or msg
                    )
                else:
                    updated = self.store.get_by_id(msg_id) or msg
                with self._lock:
                    still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                pub = _public_message(updated)
                if is_race:
                    self._emit(
                        "message",
                        {
                            "message": pub,
                            "running": still_running,
                            "engine": engine,
                            "ts": int(self.clock()),
                        },
                    )
                    return 200, {
                        "ok": True,
                        "status": "already_running",
                        "steered": False,
                        "user_message": pub,
                        "running": still_running,
                    }
                return 502, {
                    "error": _clip(str(exc) or "Failed to promote queued run", 240),
                    "user_message": pub,
                    "running": still_running,
                }

            promoted_target = (
                str(
                    (promote_res.get("targetRunId") if isinstance(promote_res, dict) else None)
                    or (promote_res.get("runId") if isinstance(promote_res, dict) else None)
                    or t3_active_run_id
                    or ""
                ).strip()
                or None
            )
            with self._lock:
                self._steering_ids.discard(msg_id)
                if self._active_job is active_job:
                    active_job["t3_queued_run_id"] = None
                    if promoted_target:
                        active_job["t3_promoted_target_run_id"] = promoted_target
                    ext_since = active_job.get("t3_external_busy_since")
                    if (
                        self._active_progress is not None
                        and isinstance(ext_since, (int, float))
                        and float(ext_since) > 0.0
                    ):
                        cur_started = self._active_progress.get("started")
                        if not isinstance(cur_started, (int, float)) or float(ext_since) < float(cur_started):
                            self._active_progress["started"] = float(ext_since)
            updated = (
                self.store.reposition_to_end(
                    msg_id,
                    created_at=float(self.clock()),
                    queued=False,
                    steered=True,
                )
                or msg
            )
            removed_pending_id = self.store.remove_pending_assistant_for(msg_id)
            with self._lock:
                still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
        finally:
            with self._lock:
                self._steering_ids.discard(msg_id)
                if active_job.get("t3_queue_op_event") is queue_op_ev:
                    active_job.pop("t3_queue_op_event", None)
            queue_op_ev.set()
        pub = _public_message(updated)
        self._emit(
            "message",
            {
                "message": pub,
                "running": still_running,
                "engine": engine,
                "steered": True,
                **({"removed_message_id": removed_pending_id} if removed_pending_id else {}),
                "ts": int(self.clock()),
            },
        )
        return 200, {
            "ok": True,
            "status": "steered",
            "steered": True,
            "user_message": pub,
            "running": still_running,
        }

    def _emit_deletion(self, msg_id: str) -> list[str]:
        attachments = self.store.deleted_attachments(msg_id)
        self._emit("message_deleted", {
            "id": msg_id, "deleted_attachment_ids": attachments, "ts": int(self.clock()),
        })
        return attachments

    def handle_delete_message(self, msg_id: str) -> tuple[int, dict[str, Any]]:
        denied = self._check_chat_rbac()
        if denied is not None:
            return denied
        msg = self.store.get_by_id(msg_id)
        if msg is None or msg.get("role") not in ("user", "assistant"):
            return 404, {"error": "message not found"}
        with self._lock:
            queued = msg_id in self._queued_message_ids_locked()
            if not queued and self.store.delete_message(msg_id, remove_uploads=self._remove_uploads) is None:
                return 404, {"error": "message not found"}
        if queued:
            return self.delete_queued(msg_id)
        attachments = self._emit_deletion(msg_id)
        return 200, {"ok": True, "id": msg_id, "deleted": True, "deleted_attachment_ids": attachments}

    def _notify_reaction(self, msg: dict[str, Any], emoji: str) -> None:
        """Tell the agent how its reply landed, as a wake turn: no user bubble, never blocks the caller."""
        snippet = _clip(msg.get("text") or msg.get("error") or "(attachment)", 120)
        text = (
            f'[Reaction] User reacted {emoji} to your message: "{snippet}"\n'
            "This is context only. Reply only if it is useful; a short acknowledgement or nothing is fine."
        )
        # One wake per message and emoji, so toggling the same reaction never spams the thread.
        body = {"text": text, "wake_id": f"reaction:{msg['id']}:{emoji}"}

        def send() -> None:
            try:
                code, out = self.handle_wake(body)
                if code >= 400:
                    print(f"chat reaction notify failed: {code} {out}", file=sys.stderr, flush=True)
            except Exception as exc:
                print(f"chat reaction notify error: {type(exc).__name__}: {exc}", file=sys.stderr, flush=True)

        threading.Thread(target=send, name="chat-reaction-notify", daemon=True).start()

    def handle_message_reaction(self, msg_id: str, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """Add, remove or toggle one emoji reaction.

        Adding one to an assistant reply tells the agent in the background; removing one and
        reacting to your own messages stay silent.
        """
        denied = self._check_chat_rbac()
        if denied is not None:
            return denied
        emoji = _valid_reaction(body.get("emoji"))
        if emoji is None:
            return 400, {"error": "emoji must be a single emoji"}
        active = body.get("active")
        if active is not None and not isinstance(active, bool):
            return 400, {"error": "active must be a boolean"}
        with self._reaction_lock:
            msg = self.store.get_by_id(msg_id)
            if msg is None or msg.get("role") not in ("user", "assistant"):
                return 404, {"error": "message not found"}
            if msg.get("status") in ("pending", "streaming"):
                return 409, {"error": "message is still in progress"}
            try:
                result = self.store.set_reaction(msg_id, emoji, active)
            except OSError:
                return 500, {"error": "could not save reaction"}
            if result is None:
                return 404, {"error": "message not found"}
            reactions, changed = result
            if changed:
                self._emit("message_reaction", {"id": msg_id, "reactions": reactions, "ts": int(self.clock())})
        if changed and emoji in reactions and msg.get("role") == "assistant":
            self._notify_reaction(msg, emoji)
        return 200, {"ok": True, "id": msg_id, "reactions": reactions, "changed": changed}

    def delete_queued(self, msg_id: str, *, keep_attachments: bool = False) -> tuple[int, dict[str, Any]]:
        """Delete a queued user message (either from the local queue or a T3-queued active run)."""
        if not isinstance(msg_id, str) or not msg_id.strip():
            return 400, {"error": "id is required"}
        msg_id = msg_id.strip()

        msg = self.store.get_by_id(msg_id)
        if msg is None or msg.get("role") != "user":
            return 404, {"error": "message not found"}

        mode = ""
        active_job: dict[str, Any] | None = None
        t3_thread_id: str | None = None
        t3_queued_run_id: str | None = None
        engine = str(msg.get("engine") or self._current_engine())

        with self._lock:
            if msg_id in self._steering_ids:
                return 409, {"error": "Message is currently being steered"}
            queued_idx = next(
                (i for i, j in enumerate(self._queue) if j.get("user_id") == msg_id),
                None,
            )
            if queued_idx is not None:
                job = self._queue[queued_idx]
                engine = str(job.get("engine") or engine)
                del self._queue[queued_idx]
                if not job.get("in_flight_released"):
                    job["in_flight_released"] = True
                    self._in_flight = max(0, self._in_flight - 1)
                mode = "local_deleted"
            elif self._active_job is not None and self._active_job.get("user_id") == msg_id:
                active_job = self._active_job
                t3_queued_run_id = active_job.get("t3_queued_run_id")
                t3_thread_id = active_job.get("t3_thread_id")
                engine = str(active_job.get("engine") or engine)
                if t3_queued_run_id and t3_thread_id:
                    if isinstance(active_job.get("t3_queue_op_event"), threading.Event):
                        return 409, {"error": "Queue operation already in progress"}
                    mode = "t3_cancel"
                else:
                    return 409, {"error": "Message already started running"}
            else:
                return 409, {"error": "Message is not queued"}

        if mode == "local_deleted":
            self.store.delete_message(
                msg_id, include_pending=True, remove_uploads=None if keep_attachments else self._remove_uploads,
            )
            with self._lock:
                queued_ids = self._queued_message_ids_locked()
                still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
            now_ts = int(self.clock())
            attachments = self._emit_deletion(msg_id)
            self._emit(
                "state",
                {
                    "running": still_running,
                    "engine": engine,
                    "queued_ids": queued_ids,
                    "ts": now_ts,
                },
            )
            return 200, {
                "ok": True,
                "id": msg_id,
                "deleted": True,
                "deleted_attachment_ids": attachments,
                "queued_ids": queued_ids,
                "running": still_running,
            }

        # mode == "t3_cancel"
        assert active_job is not None and t3_thread_id and t3_queued_run_id
        adapter = self._adapter_for(engine)
        cancel_op_ev = threading.Event()
        with self._lock:
            if self._active_job is active_job:
                active_job["t3_queue_op_event"] = cancel_op_ev
        try:
            try:
                if hasattr(adapter, "cancel_queued_run"):
                    adapter.cancel_queued_run(thread_id=t3_thread_id, queued_run_id=t3_queued_run_id)
                elif hasattr(adapter, "client") and hasattr(adapter.client, "call_tool"):
                    adapter.client.call_tool(
                        "t3_queue",
                        {
                            "action": "cancel",
                            "threadId": t3_thread_id,
                            "queuedRunId": t3_queued_run_id,
                        },
                    )
                else:
                    return 409, {"error": "Message cannot be cancelled"}
            except Exception as exc:
                err_lower = str(exc).lower()
                is_not_queued = _is_not_running_steer_error(exc) or any(
                    p in err_lower for p in ("already running", "no longer queued", "not queued", "not found")
                )
                if is_not_queued:
                    with self._lock:
                        if self._active_job is active_job:
                            active_job["t3_queued_run_id"] = None
                    cur_u = self.store.get_by_id(msg_id)
                    updated_u = self.store.update(msg_id, queued=False) if (cur_u and cur_u.get("queued")) else None
                    with self._lock:
                        still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                    if updated_u is not None:
                        self._emit(
                            "message",
                            {
                                "message": _public_message(updated_u),
                                "running": still_running,
                                "engine": engine,
                                "ts": int(self.clock()),
                            },
                        )
                    return 409, {"error": "Message already started running"}
                return 502, {"error": _clip(str(exc) or "Failed to cancel queued run", 240)}

            self.delivery_store.clear_submitted(t3_thread_id, t3_queued_run_id)
            with self._lock:
                active_job["cancelled"] = True
                active_job["stopped"] = True
                active_job["t3_queued_run_id"] = None
            self.store.delete_message(
                msg_id, include_pending=True, remove_uploads=None if keep_attachments else self._remove_uploads,
            )
            self.run_coordinator.wake_thread(t3_thread_id)
            with self._lock:
                queued_ids = self._queued_message_ids_locked()
                still_running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
        finally:
            with self._lock:
                if active_job.get("t3_queue_op_event") is cancel_op_ev:
                    active_job.pop("t3_queue_op_event", None)
            cancel_op_ev.set()

        now_ts = int(self.clock())
        attachments = self._emit_deletion(msg_id)
        self._emit(
            "state",
            {
                "running": still_running,
                "engine": engine,
                "queued_ids": queued_ids,
                "ts": now_ts,
            },
        )
        return 200, {
            "ok": True,
            "id": msg_id,
            "deleted": True,
            "deleted_attachment_ids": attachments,
            "queued_ids": queued_ids,
            "running": still_running,
        }

    def handle_delete_queued(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        raw_id = body.get("id")
        if raw_id is None:
            raw_id = body.get("message_id")
        if not isinstance(raw_id, str) or not raw_id.strip():
            return 400, {"error": "id is required"}
        return self.delete_queued(raw_id.strip(), keep_attachments=body.get("keep_attachments") is True)

    def handle_push(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        raw_text = body.get("text")
        if not isinstance(raw_text, str):
            return 400, {"error": "text must be a string"}
        text = raw_text.strip()
        if not text:
            return 400, {"error": "text is required"}
        if len(text) > MAX_TEXT_LEN:
            return 400, {"error": f"text exceeds {MAX_TEXT_LEN} characters"}

        raw_engine = body.get("engine")
        if raw_engine is None:
            engine = self._current_engine()
        elif isinstance(raw_engine, str) and raw_engine.strip().lower() in VALID_ENGINES:
            engine = raw_engine.strip().lower()
        else:
            return 400, {"error": "engine must be claude or gemini"}

        pub, pushed = self._append_and_push_standalone(engine=engine, text=text)
        return 200, {
            "ok": True,
            "message": pub,
            "pushed": pushed,
        }

    def handle_wake(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        """POST /pc/api/chat/wake — dispatch a `<wake ...>` turn to the active engine's T3 thread."""
        if not isinstance(body, dict):
            return 400, {"error": "body must be a JSON object"}
        raw_label = body.get("label")
        raw_text = body.get("text")
        label = raw_label.strip() if isinstance(raw_label, str) and raw_label.strip() else ""
        if not label and not (isinstance(raw_text, str) and raw_text.strip()):
            return 400, {"error": "label or text is required"}

        raw_engine = body.get("engine")
        if raw_engine is None:
            engine = self._current_engine()
        elif isinstance(raw_engine, str) and raw_engine.strip().lower() in VALID_ENGINES:
            engine = raw_engine.strip().lower()
        else:
            return 400, {"error": "engine must be 'claude' or 'gemini'"}

        raw_channel = body.get("channel")
        if raw_channel is None:
            channel = self._read_last_channel()
        elif isinstance(raw_channel, str) and raw_channel.strip().lower() in VALID_CHANNELS:
            channel = raw_channel.strip().lower()
        else:
            return 400, {"error": "channel must be 'app'"}

        raw_tid = body.get("thread_id") if body.get("thread_id") is not None else body.get("threadId")
        wake_thread_id = raw_tid.strip() if isinstance(raw_tid, str) and raw_tid.strip() else None
        raw_wid = body.get("wake_id") if body.get("wake_id") is not None else body.get("idempotency_key")
        wake_id = (
            raw_wid.strip()[:128]
            if isinstance(raw_wid, str) and raw_wid.strip()
            else None
        )
        wake_event = str(body.get("event") or "").strip().lower()
        wake_status = str(body.get("status") or "").strip().lower()

        if isinstance(raw_text, str) and raw_text.strip() and not label:
            prompt = raw_text.strip()
            wake_block = prompt
            wake_is_thread_watch = bool(wake_thread_id or body.get("event"))
            label = "wake"
        else:
            wake_block, wake_instruction = format_wake_block(body, channel=channel)
            prompt = f"{wake_block}\n{wake_instruction}"
            wake_is_thread_watch = bool(wake_thread_id or body.get("event"))
        if self.captains.enabled and (wake_is_thread_watch or label.startswith("t3-watch-")):
            return 200, {"ok": True, "skipped": "native_captain"}
        if len(prompt) > MAX_TEXT_LEN:
            prompt = prompt[:MAX_TEXT_LEN]

        dry_run = bool(body.get("dry_run", False))
        if dry_run:
            return 200, {
                "ok": True,
                "dry_run": True,
                "engine": engine,
                "channel": channel,
                "label": label,
                "prompt": prompt,
            }

        now_ts = float(self.clock())
        with self._lock:
            if wake_id and wake_id in self._seen_wake_ids:
                running_now = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                return 200, {
                    "ok": True,
                    "deduped": True,
                    "engine": engine,
                    "channel": channel,
                    "label": label,
                    "running": running_now,
                }
            if wake_thread_id:
                for qj in self._queue:
                    if (
                        qj.get("origin") == "wake"
                        and qj.get("engine") == engine
                        and qj.get("wake_thread_id") == wake_thread_id
                        and qj.get("wake_event") == wake_event
                        and qj.get("wake_status") == wake_status
                    ):
                        if wake_id:
                            self._seen_wake_ids[wake_id] = now_ts
                            while len(self._seen_wake_ids) > self._seen_wake_ids_max:
                                self._seen_wake_ids.popitem(last=False)
                        running_now = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
                        return 200, {
                            "ok": True,
                            "deduped": True,
                            "engine": engine,
                            "channel": channel,
                            "label": label,
                            "running": running_now,
                        }
            if wake_id:
                self._seen_wake_ids[wake_id] = now_ts
                while len(self._seen_wake_ids) > self._seen_wake_ids_max:
                    self._seen_wake_ids.popitem(last=False)
            self._in_flight += 1
            self._queue.append(
                {
                    "engine": engine,
                    "text": prompt,
                    "user_id": None,
                    "fresh": False,
                    "queued": self._in_flight > 1,
                    "origin": "wake",
                    "channel": channel,
                    "wake_label": label,
                    "wake_thread_id": wake_thread_id,
                    "wake_event": wake_event,
                    "wake_status": wake_status,
                    "wake_id": wake_id,
                    "wake_block": wake_block,
                    "wake_is_thread_watch": wake_is_thread_watch,
                    "wake_enqueued_mono": time.monotonic(),
                }
            )
            queued_ids = self._queued_message_ids_locked()
            cached_busy = self._t3_busy_cache.get(engine)
            if not isinstance(cached_busy, dict) or not cached_busy.get("busy"):
                cached_busy = {}
            bg_tasks = list(cached_busy.get("background_tasks") or [])
            if cached_busy.get("busy_kind") == "waiting_for_children":
                # The wake starts a reply, so the chat no longer only waits on background work.
                cached_busy = {}
            busy_kind = cached_busy.get("busy_kind") or "running"
            busy_reason = cached_busy.get("reason")
            busy_since = cached_busy.get("busy_since")
            self._cond.notify_all()

        self._emit(
            "state",
            {
                "running": True,
                "busy_kind": busy_kind,
                "busy_reason": busy_reason,
                "busy_since": busy_since,
                "background_tasks": bg_tasks,
                "engine": engine,
                "queued_ids": queued_ids,
                "ts": int(now_ts),
            },
        )
        return 202, {
            "ok": True,
            "engine": engine,
            "channel": channel,
            "label": label,
            "running": True,
        }

    def _maybe_drain_pending_wakes_nonempty(self) -> int:
        """Fast 1-stat opportunistic drain of wake-pending.jsonl when non-empty."""
        if self._stop:
            return 0
        path_str = self.wake_pending_file if self.wake_pending_file is not None else WAKE_PENDING_FILE
        if not path_str:
            return 0
        try:
            st = os.stat(os.path.abspath(os.path.expanduser(path_str)))
            if st.st_size <= 0:
                return 0
        except OSError:
            return 0
        return self.drain_pending_wakes(path_str)

    def drain_pending_wakes(self, pending_file: str | None = None) -> int:
        """Drain any wake events spooled while pc-api was restarting or transiently unreachable."""
        if self._stop:
            return 0
        path_str = pending_file if pending_file is not None else (
            self.wake_pending_file if self.wake_pending_file is not None else WAKE_PENDING_FILE
        )
        if not path_str:
            return 0
        p = Path(os.path.abspath(os.path.expanduser(path_str)))
        if not p.is_file():
            return 0
        lines: list[str] = []
        try:
            with p.open("r+", encoding="utf-8") as fh:
                try:
                    fcntl.flock(fh.fileno(), fcntl.LOCK_EX)
                except OSError:
                    pass
                lines = fh.read().splitlines()
                if lines:
                    fh.seek(0)
                    fh.truncate(0)
                    fh.flush()
        except OSError:
            return 0
        dispatched = 0
        for line in lines:
            s = line.strip()
            if not s:
                continue
            try:
                ev = json.loads(s)
            except ValueError:
                continue
            if isinstance(ev, dict):
                code, _ = self.handle_wake(ev)
                if code in (200, 202):
                    dispatched += 1
        return dispatched

    def handle_new(self, _body: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
        engine = self._current_engine()
        adapter = self._adapter_for(engine)
        rotated_tid: str | None = None
        if hasattr(adapter, "rotate_thread"):
            try:
                rot = adapter.rotate_thread(archive_old=True)
                if isinstance(rot, dict) and isinstance(rot.get("thread_id"), str) and rot["thread_id"]:
                    rotated_tid = rot["thread_id"]
                    self.delivery_store.record_consumed(rotated_tid, max_position=-1)
                    if self.captains.enabled:
                        self._pending_poll_wake.set()
                    if self._event_watcher is not None:
                        self._event_watcher.refresh_threads()
            except Exception as exc:
                print(f"chat thread rotation failed ({engine}), falling back to freshContext: {exc}", file=sys.stderr, flush=True)
        now = self._monotonic_now()
        with self._lock:
            self._fresh_next[engine] = rotated_tid is None
            if rotated_tid is not None:
                self._ext_progress.pop(engine, None)
                self._ext_stream.pop(engine, None)
                self._ext_tail_state.pop(engine, None)
                self._t3_busy_cache.pop(engine, None)
            boundary = self.store.append_memory(
                {
                    "id": self._new_id(),
                    "role": "system",
                    "kind": "session_break",
                    "engine": engine,
                    "text": "New conversation",
                    "created_at": now,
                    "status": "done",
                    "error": None,
                }
            )
            running = self._in_flight > 0 or bool(self._queue) or self.store.has_pending()
        self.store.persist_record(boundary)
        self._emit(
            "message",
            {
                "message": _public_message(boundary),
                "running": running,
                "engine": engine,
                "ts": int(now),
            },
        )
        res: dict[str, Any] = {
            "ok": True,
            "engine": engine,
            "boundary_message": boundary,
            "running": running,
        }
        if rotated_tid:
            res["thread_id"] = rotated_tid
        return 200, res

    def handle_prewarm(self, _body: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
        """Best-effort rate-limited pre-warm of T3 keep-alive socket & cached position (zero LLM tokens)."""
        engine = self._current_engine()
        now_mono = time.monotonic()
        with self._lock:
            last = self._last_prewarm.get(engine, 0.0)
            if last > 0.0 and (now_mono - last) < PREWARM_COOLDOWN_S:
                return 200, {"ok": True, "engine": engine, "warmed": False, "cached": True}
            self._last_prewarm[engine] = now_mono
        adapter = self._adapter_for(engine)
        if hasattr(adapter, "prewarm"):
            def _bg_prewarm() -> None:
                try:
                    adapter.prewarm(self.delivery_store)
                except Exception:
                    pass

            t = threading.Thread(target=_bg_prewarm, name="pcapi-chat-prewarm", daemon=True)
            t.start()
            return 200, {"ok": True, "engine": engine, "warmed": True, "cached": False}
        return 200, {"ok": True, "engine": engine, "warmed": False, "cached": False}

    def handle_stop(self, _body: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
        """Interrupt the active T3 chat turn and settle any in-flight/queued chat job state."""
        stop_reason = "Stopped by user from PC Control Chat"
        with self._lock:
            active_job = self._active_job
            queued_at_stop = {id(j) for j in self._queue}
            engine = active_job["engine"] if active_job is not None else self._current_engine()
            job_thread_id = (
                str(active_job.get("t3_thread_id")).strip()
                if active_job is not None and isinstance(active_job.get("t3_thread_id"), str)
                else ""
            ) or None
            marked_stopped = False
            if active_job is not None and not active_job.get("stopped"):
                active_job["stopped"] = True
                marked_stopped = True
        if job_thread_id:
            self.run_coordinator.wake_thread(job_thread_id)
        else:
            self.run_coordinator.wake_all()

        adapter = self._adapter_for(engine)
        thread_id = job_thread_id
        if not thread_id and hasattr(adapter, "active_thread_id"):
            try:
                thread_id = adapter.active_thread_id()
            except Exception:
                thread_id = None

        interrupted = False
        if thread_id and hasattr(adapter, "interrupt"):
            try:
                res = adapter.interrupt(thread_id=thread_id, reason=stop_reason)
                if isinstance(res, dict) and isinstance(res.get("interrupted"), bool):
                    interrupted = res["interrupted"]
                elif isinstance(res, dict) and str(res.get("status") or "").strip().lower() in (
                    "idle",
                    "not_running",
                    "noop",
                ):
                    interrupted = False
                else:
                    interrupted = True
            except Exception as exc:
                if _is_not_running_interrupt_error(exc):
                    interrupted = False
                else:
                    if marked_stopped and active_job is not None:
                        with self._lock:
                            active_job["stopped"] = False
                    return 502, {
                        "ok": False,
                        "error": _clip(str(exc) or "Failed to interrupt active chat turn", 240),
                        "engine": engine,
                        "threadId": thread_id,
                    }

        cleared_updates: list[tuple[dict[str, Any], str | None]] = []
        jobs_to_clear: list[dict[str, Any]] = []
        with self._lock:
            if active_job is None or self._active_job is active_job:
                self._active_progress = None
                self._active_stream = None
            if active_job is not None:
                jobs_to_clear.append(active_job)
                if self._active_job is active_job:
                    self._active_job = None
            if self._queue:
                kept_q = type(self._queue)()
                for j in self._queue:
                    if id(j) in queued_at_stop:
                        jobs_to_clear.append(j)
                    else:
                        kept_q.append(j)
                self._queue = kept_q

            for j in jobs_to_clear:
                j["stopped"] = True
                j["t3_queued_run_id"] = None
                if not j.get("in_flight_released"):
                    j["in_flight_released"] = True
                    self._in_flight = max(0, self._in_flight - 1)

        for j in jobs_to_clear:
            uid = j.get("user_id")
            if isinstance(uid, str) and uid:
                removed_pending_id = self.store.remove_pending_assistant_for(uid)
                cur_u = self.store.get_by_id(uid)
                if cur_u is not None and cur_u.get("queued"):
                    updated_u = self.store.reposition_to_end(
                        uid,
                        created_at=float(self.clock()),
                        queued=False,
                    )
                    if updated_u is not None:
                        cleared_updates.append((updated_u, removed_pending_id))
                elif removed_pending_id and cur_u is not None:
                    cleared_updates.append((cur_u, removed_pending_id))

        snap = self.snapshot_state()
        now_ts = int(self.clock())
        for updated_u, removed_pending_id in cleared_updates:
            self._emit(
                "message",
                {
                    "message": _public_message(updated_u),
                    "running": snap["running"],
                    "engine": updated_u.get("engine") or engine,
                    **({"removed_message_id": removed_pending_id} if removed_pending_id else {}),
                    "ts": now_ts,
                },
            )
        self._emit("snapshot", snap)

        return 200, {
            "ok": True,
            "interrupted": interrupted,
            "engine": engine,
            "threadId": thread_id,
            "running": snap["running"],
        }
