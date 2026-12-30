"""Splitwise REST API v3.0 client.

Two deterministic transports for the same /api/v3.0 endpoints:
  * API key (optional override): ~/.config/pc-control/splitwise.json (0600) {"api_key": "..."} or env
    PCAPI_SPLITWISE_API_KEY -> Bearer requests from pc-api.
  * Session (default when no key): Ayush's logged-in secure.splitwise.com session in helium-pilot. A fixed
    script runs same-origin fetch() with the session cookies + the page's CSRF token (no API key, no Pro).
A logged-out session raises AuthExpired.
"""
from __future__ import annotations

import datetime as dt
import json
import os
import re
import threading
import time
import urllib.error
import urllib.request
from typing import Callable, Optional, Sequence

from .money import fmt_rupees
from .parsers import AuthExpired, CollectorError, NeedsConfig
from .split import FRIEND_PREFIX, MEMBERS, SELF, friend_key

API_BASE = "https://secure.splitwise.com/api/v3.0"
DEFAULT_GROUP_ID = 98264033
DEFAULT_GROUP_NAME = "Luxtay New"
DEFAULT_CONFIG_PATH = os.path.join(os.path.expanduser("~"), ".config", "pc-control", "splitwise.json")
MAX_DETAILS = 2000
MEMBER_CACHE_TTL = 3600
PEOPLE_CACHE_TTL = 3600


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


def user_id_for(key: str, member_ids: dict[str, int]) -> int:
    """Splitwise user id for a split member key: the flat's names via `member_ids`, friends via "sw:<id>"."""
    if key in member_ids and member_ids[key]:
        return int(member_ids[key])
    if key.startswith(FRIEND_PREFIX) and key[len(FRIEND_PREFIX):].isdigit():
        return int(key[len(FRIEND_PREFIX):])
    raise ValueError(f"no Splitwise user id for {key}")  # includes "guest:<n>" (not on Splitwise)


def build_expense_payload(group_id: int, description: str, details: str, occurred_at: int, net_paise: int,
                          shares: dict[str, int], member_ids: dict[str, int], payer: str = SELF) -> dict:
    """Flattened create_expense body with exact unequal shares, for any members.

    `group_id` 0 is a non-group expense between friends (standard Splitwise API). The payer comes first, then
    everyone who owes something, in `shares` order. Raises ValueError if a member id is missing or repeated."""
    if net_paise <= 0:
        raise ValueError("Splitwise expense cost must be positive")
    if sum(shares.values()) != net_paise:
        raise ValueError("shares do not sum to the expense cost")
    if isinstance(group_id, bool) or not isinstance(group_id, int) or group_id < 0:
        raise ValueError("group_id must be a Splitwise group id, or 0 for friends outside a group")
    involved = [payer] + [m for m in shares if m != payer and shares.get(m, 0) > 0]
    if len(involved) < 2:
        raise ValueError("nobody else owes anything")
    payload: dict = {
        "cost": fmt_rupees(net_paise),
        "description": description[:120],
        "details": details[:MAX_DETAILS],
        "date": iso_utc(occurred_at),
        "currency_code": "INR",
        "group_id": int(group_id),
    }
    seen: set[int] = set()
    for i, m in enumerate(involved):
        uid = user_id_for(m, member_ids)
        if uid in seen:
            raise ValueError(f"{m} is in the split twice")
        seen.add(uid)
        payload[f"users__{i}__user_id"] = uid
        payload[f"users__{i}__paid_share"] = fmt_rupees(net_paise if m == payer else 0)
        payload[f"users__{i}__owed_share"] = fmt_rupees(shares.get(m, 0))
    return payload


class SplitwiseClient:
    def __init__(self, config_loader: Callable[[], dict] = load_config,
                 opener: Callable | None = None, timeout: float = 20.0,
                 session_transport: Optional[Callable[[str, str, Optional[dict]], dict]] = None):
        self._load = config_loader
        self._session = session_transport
        self._open = opener or urllib.request.urlopen
        self._timeout = timeout
        self._lock = threading.Lock()
        self._members_cache: tuple[float, dict] | None = None
        self._people_cache: tuple[float, dict] | None = None

    @property
    def config(self) -> dict:
        return self._load()

    def has_api_key(self) -> bool:
        return bool(str(self.config.get("api_key") or "").strip())

    @property
    def mode(self) -> str:
        """api_key (explicit override) | session (helium cookies) | none"""
        if self.has_api_key():
            return "api_key"
        return "session" if self._session is not None else "none"

    def configured(self) -> bool:
        return self.mode != "none"

    @property
    def group_id(self) -> int:
        return int(self.config.get("group_id") or DEFAULT_GROUP_ID)

    def _request(self, method: str, path: str, body: dict | None = None) -> dict:
        if not re.fullmatch(r"(get_current_user|get_group/\d{1,12}|get_groups|get_friends|create_expense)", path):
            raise CollectorError(f"Splitwise path not allowed: {path}")
        key = str(self.config.get("api_key") or "").strip()
        if not key:
            if self._session is not None:
                return self._session(method, path, body)
            raise NeedsConfig("Splitwise not connected (no API key and no helium session transport)")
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

    def people(self, force: bool = False) -> dict:
        """Everyone Ayush can split with. -> {"self", "default_group", "groups", "friends"}; every person is
        {key, id, first_name, last_name, name} where key is the flat's member name or "sw:<id>"."""
        with self._lock:
            if not force and self._people_cache and time.time() - self._people_cache[0] < PEOPLE_CACHE_TTL:
                return self._people_cache[1]
        flat = self.group_members(force=force)
        ids = flat["ids"]
        by_id = {int(v): k for k, v in ids.items() if v}

        def person(raw: dict) -> Optional[dict]:
            try:
                uid = int(raw.get("id") or 0)
            except (TypeError, ValueError):
                return None
            if uid <= 0:
                return None
            first = str(raw.get("first_name") or "").strip()[:60]
            last = str(raw.get("last_name") or "").strip()[:60]
            return {"key": by_id.get(uid) or friend_key(uid), "id": uid, "first_name": first, "last_name": last,
                    "name": f"{first} {last}".strip() or f"User {uid}"}

        friends = [p for p in (person(f) for f in self._request("GET", "get_friends").get("friends") or []) if p]
        friends.sort(key=lambda p: p["name"].lower())
        default, groups = None, []
        for g in self._request("GET", "get_groups").get("groups") or []:
            try:
                gid = int(g.get("id") or 0)
            except (TypeError, ValueError):
                continue
            if gid <= 0:  # 0 is Splitwise's "Non-group expenses" bucket
                continue
            entry = {"id": gid, "name": str(g.get("name") or f"Group {gid}")[:80],
                     "members": [p for p in (person(m) for m in g.get("members") or []) if p]}
            if gid == flat["group_id"]:
                default = entry
            else:
                groups.append(entry)
        if default is None:
            default = {"id": flat["group_id"], "name": flat["group_name"],
                       "members": [{"key": m["key"], "id": m["id"], "first_name": m["name"].split(" ")[0],
                                    "last_name": " ".join(m["name"].split(" ")[1:]), "name": m["name"]}
                                   for m in flat["members"] if m["id"]]}
        default["name"] = flat["group_name"]
        out = {"self": {"key": SELF, "id": ids.get(SELF)}, "default_group": default, "groups": groups,
               "friends": friends}
        with self._lock:
            self._people_cache = (time.time(), out)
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


# ---------------------------------------------------------------- helium session transport

SPLITWISE_HOME = "https://secure.splitwise.com/"
_SESSION_JS = """(async()=>{
const path=%(path)s, method=%(method)s, body=%(body)s;
if(!/^https:\\/\\/secure\\.splitwise\\.com\\//.test(location.href)||/\\/login/.test(location.pathname))
  return JSON.stringify({auth:false,url:location.href});
const meta=document.querySelector('meta[name=csrf-token]');
const h={'Accept':'application/json','X-Requested-With':'XMLHttpRequest'};
if(body!==null){h['Content-Type']='application/json';if(meta&&meta.content)h['X-CSRF-Token']=meta.content;}
const r=await fetch('/api/v3.0/'+path,{method:method,credentials:'include',headers:h,
  body:body===null?undefined:JSON.stringify(body)});
return JSON.stringify({auth:true,status:r.status,body:await r.text()});
})()"""


def session_script(method: str, path: str, body: dict | None) -> str:
    """Fixed fetch script; every dynamic value is a JSON literal (no string concatenation of input)."""
    return _SESSION_JS % {"path": json.dumps(path), "method": json.dumps(method.upper()),
                          "body": json.dumps(body) if body is not None else "null"}


def parse_session_result(raw) -> dict:
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except ValueError:
            raise CollectorError("Splitwise session script returned non-JSON") from None
    if not isinstance(raw, dict):
        raise CollectorError("Splitwise session script returned nothing")
    if not raw.get("auth"):
        raise AuthExpired("Splitwise is logged out in Helium (secure.splitwise.com redirected to login)")
    status = int(raw.get("status") or 0)
    if status in (401, 403):
        raise AuthExpired(f"Splitwise session rejected (HTTP {status}); log in again in Helium")
    if status != 200:
        raise CollectorError(f"Splitwise HTTP {status}")
    try:
        return json.loads(raw.get("body") or "{}")
    except ValueError:
        raise CollectorError("Splitwise returned non-JSON") from None


class HeliumSplitwiseTransport:
    """Runs Splitwise /api/v3.0 calls inside Ayush's logged-in helium-pilot session (private tab,
    then Helium goes back to sleep via HeliumClient.session())."""

    def __init__(self, helium):
        self.helium = helium

    def __call__(self, method: str, path: str, body: dict | None = None) -> dict:
        with self.helium.session() as tab:
            raw = self.helium.eval_json([
                {"op": "goto", "url": SPLITWISE_HOME, "wait_until": "load"},
                {"op": "eval", "js": session_script(method, path, body)},
            ], tab_id=tab, timeout=60.0)
        return parse_session_result(raw)
