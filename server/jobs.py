"""Private `/pc/api/jobs/*` backend for PC Control, backed by local $0 job-search engines.

Two profiles share one API surface, selected with `?profile=` (or `"profile"` in a POST body):
- `ayush` (default): SWE engine at `~/agent/job-search/api_bridge.py`.
- `amrita`: Indian law internship / fresher engine at `~/agent/law-job-search/api_bridge.py`.

Each engine lives outside this repo and is imported lazily from its file path, so pc-api still boots
(and every other route keeps working) if one is missing; that profile just answers 503
`{"available": false}` until the file appears. Every profile gets its own `JobsService`: its own
module import, SQLite DB, resumes directory confinement, tailor lock and single-flight poll state.

pc-api is a `ThreadingHTTPServer`, so every request already runs on its own worker thread and the
synchronous SQLite / tectonic calls never block other requests. The one long operation, the ATS
poll, runs on a background thread behind a single-flight lock and reports back over the unified
SSE bus (`jobs` topic).

Hard invariants enforced here on top of the engine's own guards:
- Nothing in this module applies to a job or sends an email. `draft-outreach` only creates a local
  preview (or, when explicitly requested and the contact is verified, a Gmail *draft*), and every
  response is stamped `sent: false`.
- Tailored PDFs are only served from inside the engine's resumes directory (realpath-checked).
- Blocked employers (Rippling, Zepto, user-blocked) are refused by the engine; this layer maps
  those refusals to HTTP 409.
"""

from __future__ import annotations

import importlib.util
import inspect
import os
import re
import sqlite3
import sys
import threading
import time
from contextlib import closing
from dataclasses import dataclass
from typing import Any, Callable

try:
    import auth_users as _auth_users_mod
except ImportError:  # pragma: no cover
    _auth_users_mod = None  # type: ignore[assignment]

DEFAULT_JOB_SEARCH_DIR = os.path.join(os.path.expanduser("~"), "agent", "job-search")
DEFAULT_LAW_JOB_SEARCH_DIR = os.path.join(os.path.expanduser("~"), "agent", "law-job-search")


@dataclass(frozen=True)
class JobsProfile:
    id: str
    label: str
    subtitle: str
    kind: str  # "swe" | "law"
    default_dir: str
    env_var: str
    module_name: str


PROFILES: tuple[JobsProfile, ...] = (
    JobsProfile("ayush", "Ayush", "SWE · ₹80L+ TC", "swe", DEFAULT_JOB_SEARCH_DIR,
                "PCAPI_JOB_SEARCH_DIR", "job_search_api_bridge"),
    JobsProfile("amrita", "Amrita", "Law · Intern & Fresher", "law", DEFAULT_LAW_JOB_SEARCH_DIR,
                "PCAPI_LAW_JOB_SEARCH_DIR", "law_job_search_api_bridge"),
)
PROFILES_BY_ID = {p.id: p for p in PROFILES}
DEFAULT_PROFILE = "ayush"

API_STATUSES = ("new", "saved", "applied", "interviewing", "offer", "rejected", "skipped")
API_TO_DB_STATUS = {
    "new": "new",
    "saved": "shortlisted",
    "applied": "applied",
    "interviewing": "interview",
    "offer": "offer",
    "rejected": "rejected",
    "skipped": "skipped",
}
DB_TO_API_STATUS = {
    "new": "new",
    "shortlisted": "saved",
    "tailored": "saved",
    "applied": "applied",
    "interview": "interviewing",
    "offer": "offer",
    "rejected": "rejected",
    "skipped": "skipped",
}
ALL_DB_STATUSES = ("new", "shortlisted", "tailored", "applied", "interview", "offer", "rejected", "skipped")

REMOTE_TYPES = ("remote_global", "remote_india", "onsite", "hybrid", "unknown")
COMP_TIERS = ("S", "A", "B", "C")
SORTS = ("score", "salary", "newest")
ATS_TYPES = ("ashby", "greenhouse", "lever")

# (key, label, min, max) in display order; ranges mirror scorer.score_job().
SCORE_COMPONENTS = (
    ("role_level", "Role & seniority", 0.0, 23.0),
    ("stack_match", "Stack match", 0.0, 35.0),
    ("domain_synergy", "Domain synergy", 0.0, 15.0),
    ("location_priority", "Location", 0.0, 15.0),
    ("comp_adjustment", "Comp fit", -35.0, 12.0),
    ("yoe_adjustment", "YOE fit", -20.0, 2.0),
    ("scope_penalty", "Scope", -18.0, 0.0),
)

# Law engine relabels the same breakdown keys; ranges widen to fit whatever the engine emits.
LAW_SCORE_LABELS = {
    "role_level": "Role & stage",
    "stack_match": "Practice fit",
    "domain_synergy": "Firm prestige",
    "location_priority": "Location",
    "comp_adjustment": "Stipend / A0",
    "yoe_adjustment": "Eligibility fit",
    "scope_penalty": "Scope",
}

# Year-of-study eligibility (law engine): board filter vocabulary and per-job stages.
ELIGIBILITY_FILTERS = ("my_year", "internships", "assessment", "final_year", "all")
ELIGIBILITY_STAGES = ("current_year", "penultimate_assessment", "final_year_only", "fresher_pqe")
STUDENT_OPPORTUNITY_TYPES = ("internship", "assessment_internship")

FIRM_TIERS = ("tier1", "tier2", "boutique", "inhouse")
OPPORTUNITY_TYPES = ("assessment_internship", "internship", "fresher", "inhouse")
SOURCE_TYPES = ("live_posting", "firm_portal")
_LAW_ALIASES = {
    "tier1": "tier1", "t1": "tier1",
    "tier2": "tier2", "t2": "tier2",
    "boutique": "boutique",
    "inhouse": "inhouse", "corporate": "inhouse",
    "assessmentinternship": "assessment_internship", "assessment": "assessment_internship",
    "internship": "internship", "intern": "internship",
    "fresher": "fresher", "a0": "fresher", "freshera0": "fresher", "associate": "fresher",
    "liveposting": "live_posting", "live": "live_posting", "posting": "live_posting",
    "firmportal": "firm_portal", "portal": "firm_portal", "directportal": "firm_portal",
}

DEFAULT_LIST_LIMIT = 50
MAX_LIST_LIMIT = 500
MAX_PDF_BYTES = 25 * 1024 * 1024
MAX_ATTACHED_JD_CHARS = 12_000
TAILOR_LOCK_TIMEOUT_SEC = 150
BRIDGE_RETRY_SEC = 30.0

_EMAIL_RE = re.compile(r"^[^@\s<>\"',;]{1,64}@[A-Za-z0-9.-]{1,253}\.[A-Za-z]{2,24}$")
_DOMAIN_RE = re.compile(r"^(?=.{3,253}$)[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?)+$")
_TRACK_RE = re.compile(r"^[a-z_]{1,24}$")
_PROFILE_RE = re.compile(r"^[a-z][a-z0-9_-]{0,31}$")
_JOB_PATH_RE = re.compile(r"/api/jobs/(\d{1,12})(?:/(status|tailor|pdf|draft-outreach))?")


class JobsUnavailable(RuntimeError):
    """The job-search engine could not be imported."""


def _truthy(raw: Any, default: bool) -> bool:
    if raw is None:
        return default
    if isinstance(raw, bool):
        return raw
    s = str(raw).strip().lower()
    if s in ("1", "true", "yes", "on"):
        return True
    if s in ("0", "false", "no", "off"):
        return False
    return default


def _q(qs: dict[str, list[str]], key: str) -> str | None:
    vals = qs.get(key) or []
    if not vals:
        return None
    v = str(vals[0]).strip()
    return v or None


def _int(raw: Any, default: int, lo: int, hi: int) -> int:
    try:
        v = int(str(raw).strip()) if raw is not None and str(raw).strip() != "" else default
    except (TypeError, ValueError):
        raise ValueError(f"expected an integer, got {raw!r}")
    return max(lo, min(hi, v))


def _csv(raw: str | None) -> list[str]:
    if not raw:
        return []
    return [p.strip() for p in raw.split(",") if p.strip()]


def _num(v: Any) -> float | None:
    try:
        return float(v) if v is not None else None
    except (TypeError, ValueError):
        return None


def _within(path: str, root: str) -> bool:
    try:
        return os.path.commonpath([path, root]) == root
    except ValueError:
        return False


def _canon(raw: Any) -> str | None:
    """Normalise a law vocabulary value ("Tier 1", "in-house", "A0") to its canonical API id."""
    if raw is None:
        return None
    s = str(raw).strip().lower()
    if not s:
        return None
    key = re.sub(r"[^a-z0-9]", "", s)
    return _LAW_ALIASES.get(key, re.sub(r"[^a-z0-9]+", "_", s).strip("_") or None)


def _str_or_none(raw: Any, limit: int = 300) -> str | None:
    if raw is None or isinstance(raw, (dict, list, tuple, set)):
        return None
    s = str(raw).strip()
    return s[:limit] or None


def _str_list(raw: Any, limit: int = 24) -> list[str]:
    if raw is None:
        return []
    if isinstance(raw, str):
        items = [p.strip() for p in raw.split(",")]
    elif isinstance(raw, (list, tuple, set)):
        items = [str(p).strip() for p in raw if p is not None and not isinstance(p, (dict, list))]
    else:
        return []
    return [p[:80] for p in items if p][:limit]


def _relationship(raw: Any) -> str | None:
    if isinstance(raw, dict):
        parts = [str(raw.get(k)).strip() for k in ("firm", "label", "name", "status", "when", "date") if raw.get(k)]
        return " · ".join(p for p in parts if p)[:160] or None
    return _str_or_none(raw, 160)


def score_components(breakdown: dict[str, Any] | None, kind: str = "swe") -> list[dict[str, Any]]:
    bd = breakdown if isinstance(breakdown, dict) else {}
    out = []
    for key, label, lo, hi in SCORE_COMPONENTS:
        val = _num(bd.get(key))
        if val is None:
            continue
        if kind == "law":
            label = LAW_SCORE_LABELS.get(key, label)
            lo, hi = min(lo, val), max(hi, val)
        out.append({"key": key, "label": label, "value": round(val, 1), "min": lo, "max": hi})
    return out


def _law_field(job: dict[str, Any], bd: dict[str, Any], key: str) -> Any:
    v = job.get(key)
    return v if v not in (None, "", []) else bd.get(key)


def present_job(
    job: dict[str, Any],
    *,
    tailored_ids: set[int] | frozenset[int] = frozenset(),
    kind: str = "swe",
) -> dict[str, Any]:
    """Map an engine job dict to the API shape (API status vocabulary + derived display fields).

    Law fields are always present (null / [] for SWE jobs) so typed clients can rely on them.
    """
    out = dict(job)
    db_status = str(job.get("status") or "new")
    out["db_status"] = db_status
    out["status"] = DB_TO_API_STATUS.get(db_status, db_status)
    bd = job.get("score_breakdown") if isinstance(job.get("score_breakdown"), dict) else {}
    out["score_components"] = score_components(bd, kind)
    out["matched_skills"] = [str(s) for s in (bd.get("matched_skills") or [])][:24]
    out["matched_domains"] = [str(s) for s in (bd.get("matched_domains") or [])][:12]
    out["stretch_flag"] = bd.get("stretch_flag") or None
    min_yoe = bd.get("min_yoe")
    out["min_yoe"] = int(min_yoe) if isinstance(min_yoe, (int, float)) else None
    out["salary_display"] = str(job.get("salary_display") or "")
    out["salary_source"] = "jd" if str(job.get("salary_source") or "").lower() == "jd" else "est"
    out["comp_tier"] = str(job.get("comp_tier") or "C").upper()
    out["meets_comp_floor"] = bool(job.get("meets_comp_floor"))
    try:
        jid = int(job.get("id"))
    except (TypeError, ValueError):
        jid = -1
    out["has_tailored_pdf"] = jid in tailored_ids or db_status == "tailored"
    out["firm_tier"] = _canon(_law_field(job, bd, "firm_tier"))
    out["opportunity_type"] = _canon(_law_field(job, bd, "opportunity_type"))
    out["source_type"] = _canon(_law_field(job, bd, "source_type"))
    out["source_name"] = _str_or_none(_law_field(job, bd, "source_name"), 80)
    out["practice_areas"] = _str_list(_law_field(job, bd, "practice_areas"))
    out["application_deadline"] = _str_or_none(_law_field(job, bd, "application_deadline"), 40)
    email = _str_or_none(_law_field(job, bd, "contact_email"), 254)
    out["contact_email"] = email if email and _EMAIL_RE.fullmatch(email) else None
    out["prior_relationship"] = _relationship(_law_field(job, bd, "prior_relationship"))
    out["stipend_display"] = _str_or_none(_law_field(job, bd, "stipend_display"), 120)
    out["target_months"] = _str_list(_law_field(job, bd, "target_months"), 12)
    stage = _law_field(job, bd, "eligibility_stage")
    out["eligibility_stage"] = stage if stage in ELIGIBILITY_STAGES else None
    now_ok = _law_field(job, bd, "eligible_for_current_year")
    out["eligible_for_current_year"] = None if now_ok is None else (1 if now_ok else 0)
    out["eligibility_label"] = _str_or_none(_law_field(job, bd, "eligibility_label"), 60)
    return out


def _eligibility_param(qs: dict[str, list[str]]) -> str:
    raw = (_q(qs, "eligibility") or "all").strip().lower().replace("-", "_")
    if raw not in ELIGIBILITY_FILTERS:
        raise ValueError(f"eligibility must be one of {', '.join(ELIGIBILITY_FILTERS)}")
    return raw


def _matches_eligibility(pj: dict[str, Any], wanted: str) -> bool:
    """Re-apply the engine's eligibility filter on presented fields (engines without year data fall
    back to opportunity_type: internships count as "my year", fresher / in-house as "final year")."""
    if wanted == "all":
        return True
    ot = pj.get("opportunity_type")
    if wanted == "internships":
        return ot in STUDENT_OPPORTUNITY_TYPES
    if wanted == "assessment":
        return ot == "assessment_internship"
    stage = pj.get("eligibility_stage")
    if wanted == "my_year":
        if pj.get("eligible_for_current_year") is not None and stage is not None:
            return pj["eligible_for_current_year"] == 1
        return ot in STUDENT_OPPORTUNITY_TYPES
    if stage is None:
        return ot not in STUDENT_OPPORTUNITY_TYPES
    return stage in ("final_year_only", "fresher_pqe")


def _matches_remote(job: dict[str, Any], wanted: set[str]) -> bool:
    rt = str(job.get("remote_type") or "unknown")
    if rt in wanted:
        return True
    return "remote" in wanted and rt in ("remote_global", "remote_india")


_CITY_ALIASES = {
    "bengaluru": ("bengaluru", "bangalore"),
    "bangalore": ("bengaluru", "bangalore"),
    "blr": ("bengaluru", "bangalore"),
    "mumbai": ("mumbai", "bombay"),
    "delhi": ("delhi", "gurgaon", "gurugram", "noida", "ncr"),
    "delhi ncr": ("delhi", "gurgaon", "gurugram", "noida", "ncr"),
    "delhi_ncr": ("delhi", "gurgaon", "gurugram", "noida", "ncr"),
    "ncr": ("delhi", "gurgaon", "gurugram", "noida", "ncr"),
}


def _matches_city(job: dict[str, Any], city: str) -> bool:
    loc = str(job.get("location") or "").lower()
    c = city.strip().lower()
    if c == "remote":
        return "remote" in loc or str(job.get("remote_type") or "").startswith("remote")
    return any(a in loc for a in _CITY_ALIASES.get(c, (c,)))


def _law_csv(qs: dict[str, list[str]], key: str, vocab: tuple[str, ...]) -> list[str]:
    out = []
    for raw in _csv(_q(qs, key)):
        v = _canon(raw)
        if v not in vocab:
            raise ValueError(f"{key} must be a CSV of {', '.join(vocab)}")
        if v not in out:
            out.append(v)
    return out


def _matches_practice(job: dict[str, Any], terms: list[str]) -> bool:
    hay = " | ".join(
        [str(job.get("title") or "")]
        + [str(x) for x in job.get("practice_areas") or []]
        + [str(x) for x in job.get("matched_skills") or []]
    ).lower()
    return any(t in hay for t in terms)


def _call_compat(fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
    """Call an engine function, dropping keyword args its signature does not accept."""
    try:
        params = inspect.signature(fn).parameters.values()
    except (TypeError, ValueError):
        return fn(*args, **kwargs)
    if any(p.kind is inspect.Parameter.VAR_KEYWORD for p in params):
        return fn(*args, **kwargs)
    names = {p.name for p in params if p.kind in (inspect.Parameter.KEYWORD_ONLY, inspect.Parameter.POSITIONAL_OR_KEYWORD)}
    return fn(*args, **{k: v for k, v in kwargs.items() if k in names})


def _int_map(raw: Any, canon: bool = False) -> dict[str, int]:
    if not isinstance(raw, dict):
        return {}
    out: dict[str, int] = {}
    for k, v in raw.items():
        key = (_canon(k) if canon else str(k)) or str(k)
        try:
            out[key] = out.get(key, 0) + int(v or 0)
        except (TypeError, ValueError):
            continue
    return out


_ENGINE_IMPORT_LOCK = threading.RLock()


def _module_within(mod: Any, root: str) -> bool:
    f = getattr(mod, "__file__", None)
    return bool(f) and _within(os.path.realpath(str(f)), root)


def _engine_local_names(root: str) -> set[str]:
    names: set[str] = set()
    try:
        entries = os.listdir(root)
    except OSError:
        return names
    for e in entries:
        full = os.path.join(root, e)
        if e.endswith(".py") and os.path.isfile(full):
            names.add(e[:-3])
        elif os.path.isfile(os.path.join(full, "__init__.py")):
            names.add(e)
    return names


def load_engine_isolated(root: str, module_name: str) -> Any:
    """Import `<root>/api_bridge.py` so its sibling modules (db, scorer, tailor...) never mix with
    another engine's same-named modules.

    While loading, any already-imported module with a colliding top-level name that lives outside
    `root` is stashed, `root` is put first on sys.path, and afterwards the engine's own sibling
    modules are dropped from sys.modules (the bridge keeps its references) and the stash restored.
    Engines must therefore import their siblings at module load time, not lazily inside functions.
    """
    path = os.path.join(root, "api_bridge.py")
    if not os.path.isfile(path):
        raise JobsUnavailable(f"job-search engine not found at {path}")
    with _ENGINE_IMPORT_LOCK:
        local = _engine_local_names(root)

        def is_local_name(name: str) -> bool:
            return name.split(".", 1)[0] in local

        stashed = {}
        for name in [n for n in list(sys.modules) if is_local_name(n)]:
            mod = sys.modules.get(name)
            if mod is not None and not _module_within(mod, root):
                stashed[name] = sys.modules.pop(name)
        path_before = list(sys.path)
        sys.path.insert(0, root)
        try:
            spec = importlib.util.spec_from_file_location(module_name, path)
            if spec is None or spec.loader is None:
                raise JobsUnavailable("cannot load job-search api_bridge")
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)
            return mod
        finally:
            for name in [n for n in list(sys.modules) if is_local_name(n)]:
                if _module_within(sys.modules.get(name), root):
                    sys.modules.pop(name, None)
            sys.modules.update(stashed)
            sys.path[:] = path_before


def _sort_key_salary(job: dict[str, Any]):
    mx = _num(job.get("salary_max_lpa")) or 0.0
    mn = _num(job.get("salary_min_lpa")) or 0.0
    return (-mx, -mn, -int(job.get("fit_score") or 0), int(job.get("id") or 0))


def _sort_key_newest(job: dict[str, Any]):
    ts = str(job.get("posted_at") or job.get("discovered_at") or "")
    return ts


class JobsService:
    """Request-level glue between pc-api and one profile's job-search `api_bridge` module."""

    def __init__(
        self,
        *,
        profile: JobsProfile | str = DEFAULT_PROFILE,
        job_search_dir: str | None = None,
        bridge_loader: Callable[[], Any] | None = None,
        publish: Callable[[str, dict[str, Any]], Any] | None = None,
        spawn: Callable[[Callable[[], None]], Any] | None = None,
        clock: Callable[[], float] = time.time,
        isolation_check: Callable[["JobsService", Any], None] | None = None,
    ) -> None:
        self.profile = profile if isinstance(profile, JobsProfile) else PROFILES_BY_ID[profile]
        self.profile_id = self.profile.id
        self.kind = self.profile.kind
        self.job_search_dir = os.path.realpath(
            job_search_dir
            or (os.environ.get(self.profile.env_var) or "").strip()
            or self.profile.default_dir
        )
        self._bridge_loader = bridge_loader or self._load_bridge_from_file
        self._isolation_check = isolation_check
        self._publish = publish
        self._spawn = spawn or (lambda fn: threading.Thread(target=fn, daemon=True, name="jobs-poll").start())
        self._clock = clock

        self._bridge: Any = None
        self._bridge_error: str | None = None
        self._bridge_failed_at = 0.0
        self._bridge_missing = False
        self._bridge_lock = threading.Lock()

        self._poll_lock = threading.Lock()  # single-flight: held for the whole poll (or a rescore)
        self._state_lock = threading.Lock()
        self._tailor_lock = threading.Lock()
        self._poll_state: dict[str, Any] = {
            "running": False,
            "started_at": None,
            "finished_at": None,
            "last_result": None,
            "error": None,
        }

    # ------------------------------------------------------------ engine loading

    def _bridge_file(self) -> str:
        return os.path.join(self.job_search_dir, "api_bridge.py")

    def _load_bridge_from_file(self) -> Any:
        return load_engine_isolated(self.job_search_dir, self.profile.module_name)

    def bridge(self) -> Any:
        if self._bridge is not None:
            return self._bridge
        with self._bridge_lock:
            if self._bridge is not None:
                return self._bridge
            # A missing engine file is re-checked on every call (one stat), so a profile whose
            # engine is still being built activates the moment api_bridge.py appears.
            appeared = self._bridge_missing and os.path.isfile(self._bridge_file())
            if self._bridge_error and not appeared and self._clock() - self._bridge_failed_at < BRIDGE_RETRY_SEC:
                raise JobsUnavailable(self._bridge_error)
            try:
                mod = self._bridge_loader()
                if self._isolation_check is not None:
                    self._isolation_check(self, mod)
                self._bridge = mod
                self._bridge_error = None
                self._bridge_missing = False
            except Exception as e:  # ImportError, SyntaxError, missing deps, isolation clash...
                self._bridge_error = f"job-search engine unavailable: {type(e).__name__}: {e}"[:300]
                self._bridge_failed_at = self._clock()
                self._bridge_missing = not os.path.isfile(self._bridge_file())
                raise JobsUnavailable(self._bridge_error) from e
            return self._bridge

    def _err_cls(self, name: str) -> type[BaseException]:
        cls = getattr(self._bridge, name, None) if self._bridge is not None else None
        return cls if isinstance(cls, type) and issubclass(cls, BaseException) else _NeverRaised

    def _db_path(self, bridge: Any = None) -> str:
        b = bridge if bridge is not None else self._bridge
        p = getattr(b, "DEFAULT_DB_PATH", None) if b is not None else None
        return str(p) if p else os.path.join(self.job_search_dir, "jobs.db")

    def resumes_dir(self, bridge: Any = None) -> str:
        b = bridge if bridge is not None else self._bridge
        p = getattr(b, "DEFAULT_RESUMES_DIR", None) if b is not None else None
        return os.path.realpath(str(p) if p else os.path.join(self.job_search_dir, "resumes"))

    def db_realpath(self, bridge: Any = None) -> str:
        return os.path.realpath(self._db_path(bridge))

    def is_loaded(self) -> bool:
        return self._bridge is not None

    def _pdf_url(self, job_id: int, resume_id: int | None = None) -> str:
        params = []
        if resume_id:
            params.append(f"resume_id={int(resume_id)}")
        if self.profile_id != DEFAULT_PROFILE:
            params.append(f"profile={self.profile_id}")
        return f"/pc/api/jobs/{job_id}/pdf" + (("?" + "&".join(params)) if params else "")

    def _present(self, job: dict[str, Any], tailored_ids: set[int] | frozenset[int] = frozenset()) -> dict[str, Any]:
        return present_job(job, tailored_ids=tailored_ids, kind=self.kind)

    def _ro_conn(self) -> sqlite3.Connection | None:
        path = self._db_path()
        if not os.path.isfile(path):
            return None
        conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=5)
        conn.row_factory = sqlite3.Row
        return conn

    def _tailored_job_ids(self) -> set[int]:
        try:
            conn = self._ro_conn()
            if conn is None:
                return set()
            with closing(conn):
                return {int(r[0]) for r in conn.execute("SELECT DISTINCT job_id FROM resumes").fetchall()}
        except sqlite3.Error:
            return set()

    def _emit(self, event: dict[str, Any]) -> None:
        if self._publish is None:
            return
        payload = {**event, "profile": self.profile_id, "poll": self.poll_state()}
        try:
            self._publish("jobs", payload)
        except Exception as e:
            print(f"jobs publish error: {type(e).__name__}: {e}", file=sys.stderr, flush=True)

    # ------------------------------------------------------------ routing

    def route_get(self, path: str, qs: dict[str, list[str]]) -> tuple[int, Any] | None:
        if path != "/api/jobs" and not path.startswith("/api/jobs/"):
            return None
        try:
            if path == "/api/jobs":
                return self.list_jobs(qs)
            if path == "/api/jobs/stats":
                return self.stats()
            if path == "/api/jobs/poll":
                return 200, {"poll": self.poll_state()}
            m = _JOB_PATH_RE.fullmatch(path)
            if m and m.group(2) is None:
                return self.job_detail(int(m.group(1)))
        except JobsUnavailable as e:
            return 503, {"error": str(e), "available": False}
        except ValueError as e:
            return 400, {"error": str(e)}
        return 404, {"error": "not found"}

    def route_post(self, path: str, body: dict[str, Any]) -> tuple[int, Any] | None:
        if not path.startswith("/api/jobs/"):
            return None
        try:
            if path == "/api/jobs/poll":
                return self.start_poll(body)
            if path == "/api/jobs/rescore":
                return self.rescore()
            if path == "/api/jobs/block-company":
                return self.block_company(body)
            m = _JOB_PATH_RE.fullmatch(path)
            if m and m.group(2):
                job_id, action = int(m.group(1)), m.group(2)
                if action == "status":
                    return self.update_status(job_id, body)
                if action == "tailor":
                    return self.tailor(job_id, body)
                if action == "draft-outreach":
                    return self.draft_outreach(job_id, body)
        except JobsUnavailable as e:
            return 503, {"error": str(e), "available": False}
        return 404, {"error": "not found"}

    @staticmethod
    def match_pdf_path(path: str) -> int | None:
        m = _JOB_PATH_RE.fullmatch(path)
        if m and m.group(2) == "pdf":
            return int(m.group(1))
        return None

    # ------------------------------------------------------------ reads

    def list_jobs(self, qs: dict[str, list[str]]) -> tuple[int, Any]:
        b = self.bridge()
        limit = _int(_q(qs, "limit"), DEFAULT_LIST_LIMIT, 1, MAX_LIST_LIMIT)
        offset = _int(_q(qs, "offset"), 0, 0, 1_000_000)
        min_score = _int(_q(qs, "min_score"), 0, 0, 100)
        # Law postings have no SWE comp floor: never hide Tier 1/2/boutique roles unless asked.
        comp_aligned = _truthy(_q(qs, "comp_aligned"), self.kind != "law")
        dedupe = _truthy(_q(qs, "dedupe"), True)

        sort = (_q(qs, "sort") or "score").lower()
        if sort not in SORTS:
            raise ValueError(f"sort must be one of {', '.join(SORTS)}")

        status_raw = [s.lower() for s in _csv(_q(qs, "status"))]
        db_statuses: list[str] | None = None
        if status_raw == ["all"]:
            db_statuses = list(ALL_DB_STATUSES)
        elif status_raw:
            db_statuses = []
            for s in status_raw:
                if s not in API_STATUSES:
                    raise ValueError(f"status must be one of {', '.join(API_STATUSES)} or 'all'")
                if s == "saved":
                    db_statuses.extend(["shortlisted", "tailored"])
                else:
                    db_statuses.append(API_TO_DB_STATUS[s])

        tiers = [t.upper() for t in _csv(_q(qs, "comp_tier"))]
        for t in tiers:
            if t not in COMP_TIERS:
                raise ValueError("comp_tier must be a CSV of S, A, B, C")

        remote = {r.lower() for r in _csv(_q(qs, "remote_type"))}
        for r in remote:
            if r != "remote" and r not in REMOTE_TYPES:
                raise ValueError(f"remote_type must be 'remote' or one of {', '.join(REMOTE_TYPES)}")

        search = (_q(qs, "search") or "")[:120] or None
        city = (_q(qs, "city") or "")[:60] or None

        filters: dict[str, Any] = {
            "limit": 0,  # 0 = everything; remote/city/sort/pagination happen below
            "offset": 0,
            "min_score": min_score,
            "comp_aligned": comp_aligned,
            "dedupe": dedupe,
            "statuses": db_statuses,
            "comp_tiers": tiers or None,
            "search": search,
        }
        firm_tiers: list[str] = []
        opp_types: list[str] = []
        source_type: str | None = None
        practice: list[str] = []
        eligibility = "all"
        if self.kind == "law":
            eligibility = _eligibility_param(qs)
            firm_tiers = _law_csv(qs, "firm_tier", FIRM_TIERS)
            opp_types = _law_csv(qs, "opportunity_type", OPPORTUNITY_TYPES)
            raw_src = _q(qs, "source_type")
            if raw_src and raw_src.strip().lower() != "all":
                source_type = _canon(raw_src)
                if source_type not in SOURCE_TYPES:
                    raise ValueError("source_type must be live_posting, firm_portal or all")
            practice = [t.lower()[:60] for t in _csv((_q(qs, "practice") or "")[:200])][:8]
            # Additive hints; engines that don't know them ignore unknown filter keys, and the
            # same filters are re-applied below on the presented fields either way.
            if firm_tiers:
                filters["firm_tier"] = ",".join(firm_tiers)
            if opp_types:
                filters["opportunity_type"] = ",".join(opp_types)
            if source_type:
                filters["source_type"] = source_type
            if practice:
                filters["practice"] = ",".join(practice)
            if eligibility != "all":
                filters["eligibility"] = eligibility

        res = b.list_jobs(filters)
        jobs = list(res.get("jobs") or [])
        if remote:
            jobs = [j for j in jobs if _matches_remote(j, remote)]
        if city:
            jobs = [j for j in jobs if _matches_city(j, city)]
        if self.kind == "law" and (firm_tiers or opp_types or source_type or practice or eligibility != "all"):
            def keep(j: dict[str, Any]) -> bool:
                pj = present_job(j, kind="law")
                if not _matches_eligibility(pj, eligibility):
                    return False
                if firm_tiers and pj["firm_tier"] not in firm_tiers:
                    return False
                if opp_types and pj["opportunity_type"] not in opp_types:
                    return False
                if source_type and pj["source_type"] != source_type:
                    return False
                return not practice or _matches_practice(pj, practice)

            jobs = [j for j in jobs if keep(j)]
        if sort == "salary":
            jobs.sort(key=_sort_key_salary)
        elif sort == "newest":
            jobs.sort(key=_sort_key_newest, reverse=True)
        total = len(jobs)
        page = jobs[offset : offset + limit]
        tailored = self._tailored_job_ids()
        out = [self._present(j, tailored) for j in page]
        body: dict[str, Any] = {
            "available": True,
            "profile": self.profile_id,
            "kind": self.kind,
            "jobs": out,
            "count": len(out),
            "total": total,
            "limit": limit,
            "offset": offset,
            "sort": sort,
        }
        if self.kind == "law":
            body["eligibility"] = eligibility
        return 200, body

    def _last_poll_at(self) -> str | None:
        try:
            conn = self._ro_conn()
            if conn is None:
                return None
            with closing(conn):
                row = conn.execute("SELECT MAX(last_polled_at) FROM companies WHERE blocked = 0").fetchone()
                return row[0] if row and row[0] else None
        except sqlite3.Error:
            return None

    def stats(self) -> tuple[int, Any]:
        b = self.bridge()
        st = b.get_stats()
        jobs = st.get("jobs") or {}
        comps = st.get("companies") or {}
        tiers_raw = st.get("jobs_by_comp_tier") or {}
        funnel = {s: 0 for s in API_STATUSES}
        for db_s, cnt in (st.get("jobs_by_status") or {}).items():
            api_s = DB_TO_API_STATUS.get(str(db_s))
            if api_s:
                funnel[api_s] += int(cnt or 0)
        top = jobs.get("comp_aligned_top")
        if top is None:
            top = jobs.get("top_matches", st.get("top_matches"))
        out = {
            "available": True,
            "profile": self.profile_id,
            "kind": self.kind,
            "total": int(jobs.get("total") or 0),
            "india_eligible": int(jobs.get("india_eligible") or 0),
            "comp_aligned": int(jobs.get("comp_aligned") or 0),
            "top_matches": int(top or 0),
            "jd_salary_count": int(jobs.get("jd_salary_count") or 0),
            "tiers": {t: int(tiers_raw.get(t) or 0) for t in COMP_TIERS},
            "status_funnel": funnel,
            "last_poll_at": self._last_poll_at(),
            "active_companies": int(comps.get("active") or 0),
            "blocked_companies": int(comps.get("blocked") or 0),
            "comp_floor": st.get("comp_floor") or {},
            "poll": self.poll_state(),
        }
        if self.kind == "law":
            for key in ("by_firm_tier", "by_opportunity_type", "by_source_type"):
                out[key] = _int_map(st.get(key, jobs.get(key)), canon=True)
            by_elig = _int_map(st.get("by_eligibility"))
            out["by_eligibility"] = {k: by_elig[k] for k in ELIGIBILITY_FILTERS if k in by_elig}
            meta = st.get("profile_meta")
            out["profile_meta"] = meta if isinstance(meta, dict) else {}
        return 200, out

    def _resume_entry(self, job_id: int, r: dict[str, Any]) -> dict[str, Any] | None:
        pdf = os.path.realpath(str(r.get("pdf_path") or ""))
        if not (pdf.endswith(".pdf") and _within(pdf, self.resumes_dir()) and os.path.isfile(pdf)):
            return None
        rid = int(r.get("id") or 0)
        return {
            "id": rid,
            "page_count": int(r.get("page_count") or 1),
            "tailor_notes": r.get("tailor_notes") or "",
            "created_at": r.get("created_at"),
            "pdf_url": self._pdf_url(job_id, rid),
            "pdf_name": os.path.basename(pdf),
        }

    def _outreach_bodies(self, job_id: int) -> dict[int, str]:
        try:
            conn = self._ro_conn()
            if conn is None:
                return {}
            with closing(conn):
                rows = conn.execute("SELECT id, body FROM outreach WHERE job_id = ?", (job_id,)).fetchall()
                return {int(r["id"]): r["body"] or "" for r in rows}
        except sqlite3.Error:
            return {}

    def job_detail(self, job_id: int) -> tuple[int, Any]:
        b = self.bridge()
        job = b.get_job(job_id)
        if not job:
            return 404, {"error": f"job {job_id} not found"}
        resumes = [e for e in (self._resume_entry(job_id, r) for r in job.get("resumes") or []) if e]
        bodies = self._outreach_bodies(job_id) if job.get("outreach") else {}
        outreach = []
        for o in job.get("outreach") or []:
            oid = int(o.get("id") or 0)
            outreach.append({
                "id": oid,
                "step": o.get("step"),
                "status": o.get("status"),
                "subject": o.get("subject") or "",
                "body": bodies.get(oid, ""),
                "recipient_name": o.get("recipient_name"),
                "recipient_email": o.get("recipient_email"),
                "role_type": o.get("role_type"),
                "verify_status": o.get("verify_status"),
                "gmail_draft_id": o.get("gmail_draft_id"),
                "created_at": o.get("created_at"),
                "followup_due_at": o.get("followup_due_at"),
            })
        similar = []
        for s in job.get("similar_reqs") or []:
            sd = dict(s)
            sd["status"] = DB_TO_API_STATUS.get(str(sd.get("status") or "new"), sd.get("status"))
            similar.append(sd)
        out = self._present(job, {job_id} if resumes else set())
        out["profile"] = self.profile_id
        out["kind"] = self.kind
        out["jd_text"] = str(job.get("jd_text") or "")
        out["similar_reqs"] = similar
        out["resumes"] = resumes
        out["latest_pdf"] = (
            {
                "resume_id": resumes[0]["id"],
                "pdf_url": resumes[0]["pdf_url"],
                "pdf_name": resumes[0]["pdf_name"],
                "page_count": resumes[0]["page_count"],
                "created_at": resumes[0]["created_at"],
            }
            if resumes
            else None
        )
        out["outreach"] = outreach
        return 200, out

    def pdf_file(self, job_id: int, resume_id: str | None) -> tuple[int, Any]:
        """Return (200, (abs_path, filename)) or (code, {"error": ...}) for the tailored PDF."""
        try:
            self.bridge()
        except JobsUnavailable as e:
            return 503, {"error": str(e), "available": False}
        rid = None
        if resume_id:
            if not resume_id.isdigit():
                return 400, {"error": "resume_id must be an integer"}
            rid = int(resume_id)
        try:
            conn = self._ro_conn()
            if conn is None:
                return 404, {"error": "no tailored PDF for this job"}
            with closing(conn):
                if rid is None:
                    row = conn.execute(
                        "SELECT pdf_path FROM resumes WHERE job_id = ? ORDER BY id DESC LIMIT 1", (job_id,)
                    ).fetchone()
                else:
                    row = conn.execute(
                        "SELECT pdf_path FROM resumes WHERE job_id = ? AND id = ?", (job_id, rid)
                    ).fetchone()
        except sqlite3.Error as e:
            return 500, {"error": f"jobs db error: {e}"}
        if not row or not row[0]:
            return 404, {"error": "no tailored PDF for this job"}
        root = self.resumes_dir()
        pdf = os.path.realpath(str(row[0]))
        if not pdf.lower().endswith(".pdf") or not _within(pdf, root):
            return 403, {"error": "PDF path outside the resumes directory"}
        if not os.path.isfile(pdf):
            return 404, {"error": "tailored PDF file is missing"}
        if os.path.getsize(pdf) > MAX_PDF_BYTES:
            return 413, {"error": "PDF too large"}
        return 200, (pdf, os.path.basename(pdf))

    # ------------------------------------------------------------ writes

    def update_status(self, job_id: int, body: dict[str, Any]) -> tuple[int, Any]:
        b = self.bridge()
        status = str(body.get("status") or "").strip().lower()
        if status not in API_STATUSES:
            return 400, {"error": f"status must be one of {', '.join(API_STATUSES)}"}
        cur = b.get_job(job_id)
        if not cur:
            return 404, {"error": f"job {job_id} not found"}
        db_status = API_TO_DB_STATUS[status]
        # "saved" on an already-tailored job keeps the richer engine state.
        if status == "saved" and cur.get("status") == "tailored":
            db_status = "tailored"
        try:
            res = b.update_status(job_id, db_status)
        except ValueError as e:
            return 400, {"error": str(e)}
        job = res.get("job")
        out = self._present(job, self._tailored_job_ids()) if job else None
        self._emit({"type": "job_updated", "job_id": job_id, "status": status})
        return 200, {"ok": True, "job_id": job_id, "status": status, "job": out}

    def tailor(self, job_id: int, body: dict[str, Any]) -> tuple[int, Any]:
        b = self.bridge()
        track = str(body.get("track") or "auto").strip().lower()
        if not _TRACK_RE.fullmatch(track):
            return 400, {"error": "invalid track"}
        if not self._tailor_lock.acquire(timeout=TAILOR_LOCK_TIMEOUT_SEC):
            return 409, {"error": "another tailoring run is still in progress"}
        try:
            res = _call_compat(b.tailor_job, job_id, track=track)
        except self._err_cls("BlockedEmployerError") as e:
            return 409, {"error": str(e)}
        except ValueError as e:
            msg = str(e)
            return (404 if "not found" in msg.lower() else 400), {"error": msg}
        except (RuntimeError, OSError) as e:
            return 500, {"error": f"tailoring failed: {e}"[:400]}
        finally:
            self._tailor_lock.release()
        pdf = os.path.realpath(str(res.get("pdf_path") or ""))
        if not (_within(pdf, self.resumes_dir()) and os.path.isfile(pdf)):
            return 500, {"error": "tailored PDF was not written inside the resumes directory"}
        rid = int(res.get("resume_record_id") or 0)
        self._emit({"type": "tailored", "job_id": job_id})
        return 200, {
            "ok": True,
            "job_id": job_id,
            "track": res.get("track"),
            "page_count": int(res.get("page_count") or 1),
            "tailor_notes": res.get("tailor_notes") or "",
            "resume_id": rid,
            "pdf_url": self._pdf_url(job_id, rid or None),
            "pdf_name": os.path.basename(pdf),
        }

    def draft_outreach(self, job_id: int, body: dict[str, Any]) -> tuple[int, Any]:
        b = self.bridge()
        name = str(body.get("recipient_name") or "").strip()
        email = str(body.get("recipient_email") or "").strip()
        role = str(body.get("role_type") or "").strip().lower()
        verify = str(body.get("verify_status") or "unverified").strip().lower()
        step = str(body.get("step") or "initial").strip().lower()
        if not name or len(name) > 120:
            return 400, {"error": "recipient_name is required (max 120 chars)"}
        if not _EMAIL_RE.fullmatch(email):
            return 400, {"error": "recipient_email is not a valid email address"}
        roles = ("hr", "partner", "recruiter") if self.kind == "law" else ("hm", "recruiter")
        if role not in roles:
            return 400, {"error": "role_type must be " + " or ".join(f"'{r}'" for r in roles)}
        if verify not in ("verified", "unverified", "risky", "catch_all", "invalid"):
            return 400, {"error": "invalid verify_status"}
        if step not in ("initial", "followup_1"):
            return 400, {"error": "step must be 'initial' or 'followup_1'"}
        payload = {
            "recipient_name": name,
            "recipient_email": email,
            "role_type": role,
            "recipient_title": str(body.get("recipient_title") or "")[:160],
            "linkedin_url": str(body.get("linkedin_url") or "")[:300],
            "verify_status": verify,
            "step": step,
            "custom_hook": (str(body.get("custom_hook")).strip()[:600] or None) if body.get("custom_hook") else None,
            # A Gmail *draft* only, and only when explicitly asked. Nothing here can send.
            "create_gmail_draft": _truthy(body.get("create_gmail_draft"), False),
        }
        try:
            res = b.draft_outreach(job_id, payload)
        except (self._err_cls("OutreachGuardError"), self._err_cls("BlockedEmployerError")) as e:
            return 409, {"error": str(e)}
        except self._err_cls("BudgetExceededError") as e:
            return 429, {"error": str(e)}
        except ValueError as e:
            msg = str(e)
            return (404 if "not found" in msg.lower() else 400), {"error": msg}
        except (RuntimeError, OSError) as e:
            return 500, {"error": f"draft failed: {e}"[:400]}
        out = {
            "ok": True,
            "outreach_id": res.get("outreach_id"),
            "job_id": job_id,
            "step": res.get("step"),
            "subject": res.get("subject") or "",
            "body": res.get("body") or "",
            "warning": res.get("warning"),
            "gmail_draft_id": res.get("gmail_draft_id"),
            "sent": False,
        }
        self._emit({"type": "job_updated", "job_id": job_id})
        return 200, out

    def block_company(self, body: dict[str, Any]) -> tuple[int, Any]:
        b = self.bridge()
        raw = str(body.get("domain") or "").strip().lower()
        raw = re.sub(r"^[a-z]+://", "", raw).split("/", 1)[0].removeprefix("www.")
        if not _DOMAIN_RE.fullmatch(raw):
            return 400, {"error": "domain must look like example.com"}
        reason = str(body.get("reason") or "Blocked from PC Control").strip()[:200]
        res = b.block_company(raw, reason=reason)
        self._emit({"type": "company_blocked", "domain": res.get("domain") or raw})
        return 200, {
            "ok": True,
            "domain": res.get("domain") or raw,
            "reason": reason,
            "skipped_jobs": int(res.get("skipped_jobs") or 0),
        }

    def poll_state(self) -> dict[str, Any]:
        with self._state_lock:
            return dict(self._poll_state)

    def _set_poll_state(self, **kw: Any) -> None:
        with self._state_lock:
            self._poll_state.update(kw)

    def start_poll(self, body: dict[str, Any]) -> tuple[int, Any]:
        b = self.bridge()
        opts: dict[str, Any] = {}
        ats = str(body.get("ats_type") or "").strip().lower()
        if ats and self.kind != "law":
            if ats not in ATS_TYPES:
                return 400, {"error": f"ats_type must be one of {', '.join(ATS_TYPES)}"}
            opts["ats_type"] = ats
        if self.kind == "law" and body.get("source_type"):
            src = _canon(body.get("source_type"))
            if src not in SOURCE_TYPES:
                return 400, {"error": "source_type must be live_posting or firm_portal"}
            opts["source_type"] = src
        dom = str(body.get("domain") or "").strip().lower()
        if dom:
            if not _DOMAIN_RE.fullmatch(dom):
                return 400, {"error": "invalid domain"}
            opts["domain"] = dom
        if body.get("limit_companies") is not None:
            try:
                opts["limit_companies"] = _int(body.get("limit_companies"), 0, 1, 1000)
            except ValueError as e:
                return 400, {"error": str(e)}

        if not self._poll_lock.acquire(blocking=False):
            return 202, {"ok": True, "started": False, "poll": self.poll_state()}
        self._set_poll_state(running=True, started_at=self._clock(), finished_at=None, error=None)
        self._emit({"type": "poll_started"})

        def run() -> None:
            try:
                res = _call_compat(b.trigger_poll, use_llm_score=False, **opts)
                errors = res.get("errors") or []
                summary = {k: v for k, v in res.items() if k != "errors"}
                summary["errors"] = [str(e)[:200] for e in errors[:10]]
                summary["error_count"] = len(errors)
                self._set_poll_state(running=False, finished_at=self._clock(), last_result=summary, error=None)
                ev = {"type": "poll_done"}
            except Exception as e:
                self._set_poll_state(running=False, finished_at=self._clock(), error=f"{type(e).__name__}: {e}"[:300])
                ev = {"type": "poll_failed"}
            finally:
                self._poll_lock.release()
            self._emit(ev)

        try:
            self._spawn(run)
        except Exception as e:
            self._set_poll_state(running=False, finished_at=self._clock(), error=f"could not start poll: {e}"[:300])
            self._poll_lock.release()
            return 500, {"error": "could not start poll"}
        return 202, {"ok": True, "started": True, "poll": self.poll_state()}

    def rescore(self) -> tuple[int, Any]:
        b = self.bridge()
        if not self._poll_lock.acquire(blocking=False):
            return 409, {"error": "an ATS poll is running; rescore after it finishes"}
        try:
            res = b.rescore_jobs()
        finally:
            self._poll_lock.release()
        self._emit({"type": "rescored"})
        return 200, res

    def sse_snapshot(self, _qparams: dict[str, Any] | None = None) -> tuple[str, dict[str, Any]]:
        return "jobs", {"type": "snapshot", "profile": self.profile_id, "poll": self.poll_state()}

    def profile_summary(self) -> dict[str, Any]:
        """One entry of GET /api/jobs/profiles; never raises."""
        p = self.profile
        entry: dict[str, Any] = {
            "id": p.id, "label": p.label, "subtitle": p.subtitle, "kind": p.kind,
            "available": False, "total": 0, "top_matches": 0,
        }
        try:
            code, st = self.stats()
        except JobsUnavailable as e:
            entry["error"] = str(e)
            return entry
        except Exception as e:  # a broken engine must not break the switcher
            entry["error"] = f"stats failed: {type(e).__name__}: {e}"[:300]
            entry["available"] = self.is_loaded()
            return entry
        if code == 200 and isinstance(st, dict):
            entry["available"] = True
            entry["total"] = int(st.get("total") or 0)
            entry["top_matches"] = int(st.get("top_matches") or 0)
            meta = st.get("profile_meta") if isinstance(st.get("profile_meta"), dict) else {}
            sub = _str_or_none(meta.get("subtitle"), 80)
            if sub:
                entry["subtitle"] = sub
            entry["poll"] = st.get("poll")
        return entry


class _NeverRaised(Exception):
    """Placeholder exception type used when the engine doesn't define an error class."""


class JobsRegistry:
    """Routes `/api/jobs/*` to one isolated `JobsService` per profile (`?profile=` / body `profile`)."""

    def __init__(
        self,
        services: dict[str, JobsService] | None = None,
        *,
        publish: Callable[[str, dict[str, Any]], Any] | None = None,
        profiles: tuple[JobsProfile, ...] = PROFILES,
        default: str = DEFAULT_PROFILE,
    ) -> None:
        if services is None:
            services = {p.id: JobsService(profile=p, publish=publish) for p in profiles}
        if default not in services:
            raise ValueError(f"default profile {default!r} has no service")
        self.services: dict[str, JobsService] = dict(services)
        self.default = default
        for svc in self.services.values():
            if svc._isolation_check is None:
                svc._isolation_check = self._check_isolation

    def _check_isolation(self, svc: JobsService, bridge: Any) -> None:
        """Refuse to activate a profile whose engine points at another loaded profile's DB/resumes."""
        db, resumes = svc.db_realpath(bridge), svc.resumes_dir(bridge)
        for other in self.services.values():
            if other is svc or not other.is_loaded():
                continue
            if other.db_realpath() == db:
                raise JobsUnavailable(f"profile {svc.profile_id} shares its jobs DB with {other.profile_id}")
            if other.resumes_dir() == resumes:
                raise JobsUnavailable(f"profile {svc.profile_id} shares its resumes dir with {other.profile_id}")

    def _active_principal(self) -> Any:
        if _auth_users_mod is None:
            return None
        return _auth_users_mod.get_current_principal()

    def _effective_default(self) -> str:
        p = self._active_principal()
        if p is not None and getattr(p, "job_profile", None):
            jp = str(p.job_profile).strip().lower()
            if jp in self.services:
                return jp
        return self.default

    def _check_principal_profile(
        self,
        qs: dict[str, list[str]] | None,
        body: dict[str, Any] | None = None,
        path: str | None = None,
    ) -> tuple[int, Any] | None:
        p = self._active_principal()
        if p is None or getattr(p, "is_admin", True):
            return None
        if _auth_users_mod is not None:
            ok, err = _auth_users_mod.check_jobs_profile_access(
                p,
                qs=qs,
                body=body,
                path=path,
                known_profiles=frozenset(self.services.keys()),
            )
            if not ok:
                return 403, {"error": err or "forbidden"}
        return None

    def service(self, profile_id: str | None = None) -> JobsService:
        return self.services[profile_id or self._effective_default()]

    def resolve(self, qs: dict[str, list[str]] | None, body: dict[str, Any] | None = None) -> JobsService | None:
        """Pick the service for a request; None means the profile id is unknown."""
        raw = _q(qs or {}, "profile")
        if raw is None and isinstance(body, dict) and body.get("profile") is not None:
            raw = str(body.get("profile")).strip() or None
        pid = (raw or self._effective_default()).strip().lower()
        if not _PROFILE_RE.fullmatch(pid):
            return None
        return self.services.get(pid)

    @staticmethod
    def _is_jobs_path(path: str) -> bool:
        return path == "/api/jobs" or path.startswith("/api/jobs/")

    def route_get(self, path: str, qs: dict[str, list[str]]) -> tuple[int, Any] | None:
        if not self._is_jobs_path(path):
            return None
        denied = self._check_principal_profile(qs, path=path)
        if denied is not None:
            return denied
        if path == "/api/jobs/profiles":
            return 200, self.profiles()
        svc = self.resolve(qs)
        if svc is None:
            return 400, {"error": "unknown profile"}
        return svc.route_get(path, qs)

    def route_post(
        self, path: str, body: dict[str, Any], qs: dict[str, list[str]] | None = None
    ) -> tuple[int, Any] | None:
        if not path.startswith("/api/jobs/"):
            return None
        denied = self._check_principal_profile(qs, body=body, path=path)
        if denied is not None:
            return denied
        svc = self.resolve(qs, body)
        if svc is None:
            return 400, {"error": "unknown profile"}
        return svc.route_post(path, body)

    match_pdf_path = staticmethod(JobsService.match_pdf_path)

    def pdf_file(
        self, job_id: int, resume_id: str | None, qs: dict[str, list[str]] | None = None
    ) -> tuple[int, Any]:
        denied = self._check_principal_profile(qs)
        if denied is not None:
            return denied
        svc = self.resolve(qs)
        if svc is None:
            return 400, {"error": "unknown profile"}
        return svc.pdf_file(job_id, resume_id)

    def profiles(self) -> dict[str, Any]:
        p = self._active_principal()
        if p is not None and not getattr(p, "is_admin", True):
            jp = self._effective_default()
            svc = self.services.get(jp)
            return {
                "default": jp,
                "profiles": [svc.profile_summary()] if svc is not None else [],
            }
        return {"default": self._effective_default(), "profiles": [svc.profile_summary() for svc in self.services.values()]}

    def sse_snapshot(self, qparams: dict[str, Any] | None = None) -> tuple[str, dict[str, Any]]:
        p = self._active_principal()
        if p is not None and not getattr(p, "is_admin", True):
            jp = self._effective_default()
            svc = self.service(jp)
            name, payload = svc.sse_snapshot(qparams)
            payload["polls"] = {jp: svc.poll_state()}
            return name, payload
        name, payload = self.service().sse_snapshot(qparams)
        payload["polls"] = {pid: svc.poll_state() for pid, svc in self.services.items()}
        return name, payload

    def spa_paths(self) -> frozenset[str]:
        """`/jobs`, `/pc/jobs` and their per-profile deep links, with and without trailing slash."""
        out = set()
        for base in ("/jobs", "/pc/jobs"):
            out.update((base, base + "/"))
            for pid in self.services:
                out.update((f"{base}/{pid}", f"{base}/{pid}/"))
        return frozenset(out)

    def known_profiles(self) -> frozenset[str]:
        return frozenset(self.services.keys())

    def resolve_job_for_chat(self, profile: str, job_id: int) -> dict[str, Any] | None:
        """Resolve the full authoritative job detail for chat prompt injection.

        Raises PermissionError if the current principal may not access `profile`.
        Raises ValueError if `profile` is unknown.
        Returns None if the job does not exist or the profile's engine is unavailable.
        """
        pid = str(profile or "").strip().lower()
        if not _PROFILE_RE.fullmatch(pid) or pid not in self.services:
            raise ValueError(f"unknown profile: {profile!r}")
        denied = self._check_principal_profile(None, body={"profile": pid})
        if denied is not None:
            _, err_body = denied
            msg = err_body.get("error") if isinstance(err_body, dict) else "forbidden"
            raise PermissionError(str(msg or "forbidden"))
        svc = self.services[pid]
        try:
            code, payload = svc.job_detail(int(job_id))
        except (JobsUnavailable, sqlite3.Error, OSError, RuntimeError, ValueError):
            return None
        if code == 200 and isinstance(payload, dict):
            return payload
        return None


# ------------------------------------------------------------ Chat context helpers

_ATTACHED_JOB_CLOSE_RE = re.compile(r"</\s*attached_job\b", re.IGNORECASE)


def _xml_escape_attr(value: Any) -> str:
    s = str(value or "").replace("&", "&amp;").replace('"', "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    return " ".join(s.split())


def _safe_http_url(raw: Any, limit: int = 500) -> str:
    if not isinstance(raw, str):
        return ""
    s = raw.strip()
    if s.startswith(("http://", "https://")):
        return s[:limit]
    return ""


def _sanitize_job_score(raw: Any) -> int | None:
    if raw is None or isinstance(raw, bool):
        return None
    try:
        val = float(raw)
    except (TypeError, ValueError):
        return None
    if val != val:  # NaN
        return None
    return max(0, min(100, int(round(val))))


def job_attachment_snapshot(
    detail: dict[str, Any] | None,
    *,
    profile: str,
    job_id: int,
    fallback: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Build compact display metadata for a chat job attachment, preferring live job detail."""
    fb = fallback if isinstance(fallback, dict) else {}
    d = detail if isinstance(detail, dict) else {}

    title = (
        _str_or_none(d.get("title"), 240)
        or _str_or_none(fb.get("title"), 240)
        or f"Job #{int(job_id)}"
    )
    company = (
        _str_or_none(d.get("company_name"), 160)
        or _str_or_none(d.get("company_domain"), 160)
        or _str_or_none(fb.get("company"), 160)
        or ""
    )
    location = (
        _str_or_none(d.get("location"), 160)
        or _str_or_none(fb.get("location"), 160)
        or ""
    )
    remote_type = (
        _str_or_none(d.get("remote_type"), 32)
        or _str_or_none(fb.get("remote_type"), 32)
    )
    if remote_type and remote_type.lower() == "unknown":
        remote_type = None
    salary = (
        _str_or_none(d.get("stipend_display"), 160)
        or _str_or_none(d.get("salary_display"), 160)
        or _str_or_none(fb.get("salary"), 160)
        or ""
    )
    score = _sanitize_job_score(d.get("fit_score"))
    if score is None:
        score = _sanitize_job_score(fb.get("score"))
    raw_status = _str_or_none(d.get("status"), 32) or _str_or_none(fb.get("status"), 32) or ""
    status = DB_TO_API_STATUS.get(raw_status.lower(), raw_status.lower()) if raw_status else ""
    url = _safe_http_url(d.get("apply_url")) or _safe_http_url(fb.get("url"))

    snap: dict[str, Any] = {
        "profile": str(profile).strip().lower(),
        "job_id": int(job_id),
        "title": title,
        "company": company,
        "location": location,
        "salary": salary,
        "status": status,
        "url": url,
    }
    if remote_type:
        snap["remote_type"] = remote_type
    if score is not None:
        snap["score"] = score
    return snap


def format_attached_job_prompt(
    snapshot: dict[str, Any],
    detail: dict[str, Any] | None = None,
    *,
    max_jd_chars: int = MAX_ATTACHED_JD_CHARS,
) -> str:
    """Format an attached job as a clean `<attached_job ...>...</attached_job>` prompt context block."""
    profile = str(snapshot.get("profile") or DEFAULT_PROFILE).strip().lower()
    job_id = int(snapshot.get("job_id") or 0)
    is_live = isinstance(detail, dict) and bool(detail)
    kind = str((detail or {}).get("kind") or (PROFILES_BY_ID[profile].kind if profile in PROFILES_BY_ID else "swe"))

    attrs = [
        f'profile="{_xml_escape_attr(profile)}"',
        f'job_id="{job_id}"',
        f'kind="{_xml_escape_attr(kind)}"',
        f'source="{"live" if is_live else "snapshot"}"',
    ]
    lines: list[str] = []

    if not is_live:
        lines.append(
            "Note: Live job record was unavailable or pruned from the jobs database; "
            "using the snapshot attached from the client."
        )
        if snapshot.get("company"):
            lines.append(f"Company: {snapshot['company']}")
        if snapshot.get("title"):
            lines.append(f"Title: {snapshot['title']}")
        loc_parts = [p for p in (snapshot.get("location"), snapshot.get("remote_type")) if p]
        if loc_parts:
            lines.append("Location: " + " · ".join(str(p) for p in loc_parts))
        if snapshot.get("salary"):
            lines.append(f"Compensation: {snapshot['salary']}")
        if snapshot.get("score") is not None:
            lines.append(f"Match Score: {snapshot['score']}/100")
        if snapshot.get("status"):
            lines.append(f"Status: {snapshot['status']}")
        if snapshot.get("url"):
            lines.append(f"Apply URL: {snapshot['url']}")
    else:
        d = detail
        comp_bits = [str(d.get("company_name") or snapshot.get("company") or "").strip()]
        domain = str(d.get("company_domain") or "").strip()
        extra_comp = []
        if domain and domain.lower() != comp_bits[0].lower():
            extra_comp.append(domain)
        if kind == "law" and d.get("firm_tier"):
            extra_comp.append(f"Firm tier: {d['firm_tier']}")
        elif d.get("company_tier") is not None:
            extra_comp.append(f"Tier {d['company_tier']}")
        comp_line = comp_bits[0] or domain
        if extra_comp and comp_line:
            comp_line = f"{comp_line} ({', '.join(extra_comp)})"
        if comp_line:
            lines.append(f"Company: {comp_line}")
        title = str(d.get("title") or snapshot.get("title") or "").strip()
        if title:
            lines.append(f"Title: {title}")
        dept = str(d.get("department") or "").strip()
        if dept:
            lines.append(f"Department: {dept}")

        loc_bits = []
        if d.get("location"):
            loc_bits.append(str(d["location"]).strip())
        rt = str(d.get("remote_type") or "").strip()
        if rt and rt != "unknown":
            loc_bits.append(f"work_mode={rt}")
        if kind != "law" and d.get("india_eligible") is not None:
            loc_bits.append(f"india_eligible={'yes' if d.get('india_eligible') else 'no'}")
        if loc_bits:
            lines.append("Location: " + " · ".join(loc_bits))

        comp_val = str(d.get("stipend_display") or d.get("salary_display") or snapshot.get("salary") or "").strip()
        comp_meta = []
        if d.get("salary_source"):
            comp_meta.append(str(d["salary_source"]))
        if kind != "law":
            if d.get("comp_tier"):
                comp_meta.append(f"Tier {d['comp_tier']}")
            if d.get("meets_comp_floor") is not None:
                comp_meta.append(f"meets_comp_floor={'yes' if d.get('meets_comp_floor') else 'no'}")
            if d.get("salary_min_lpa") is not None or d.get("salary_max_lpa") is not None:
                comp_meta.append(f"lpa={d.get('salary_min_lpa')}-{d.get('salary_max_lpa')}")
        if comp_val or comp_meta:
            label = "Stipend / Comp" if kind == "law" else "Compensation"
            suffix = f" ({', '.join(comp_meta)})" if comp_meta else ""
            lines.append(f"{label}: {comp_val or 'unspecified'}{suffix}")

        score = _sanitize_job_score(d.get("fit_score"))
        if score is not None:
            lines.append(f"Match Score: {score}/100")
        api_status = str(d.get("status") or snapshot.get("status") or "").strip()
        db_status = str(d.get("db_status") or "").strip()
        if api_status:
            st_line = f"{api_status} (db: {db_status})" if db_status and db_status != api_status else api_status
            lines.append(f"Status: {st_line}")

        src_bits = [
            str(x).strip()
            for x in (d.get("source_name"), d.get("source_type"), d.get("ats_type"), d.get("source"))
            if x and str(x).strip() and str(x).strip().lower() != "unknown"
        ]
        # Deduplicate while preserving order
        dedup_src = list(dict.fromkeys(src_bits))
        if dedup_src:
            lines.append("Source: " + " / ".join(dedup_src))

        apply_url = _safe_http_url(d.get("apply_url")) or _safe_http_url(snapshot.get("url"))
        if apply_url:
            lines.append(f"Apply URL: {apply_url}")

        # Law-specific metadata when present
        if d.get("opportunity_type"):
            lines.append(f"Opportunity Type: {d['opportunity_type']}")
        if d.get("eligibility_label"):
            elig_now = d.get("eligible_for_current_year")
            elig_suffix = "" if elig_now is None else f" (eligible_now={'yes' if elig_now == 1 else 'no'})"
            lines.append(f"Eligibility: {d['eligibility_label']}{elig_suffix}")
        if d.get("application_deadline"):
            lines.append(f"Application Deadline: {d['application_deadline']}")
        if d.get("target_months"):
            lines.append("Target Months: " + ", ".join(str(m) for m in d["target_months"]))
        if d.get("practice_areas"):
            lines.append("Practice Areas: " + ", ".join(str(p) for p in d["practice_areas"]))
        if d.get("contact_email"):
            lines.append(f"Contact Email: {d['contact_email']}")
        if d.get("prior_relationship"):
            lines.append(f"Prior Relationship: {d['prior_relationship']}")

        fit_notes = str(d.get("fit_notes") or "").strip()
        if fit_notes:
            lines.append(f"Fit Signals: {fit_notes}")

        comps = d.get("score_components")
        if isinstance(comps, list) and comps:
            parts = []
            for c in comps:
                if not isinstance(c, dict):
                    continue
                lbl = str(c.get("label") or c.get("key") or "").strip()
                val = c.get("value")
                hi = c.get("max")
                if lbl and val is not None:
                    parts.append(f"{lbl} {val}/{hi}" if hi is not None and hi > 0 else f"{lbl} {val}")
            if parts:
                lines.append("Score Breakdown: " + ", ".join(parts))

        skills = d.get("matched_skills") or []
        if skills:
            lines.append("Matched Skills: " + ", ".join(str(s) for s in skills[:24]))
        domains = d.get("matched_domains") or []
        if domains:
            lines.append("Matched Domains: " + ", ".join(str(x) for x in domains[:12]))
        if d.get("min_yoe") is not None:
            lines.append(f"Min YOE: {d['min_yoe']}+")
        if d.get("stretch_flag"):
            lines.append(f"Stretch Flag: {d['stretch_flag']}")

        user_notes = str(d.get("user_notes") or d.get("notes") or "").strip()
        if user_notes:
            lines.append(f"User Notes: {user_notes}")

        resumes = d.get("resumes") if isinstance(d.get("resumes"), list) else []
        if resumes:
            latest = resumes[0]
            r_name = str(latest.get("pdf_name") or "").strip()
            r_pages = latest.get("page_count")
            r_notes = str(latest.get("tailor_notes") or "").strip()
            r_summary = f"{r_name or 'tailored PDF'} ({r_pages or 1}p)"
            if r_notes:
                r_summary += f" — {r_notes[:300]}"
            lines.append(f"Tailored Resume: {r_summary}")

        outreach = d.get("outreach") if isinstance(d.get("outreach"), list) else []
        if outreach:
            o_parts = []
            for o in outreach[:3]:
                if not isinstance(o, dict):
                    continue
                step = o.get("step") or "initial"
                st = o.get("status") or "drafted"
                rcpt = o.get("recipient_name") or o.get("recipient_email") or "contact"
                o_parts.append(f"{step}:{st} ({rcpt})")
            if o_parts:
                lines.append(f"Outreach ({len(outreach)}): " + "; ".join(o_parts))

        sim_count = len(d.get("similar_reqs") or []) or int(d.get("similar_req_count") or 0)
        if sim_count > 0:
            lines.append(f"Similar Open Reqs at Company: {sim_count}")

        time_bits = []
        if d.get("posted_at"):
            time_bits.append(f"posted={d['posted_at']}")
        if d.get("discovered_at"):
            time_bits.append(f"discovered={d['discovered_at']}")
        if d.get("applied_at"):
            time_bits.append(f"applied={d['applied_at']}")
        if time_bits:
            lines.append("Timestamps: " + ", ".join(time_bits))

        jd_raw = str(d.get("jd_text") or "").strip()
        if jd_raw:
            if len(jd_raw) > max_jd_chars:
                jd_body = jd_raw[:max_jd_chars].rstrip() + "\n...[truncated]"
            else:
                jd_body = jd_raw
            lines.append("")
            lines.append("Job Description:")
            lines.append(jd_body)

    body = "\n".join(lines)
    body = _ATTACHED_JOB_CLOSE_RE.sub("&lt;/attached_job", body)
    return f"<attached_job {' '.join(attrs)}>\n{body}\n</attached_job>"
