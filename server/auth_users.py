"""Multi-user Authentication, Sessions, 1-Tap Invites, and Strict Allowlist RBAC for pc-api.

Storage (atomic writes, mode 0600, overrideable via env vars for tests):
- Users + invites: PCAPI_USERS_FILE or ~/.config/pc-control/users.json
- Sessions:        PCAPI_AUTH_SESSIONS_FILE or ~/.local/share/pc-control/auth-sessions.json

Security invariants:
- Passwords hashed with hashlib.scrypt(n=16384, r=8, p=1, dklen=32) + 16-byte random salt,
  verified in constant time via hmac.compare_digest. Minimum 8 characters.
- Opaque session tokens prefixed `pcc_u_` — only SHA-256 hashes are persisted on disk.
- Single-use invite codes — only SHA-256 hashes are persisted on disk.
- Sliding-window rate limiter on login and invite lookup/redemption (default: 10 failures / 15 min -> 429).
- Strict default-deny allowlist RBAC for non-admin (`member`) principals.
- Request-scoped `CURRENT_PRINCIPAL` ContextVar so downstream services (`watch.py`, `jobs.py`, `places.py`)
  automatically scope Jellyfin users and job profiles per request without changing every call site.
"""

from __future__ import annotations

import base64
import contextvars
import hashlib
import hmac
import http.cookies
import json
import os
import re
import secrets
import tempfile
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable


SESSION_TOKEN_PREFIX = "pcc_u_"
SESSION_COOKIE_NAME = "pcc_session"
DEFAULT_SESSION_TTL_SEC = 90 * 86400  # 90 days rolling
SESSION_TOUCH_INTERVAL_SEC = 300      # throttle last_seen/rolling-expiry disk writes
DEFAULT_INVITE_TTL_HOURS = 48
MIN_PASSWORD_LEN = 8
MAX_PASSWORD_LEN = 256
RATE_LIMIT_MAX_FAILURES = 10
RATE_LIMIT_WINDOW_SEC = 15 * 60.0

SCRYPT_N = 16384
SCRYPT_R = 8
SCRYPT_P = 1
SCRYPT_DKLEN = 32

_USERNAME_RE = re.compile(r"^[a-z][a-z0-9_-]{0,31}$")
_SAFE_INVITE_ID_RE = re.compile(r"^inv_[0-9a-f]{8,32}$")


@dataclass(frozen=True)
class Principal:
    user_id: str
    username: str
    display_name: str
    role: str              # "admin" | "member"
    job_profile: str       # "ayush" | "amrita"
    jellyfin_user: str     # "ayush" | "amrita"
    auth_mode: str         # "tailscale" | "local" | "api_token" | "chat_token" | "user_session" | "apex_token"
    session_id: str | None = None

    @property
    def is_admin(self) -> bool:
        return self.role == "admin"


CURRENT_PRINCIPAL: contextvars.ContextVar[Principal | None] = contextvars.ContextVar(
    "pcc_current_principal",
    default=None,
)


def get_current_principal() -> Principal | None:
    return CURRENT_PRINCIPAL.get()


def set_current_principal(principal: Principal | None) -> contextvars.Token[Principal | None]:
    return CURRENT_PRINCIPAL.set(principal)


def reset_current_principal(token: contextvars.Token[Principal | None]) -> None:
    CURRENT_PRINCIPAL.reset(token)


def get_active_jellyfin_user(default: str = "ayush") -> str:
    p = CURRENT_PRINCIPAL.get()
    if p is not None and p.jellyfin_user:
        return p.jellyfin_user
    return default


def get_active_job_profile(default: str = "ayush") -> str:
    p = CURRENT_PRINCIPAL.get()
    if p is not None and p.job_profile:
        return p.job_profile
    return default


def admin_principal(auth_mode: str, session_id: str | None = None) -> Principal:
    return Principal(
        user_id="ayush",
        username="ayush",
        display_name="Ayush",
        role="admin",
        job_profile="ayush",
        jellyfin_user="ayush",
        auth_mode=auth_mode,
        session_id=session_id,
    )


def capabilities_for_role(role: str) -> dict[str, bool]:
    is_admin = str(role).strip().lower() == "admin"
    return {
        "admin": is_admin,
        "jobs": True,
        "jobsAllProfiles": is_admin,
        "places": True,
        "watch": True,
        "seerr": True,
        "downloadsRead": True,
        "downloadsWrite": is_admin,
        "tvRemote": True,
        "chat": True,  # members get their own isolated thread (chat/member.py)
        "system": is_admin,
        "root": is_admin,
        "space": is_admin,
        "cams": is_admin,
        "agent": is_admin,
        "vpn": is_admin,
        "keyring": is_admin,
        "echo": is_admin,
        "scenes": is_admin,
        "notifications": is_admin,
        "usersManage": is_admin,
    }


def capabilities_for_principal(principal: Principal) -> dict[str, bool]:
    return capabilities_for_role(principal.role)


def principal_public_dict(principal: Principal) -> dict[str, Any]:
    return {
        "user_id": principal.user_id,
        "username": principal.username,
        "display_name": principal.display_name,
        "role": principal.role,
        "job_profile": principal.job_profile,
        "jellyfin_user": principal.jellyfin_user,
    }


# ---------------------------------------------------------------- Password hashing


def validate_password(password: Any) -> str | None:
    """Return an error string if password is invalid, else None."""
    if not isinstance(password, str):
        return "Password must be a string"
    if not password.strip():
        return "Password cannot be empty or whitespace"
    if len(password) < MIN_PASSWORD_LEN:
        return f"Password must be at least {MIN_PASSWORD_LEN} characters"
    if len(password) > MAX_PASSWORD_LEN:
        return f"Password must be at most {MAX_PASSWORD_LEN} characters"
    return None


def hash_password(password: str) -> str:
    err = validate_password(password)
    if err:
        raise ValueError(err)
    salt = os.urandom(16)
    dk = hashlib.scrypt(
        password.encode("utf-8"),
        salt=salt,
        n=SCRYPT_N,
        r=SCRYPT_R,
        p=SCRYPT_P,
        dklen=SCRYPT_DKLEN,
    )
    salt_b64 = base64.b64encode(salt).decode("ascii")
    dk_b64 = base64.b64encode(dk).decode("ascii")
    return f"scrypt${SCRYPT_N}${SCRYPT_R}${SCRYPT_P}${salt_b64}${dk_b64}"


def verify_password(password: str, stored_hash: str | None) -> bool:
    if not isinstance(password, str) or not password or not isinstance(stored_hash, str) or not stored_hash:
        return False
    parts = stored_hash.split("$")
    if len(parts) != 6 or parts[0] != "scrypt":
        return False
    try:
        n = int(parts[1])
        r = int(parts[2])
        p = int(parts[3])
        salt = base64.b64decode(parts[4].encode("ascii"), validate=True)
        expected = base64.b64decode(parts[5].encode("ascii"), validate=True)
        if n <= 0 or r <= 0 or p <= 0 or len(salt) < 8 or not expected:
            return False
        actual = hashlib.scrypt(
            password.encode("utf-8"),
            salt=salt,
            n=n,
            r=r,
            p=p,
            dklen=len(expected),
        )
    except Exception:
        return False
    return hmac.compare_digest(actual, expected)


def sha256_hex(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


# ---------------------------------------------------------------- Rate limiter


class SlidingWindowRateLimiter:
    """Thread-safe sliding window failure counter (max_failures within window_sec -> blocked)."""

    def __init__(
        self,
        max_failures: int = RATE_LIMIT_MAX_FAILURES,
        window_sec: float = RATE_LIMIT_WINDOW_SEC,
        clock: Callable[[], float] | None = None,
    ) -> None:
        self.max_failures = max(1, int(max_failures))
        self.window_sec = max(1.0, float(window_sec))
        self._clock = clock or time.monotonic
        self._lock = threading.Lock()
        self._events: dict[str, list[float]] = {}

    def _prune_locked(self, key: str, now: float) -> list[float]:
        cutoff = now - self.window_sec
        lst = [ts for ts in self._events.get(key, ()) if ts > cutoff]
        if lst:
            self._events[key] = lst
        else:
            self._events.pop(key, None)
        return lst

    def check(self, *keys: str) -> tuple[bool, int]:
        """Return (allowed, retry_after_seconds)."""
        now = self._clock()
        with self._lock:
            max_retry = 0
            for k in keys:
                if not k:
                    continue
                lst = self._prune_locked(k, now)
                if len(lst) >= self.max_failures:
                    retry = max(1, int(self.window_sec - (now - lst[0])) + 1)
                    if retry > max_retry:
                        max_retry = retry
            if max_retry > 0:
                return False, max_retry
            return True, 0

    def record_failure(self, *keys: str) -> None:
        now = self._clock()
        with self._lock:
            for k in keys:
                if not k:
                    continue
                lst = self._prune_locked(k, now)
                lst.append(now)
                self._events[k] = lst

    def clear(self, *keys: str) -> None:
        with self._lock:
            for k in keys:
                if k:
                    self._events.pop(k, None)


# ---------------------------------------------------------------- Atomic secure JSON I/O


def _atomic_write_json(path: str, data: dict[str, Any]) -> None:
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, mode=0o700, exist_ok=True)
    payload = json.dumps(data, ensure_ascii=False, indent=2).encode("utf-8")
    fd, tmp_path = tempfile.mkstemp(prefix=".pcc-auth-", suffix=".tmp", dir=parent or None)
    try:
        os.chmod(tmp_path, 0o600)
        with os.fdopen(fd, "wb") as f:
            f.write(payload)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp_path, path)
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass
    except Exception:
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        raise


def _read_json_dict(path: str) -> dict[str, Any] | None:
    try:
        with open(path, "r", encoding="utf-8") as f:
            obj = json.load(f)
        return obj if isinstance(obj, dict) else None
    except (FileNotFoundError, ValueError, OSError):
        return None


# ---------------------------------------------------------------- Auth Store


def _default_users_path() -> str:
    env = os.environ.get("PCAPI_USERS_FILE")
    if env and env.strip():
        return env.strip()
    return os.path.join(os.path.expanduser("~"), ".config", "pc-control", "users.json")


def _default_sessions_path() -> str:
    env = os.environ.get("PCAPI_AUTH_SESSIONS_FILE")
    if env and env.strip():
        return env.strip()
    return os.path.join(os.path.expanduser("~"), ".local", "share", "pc-control", "auth-sessions.json")


def _seeded_users(now: int) -> dict[str, dict[str, Any]]:
    return {
        "ayush": {
            "user_id": "ayush",
            "username": "ayush",
            "display_name": "Ayush",
            "role": "admin",
            "job_profile": "ayush",
            "jellyfin_user": "ayush",
            "enabled": True,
            "password_hash": None,
            "created_at": now,
            "updated_at": now,
        },
        "amrita": {
            "user_id": "amrita",
            "username": "amrita",
            "display_name": "Amrita",
            "role": "member",
            "job_profile": "amrita",
            "jellyfin_user": "amrita",
            "enabled": True,
            "password_hash": None,
            "created_at": now,
            "updated_at": now,
        },
    }


def _clip_label(raw: Any, default: str = "Unknown device", limit: int = 80) -> str:
    s = str(raw or "").strip()
    s = re.sub(r"[\r\n\t]+", " ", s)
    return (s[:limit] if s else default)


class AuthStore:
    """Thread-safe multi-user auth, session, and invite store with strict RBAC helpers."""

    def __init__(
        self,
        users_path: str | None = None,
        sessions_path: str | None = None,
        *,
        session_ttl_sec: int = DEFAULT_SESSION_TTL_SEC,
        rate_limit_max_failures: int = RATE_LIMIT_MAX_FAILURES,
        rate_limit_window_sec: float = RATE_LIMIT_WINDOW_SEC,
        wall_clock: Callable[[], float] | None = None,
        mono_clock: Callable[[], float] | None = None,
    ) -> None:
        self._explicit_users_path = users_path
        self._explicit_sessions_path = sessions_path
        self.session_ttl_sec = max(60, int(session_ttl_sec))
        self._wall = wall_clock or time.time
        self.rate_limiter = SlidingWindowRateLimiter(
            max_failures=rate_limit_max_failures,
            window_sec=rate_limit_window_sec,
            clock=mono_clock or time.monotonic,
        )
        self._lock = threading.RLock()
        self._users_cache: dict[str, Any] | None = None
        self._users_sig: tuple[str, int, int] | None = None
        self._sessions_cache: dict[str, Any] | None = None
        self._sessions_sig: tuple[str, int, int] | None = None

    @property
    def users_path(self) -> str:
        return self._explicit_users_path or _default_users_path()

    @property
    def sessions_path(self) -> str:
        return self._explicit_sessions_path or _default_sessions_path()

    def _file_sig(self, path: str) -> tuple[str, int, int] | None:
        try:
            st = os.stat(path)
            return (path, st.st_mtime_ns, st.st_size)
        except OSError:
            return None

    def _load_users_locked(self) -> dict[str, Any]:
        path = self.users_path
        sig = self._file_sig(path)
        if self._users_cache is not None and sig is not None and sig == self._users_sig:
            return self._users_cache

        now = int(self._wall())
        raw = _read_json_dict(path)
        dirty = False
        if raw is None:
            data: dict[str, Any] = {
                "version": 1,
                "users": _seeded_users(now),
                "invites": {},
            }
            dirty = True
        else:
            users = raw.get("users")
            if not isinstance(users, dict):
                users = {}
                dirty = True
            invites = raw.get("invites")
            if not isinstance(invites, dict):
                invites = {}
                dirty = True
            defaults = _seeded_users(now)
            for uname, spec in defaults.items():
                if uname not in users or not isinstance(users[uname], dict):
                    users[uname] = dict(spec)
                    dirty = True
                else:
                    # Ensure required fields exist without clobbering stored password/enabled
                    u = users[uname]
                    for k, v in spec.items():
                        if k not in u:
                            u[k] = v
                            dirty = True
            data = {"version": 1, "users": users, "invites": invites}

        if dirty:
            _atomic_write_json(path, data)
            sig = self._file_sig(path)
        self._users_cache = data
        self._users_sig = sig
        return data

    def _save_users_locked(self, data: dict[str, Any]) -> None:
        path = self.users_path
        _atomic_write_json(path, data)
        self._users_cache = data
        self._users_sig = self._file_sig(path)

    def _load_sessions_locked(self) -> dict[str, Any]:
        path = self.sessions_path
        sig = self._file_sig(path)
        if self._sessions_cache is not None and sig is not None and sig == self._sessions_sig:
            return self._sessions_cache

        raw = _read_json_dict(path)
        if raw is None or not isinstance(raw.get("sessions"), dict):
            data: dict[str, Any] = {"version": 1, "sessions": {}}
            if raw is None and os.path.exists(path):
                _atomic_write_json(path, data)
                sig = self._file_sig(path)
        else:
            data = {"version": 1, "sessions": raw["sessions"]}

        self._sessions_cache = data
        self._sessions_sig = sig
        return data

    def _save_sessions_locked(self, data: dict[str, Any]) -> None:
        path = self.sessions_path
        _atomic_write_json(path, data)
        self._sessions_cache = data
        self._sessions_sig = self._file_sig(path)

    def ensure_initialized(self) -> None:
        """Ensure users.json exists (seeded with ayush + amrita) and sessions.json is ready."""
        with self._lock:
            self._load_users_locked()
            path = self.sessions_path
            if not os.path.exists(path):
                self._save_sessions_locked({"version": 1, "sessions": {}})
            else:
                self._load_sessions_locked()

    def _user_to_principal(self, user: dict[str, Any], auth_mode: str, session_id: str | None = None) -> Principal:
        return Principal(
            user_id=str(user.get("user_id") or user.get("username") or "ayush"),
            username=str(user.get("username") or "ayush"),
            display_name=str(user.get("display_name") or user.get("username") or "User"),
            role=str(user.get("role") or "member"),
            job_profile=str(user.get("job_profile") or user.get("username") or "ayush"),
            jellyfin_user=str(user.get("jellyfin_user") or user.get("username") or "ayush"),
            auth_mode=auth_mode,
            session_id=session_id,
        )

    def _mint_session_locked(self, user: dict[str, Any], device_label: str) -> tuple[str, dict[str, Any]]:
        now = int(self._wall())
        raw_token = SESSION_TOKEN_PREFIX + secrets.token_urlsafe(32)
        tok_hash = sha256_hex(raw_token)
        sess_id = "sess_" + secrets.token_hex(8)
        record = {
            "session_id": sess_id,
            "token_hash": tok_hash,
            "user_id": str(user["user_id"]),
            "username": str(user["username"]),
            "device_label": _clip_label(device_label),
            "created_at": now,
            "last_seen_at": now,
            "expires_at": now + self.session_ttl_sec,
            "revoked": False,
        }
        sdata = self._load_sessions_locked()
        # Prune long-expired / revoked records opportunistically (keep recent revoked for audit if small)
        sessions = sdata["sessions"]
        if len(sessions) > 200:
            sessions = {
                k: v for k, v in sessions.items()
                if isinstance(v, dict) and not v.get("revoked") and int(v.get("expires_at") or 0) > now
            }
            sdata["sessions"] = sessions
        sessions[tok_hash] = record
        self._save_sessions_locked(sdata)
        return raw_token, record

    def authenticate_token(self, raw_token: str | None) -> Principal | None:
        """Validate a `pcc_u_...` session token. Returns Principal or None."""
        if not raw_token or not isinstance(raw_token, str):
            return None
        tok = raw_token.strip()
        if not tok.startswith(SESSION_TOKEN_PREFIX) or len(tok) <= len(SESSION_TOKEN_PREFIX) + 12:
            return None
        tok_hash = sha256_hex(tok)
        now = int(self._wall())
        with self._lock:
            sdata = self._load_sessions_locked()
            sess = sdata["sessions"].get(tok_hash)
            if not isinstance(sess, dict):
                return None
            if sess.get("revoked"):
                return None
            if int(sess.get("expires_at") or 0) <= now:
                return None
            udata = self._load_users_locked()
            uid = str(sess.get("user_id") or sess.get("username") or "").strip().lower()
            user = udata["users"].get(uid)
            if not isinstance(user, dict) or not user.get("enabled", False):
                return None
            # Rolling refresh (throttled to avoid fsync on every request)
            last_seen = int(sess.get("last_seen_at") or 0)
            if now - last_seen >= SESSION_TOUCH_INTERVAL_SEC:
                sess["last_seen_at"] = now
                sess["expires_at"] = now + self.session_ttl_sec
                try:
                    self._save_sessions_locked(sdata)
                except OSError:
                    pass
            return self._user_to_principal(user, auth_mode="user_session", session_id=str(sess.get("session_id") or ""))

    def login(
        self,
        username: Any,
        password: Any,
        *,
        device_label: Any = "",
        client_ip: str = "",
    ) -> tuple[int, dict[str, Any], str | None]:
        """Authenticate username + password. Returns (http_status, json_body, raw_session_token_or_None)."""
        uname = str(username or "").strip().lower()
        ip_key = f"login:ip:{client_ip}" if client_ip else ""
        user_key = f"login:user:{uname}" if uname else ""

        allowed, retry_after = self.rate_limiter.check(ip_key, user_key)
        if not allowed:
            return 429, {"error": "Too many failed login attempts. Try again later.", "retry_after": retry_after}, None

        if not uname or not isinstance(password, str) or not password:
            self.rate_limiter.record_failure(ip_key, user_key)
            return 401, {"error": "Invalid username or password"}, None

        with self._lock:
            udata = self._load_users_locked()
            user = udata["users"].get(uname)
            if not isinstance(user, dict) or not verify_password(password, user.get("password_hash")):
                self.rate_limiter.record_failure(ip_key, user_key)
                return 401, {"error": "Invalid username or password"}, None
            if not user.get("enabled", False):
                self.rate_limiter.record_failure(ip_key, user_key)
                return 403, {"error": "Account is disabled"}, None

            raw_token, sess = self._mint_session_locked(user, _clip_label(device_label, default="PC Control"))
            principal = self._user_to_principal(user, auth_mode="user_session", session_id=sess["session_id"])

        self.rate_limiter.clear(user_key)
        return 200, {
            "ok": True,
            "token": raw_token,
            "session_id": sess["session_id"],
            "expires_at": sess["expires_at"],
            "user": principal_public_dict(principal),
            "capabilities": capabilities_for_principal(principal),
        }, raw_token

    def logout(self, raw_token: str | None = None, session_id: str | None = None) -> tuple[int, dict[str, Any]]:
        """Revoke the current session token (if any)."""
        revoked = False
        with self._lock:
            sdata = self._load_sessions_locked()
            sessions = sdata["sessions"]
            if raw_token and isinstance(raw_token, str) and raw_token.strip().startswith(SESSION_TOKEN_PREFIX):
                h = sha256_hex(raw_token.strip())
                rec = sessions.get(h)
                if isinstance(rec, dict) and not rec.get("revoked"):
                    rec["revoked"] = True
                    rec["revoked_at"] = int(self._wall())
                    revoked = True
            elif session_id:
                for rec in sessions.values():
                    if isinstance(rec, dict) and rec.get("session_id") == session_id and not rec.get("revoked"):
                        rec["revoked"] = True
                        rec["revoked_at"] = int(self._wall())
                        revoked = True
                        break
            if revoked:
                self._save_sessions_locked(sdata)
        return 200, {"ok": True, "revoked": revoked}

    def change_password(
        self,
        principal: Principal,
        *,
        current_password: Any = None,
        new_password: Any = None,
        revoke_other_sessions: bool = False,
    ) -> tuple[int, dict[str, Any]]:
        err = validate_password(new_password)
        if err:
            return 400, {"error": err}
        new_pw_str = str(new_password)

        with self._lock:
            udata = self._load_users_locked()
            user = udata["users"].get(principal.username.lower())
            if not isinstance(user, dict):
                return 404, {"error": "User not found"}
            existing_hash = user.get("password_hash")
            if existing_hash:
                if not isinstance(current_password, str) or not verify_password(current_password, existing_hash):
                    return 401, {"error": "Current password is incorrect"}
            user["password_hash"] = hash_password(new_pw_str)
            user["updated_at"] = int(self._wall())
            self._save_users_locked(udata)

            if revoke_other_sessions:
                sdata = self._load_sessions_locked()
                changed = False
                now = int(self._wall())
                for rec in sdata["sessions"].values():
                    if not isinstance(rec, dict):
                        continue
                    if str(rec.get("user_id") or "").lower() != principal.user_id.lower():
                        continue
                    if principal.session_id and rec.get("session_id") == principal.session_id:
                        continue
                    if not rec.get("revoked"):
                        rec["revoked"] = True
                        rec["revoked_at"] = now
                        changed = True
                if changed:
                    self._save_sessions_locked(sdata)

        return 200, {"ok": True}

    def create_invite(
        self,
        username: Any,
        *,
        ttl_hours: Any = DEFAULT_INVITE_TTL_HOURS,
        public_api_url: str = "",
        cf_access_client_id: str = "",
        cf_access_client_secret: str = "",
    ) -> tuple[int, dict[str, Any]]:
        uname = str(username or "").strip().lower()
        if not uname or not _USERNAME_RE.fullmatch(uname):
            return 400, {"error": "Invalid username"}
        try:
            hours = float(ttl_hours if ttl_hours is not None else DEFAULT_INVITE_TTL_HOURS)
        except (TypeError, ValueError):
            return 400, {"error": "ttl_hours must be a number"}
        if hours <= 0 or hours > 720:
            return 400, {"error": "ttl_hours must be between 1 and 720"}

        now = int(self._wall())
        expires_at = now + int(hours * 3600)
        invite_id = "inv_" + secrets.token_hex(8)
        code = secrets.token_urlsafe(24)
        code_hash = sha256_hex(code)

        with self._lock:
            udata = self._load_users_locked()
            user = udata["users"].get(uname)
            if not isinstance(user, dict):
                return 404, {"error": f"Unknown user: {uname}"}
            udata["invites"][invite_id] = {
                "invite_id": invite_id,
                "code_hash": code_hash,
                "user_id": str(user["user_id"]),
                "username": str(user["username"]),
                "created_at": now,
                "expires_at": expires_at,
                "used_at": None,
                "revoked": False,
            }
            self._save_users_locked(udata)
            display_name = str(user.get("display_name") or uname)

        api_url = (public_api_url or "https://api.neekhar.dev").strip().rstrip("/")
        bundle_obj = {
            "v": 1,
            "api_url": api_url,
            "cf_access_client_id": str(cf_access_client_id or "").strip(),
            "cf_access_client_secret": str(cf_access_client_secret or "").strip(),
            "code": code,
            "username": uname,
        }
        bundle_raw = json.dumps(bundle_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        android_bundle = base64.urlsafe_b64encode(bundle_raw).decode("ascii").rstrip("=")
        web_url = f"{api_url}/invite/{code}"
        tailnet_path = f"/pc/invite/{code}"
        android_deep_link = f"pccontrol://invite?bundle={android_bundle}"

        return 200, {
            "ok": True,
            "invite_id": invite_id,
            "username": uname,
            "display_name": display_name,
            "code": code,
            "created_at": now,
            "expires_at": expires_at,
            "web_url": web_url,
            "tailnet_path": tailnet_path,
            "android_invite_bundle": android_bundle,
            "android_deep_link": android_deep_link,
        }

    def _find_invite_by_code_locked(self, udata: dict[str, Any], code: str) -> dict[str, Any] | None:
        if not code:
            return None
        target_hash = sha256_hex(code)
        for inv in udata.get("invites", {}).values():
            if not isinstance(inv, dict):
                continue
            stored = str(inv.get("code_hash") or "")
            if stored and hmac.compare_digest(stored, target_hash):
                return inv
        return None

    def invite_info(self, code: Any, *, client_ip: str = "") -> tuple[int, dict[str, Any]]:
        ip_key = f"invite:ip:{client_ip}" if client_ip else ""
        allowed, retry_after = self.rate_limiter.check(ip_key)
        if not allowed:
            return 429, {"valid": False, "error": "Too many attempts. Try again later.", "retry_after": retry_after}

        raw_code = str(code or "").strip()
        if not raw_code:
            return 200, {"valid": False, "reason": "missing"}

        now = int(self._wall())
        with self._lock:
            udata = self._load_users_locked()
            inv = self._find_invite_by_code_locked(udata, raw_code)
            if inv is None:
                self.rate_limiter.record_failure(ip_key)
                return 200, {"valid": False, "reason": "invalid"}
            if inv.get("revoked"):
                return 200, {"valid": False, "reason": "revoked"}
            if inv.get("used_at"):
                return 200, {"valid": False, "reason": "used"}
            if int(inv.get("expires_at") or 0) <= now:
                return 200, {"valid": False, "reason": "expired"}
            uname = str(inv.get("username") or "").lower()
            user = udata["users"].get(uname)
            if not isinstance(user, dict) or not user.get("enabled", False):
                return 200, {"valid": False, "reason": "disabled"}
            return 200, {
                "valid": True,
                "username": str(user["username"]),
                "display_name": str(user.get("display_name") or user["username"]),
                "expires_at": int(inv["expires_at"]),
            }

    def redeem_invite(
        self,
        code: Any,
        password: Any,
        *,
        device_label: Any = "",
        client_ip: str = "",
    ) -> tuple[int, dict[str, Any], str | None]:
        ip_key = f"invite:ip:{client_ip}" if client_ip else ""
        allowed, retry_after = self.rate_limiter.check(ip_key)
        if not allowed:
            return 429, {"error": "Too many attempts. Try again later.", "retry_after": retry_after}, None

        raw_code = str(code or "").strip()
        if not raw_code:
            self.rate_limiter.record_failure(ip_key)
            return 400, {"error": "Invite code is required"}, None

        pw_err = validate_password(password)
        if pw_err:
            return 400, {"error": pw_err}, None

        now = int(self._wall())
        with self._lock:
            udata = self._load_users_locked()
            inv = self._find_invite_by_code_locked(udata, raw_code)
            if inv is None:
                self.rate_limiter.record_failure(ip_key)
                return 404, {"error": "Invalid invite code"}, None
            if inv.get("revoked"):
                return 410, {"error": "This invite link has been revoked"}, None
            if inv.get("used_at"):
                return 410, {"error": "This invite link has already been used"}, None
            if int(inv.get("expires_at") or 0) <= now:
                return 410, {"error": "This invite link has expired"}, None

            uname = str(inv.get("username") or "").lower()
            user = udata["users"].get(uname)
            if not isinstance(user, dict) or not user.get("enabled", False):
                return 403, {"error": "Account is disabled"}, None

            user["password_hash"] = hash_password(str(password))
            user["updated_at"] = now
            inv["used_at"] = now
            self._save_users_locked(udata)

            raw_token, sess = self._mint_session_locked(user, _clip_label(device_label, default="PC Control"))
            principal = self._user_to_principal(user, auth_mode="user_session", session_id=sess["session_id"])

        return 200, {
            "ok": True,
            "token": raw_token,
            "session_id": sess["session_id"],
            "expires_at": sess["expires_at"],
            "user": principal_public_dict(principal),
            "capabilities": capabilities_for_principal(principal),
        }, raw_token

    def member_principal(self, user_id: str, auth_mode: str) -> Principal | None:
        """Principal for an enabled member, so a trusted local caller can act with that member's rights."""
        uid = str(user_id or "").strip().lower()
        with self._lock:
            for user in self._load_users_locked()["users"].values():
                if (
                    isinstance(user, dict)
                    and str(user.get("user_id") or user.get("username") or "").lower() == uid
                    and user.get("role") == "member"
                    and user.get("enabled", False)
                ):
                    return self._user_to_principal(user, auth_mode)
        return None

    def list_users(self) -> dict[str, Any]:
        now = int(self._wall())
        with self._lock:
            udata = self._load_users_locked()
            sdata = self._load_sessions_locked()
            users_out: list[dict[str, Any]] = []
            for uname, user in sorted(udata["users"].items()):
                if not isinstance(user, dict):
                    continue
                uid = str(user.get("user_id") or uname).lower()
                active_sessions = []
                last_seen = None
                for sess in sdata["sessions"].values():
                    if not isinstance(sess, dict):
                        continue
                    if str(sess.get("user_id") or "").lower() != uid:
                        continue
                    if sess.get("revoked") or int(sess.get("expires_at") or 0) <= now:
                        continue
                    active_sessions.append({
                        "session_id": sess.get("session_id"),
                        "device_label": sess.get("device_label") or "Unknown device",
                        "created_at": sess.get("created_at"),
                        "last_seen_at": sess.get("last_seen_at"),
                        "expires_at": sess.get("expires_at"),
                    })
                    ls = int(sess.get("last_seen_at") or 0)
                    if ls and (last_seen is None or ls > last_seen):
                        last_seen = ls

                pending_invites = []
                for inv in udata.get("invites", {}).values():
                    if not isinstance(inv, dict):
                        continue
                    if str(inv.get("user_id") or inv.get("username") or "").lower() != uid:
                        continue
                    if inv.get("revoked") or inv.get("used_at") or int(inv.get("expires_at") or 0) <= now:
                        continue
                    pending_invites.append({
                        "invite_id": inv.get("invite_id"),
                        "created_at": inv.get("created_at"),
                        "expires_at": inv.get("expires_at"),
                    })
                pending_invites.sort(key=lambda x: int(x.get("created_at") or 0), reverse=True)
                active_sessions.sort(key=lambda x: int(x.get("last_seen_at") or 0), reverse=True)

                users_out.append({
                    "user_id": str(user.get("user_id") or uname),
                    "username": str(user.get("username") or uname),
                    "display_name": str(user.get("display_name") or uname),
                    "role": str(user.get("role") or "member"),
                    "job_profile": str(user.get("job_profile") or uname),
                    "jellyfin_user": str(user.get("jellyfin_user") or uname),
                    "enabled": bool(user.get("enabled", False)),
                    "has_password": bool(user.get("password_hash")),
                    "active_sessions": len(active_sessions),
                    "sessions": active_sessions,
                    "active_invites": len(pending_invites),
                    "pending_invites": pending_invites,
                    "last_seen_at": last_seen,
                })
        return {"users": users_out}

    def list_invites(self) -> dict[str, Any]:
        now = int(self._wall())
        with self._lock:
            udata = self._load_users_locked()
            out = []
            for inv in udata.get("invites", {}).values():
                if not isinstance(inv, dict):
                    continue
                status = (
                    "revoked" if inv.get("revoked")
                    else "used" if inv.get("used_at")
                    else "expired" if int(inv.get("expires_at") or 0) <= now
                    else "active"
                )
                out.append({
                    "invite_id": inv.get("invite_id"),
                    "username": inv.get("username"),
                    "created_at": inv.get("created_at"),
                    "expires_at": inv.get("expires_at"),
                    "used_at": inv.get("used_at"),
                    "revoked": bool(inv.get("revoked")),
                    "status": status,
                })
            out.sort(key=lambda x: int(x.get("created_at") or 0), reverse=True)
        return {"invites": out}

    def revoke_invite(self, invite_id: str) -> tuple[int, dict[str, Any]]:
        iid = str(invite_id or "").strip()
        if not iid or not _SAFE_INVITE_ID_RE.fullmatch(iid):
            return 404, {"error": "Invite not found"}
        with self._lock:
            udata = self._load_users_locked()
            inv = udata.get("invites", {}).get(iid)
            if not isinstance(inv, dict):
                return 404, {"error": "Invite not found"}
            inv["revoked"] = True
            inv["revoked_at"] = int(self._wall())
            self._save_users_locked(udata)
        return 200, {"ok": True, "invite_id": iid}

    def revoke_user_sessions(self, username: str) -> tuple[int, dict[str, Any]]:
        uname = str(username or "").strip().lower()
        with self._lock:
            udata = self._load_users_locked()
            user = udata["users"].get(uname)
            if not isinstance(user, dict):
                return 404, {"error": f"Unknown user: {uname}"}
            uid = str(user.get("user_id") or uname).lower()
            sdata = self._load_sessions_locked()
            now = int(self._wall())
            count = 0
            for rec in sdata["sessions"].values():
                if not isinstance(rec, dict):
                    continue
                if str(rec.get("user_id") or "").lower() != uid:
                    continue
                if not rec.get("revoked"):
                    rec["revoked"] = True
                    rec["revoked_at"] = now
                    count += 1
            if count > 0:
                self._save_sessions_locked(sdata)
        return 200, {"ok": True, "username": uname, "revoked_count": count}

    def set_user_enabled(self, username: str, enabled: Any) -> tuple[int, dict[str, Any]]:
        if not isinstance(enabled, bool):
            return 400, {"error": "enabled must be a boolean"}
        uname = str(username or "").strip().lower()
        with self._lock:
            udata = self._load_users_locked()
            user = udata["users"].get(uname)
            if not isinstance(user, dict):
                return 404, {"error": f"Unknown user: {uname}"}
            if str(user.get("role") or "") == "admin" and not enabled:
                return 400, {"error": "Cannot disable the admin account"}
            user["enabled"] = enabled
            user["updated_at"] = int(self._wall())
            self._save_users_locked(udata)
        return 200, {
            "ok": True,
            "username": uname,
            "enabled": enabled,
        }


# ---------------------------------------------------------------- Cookie & Token Extraction


def extract_session_cookie(headers: Any) -> str | None:
    if headers is None:
        return None
    raw_cookie = headers.get("Cookie")
    if not raw_cookie:
        return None
    try:
        jar = http.cookies.SimpleCookie()
        jar.load(str(raw_cookie))
        morsel = jar.get(SESSION_COOKIE_NAME)
        if morsel is not None and morsel.value:
            return morsel.value.strip()
    except Exception:
        # Fallback simple parser
        for part in str(raw_cookie).split(";"):
            k, _, v = part.strip().partition("=")
            if k.strip() == SESSION_COOKIE_NAME and v.strip():
                return v.strip()
    return None


def extract_bearer_token(headers: Any) -> str | None:
    if headers is None:
        return None
    auth = str(headers.get("Authorization") or "").strip()
    if auth.lower().startswith("bearer "):
        tok = auth[7:].strip()
        return tok or None
    return None


def build_session_cookie_header(
    token: str | None,
    *,
    max_age: int = DEFAULT_SESSION_TTL_SEC,
    secure: bool = False,
) -> str:
    val = token or ""
    age = max(0, int(max_age)) if token else 0
    parts = [
        f"{SESSION_COOKIE_NAME}={val}",
        "Path=/",
        "HttpOnly",
        "SameSite=Lax",
        f"Max-Age={age}",
    ]
    if secure:
        parts.append("Secure")
    return "; ".join(parts)


def is_https_request(headers: Any) -> bool:
    if headers is None:
        return False
    xfp = str(headers.get("X-Forwarded-Proto") or "").strip().lower()
    if xfp == "https":
        return True
    cf_vis = str(headers.get("CF-Visitor") or "").lower()
    if '"https"' in cf_vis:
        return True
    if headers.get("Tailscale-User-Login") or headers.get("CF-Ray") or headers.get("CF-Access-Client-Id"):
        return True
    return False


# ---------------------------------------------------------------- Strict Allowlist RBAC


MEMBER_ALLOWED_SSE_TOPICS: frozenset[str] = frozenset({
    "downloads",
    "projector",
    "tv_session",
    "syncplay",
    "jobs",
})

# Allowed route filtering for GET /pc/api/routes when principal is `member`
_MEMBER_ALLOWED_ROUTE_IDS = frozenset({"jellyfin", "seerr"})
_MEMBER_ALLOWED_ROUTE_PORTS = frozenset({8096, 8920, 5055})


def filter_routes_for_principal(principal: Principal, routes: list[dict[str, Any]]) -> list[dict[str, Any]]:
    if principal.is_admin:
        return routes
    out: list[dict[str, Any]] = []
    for r in routes:
        if not isinstance(r, dict):
            continue
        if r.get("hidden"):
            continue
        rid = str(r.get("id") or "").strip().lower()
        port = r.get("port")
        if rid in _MEMBER_ALLOWED_ROUTE_IDS or port in _MEMBER_ALLOWED_ROUTE_PORTS:
            # Omit raw upstream target proxy details for members
            clean = {k: v for k, v in r.items() if k != "target"}
            out.append(clean)
    return out


def sanitize_info_for_principal(principal: Principal, info: dict[str, Any]) -> dict[str, Any]:
    if principal.is_admin:
        return info
    return {
        "host": info.get("host"),
        "version": info.get("version"),
        "apk": info.get("apk"),
        "latest_release": info.get("latest_release"),
        "latest_watch_release": info.get("latest_watch_release"),
    }


MEMBER_CHAT_GET_PATHS = frozenset({
    "/api/chat/messages",
    "/api/chat/search",
    "/api/chat/events",
    "/api/chat/link-preview",
    "/api/chat/pending-requests",
    "/api/chat/pending-input",
    "/api/chat/queue",
})
MEMBER_CHAT_POST_PATHS = frozenset({
    "/api/chat/upload",
    "/api/chat/send",
    "/api/chat/steer",
    "/api/chat/queued/delete",
    "/api/chat/new",
    "/api/chat/stop",
    "/api/chat/prewarm",
    "/api/chat/pending-requests/respond",
    "/api/chat/pending-input/answer",
    "/api/chat/queue/action",
})


def is_member_allowed_request(method: str, stripped_path: str) -> bool:
    """Strict default-deny allowlist for `member` role on stripped `/api/...` paths.

    Note: Jobs profile confinement (member may only access own `job_profile`) and SSE topic
    filtering are enforced additionally by `check_jobs_profile_access` and `filter_sse_topics`.
    """
    m = method.upper()
    p = stripped_path

    # 1. Auth & Identity
    if m == "GET" and p in ("/api/whoami", "/api/auth/me", "/api/info", "/api/routes"):
        return True
    if m == "POST" and p in ("/api/auth/logout", "/api/auth/change-password"):
        return True

    # 2. Jobs (profile-scoped separately)
    if (p == "/api/jobs" or p.startswith("/api/jobs/")) and m in ("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE"):
        return True

    # 2b. Shared Places, Movies, Activities and Trips logbooks (both people read and write; per-person rating / attribution
    #     rules are enforced in places.py)
    if (p == "/api/places" or p.startswith("/api/places/")) and m in ("GET", "HEAD", "POST", "PATCH", "DELETE"):
        return True
    if (p == "/api/movies" or p.startswith("/api/movies/")) and m in ("GET", "HEAD", "POST", "PATCH", "DELETE"):
        return True
    if (p == "/api/activities" or p.startswith("/api/activities/")) and m in ("GET", "HEAD", "POST", "PATCH", "DELETE"):
        return True
    # Trips: hidden (surprise) trips are filtered per request in trips.py.
    if (p == "/api/trips" or p.startswith("/api/trips/")) and m in ("GET", "HEAD", "POST", "PATCH", "DELETE"):
        return True
    if p == "/api/scrapbook/summary" and m in ("GET", "HEAD"):
        return True
    # App updates: the public GitHub release, mirrored for when GitHub itself is unreachable.
    if p in ("/api/ota/apk/version.json", "/api/ota/apk/pc-control.apk") and m in ("GET", "HEAD"):
        return True

    # 3. Watch, Seerr, Jellyfin
    if (p == "/api/watch" or p.startswith("/api/watch/")) and m in ("GET", "HEAD", "POST", "DELETE"):
        return True
    if (p == "/api/seerr" or p.startswith("/api/seerr/")) and m in ("GET", "HEAD", "POST"):
        return True
    if (p == "/api/jellyfin" or p.startswith("/api/jellyfin/")) and m in ("GET", "HEAD", "POST"):
        return True

    # 4. Downloads (READ-ONLY) + unified SSE stream (topic-filtered separately)
    if m in ("GET", "HEAD") and p in ("/api/downloads", "/api/downloads/all"):
        return True
    if m == "GET" and p == "/api/stream":
        return True

    # 5. Projector TV Remote
    if (p == "/api/tv/projector" or p.startswith("/api/tv/projector/")) and m in ("GET", "POST"):
        return True
    if (p == "/api/projector" or p.startswith("/api/projector/")) and m in ("GET", "POST"):
        return True

    # 6. Chat: served only from the member's own isolated ChatManager. Model/harness controls, thread peek and the
    #    local-only push/wake/watch routes stay admin-only.
    if m == "DELETE" and re.fullmatch(r"/api/chat/messages/[A-Za-z0-9_-]+", p):
        return True
    if m == "POST" and re.fullmatch(r"/api/chat/messages/[A-Za-z0-9_-]+/reaction", p):
        return True
    if m == "GET" and p in MEMBER_CHAT_GET_PATHS:
        return True
    if m == "POST" and p in MEMBER_CHAT_POST_PATHS:
        return True
    if m in ("GET", "HEAD") and re.fullmatch(r"/api/chat/file/[0-9a-f]{16}(?:/poster)?", p):
        return True

    # Everything else: STRICT DEFAULT-DENY
    return False


def check_rbac(principal: Principal, method: str, stripped_path: str) -> tuple[bool, str | None]:
    """Return (allowed, error_message)."""
    if principal.is_admin:
        return True, None
    if is_member_allowed_request(method, stripped_path):
        return True, None
    return False, "Forbidden: insufficient permissions for this endpoint"


def check_jobs_profile_access(
    principal: Principal,
    qs: dict[str, list[str]] | None = None,
    body: dict[str, Any] | None = None,
    path: str | None = None,
    known_profiles: frozenset[str] = frozenset({"ayush", "amrita"}),
) -> tuple[bool, str | None]:
    """Ensure non-admin principals can ONLY access their assigned `job_profile`."""
    if principal.is_admin:
        return True, None
    allowed_profile = principal.job_profile.strip().lower()
    if path:
        for seg in path.strip("/").split("/"):
            s = seg.strip().lower()
            if s in known_profiles and s != allowed_profile:
                return False, f"Forbidden: profile '{s}' is not permitted"
    if qs:
        for raw in qs.get("profile") or []:
            val = str(raw or "").strip().lower()
            if val and val != allowed_profile:
                return False, f"Forbidden: profile '{val}' is not permitted"
    if isinstance(body, dict) and body.get("profile") is not None:
        val = str(body.get("profile") or "").strip().lower()
        if val and val != allowed_profile:
            return False, f"Forbidden: profile '{val}' is not permitted"
    return True, None


def filter_sse_topics_for_principal(principal: Principal, canonical_topics: list[str]) -> list[str]:
    if principal.is_admin:
        return list(canonical_topics)
    return [t for t in canonical_topics if t in MEMBER_ALLOWED_SSE_TOPICS]
