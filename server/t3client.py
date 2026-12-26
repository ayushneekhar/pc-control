"""Shared stateless MCP 2026-07-28 client and T3 Code helpers.

Provides:
- `T3Client`: keep-alive HTTP pooled MCP client using stateless `2026-07-28` `_meta`
  calls (zero `initialize` / `mcp-session-id` handshakes), plus SEP-3415 `events/stream`
  SSE subscription and binary attachment upload.
- `get_shared_client()`: process-wide singleton `T3Client` shared by `chat.py` and `pcapi.py`.
- `load_t3_token()` & `read_t3_oauth_expiry_ms()`: credentials helpers for `~/.claude/.credentials.json`.
- `list_t3_antigravity_instances()`, `list_t3_kiro_instances()`, & `list_t3_codex_instances()`:
  shared discovery of enabled T3 Antigravity, Kiro, and Codex provider instances.
"""

from __future__ import annotations

import base64
import datetime
import hashlib
import http.client
import io
import json
import mimetypes
import os
import queue
import re
import socket
import sqlite3
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable, Iterator

try:
    import http_pool as _http_pool_mod
except Exception:  # pragma: no cover
    _http_pool_mod = None

HOME = os.path.expanduser("~")


T3_RUNTIME_FILE = os.path.join(HOME, ".t3", "userdata", "server-runtime.json")


def _discover_t3_origin(
    default: str = "http://127.0.0.1:3773",
    runtime_file: str | Path | None = None,
) -> str:
    runtime_path = os.path.expanduser(str(runtime_file)) if runtime_file is not None else T3_RUNTIME_FILE
    try:
        with open(runtime_path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        origin = data.get("origin") if isinstance(data, dict) else None
        if isinstance(origin, str) and origin.strip().startswith(("http://", "https://")):
            return origin.strip().rstrip("/")
    except Exception:
        pass
    return default


_INITIAL_AUTO_MCP_URL = f"{_discover_t3_origin()}/mcp"
T3_MCP_URL = (
    os.environ.get("T3_MCP_URL")
    or os.environ.get("GEMINI_AGENT_T3_URL")
    or _INITIAL_AUTO_MCP_URL
)
T3_CREDENTIALS_FILE = os.environ.get(
    "GEMINI_AGENT_T3_CREDENTIALS_FILE",
    os.path.join(HOME, ".claude", ".credentials.json"),
)
T3_SETTINGS_FILE = os.environ.get(
    "PCAPI_T3_SETTINGS", os.path.join(HOME, ".t3", "userdata", "settings.json")
)
T3_PROVIDERS_DIR = os.environ.get(
    "PCAPI_T3_PROVIDERS_DIR", os.path.join(HOME, ".t3", "userdata", "providers", "antigravity")
)
T3_KIRO_PROVIDERS_DIR = os.environ.get(
    "PCAPI_T3_KIRO_PROVIDERS_DIR", os.path.join(HOME, ".t3", "userdata", "providers", "kiro")
)
T3_CODEX_PROVIDERS_DIR = os.environ.get(
    "PCAPI_T3_CODEX_PROVIDERS_DIR", os.path.join(HOME, ".t3", "userdata", "providers", "codex")
)
T3_CACHES_DIR = os.environ.get(
    "PCAPI_T3_CACHES_DIR", os.path.join(HOME, ".t3", "caches")
)
DEFAULT_CODEX_HOME = os.environ.get(
    "PCAPI_CODEX_HOME", os.environ.get("CODEX_HOME", os.path.join(HOME, ".codex"))
)
T3_PROTOCOL_VERSION = "2026-07-28"

_MIME_RE = re.compile(r"^[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+_-]*$", re.IGNORECASE)
_IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".webp", ".gif"}


def _read_t3_oauth_entry(credentials_file: str | Path = T3_CREDENTIALS_FILE) -> dict[str, Any] | None:
    try:
        data = json.loads(Path(credentials_file).expanduser().read_text(encoding="utf-8"))
    except Exception:
        return None
    mcp_oauth = data.get("mcpOAuth") if isinstance(data, dict) else None
    if not isinstance(mcp_oauth, dict):
        return None
    for key, val in mcp_oauth.items():
        if isinstance(key, str) and key.startswith("t3|") and isinstance(val, dict):
            return val
    return None


def load_t3_token(credentials_file: str | Path = T3_CREDENTIALS_FILE) -> str:
    """Read the T3 Code OAuth accessToken from `~/.claude/.credentials.json`."""
    try:
        data = json.loads(Path(credentials_file).expanduser().read_text(encoding="utf-8"))
    except Exception as exc:
        raise RuntimeError(f"Failed reading T3 credentials: {exc}") from None
    mcp_oauth = data.get("mcpOAuth") if isinstance(data, dict) else None
    if isinstance(mcp_oauth, dict):
        for key, val in mcp_oauth.items():
            if isinstance(key, str) and key.startswith("t3|") and isinstance(val, dict):
                tok = val.get("accessToken")
                if isinstance(tok, str) and tok.strip():
                    return tok.strip()
    raise RuntimeError("T3 OAuth accessToken not found in ~/.claude/.credentials.json")


def read_t3_oauth_expiry_ms(credentials_file: str | Path = T3_CREDENTIALS_FILE) -> int | None:
    """Return `mcpOAuth['t3|*'].expiresAt` in epoch milliseconds, or None if missing."""
    entry = _read_t3_oauth_entry(credentials_file)
    if not isinstance(entry, dict):
        return None
    val = entry.get("expiresAt")
    if isinstance(val, (int, float)) and not isinstance(val, bool) and val > 0:
        return int(val)
    return None


def t3_oauth_status(
    credentials_file: str | Path = T3_CREDENTIALS_FILE,
    *,
    warn_hours: float = 72.0,
    now_s: float | None = None,
) -> dict[str, Any]:
    """Return structured T3 MCP OAuth expiry diagnostics (safe, never includes token value)."""
    exp_ms = read_t3_oauth_expiry_ms(credentials_file)
    if exp_ms is None:
        return {
            "present": False,
            "expires_at_ms": None,
            "expires_at_iso": None,
            "remaining_s": None,
            "remaining_hours": None,
            "expired": False,
            "expiring_soon": False,
        }
    cur_s = float(time.time() if now_s is None else now_s)
    rem_s = (exp_ms / 1000.0) - cur_s
    rem_h = rem_s / 3600.0
    exp_dt = datetime.datetime.fromtimestamp(exp_ms / 1000.0, tz=datetime.timezone.utc)
    return {
        "present": True,
        "expires_at_ms": exp_ms,
        "expires_at_iso": exp_dt.strftime("%Y-%m-%d %H:%M UTC"),
        "remaining_s": round(rem_s, 1),
        "remaining_hours": round(rem_h, 2),
        "expired": rem_s <= 0.0,
        "expiring_soon": 0.0 < rem_h <= float(warn_hours),
    }


_INSTANCES_CACHE_LOCK = threading.Lock()
_INSTANCES_CACHE: dict[
    tuple[str, str],
    tuple[tuple[int, int, int], list[tuple[str, str, Path, Path]]],
] = {}


def list_t3_antigravity_instances(
    t3_settings_path: str | Path | None = None,
    t3_providers_dir: str | Path | None = None,
    email_map: dict[str, str] | None = None,
    *,
    include_paths: bool = False,
) -> list[dict[str, Any]]:
    """List enabled T3 Code Antigravity provider instances and whether each is signed in."""
    settings_p = Path(
        os.path.expanduser(str(t3_settings_path if t3_settings_path is not None else T3_SETTINGS_FILE))
    )
    providers_p = Path(
        os.path.expanduser(str(t3_providers_dir if t3_providers_dir is not None else T3_PROVIDERS_DIR))
    )
    cache_key = (str(settings_p), str(providers_p))
    try:
        st = os.stat(settings_p)
    except OSError:
        with _INSTANCES_CACHE_LOCK:
            _INSTANCES_CACHE.pop(cache_key, None)
        return []
    sig = (st.st_ino, st.st_mtime_ns, st.st_size)

    entries: list[tuple[str, str, Path, Path]] | None = None
    with _INSTANCES_CACHE_LOCK:
        cached = _INSTANCES_CACHE.get(cache_key)
        if cached is not None and cached[0] == sig:
            entries = cached[1]

    if entries is None:
        try:
            raw = json.loads(settings_p.read_text(encoding="utf-8"))
        except Exception:
            return []
        providers = raw.get("providerInstances") if isinstance(raw, dict) else None
        if not isinstance(providers, dict):
            return []
        parsed_entries: list[tuple[str, str, Path, Path]] = []
        for iid, entry in providers.items():
            if not isinstance(entry, dict):
                continue
            if entry.get("driver") != "antigravity" or entry.get("enabled") is False:
                continue
            inst_id = str(iid)
            label = str(entry.get("displayName") or inst_id)
            digest = hashlib.sha256(inst_id.encode("utf-8")).hexdigest()
            gemini_home = providers_p / digest
            token_path = gemini_home / "antigravity-acp" / "antigravity-oauth-token"
            parsed_entries.append((inst_id, label, gemini_home, token_path))
        entries = parsed_entries
        with _INSTANCES_CACHE_LOCK:
            if len(_INSTANCES_CACHE) > 32:
                _INSTANCES_CACHE.clear()
            _INSTANCES_CACHE[cache_key] = (sig, entries)

    out: list[dict[str, Any]] = []
    emap = email_map or {}
    for inst_id, label, gemini_home, token_path in entries:
        try:
            tst = os.stat(token_path)
            signed_in = tst.st_size > 0
        except OSError:
            signed_in = False
        row: dict[str, Any] = {
            "id": inst_id,
            "label": label,
            "signed_in": signed_in,
            "email": emap.get(inst_id),
        }
        if include_paths:
            row["instance_id"] = inst_id
            row["display_name"] = label
            row["gemini_home"] = gemini_home
            row["token_path"] = token_path
        out.append(row)
    return out


_KIRO_INSTANCES_CACHE_LOCK = threading.Lock()
_KIRO_INSTANCES_CACHE: dict[
    tuple[str, str],
    tuple[tuple[int, int, int], list[tuple[str, str, Path, Path]]],
] = {}


def _extract_env_var(entry: dict[str, Any], name: str) -> str | None:
    env = entry.get("environment")
    if isinstance(env, list):
        for item in env:
            if isinstance(item, dict) and str(item.get("name") or "").strip() == name:
                val = item.get("value")
                if isinstance(val, str) and val.strip():
                    return os.path.expanduser(val.strip())
    elif isinstance(env, dict):
        val = env.get(name)
        if isinstance(val, str) and val.strip():
            return os.path.expanduser(val.strip())
    return None


def _kiro_db_has_token(db_path: Path) -> bool:
    """Return True if a Kiro CLI SQLite store has a non-empty auth token entry (read-only)."""
    if not db_path.is_file():
        return False
    conn: sqlite3.Connection | None = None
    try:
        real_path = os.path.realpath(str(db_path))
        uri = f"file:{urllib.parse.quote(real_path)}?mode=ro"
        conn = sqlite3.connect(uri, uri=True, timeout=1.5)
        conn.execute("PRAGMA query_only = ON")
        conn.execute("PRAGMA busy_timeout = 500")
        rows = conn.execute(
            "SELECT key, value FROM auth_kv WHERE key LIKE '%:token'"
        ).fetchall()
        for _, raw_val in rows:
            if not raw_val or not isinstance(raw_val, str):
                continue
            try:
                parsed = json.loads(raw_val)
            except ValueError:
                continue
            if isinstance(parsed, dict) and (
                str(parsed.get("access_token") or "").strip()
                or str(parsed.get("refresh_token") or "").strip()
            ):
                return True
        return False
    except sqlite3.Error:
        return False
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass


def list_t3_kiro_instances(
    t3_settings_path: str | Path | None = None,
    t3_kiro_providers_dir: str | Path | None = None,
    email_map: dict[str, str] | None = None,
    *,
    include_paths: bool = False,
) -> list[dict[str, Any]]:
    """List enabled T3 Code Kiro provider instances and whether each is signed in."""
    settings_p = Path(
        os.path.expanduser(str(t3_settings_path if t3_settings_path is not None else T3_SETTINGS_FILE))
    )
    providers_p = Path(
        os.path.expanduser(
            str(t3_kiro_providers_dir if t3_kiro_providers_dir is not None else T3_KIRO_PROVIDERS_DIR)
        )
    )
    cache_key = (str(settings_p), str(providers_p))
    try:
        st = os.stat(settings_p)
    except OSError:
        with _KIRO_INSTANCES_CACHE_LOCK:
            _KIRO_INSTANCES_CACHE.pop(cache_key, None)
        return []
    sig = (st.st_ino, st.st_mtime_ns, st.st_size)

    entries: list[tuple[str, str, Path, Path]] | None = None
    with _KIRO_INSTANCES_CACHE_LOCK:
        cached = _KIRO_INSTANCES_CACHE.get(cache_key)
        if cached is not None and cached[0] == sig:
            entries = cached[1]

    if entries is None:
        try:
            raw = json.loads(settings_p.read_text(encoding="utf-8"))
        except Exception:
            return []
        providers = raw.get("providerInstances") if isinstance(raw, dict) else None
        if not isinstance(providers, dict):
            return []
        parsed_entries: list[tuple[str, str, Path, Path]] = []
        for iid, entry in providers.items():
            if not isinstance(entry, dict):
                continue
            if entry.get("driver") != "kiro" or entry.get("enabled") is False:
                continue
            inst_id = str(iid)
            label = str(entry.get("displayName") or inst_id)
            env_xdg = _extract_env_var(entry, "XDG_DATA_HOME")
            if env_xdg:
                xdg_home = Path(env_xdg)
            elif inst_id == "kiro" and (providers_p / "kiro-1").is_dir():
                xdg_home = providers_p / "kiro-1"
            else:
                xdg_home = providers_p / inst_id
            db_path = xdg_home / "kiro-cli" / "data.sqlite3"
            parsed_entries.append((inst_id, label, xdg_home, db_path))
        entries = parsed_entries
        with _KIRO_INSTANCES_CACHE_LOCK:
            if len(_KIRO_INSTANCES_CACHE) > 32:
                _KIRO_INSTANCES_CACHE.clear()
            _KIRO_INSTANCES_CACHE[cache_key] = (sig, entries)

    out: list[dict[str, Any]] = []
    emap = email_map or {}
    for inst_id, label, xdg_home, db_path in entries:
        signed_in = _kiro_db_has_token(db_path)
        row: dict[str, Any] = {
            "id": inst_id,
            "label": label,
            "signed_in": signed_in,
            "email": emap.get(inst_id),
        }
        if include_paths:
            row["instance_id"] = inst_id
            row["display_name"] = label
            row["xdg_data_home"] = xdg_home
            row["db_path"] = db_path
        out.append(row)
    return out


_CODEX_INSTANCES_CACHE_LOCK = threading.Lock()
_CODEX_INSTANCES_CACHE: dict[
    tuple[str, str, str, str],
    tuple[tuple[int, int, int], list[tuple[str, str | None, Path, Path, Path]]],
] = {}


def _decode_jwt_payload(token: str | None) -> dict[str, Any]:
    """Decode a JWT payload segment read-only without verification (returns {} on failure)."""
    if not token or not isinstance(token, str):
        return {}
    parts = token.strip().split(".")
    if len(parts) < 2 or not parts[1]:
        return {}
    seg = parts[1]
    pad = "=" * ((4 - len(seg) % 4) % 4)
    try:
        raw = base64.urlsafe_b64decode(seg + pad)
        parsed = json.loads(raw.decode("utf-8", errors="replace"))
        return parsed if isinstance(parsed, dict) else {}
    except Exception:
        return {}


def _format_codex_plan(raw_plan: str | None) -> str | None:
    if not raw_plan or not isinstance(raw_plan, str):
        return None
    val = raw_plan.strip()
    if not val:
        return None
    low = val.lower()
    if low.startswith("chatgpt "):
        val = val[8:].strip()
        low = val.lower()
    if low.endswith(" subscription"):
        val = val[:-13].strip()
        low = val.lower()
    mapping = {
        "plus": "Plus",
        "pro": "Pro",
        "team": "Team",
        "enterprise": "Enterprise",
        "edu": "Edu",
        "free": "Free",
        "go": "Go",
        "business": "Business",
    }
    return mapping.get(low, val.replace("_", " ").replace("-", " ").title())


def read_codex_auth_info(auth_path: str | Path) -> dict[str, Any]:
    """Read `<CODEX_HOME>/auth.json` strictly read-only and extract auth state & metadata."""
    empty: dict[str, Any] = {
        "signed_in": False,
        "auth_mode": None,
        "access_token": None,
        "refresh_token": None,
        "id_token": None,
        "api_key": None,
        "account_id": None,
        "email": None,
        "plan": None,
    }
    p = Path(os.path.expanduser(str(auth_path)))
    if not p.is_file():
        return empty
    try:
        raw = json.loads(p.read_text(encoding="utf-8"))
    except Exception:
        return empty
    if not isinstance(raw, dict):
        return empty

    tokens = raw.get("tokens") if isinstance(raw.get("tokens"), dict) else {}
    access_token = str(tokens.get("access_token") or raw.get("access_token") or "").strip() or None
    refresh_token = str(tokens.get("refresh_token") or raw.get("refresh_token") or "").strip() or None
    id_token = str(tokens.get("id_token") or raw.get("id_token") or "").strip() or None
    api_key = str(raw.get("OPENAI_API_KEY") or raw.get("api_key") or "").strip() or None
    account_id = str(tokens.get("account_id") or raw.get("account_id") or "").strip() or None

    raw_mode = str(raw.get("auth_mode") or "").strip().lower() or None
    if raw_mode is None:
        if access_token or refresh_token or id_token:
            raw_mode = "chatgpt"
        elif api_key:
            raw_mode = "api_key"

    email: str | None = None
    plan: str | None = None
    for tok in (id_token, access_token):
        claims = _decode_jwt_payload(tok)
        if not claims:
            continue
        if not email:
            prof = claims.get("https://api.openai.com/profile")
            cand_email = (
                claims.get("email")
                or (prof.get("email") if isinstance(prof, dict) else None)
            )
            if isinstance(cand_email, str) and cand_email.strip():
                email = cand_email.strip()
        auth_claims = claims.get("https://api.openai.com/auth")
        if isinstance(auth_claims, dict):
            if not account_id:
                cand_aid = auth_claims.get("chatgpt_account_id")
                if isinstance(cand_aid, str) and cand_aid.strip():
                    account_id = cand_aid.strip()
            if not plan:
                cand_plan = auth_claims.get("chatgpt_plan_type")
                if isinstance(cand_plan, str) and cand_plan.strip():
                    plan = _format_codex_plan(cand_plan)

    signed_in = bool(access_token or refresh_token or id_token or api_key)
    return {
        "signed_in": signed_in,
        "auth_mode": raw_mode,
        "access_token": access_token,
        "refresh_token": refresh_token,
        "id_token": id_token,
        "api_key": api_key,
        "account_id": account_id,
        "email": email,
        "plan": plan,
    }


def read_t3_codex_cache(
    instance_id: str = "codex",
    t3_caches_dir: str | Path | None = None,
) -> dict[str, Any] | None:
    """Read `~/.t3/caches/<instanceId>.json` safely (read-only), returning None if absent/invalid."""
    caches_p = Path(
        os.path.expanduser(str(t3_caches_dir if t3_caches_dir is not None else T3_CACHES_DIR))
    )
    inst = str(instance_id or "codex").strip() or "codex"
    cache_path = caches_p / f"{inst}.json"
    if not cache_path.is_file():
        return None
    try:
        data = json.loads(cache_path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def extract_codex_models_from_cache(cache_data: dict[str, Any] | None) -> list[dict[str, Any]]:
    """Extract normalized model descriptors (id, label, efforts, fast_mode/service_tiers) from T3 Codex cache."""
    if not isinstance(cache_data, dict):
        return []
    raw_models = cache_data.get("models")
    if not isinstance(raw_models, list) or not raw_models:
        return []
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    for m in raw_models:
        if not isinstance(m, dict):
            continue
        slug = str(m.get("slug") or m.get("id") or "").strip()
        if not slug or slug in seen:
            continue
        seen.add(slug)
        label = str(m.get("name") or m.get("label") or slug).strip() or slug
        efforts: list[str] = []
        supports_fast_mode = False
        service_tiers: list[str] = []
        caps = m.get("capabilities") if isinstance(m.get("capabilities"), dict) else {}
        descriptors = caps.get("optionDescriptors") if isinstance(caps.get("optionDescriptors"), list) else []
        for desc in descriptors:
            if not isinstance(desc, dict):
                continue
            did = str(desc.get("id") or "").strip()
            did_low = did.lower()
            role = str(desc.get("role") or "").strip().lower()
            opts = desc.get("options") if isinstance(desc.get("options"), list) else []
            opt_ids = [
                str(o.get("id")).strip()
                for o in opts
                if isinstance(o, dict) and str(o.get("id") or "").strip()
            ]
            if role == "reasoning" or did_low in ("reasoningeffort", "reasoning_effort", "effort"):
                efforts = opt_ids
            elif did_low in ("fastmode", "fast_mode"):
                supports_fast_mode = True
            elif did_low in ("servicetier", "service_tier"):
                service_tiers = opt_ids
                if any(t.lower() in ("fast", "priority") for t in opt_ids):
                    supports_fast_mode = True
        entry: dict[str, Any] = {
            "id": slug,
            "label": label,
            "efforts": efforts,
        }
        if m.get("isDefault"):
            entry["is_default"] = True
        if supports_fast_mode:
            entry["supports_fast_mode"] = True
        if service_tiers:
            entry["service_tiers"] = service_tiers
        out.append(entry)
    return out


def list_t3_codex_instances(
    t3_settings_path: str | Path | None = None,
    t3_codex_providers_dir: str | Path | None = None,
    t3_caches_dir: str | Path | None = None,
    default_codex_home: str | Path | None = None,
    email_map: dict[str, str] | None = None,
    *,
    include_paths: bool = False,
) -> list[dict[str, Any]]:
    """List enabled T3 Code Codex provider instances and whether each is signed in."""
    settings_p = Path(
        os.path.expanduser(str(t3_settings_path if t3_settings_path is not None else T3_SETTINGS_FILE))
    )
    providers_p = Path(
        os.path.expanduser(
            str(t3_codex_providers_dir if t3_codex_providers_dir is not None else T3_CODEX_PROVIDERS_DIR)
        )
    )
    caches_p = Path(
        os.path.expanduser(str(t3_caches_dir if t3_caches_dir is not None else T3_CACHES_DIR))
    )
    default_home_p = Path(
        os.path.expanduser(
            str(default_codex_home if default_codex_home is not None else DEFAULT_CODEX_HOME)
        )
    )
    cache_key = (str(settings_p), str(providers_p), str(caches_p), str(default_home_p))
    try:
        st = os.stat(settings_p)
    except OSError:
        with _CODEX_INSTANCES_CACHE_LOCK:
            _CODEX_INSTANCES_CACHE.pop(cache_key, None)
        return []
    sig = (st.st_ino, st.st_mtime_ns, st.st_size)

    entries: list[tuple[str, str | None, Path, Path, Path]] | None = None
    with _CODEX_INSTANCES_CACHE_LOCK:
        cached = _CODEX_INSTANCES_CACHE.get(cache_key)
        if cached is not None and cached[0] == sig:
            entries = cached[1]

    if entries is None:
        try:
            raw = json.loads(settings_p.read_text(encoding="utf-8"))
        except Exception:
            return []
        providers = raw.get("providerInstances") if isinstance(raw, dict) else None
        if not isinstance(providers, dict):
            return []
        parsed_entries: list[tuple[str, str | None, Path, Path, Path]] = []
        for iid, entry in providers.items():
            if not isinstance(entry, dict):
                continue
            if entry.get("driver") != "codex" or entry.get("enabled") is False:
                continue
            inst_id = str(iid)
            raw_label = entry.get("displayName")
            explicit_label = str(raw_label).strip() if isinstance(raw_label, str) and raw_label.strip() else None
            env_home = _extract_env_var(entry, "CODEX_HOME")
            if env_home:
                codex_home = Path(env_home)
            elif inst_id != "codex" and (providers_p / inst_id).is_dir():
                codex_home = providers_p / inst_id
            else:
                codex_home = default_home_p
            auth_path = codex_home / "auth.json"
            cache_path = caches_p / f"{inst_id}.json"
            parsed_entries.append((inst_id, explicit_label, codex_home, auth_path, cache_path))
        entries = parsed_entries
        with _CODEX_INSTANCES_CACHE_LOCK:
            if len(_CODEX_INSTANCES_CACHE) > 32:
                _CODEX_INSTANCES_CACHE.clear()
            _CODEX_INSTANCES_CACHE[cache_key] = (sig, entries)

    out: list[dict[str, Any]] = []
    emap = email_map or {}
    for inst_id, explicit_label, codex_home, auth_path, cache_path in entries:
        auth_info = read_codex_auth_info(auth_path)
        cache_data = read_t3_codex_cache(inst_id, t3_caches_dir=caches_p)
        cache_auth = cache_data.get("auth") if isinstance(cache_data, dict) and isinstance(cache_data.get("auth"), dict) else {}
        cache_auth_status = str(cache_auth.get("status") or "").strip().lower()
        signed_in = bool(auth_info["signed_in"] or cache_auth_status == "authenticated")
        cache_display = (
            str(cache_data.get("displayName")).strip()
            if isinstance(cache_data, dict) and isinstance(cache_data.get("displayName"), str) and cache_data.get("displayName").strip()
            else None
        )
        default_label = "Codex" if inst_id == "codex" else (
            f"Codex {inst_id.split('-', 1)[1]}" if inst_id.startswith("codex-") else inst_id
        )
        label = explicit_label or cache_display or default_label
        cache_email = (
            str(cache_auth.get("email")).strip()
            if isinstance(cache_auth.get("email"), str) and cache_auth.get("email").strip()
            else None
        )
        email = emap.get(inst_id) or auth_info["email"] or cache_email
        row: dict[str, Any] = {
            "id": inst_id,
            "label": label,
            "signed_in": signed_in,
            "email": email,
        }
        if include_paths:
            row["instance_id"] = inst_id
            row["display_name"] = label
            row["codex_home"] = codex_home
            row["auth_path"] = auth_path
            row["cache_path"] = cache_path
        out.append(row)
    return out


def _resolve_mime(raw: str | None, filename: str) -> str:
    cand = str(raw or "").split(";", 1)[0].strip().lower()
    if cand and _MIME_RE.match(cand):
        return cand
    guessed = mimetypes.guess_type(filename)[0]
    if guessed and _MIME_RE.match(guessed):
        return guessed.lower()
    return "application/octet-stream"


class T3Client:
    """Stateless stdlib MCP 2026-07-28 client with keep-alive HTTP pooling and SEP-3415 SSE."""

    supports_multi_event_streams = True

    def __init__(
        self,
        mcp_url: str | None = None,
        credentials_file: str = T3_CREDENTIALS_FILE,
        timeout: float = 60.0,
        pool_size: int = 8,
        client_name: str = "pc-api-chat",
        runtime_file: str | Path | None = None,
    ) -> None:
        self._runtime_file = (
            os.path.expanduser(str(runtime_file)) if runtime_file is not None else T3_RUNTIME_FILE
        )
        env_url = os.environ.get("T3_MCP_URL") or os.environ.get("GEMINI_AGENT_T3_URL")
        if mcp_url is not None:
            resolved_url = mcp_url
            self._auto_discover = False
        elif runtime_file is not None:
            resolved_url = f"{_discover_t3_origin(runtime_file=self._runtime_file)}/mcp"
            self._auto_discover = True
        elif env_url:
            resolved_url = env_url
            self._auto_discover = False
        elif T3_MCP_URL != _INITIAL_AUTO_MCP_URL:
            resolved_url = T3_MCP_URL
            self._auto_discover = False
        else:
            resolved_url = f"{_discover_t3_origin(runtime_file=self._runtime_file)}/mcp"
            self._auto_discover = True

        self.credentials_file = credentials_file
        self.timeout = float(timeout)
        self.client_name = client_name
        self._lock = threading.Lock()
        self._token: str = ""
        self._req_id = 1
        self._last_origin_check_mono = 0.0
        self._conn_pool: queue.LifoQueue[tuple[http.client.HTTPConnection, float]] = queue.LifoQueue(
            maxsize=max(2, int(pool_size))
        )
        self._conn_max_idle_s = 4.0
        self.mcp_url = ""
        self._scheme = "http"
        self._host = "127.0.0.1"
        self._port = 3773
        self._rpc_path = "/mcp"
        self._set_mcp_url_locked(resolved_url)
        self._meta_plain: dict[str, Any] = {
            "io.modelcontextprotocol/protocolVersion": T3_PROTOCOL_VERSION,
            "io.modelcontextprotocol/clientCapabilities": {},
            "io.modelcontextprotocol/clientInfo": {"name": self.client_name, "version": "1"},
        }
        self._meta_events: dict[str, Any] = {
            "io.modelcontextprotocol/protocolVersion": T3_PROTOCOL_VERSION,
            "io.modelcontextprotocol/clientCapabilities": {
                "extensions": {"io.modelcontextprotocol/events": {}}
            },
            "io.modelcontextprotocol/clientInfo": {"name": self.client_name, "version": "1"},
        }

    def _set_mcp_url_locked(self, url: str) -> None:
        clean = url.rstrip("/")
        parsed = urllib.parse.urlsplit(clean)
        self.mcp_url = clean
        self._scheme = (parsed.scheme or "http").lower()
        self._host = parsed.hostname or "127.0.0.1"
        self._port = parsed.port or (443 if self._scheme == "https" else 80)
        path = parsed.path or "/"
        self._rpc_path = f"{path}?{parsed.query}" if parsed.query else path
        self._drain_pool()

    def _drain_pool(self) -> None:
        while True:
            try:
                conn, _ = self._conn_pool.get_nowait()
            except queue.Empty:
                break
            self._close_conn(conn)

    def close(self) -> None:
        """Close all idle pooled HTTP connections cleanly."""
        self._drain_pool()

    def __enter__(self) -> "T3Client":
        return self

    def __exit__(self, *_exc: Any) -> None:
        self.close()

    def _maybe_refresh_origin(self, *, force: bool = False) -> bool:
        """Re-read `~/.t3/userdata/server-runtime.json` if T3 Code restarted on a new port."""
        if not self._auto_discover:
            return False
        now = time.monotonic()
        with self._lock:
            if not force and (now - self._last_origin_check_mono) < 0.5:
                return False
            self._last_origin_check_mono = now
            cur_url = self.mcp_url
        origin = _discover_t3_origin(default="", runtime_file=self._runtime_file)
        if not origin:
            return False
        new_url = f"{origin}/mcp"
        if new_url == cur_url:
            return False
        with self._lock:
            if new_url == self.mcp_url:
                return False
            self._set_mcp_url_locked(new_url)
            return True

    def _meta(self, *, events: bool = False) -> dict[str, Any]:
        return self._meta_events if events else self._meta_plain

    def _new_conn(self) -> http.client.HTTPConnection:
        with self._lock:
            scheme, host, port = self._scheme, self._host, self._port
        if scheme == "https":
            return http.client.HTTPSConnection(host, port, timeout=self.timeout)
        return http.client.HTTPConnection(host, port, timeout=self.timeout)

    def _acquire_conn(self, *, force_fresh: bool = False) -> tuple[http.client.HTTPConnection, bool]:
        if not force_fresh:
            now = time.monotonic()
            while True:
                try:
                    conn, released_at = self._conn_pool.get_nowait()
                except queue.Empty:
                    break
                if (now - released_at) <= self._conn_max_idle_s:
                    return conn, True
                self._close_conn(conn)
        return self._new_conn(), False

    def _release_conn(self, conn: http.client.HTTPConnection) -> None:
        try:
            self._conn_pool.put_nowait((conn, time.monotonic()))
        except queue.Full:
            self._close_conn(conn)

    @staticmethod
    def _close_conn(conn: http.client.HTTPConnection | None) -> None:
        if conn is None:
            return
        try:
            conn.close()
        except Exception:
            pass

    @staticmethod
    def _configure_nodelay(conn: http.client.HTTPConnection) -> None:
        sock = getattr(conn, "sock", None)
        if sock is not None:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass

    def _load_token(self) -> str:
        return load_t3_token(self.credentials_file)

    def _get_token_locked(self, force_reload: bool = False) -> str:
        if force_reload or not self._token:
            self._token = self._load_token()
        return self._token

    def _next_id_locked(self) -> int:
        self._req_id += 1
        return self._req_id

    def _post_rpc(
        self,
        body: dict[str, Any],
        *,
        token: str,
        method_name: str,
        mcp_name: str | None = None,
    ) -> dict[str, Any] | None:
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "Authorization": f"Bearer {token}",
            "Connection": "keep-alive",
            "mcp-method": method_name,
            "mcp-protocol-version": T3_PROTOCOL_VERSION,
        }
        if mcp_name:
            headers["mcp-name"] = mcp_name
        encoded_body = json.dumps(body, separators=(",", ":")).encode("utf-8")

        raw_bytes = b""
        retried_reused = False
        origin_refreshed = False
        for attempt in range(3):
            conn, reused = self._acquire_conn(force_fresh=(attempt > 0))
            with self._lock:
                rpc_path = self._rpc_path
                cur_url = self.mcp_url
            try:
                if conn.sock is None:
                    conn.connect()
                    self._configure_nodelay(conn)
                conn.request("POST", rpc_path, body=encoded_body, headers=headers)
                resp = conn.getresponse()
                raw_bytes = resp.read()
                status = resp.status
                reason = resp.reason
                conn_hdr = (resp.getheader("Connection") or "").lower()
                keep_alive = (not resp.will_close) and ("close" not in conn_hdr)
                if status >= 400:
                    fp = io.BytesIO(raw_bytes)
                    if keep_alive:
                        self._release_conn(conn)
                    else:
                        self._close_conn(conn)
                    raise urllib.error.HTTPError(cur_url, status, reason, resp.headers, fp)
                if keep_alive:
                    self._release_conn(conn)
                else:
                    self._close_conn(conn)
                break
            except urllib.error.HTTPError:
                raise
            except TimeoutError as exc:
                # Must precede OSError (TimeoutError subclasses OSError in Python 3.10+):
                # never silently retry a timed-out RPC that may have already executed server-side.
                self._close_conn(conn)
                raise RuntimeError(f"T3 Code timed out: {exc}") from None
            except (
                http.client.RemoteDisconnected,
                http.client.BadStatusLine,
                http.client.CannotSendRequest,
                http.client.ResponseNotReady,
                ConnectionError,
                BrokenPipeError,
                OSError,
            ) as exc:
                self._close_conn(conn)
                if reused and not retried_reused:
                    retried_reused = True
                    continue
                if not origin_refreshed and self._maybe_refresh_origin(force=True):
                    origin_refreshed = True
                    continue
                raise RuntimeError(f"T3 Code unreachable: {exc}") from None

        stripped = raw_bytes.lstrip()
        if not stripped:
            return None
        # Fast path: direct JSON response (`{...}` or `[...]`) avoids UTF-8 decode + splitlines().
        if stripped[0] in (123, 91):
            parsed = json.loads(stripped)
            return parsed if isinstance(parsed, dict) else {"value": parsed}

        raw = raw_bytes.decode("utf-8", errors="replace")
        payload_txt = raw
        for line in raw.splitlines():
            if line.startswith("data: "):
                payload_txt = line[6:]
        if not payload_txt.strip():
            return None
        parsed = json.loads(payload_txt)
        return parsed if isinstance(parsed, dict) else {"value": parsed}

    def prewarm(self) -> bool:
        """Warm the T3 OAuth token cache and keep-alive TCP socket without any handshake."""
        try:
            with self._lock:
                self._get_token_locked()
            conn, reused = self._acquire_conn()
            if not reused:
                conn.connect()
                self._configure_nodelay(conn)
            self._release_conn(conn)
            return True
        except Exception:
            return False

    def _rpc_with_retry(
        self,
        method: str,
        params: dict[str, Any],
        *,
        mcp_name: str | None = None,
    ) -> dict[str, Any]:
        res: dict[str, Any] | None = None
        for attempt in range(2):
            with self._lock:
                token = self._get_token_locked(force_reload=(attempt > 0))
                req_id = self._next_id_locked()
            try:
                res = self._post_rpc(
                    {"jsonrpc": "2.0", "id": req_id, "method": method, "params": params},
                    token=token,
                    method_name=method,
                    mcp_name=mcp_name,
                )
                break
            except urllib.error.HTTPError as exc:
                if exc.code in (401, 403) and attempt == 0:
                    try:
                        exc.close()
                    except Exception:
                        pass
                    continue
                try:
                    err_body = exc.read().decode("utf-8", errors="replace")[:200]
                finally:
                    exc.close()
                raise RuntimeError(f"T3 HTTP {exc.code} on {mcp_name or method}: {err_body}") from None

        if not isinstance(res, dict):
            return {}
        if res.get("error") is not None:
            err = res["error"]
            msg = err.get("message") if isinstance(err, dict) else str(err)
            raise RuntimeError(f"T3 RPC error on {mcp_name or method}: {msg}")
        result = res.get("result")
        return result if isinstance(result, dict) else {}

    def list_tools(self) -> list[dict[str, Any]]:
        """List all MCP tools exposed by T3 Code (stateless 2026-07-28)."""
        result = self._rpc_with_retry("tools/list", {"_meta": self._meta()})
        tools = result.get("tools")
        return [t for t in tools if isinstance(t, dict)] if isinstance(tools, list) else []

    def call_tool(self, name: str, arguments: dict[str, Any] | None = None) -> dict[str, Any]:
        """Invoke a T3 Code MCP tool via stateless 2026-07-28 `tools/call`."""
        result = self._rpc_with_retry(
            "tools/call",
            {"name": name, "arguments": arguments if arguments is not None else {}, "_meta": self._meta()},
            mcp_name=name,
        )
        if result.get("isError"):
            text_parts = [
                item["text"]
                for item in (result.get("content") or [])
                if isinstance(item, dict) and item.get("type") == "text" and isinstance(item.get("text"), str)
            ]
            combined = "\n".join(text_parts).strip()
            raise RuntimeError(f"T3 tool error on {name}: {combined or 'unknown error'}")
        # Fast path: T3 MCP returns pre-decoded structuredContent matching content[0].text;
        # returning it directly skips a redundant second json.loads() on large thread payloads.
        structured = result.get("structuredContent")
        if isinstance(structured, dict):
            return structured
        content = result.get("content")
        if content:
            text_parts = [
                item["text"]
                for item in content
                if isinstance(item, dict) and item.get("type") == "text" and isinstance(item.get("text"), str)
            ]
            combined = "\n".join(text_parts).strip()
            if combined:
                try:
                    parsed = json.loads(combined)
                    return parsed if isinstance(parsed, dict) else {"value": parsed}
                except ValueError:
                    return {"text": combined}
        return {}

    def _base_origin(self) -> str:
        u = urllib.parse.urlsplit(self.mcp_url)
        return f"{u.scheme}://{u.netloc}"

    def upload_attachment(
        self,
        file_path: str | Path,
        *,
        name: str | None = None,
        mime_type: str | None = None,
        kind: str | None = None,
    ) -> dict[str, Any]:
        p = Path(file_path)
        upload_name = name or p.name
        resolved_mime = _resolve_mime(mime_type, upload_name)
        is_image = kind == "image" or (
            (resolved_mime.startswith("image/") and resolved_mime != "image/svg+xml")
            or os.path.splitext(upload_name)[1].lower() in _IMAGE_EXTS
        )
        att_type = "image" if is_image else "file"
        data = p.read_bytes()
        size_bytes = len(data)

        prep = self.call_tool(
            "t3_attachment_prepare_upload",
            {
                "upload": {
                    "type": att_type,
                    "name": upload_name,
                    "mimeType": resolved_mime,
                    "sizeBytes": size_bytes,
                }
            },
        )
        att_id = prep.get("attachmentId") or prep.get("id")
        upload_url = prep.get("uploadUrl")
        if not upload_url and prep.get("relativeUrl"):
            rel = str(prep["relativeUrl"])
            upload_url = f"{self._base_origin()}{rel if rel.startswith('/') else '/' + rel}"
        if not att_id or not upload_url:
            raise RuntimeError(f"t3_attachment_prepare_upload returned incomplete response: {prep}")

        with self._lock:
            token = self._get_token_locked()
        upload_headers = {"Content-Type": resolved_mime, "Authorization": f"Bearer {token}"}
        try:
            if _http_pool_mod is not None:
                _http_pool_mod.request_bytes(
                    "POST",
                    str(upload_url),
                    headers=upload_headers,
                    body=data,
                    timeout=self.timeout,
                )
            else:
                req = urllib.request.Request(
                    str(upload_url),
                    data=data,
                    headers=upload_headers,
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                    resp.read()
        except urllib.error.HTTPError as exc:
            try:
                err_body = exc.read().decode("utf-8", errors="replace")[:200]
            finally:
                exc.close()
            raise RuntimeError(f"T3 attachment upload HTTP {exc.code}: {err_body}") from None
        except (urllib.error.URLError, ConnectionError, TimeoutError, OSError) as exc:
            raise RuntimeError(f"T3 attachment upload failed: {exc}") from None

        return {
            "type": att_type,
            "id": str(att_id),
            "name": upload_name,
            "mimeType": resolved_mime,
            "sizeBytes": size_bytes,
        }

    def stream_events(
        self,
        event_name: str,
        arguments: dict[str, Any],
        *,
        cursor: str | None = None,
        stop_event: threading.Event | None = None,
        timeout: float = 90.0,
        on_open: Callable[[Any], None] | None = None,
    ) -> Iterator[tuple[str, dict[str, Any]]]:
        """Subscribe to one MCP Events (SEP-3415) `events/stream` SSE stream."""
        params: dict[str, Any] = {
            "name": event_name,
            "arguments": dict(arguments),
            "_meta": self._meta(events=True),
        }
        if cursor:
            params["cursor"] = cursor

        resp: Any = None
        auth_retried = False
        origin_refreshed = False
        for _ in range(3):
            with self._lock:
                token = self._get_token_locked(force_reload=auth_retried)
                req_id = self._next_id_locked()
                cur_url = self.mcp_url
            body = {"jsonrpc": "2.0", "id": req_id, "method": "events/stream", "params": params}
            headers = {
                "Content-Type": "application/json",
                "Accept": "application/json, text/event-stream",
                "Authorization": f"Bearer {token}",
                "mcp-method": "events/stream",
                "mcp-protocol-version": T3_PROTOCOL_VERSION,
                "mcp-name": event_name,
            }
            req = urllib.request.Request(
                cur_url, data=json.dumps(body).encode("utf-8"), headers=headers, method="POST"
            )
            try:
                resp = urllib.request.urlopen(req, timeout=float(timeout))
                try:
                    fp = getattr(resp, "fp", None)
                    raw_io = getattr(fp, "raw", None) if fp is not None else None
                    sock = getattr(raw_io, "_sock", None) if raw_io is not None else None
                    if sock is not None:
                        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                except OSError:
                    pass
                break
            except urllib.error.HTTPError as exc:
                if exc.code in (401, 403) and not auth_retried:
                    auth_retried = True
                    try:
                        exc.close()
                    except Exception:
                        pass
                    continue
                try:
                    err_body = exc.read().decode("utf-8", errors="replace")[:200]
                finally:
                    exc.close()
                raise RuntimeError(f"T3 events HTTP {exc.code} on {event_name}: {err_body}") from None
            except (urllib.error.URLError, ConnectionError, TimeoutError, OSError) as exc:
                if not origin_refreshed and self._maybe_refresh_origin(force=True):
                    origin_refreshed = True
                    continue
                raise RuntimeError(f"T3 events stream unreachable: {exc}") from None

        if resp is None:
            return
        if on_open is not None:
            try:
                on_open(resp)
            except Exception:
                pass
        try:
            while stop_event is None or not stop_event.is_set():
                try:
                    raw_line = resp.readline()
                except (TimeoutError, socket.timeout):
                    # Normal idle read timeout on a quiet SSE stream: return cleanly so the
                    # watcher reconnects with its saved cursor without treating it as an error.
                    break
                if not raw_line:
                    break
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line.startswith("data:"):
                    continue
                payload_str = line[5:].strip()
                if not payload_str:
                    continue
                try:
                    msg = json.loads(payload_str)
                except ValueError:
                    continue
                if not isinstance(msg, dict):
                    continue
                if msg.get("error") is not None:
                    err = msg["error"]
                    err_msg = err.get("message") if isinstance(err, dict) else str(err)
                    raise RuntimeError(f"T3 events RPC error on {event_name}: {err_msg}")
                method = msg.get("method")
                mparams = msg.get("params")
                if not isinstance(method, str):
                    continue
                yield method, (mparams if isinstance(mparams, dict) else {})
                if method == "notifications/events/terminated":
                    break
        finally:
            try:
                resp.close()
            except Exception:
                pass


_SHARED_LOCK = threading.Lock()
_SHARED_CLIENT: T3Client | None = None


def get_shared_client() -> T3Client:
    """Return the process-wide shared stateless T3Client instance."""
    global _SHARED_CLIENT
    with _SHARED_LOCK:
        if _SHARED_CLIENT is None:
            _SHARED_CLIENT = T3Client()
        return _SHARED_CLIENT
