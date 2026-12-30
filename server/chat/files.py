"""Chat file uploads, local assistant media registration, and video metadata/poster handling."""

from __future__ import annotations

import base64
import json
import logging
import mimetypes
import os
import stat
import threading
import urllib.parse
from pathlib import Path
from typing import Any

import chat_video as _chat_video

from .constants import (
    _ATT_ID_RE,
    _SNIFFED_MIME_EXTS,
    MAX_ASSISTANT_ATTACHMENTS,
    MAX_ATTACHMENT_BYTES,
)
from .media import (
    _attachment_kind,
    _parse_local_file_path,
    _process_assistant_media_text,
    _safe_serve_mime,
    _sanitize_filename,
    _sanitize_mime,
    _sniff_image_mime,
)

class ChatFilesMixin:
    """Mixin for uploaded file storage, local file registration, and video metadata."""

    def _cache_upload_entry(self, att_id: str, entry: tuple[str, str]) -> None:
        with self._upload_index_lock:
            self._upload_index[att_id] = entry
            self._upload_index.move_to_end(att_id)
            while len(self._upload_index) > 2048:
                self._upload_index.popitem(last=False)

    def _resolve_uploaded_file(self, att_id: str) -> tuple[str, str] | None:
        if not isinstance(att_id, str) or not _ATT_ID_RE.match(att_id):
            return None
        with self._upload_index_lock:
            cached = self._upload_index.get(att_id)
            if cached is not None:
                self._upload_index.move_to_end(att_id)
        if cached is not None:
            cand, orig_name = cached
            if not os.path.islink(cand) and os.path.isfile(cand):
                return cand, orig_name
            with self._upload_index_lock:
                if self._upload_index.get(att_id) == cached:
                    self._upload_index.pop(att_id, None)
        if not os.path.isdir(self.uploads_dir):
            return None
        prefix = f"{att_id}_"
        root_real = os.path.realpath(self.uploads_dir)
        try:
            for entry in os.listdir(self.uploads_dir):
                if not entry.startswith(prefix):
                    continue
                cand = os.path.realpath(os.path.join(self.uploads_dir, entry))
                if not cand.startswith(root_real + os.sep):
                    continue
                if os.path.isfile(cand):
                    result = (cand, entry[len(prefix) :])
                    self._cache_upload_entry(att_id, result)
                    return result
        except OSError:
            return None
        return None

    def _remove_uploads(self, ids: set[str]) -> None:
        # Only unlink entries under our own upload root, never a path supplied by a message.
        with self._upload_index_lock:
            for aid in ids:
                self._upload_index.pop(aid, None)
        with self._video_meta_lock:
            for aid in ids:
                self._video_meta_cache.pop(aid, None)
        try:
            paths = [entry.path for entry in os.scandir(self.uploads_dir)
                     if entry.name.partition("_")[0] in ids and "_" in entry.name]
        except FileNotFoundError:
            return
        except OSError:
            logging.exception("Cannot enumerate chat uploads for deletion")
            return
        if not os.path.islink(self._video_meta_dir):
            paths.extend(path for aid in ids for path in self._video_meta_paths(aid))
        for path in paths:
            try:
                os.unlink(path)
            except FileNotFoundError:
                pass
            except OSError:
                logging.exception("Cannot remove chat upload %s", path)

    def _save_uploaded_bytes(
        self,
        data: bytes,
        *,
        raw_name: Any,
        raw_mime: Any,
    ) -> tuple[int, dict[str, Any]]:
        if not data:
            return 400, {"error": "attachment is empty"}
        if len(data) > MAX_ATTACHMENT_BYTES:
            return 413, {"error": "attachment exceeds 15 MB limit"}

        safe_name = _sanitize_filename(raw_name, str(raw_mime or ""))
        mime_type = _sanitize_mime(raw_mime, safe_name)
        kind = _attachment_kind(mime_type, safe_name)
        att_id = self._new_id()

        os.makedirs(self.uploads_dir, mode=0o700, exist_ok=True)
        dest = os.path.join(self.uploads_dir, f"{att_id}_{safe_name}")
        fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(data)
        except Exception:
            try:
                os.remove(dest)
            except OSError:
                pass
            raise
        try:
            real_dest = os.path.realpath(dest)
            self._cache_upload_entry(att_id, (real_dest, safe_name))
        except OSError:
            pass

        info: dict[str, Any] = {
            "id": att_id,
            "name": safe_name,
            "mime_type": mime_type,
            "size_bytes": len(data),
            "kind": kind,
            "url": f"/pc/api/chat/file/{att_id}",
        }
        if kind == "video":
            info.update(self._ensure_video_meta(att_id, dest))
        return 200, info

    @property
    def _video_meta_dir(self) -> str:
        return os.path.join(self.uploads_dir, ".video-meta")

    def _video_meta_paths(self, att_id: str) -> tuple[str, str]:
        base = os.path.join(self._video_meta_dir, att_id)
        return base + ".json", base + ".jpg"

    @staticmethod
    def _public_video_fields(att_id: str, meta: dict[str, Any]) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for key in ("duration_ms", "width", "height"):
            val = meta.get(key)
            if isinstance(val, int) and not isinstance(val, bool) and val > 0:
                out[key] = val
        if meta.get("poster"):
            out["poster_url"] = f"/pc/api/chat/file/{att_id}/poster"
        return out

    def _load_video_meta(self, att_id: str) -> dict[str, Any] | None:
        if not _ATT_ID_RE.match(att_id or ""):
            return None
        meta_path, poster_path = self._video_meta_paths(att_id)
        try:
            with open(meta_path, "r", encoding="utf-8") as f:
                meta = json.load(f)
        except (OSError, ValueError):
            return None
        if not isinstance(meta, dict):
            return None
        meta["poster"] = bool(meta.get("poster")) and os.path.isfile(poster_path)
        return self._public_video_fields(att_id, meta)

    def _ensure_video_meta(self, att_id: str, video_path: str) -> dict[str, Any]:
        """Probe duration/size and render a poster once per attachment; returns public fields."""
        with self._video_meta_lock:
            mem_cached = self._video_meta_cache.get(att_id)
            if mem_cached is not None:
                self._video_meta_cache.move_to_end(att_id)
                return dict(mem_cached)
            inflight = self._video_meta_inflight.get(att_id)
            if inflight is None:
                leader_ev = threading.Event()
                self._video_meta_inflight[att_id] = leader_ev
            else:
                leader_ev = None
        if inflight is not None:
            inflight.wait(timeout=15.0)
            with self._video_meta_lock:
                mem_cached = self._video_meta_cache.get(att_id)
                if mem_cached is not None:
                    return dict(mem_cached)
            disk_cached = self._load_video_meta(att_id)
            return disk_cached if disk_cached is not None else {}

        try:
            cached = self._load_video_meta(att_id)
            if cached is not None:
                out = cached
            else:
                meta_path, poster_path = self._video_meta_paths(att_id)
                try:
                    os.makedirs(self._video_meta_dir, mode=0o700, exist_ok=True)
                except OSError:
                    return {}
                meta: dict[str, Any] = dict(_chat_video.probe_video(video_path))
                try:
                    meta["poster"] = _chat_video.make_poster(
                        video_path, poster_path, duration_ms=meta.get("duration_ms")
                    )
                except OSError:
                    meta["poster"] = False
                tmp = f"{meta_path}.{os.getpid()}.{threading.get_ident()}.part"
                try:
                    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                    try:
                        with os.fdopen(fd, "w", encoding="utf-8") as f:
                            json.dump(meta, f)
                    except Exception:
                        try:
                            os.remove(tmp)
                        except OSError:
                            pass
                        raise
                    os.replace(tmp, meta_path)
                except OSError:
                    try:
                        os.remove(tmp)
                    except OSError:
                        pass
                out = self._public_video_fields(att_id, meta)
            with self._video_meta_lock:
                self._video_meta_cache[att_id] = dict(out)
                self._video_meta_cache.move_to_end(att_id)
                while len(self._video_meta_cache) > 256:
                    self._video_meta_cache.popitem(last=False)
            return out
        finally:
            if leader_ev is not None:
                with self._video_meta_lock:
                    if self._video_meta_inflight.get(att_id) is leader_ev:
                        self._video_meta_inflight.pop(att_id, None)
                leader_ev.set()

    def video_poster_path(self, att_id: str) -> str | None:
        if not isinstance(att_id, str) or not _ATT_ID_RE.match(att_id):
            return None
        _, poster_path = self._video_meta_paths(att_id)
        if os.path.islink(poster_path) or not os.path.isfile(poster_path):
            return None
        return poster_path

    def _save_local_video_copy(self, real_path: str, raw_name: str) -> dict[str, Any] | None:
        """Chunk-copy a local video (<= 150 MB) into uploads_dir and attach poster/metadata."""
        safe_name = _sanitize_filename(raw_name)
        mime_type = _sanitize_mime(None, safe_name)
        att_id = self._new_id()
        os.makedirs(self.uploads_dir, mode=0o700, exist_ok=True)
        dest = os.path.join(self.uploads_dir, f"{att_id}_{safe_name}")
        try:
            size = _chat_video.copy_file_capped(real_path, dest, _chat_video.MAX_VIDEO_ATTACHMENT_BYTES)
        except (OSError, ValueError):
            return None
        if size <= 0:
            try:
                os.remove(dest)
            except OSError:
                pass
            return None
        self._cache_upload_entry(att_id, (os.path.realpath(dest), safe_name))
        info: dict[str, Any] = {
            "id": att_id,
            "name": safe_name,
            "mime_type": mime_type,
            "size_bytes": size,
            "kind": "video",
            "url": f"/pc/api/chat/file/{att_id}",
        }
        info.update(self._ensure_video_meta(att_id, dest))
        info["path"] = dest
        return info

    def _register_local_file(
        self,
        raw_path: str,
        *,
        cache: dict[str, dict[str, Any]] | None = None,
        max_files: int = MAX_ASSISTANT_ATTACHMENTS,
    ) -> dict[str, Any] | None:
        """Safely copy an existing local regular file into `uploads_dir` as a chat attachment."""
        local_path = _parse_local_file_path(raw_path)
        if not local_path:
            return None
        if not os.path.exists(local_path) and "%" in local_path:
            unquoted = urllib.parse.unquote(local_path)
            if unquoted.startswith("/") and not unquoted.startswith("//") and "\x00" not in unquoted:
                if os.path.exists(unquoted):
                    local_path = unquoted
        try:
            real_path = os.path.realpath(local_path)
        except OSError:
            return None
        if cache is not None and real_path in cache:
            return dict(cache[real_path])
        if cache is not None and len(cache) >= max_files:
            return None
        try:
            st = os.stat(real_path)
        except OSError:
            return None
        if not stat.S_ISREG(st.st_mode):
            return None
        if _chat_video.is_video_name(real_path):
            if st.st_size <= 0 or st.st_size > _chat_video.MAX_VIDEO_ATTACHMENT_BYTES:
                return None
            stored = self._save_local_video_copy(real_path, os.path.basename(real_path))
            if stored is not None and cache is not None:
                cache[real_path] = dict(stored)
            return stored
        if st.st_size <= 0 or st.st_size > MAX_ATTACHMENT_BYTES:
            return None
        try:
            with open(real_path, "rb") as f:
                data = f.read(MAX_ATTACHMENT_BYTES + 1)
        except OSError:
            return None
        if not data or len(data) > MAX_ATTACHMENT_BYTES:
            return None

        raw_name = os.path.basename(real_path)
        guessed_mime = mimetypes.guess_type(raw_name)[0] or ""
        raw_mime = guessed_mime or _sniff_image_mime(data)
        if raw_mime in _SNIFFED_MIME_EXTS and not os.path.splitext(raw_name)[1]:
            raw_name = f"{raw_name}{_SNIFFED_MIME_EXTS[raw_mime]}"

        try:
            code, info = self._save_uploaded_bytes(data, raw_name=raw_name, raw_mime=raw_mime)
        except OSError:
            return None
        if code != 200:
            return None
        stored = dict(info)
        stored["path"] = os.path.join(self.uploads_dir, f"{info['id']}_{info['name']}")
        if cache is not None:
            cache[real_path] = dict(stored)
        return stored

    def _prepare_assistant_media(
        self,
        text: str,
        *,
        cache: dict[str, dict[str, Any]] | None = None,
        streaming: bool = False,
    ) -> tuple[str, list[dict[str, Any]]]:
        """Register local files from inline Markdown images and `SEND_FILE:` lines in assistant text."""
        if not text or ("![" not in text and "SEND_FILE:" not in text):
            return (text if streaming else text.strip()), []
        eff_cache = cache if cache is not None else {}
        return _process_assistant_media_text(
            text,
            lambda p: self._register_local_file(p, cache=eff_cache),
            streaming=streaming,
        )

    def handle_upload_binary(
        self,
        data: bytes,
        *,
        name: str = "attachment",
        mime_type: str = "",
    ) -> tuple[int, dict[str, Any]]:
        return self._save_uploaded_bytes(data, raw_name=name, raw_mime=mime_type)

    def handle_upload(self, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        raw_b64 = body.get("data_base64")
        if not isinstance(raw_b64, str) or not raw_b64.strip():
            return 400, {"error": "data_base64 is required"}
        cleaned_b64 = "".join(raw_b64.split())
        # Quick upper-bound check before allocating decoded bytes.
        if len(cleaned_b64) > ((MAX_ATTACHMENT_BYTES + 2) // 3) * 4 + 4:
            return 413, {"error": "attachment exceeds 15 MB limit"}
        try:
            data = base64.b64decode(cleaned_b64, validate=True)
        except ValueError:
            return 400, {"error": "data_base64 is not valid base64"}
        return self._save_uploaded_bytes(
            data,
            raw_name=body.get("name"),
            raw_mime=body.get("mime_type"),
        )

    def handle_get_file(self, att_id: str) -> tuple[bytes, str, str] | None:
        found = self._resolve_uploaded_file(att_id)
        if found is None:
            return None
        abs_path, safe_name = found
        try:
            data = Path(abs_path).read_bytes()
        except OSError:
            return None
        mime_type = _safe_serve_mime(_sanitize_mime(None, safe_name))
        return data, mime_type, safe_name

    def resolve_file_for_serving(self, att_id: str) -> tuple[str, str, str, int] | None:
        """Return `(abs_path, serve_mime, safe_name, size)` for streaming without buffering."""
        found = self._resolve_uploaded_file(att_id)
        if found is None:
            return None
        abs_path, safe_name = found
        try:
            size = os.path.getsize(abs_path)
        except OSError:
            return None
        return abs_path, _safe_serve_mime(_sanitize_mime(None, safe_name)), safe_name, size
