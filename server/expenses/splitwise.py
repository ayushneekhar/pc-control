"""Splitwise REST API v3.0 client (official endpoints, Bearer API key).

Config: ~/.config/pc-control/splitwise.json (0600): {"api_key": "...", "group_id": 98264033}
or env PCAPI_SPLITWISE_API_KEY. Without a key the client reports NEEDS_CONFIG.
"""
from __future__ import annotations

import datetime as dt
import json
import os
import threading
import time
import urllib.error
import urllib.request
from typing import Callable, Optional, Sequence

from .money import fmt_rupees
from .parsers import AuthExpired, CollectorError, NeedsConfig
from .split import MEMBERS

API_BASE = "https://secure.splitwise.com/api/v3.0"
DEFAULT_GROUP_ID = 98264033
DEFAULT_GROUP_NAME = "Luxtay New"
DEFAULT_CONFIG_PATH = os.path.join(os.path.expanduser("~"), ".config", "pc-control", "splitwise.json")
MAX_DETAILS = 2000
MEMBER_CACHE_TTL = 3600


def config_path() -> str:
    return (os.environ.get("PCAPI_SPLITWISE_CONFIG") or "").strip() or DEFAULT_CONFIG_PATH


def load_config(path: str | None = None) -> dict:
    p = path or config_path()
    cfg: dict = {}
    try:
        with open(p) as f:
            cfg = json.load(f) or {}
    except (OSError, ValueError):
        cfg = {}
    env_key = (os.environ.get("PCAPI_SPLITWISE_API_KEY") or "").strip()
    if env_key:
        cfg["api_key"] = env_key
    cfg.setdefault("group_id", DEFAULT_GROUP_ID)
    return cfg


def ensure_config_slot(path: str | None = None) -> bool:
    """Create an empty 0600 config with an api_key slot if none exists. -> True if created."""
    p = path or config_path()
    if os.path.exists(p):
        return False
    os.makedirs(os.path.dirname(p), mode=0o700, exist_ok=True)
    fd = os.open(p, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump({"api_key": "", "group_id": DEFAULT_GROUP_ID,
                   "_help": "Paste a Splitwise API key (https://secure.splitwise.com/apps -> Register your "
                            "application -> API key). Third-party API access needs Splitwise Pro."}, f, indent=2)
    return True


def iso_utc(epoch: int) -> str:
    return dt.datetime.fromtimestamp(int(epoch), dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def map_members(group_members: Sequence[dict], keys: Sequence[str] = MEMBERS) -> dict[str, int]:
    """Match Splitwise group members to member keys by first name (case-insensitive prefix)."""
    out: dict[str, int] = {}
    for k in keys:
        cands = [m for m in group_members
                 if str(m.get("first_name") or "").strip().lower().startswith(k)]
        if len(cands) == 1:
            out[k] = int(cands[0]["id"])
        elif len(cands) > 1:
            exact = [m for m in cands if str(m.get("first_name") or "").strip().lower() == k]
            if len(exact) == 1:
                out[k] = int(exact[0]["id"])
    return out


def build_expense_payload(group_id: int, description: str, details: str, occurred_at: int, net_paise: int,
                          shares: dict[str, int], member_ids: dict[str, int], payer: str = "ayush") -> dict:
    """Flattened create_expense body with exact unequal shares. Raises ValueError if a member id is missing."""
    if net_paise <= 0:
        raise ValueError("Splitwise expense cost must be positive")
    if sum(shares.values()) != net_paise:
        raise ValueError("shares do not sum to the expense cost")
    involved = [m for m in MEMBERS if shares.get(m, 0) > 0 or m == payer]
    payload: dict = {
        "cost": fmt_rupees(net_paise),
        "description": description[:120],
        "details": details[:MAX_DETAILS],
        "date": iso_utc(occurred_at),
        "currency_code": "INR",
        "group_id": int(group_id),
    }
    for i, m in enumerate(involved):
        if m not in member_ids:
            raise ValueError(f"no Splitwise user id for {m}")
        payload[f"users__{i}__user_id"] = member_ids[m]
        payload[f"users__{i}__paid_share"] = fmt_rupees(net_paise if m == payer else 0)
        payload[f"users__{i}__owed_share"] = fmt_rupees(shares.get(m, 0))
    return payload


class SplitwiseClient:
    def __init__(self, config_loader: Callable[[], dict] = load_config,
                 opener: Callable | None = None, timeout: float = 20.0):
        self._load = config_loader
        self._open = opener or urllib.request.urlopen
        self._timeout = timeout
        self._lock = threading.Lock()
        self._members_cache: tuple[float, dict] | None = None

    @property
    def config(self) -> dict:
        return self._load()

    def configured(self) -> bool:
        return bool(str(self.config.get("api_key") or "").strip())

    @property
    def group_id(self) -> int:
        return int(self.config.get("group_id") or DEFAULT_GROUP_ID)

    def _request(self, method: str, path: str, body: dict | None = None) -> dict:
        key = str(self.config.get("api_key") or "").strip()
        if not key:
            raise NeedsConfig("Splitwise API key not configured (~/.config/pc-control/splitwise.json)")
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(f"{API_BASE}/{path}", data=data, method=method, headers={
            "Authorization": f"Bearer {key}", "Accept": "application/json",
            **({"Content-Type": "application/json"} if data is not None else {}),
        })
        try:
            with self._open(req, timeout=self._timeout) as r:
                return json.loads(r.read().decode() or "{}")
        except urllib.error.HTTPError as e:
            if e.code in (401, 403):
                raise AuthExpired(f"Splitwise rejected the API key (HTTP {e.code})") from None
            raise CollectorError(f"Splitwise HTTP {e.code}") from None
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            raise CollectorError(f"Splitwise unreachable: {type(e).__name__}") from None

    def group_members(self, force: bool = False) -> dict:
        """-> {"group_id", "group_name", "members": [{key, id, name}], "ids": {key: id}}"""
        with self._lock:
            if not force and self._members_cache and time.time() - self._members_cache[0] < MEMBER_CACHE_TTL:
                return self._members_cache[1]
        res = self._request("GET", f"get_group/{self.group_id}")
        group = res.get("group") or {}
        members = group.get("members") or []
        ids = map_members(members)
        cfg_ids = self.config.get("members") or {}
        for k, v in cfg_ids.items():
            if k in MEMBERS and str(v).isdigit():
                ids[k] = int(v)
        out = {
            "group_id": self.group_id,
            "group_name": group.get("name") or DEFAULT_GROUP_NAME,
            "ids": ids,
            "members": [{"key": k, "id": ids.get(k),
                         "name": next((f"{m.get('first_name') or ''} {m.get('last_name') or ''}".strip()
                                       for m in members if int(m.get("id") or 0) == ids.get(k)), k.title())}
                        for k in MEMBERS],
        }
        with self._lock:
            self._members_cache = (time.time(), out)
        return out

    def create_expense(self, payload: dict) -> dict:
        res = self._request("POST", "create_expense", payload)
        errors = res.get("errors") or {}
        if errors:
            raise CollectorError(f"Splitwise rejected the expense: {json.dumps(errors)[:300]}")
        exps = res.get("expenses") or []
        if not exps:
            raise CollectorError("Splitwise returned no expense")
        return exps[0]
