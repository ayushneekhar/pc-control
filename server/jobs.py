"""Private `/pc/api/jobs/*` backend for PC Control, backed by the local $0 job-search engine.

The engine lives outside this repo (`~/agent/job-search/api_bridge.py`) and is imported lazily
from its file path so pc-api still boots (and every other route keeps working) if it is missing.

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
import os
import re
import sqlite3
import sys
import threading
import time
from contextlib import closing
from typing import Any, Callable

DEFAULT_JOB_SEARCH_DIR = os.path.join(os.path.expanduser("~"), "agent", "job-search")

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

DEFAULT_LIST_LIMIT = 50
MAX_LIST_LIMIT = 500
MAX_PDF_BYTES = 25 * 1024 * 1024
TAILOR_LOCK_TIMEOUT_SEC = 150
BRIDGE_RETRY_SEC = 30.0

_EMAIL_RE = re.compile(r"^[^@\s<>\"',;]{1,64}@[A-Za-z0-9.-]{1,253}\.[A-Za-z]{2,24}$")
_DOMAIN_RE = re.compile(r"^(?=.{3,253}$)[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?)+$")
_TRACK_RE = re.compile(r"^[a-z_]{1,24}$")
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


def score_components(breakdown: dict[str, Any] | None) -> list[dict[str, Any]]:
    bd = breakdown if isinstance(breakdown, dict) else {}
    out = []
    for key, label, lo, hi in SCORE_COMPONENTS:
        val = _num(bd.get(key))
        if val is None:
            continue
        out.append({"key": key, "label": label, "value": round(val, 1), "min": lo, "max": hi})
    return out


def present_job(job: dict[str, Any], *, tailored_ids: set[int] | frozenset[int] = frozenset()) -> dict[str, Any]:
    """Map an engine job dict to the API shape (API status vocabulary + derived display fields)."""
    out = dict(job)
    db_status = str(job.get("status") or "new")
    out["db_status"] = db_status
    out["status"] = DB_TO_API_STATUS.get(db_status, db_status)
    bd = job.get("score_breakdown") if isinstance(job.get("score_breakdown"), dict) else {}
    out["score_components"] = score_components(bd)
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
    return out


def _matches_remote(job: dict[str, Any], wanted: set[str]) -> bool:
    rt = str(job.get("remote_type") or "unknown")
    if rt in wanted:
        return True
    return "remote" in wanted and rt in ("remote_global", "remote_india")


def _matches_city(job: dict[str, Any], city: str) -> bool:
    loc = str(job.get("location") or "").lower()
    c = city.lower()
    if c in ("bengaluru", "bangalore", "blr"):
        return "bengaluru" in loc or "bangalore" in loc
    return c in loc


def _sort_key_salary(job: dict[str, Any]):
    mx = _num(job.get("salary_max_lpa")) or 0.0
    mn = _num(job.get("salary_min_lpa")) or 0.0
    return (-mx, -mn, -int(job.get("fit_score") or 0), int(job.get("id") or 0))


def _sort_key_newest(job: dict[str, Any]):
    ts = str(job.get("posted_at") or job.get("discovered_at") or "")
    return ts


class JobsService:
    """Request-level glue between pc-api and the job-search `api_bridge` module."""

    def __init__(
        self,
        *,
        job_search_dir: str | None = None,
        bridge_loader: Callable[[], Any] | None = None,
        publish: Callable[[str, dict[str, Any]], Any] | None = None,
        spawn: Callable[[Callable[[], None]], Any] | None = None,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self.job_search_dir = os.path.realpath(
            job_search_dir
            or (os.environ.get("PCAPI_JOB_SEARCH_DIR") or "").strip()
            or DEFAULT_JOB_SEARCH_DIR
        )
        self._bridge_loader = bridge_loader or self._load_bridge_from_file
        self._publish = publish
        self._spawn = spawn or (lambda fn: threading.Thread(target=fn, daemon=True, name="jobs-poll").start())
        self._clock = clock

        self._bridge: Any = None
        self._bridge_error: str | None = None
        self._bridge_failed_at = 0.0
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

    def _load_bridge_from_file(self) -> Any:
        path = os.path.join(self.job_search_dir, "api_bridge.py")
        if not os.path.isfile(path):
            raise JobsUnavailable(f"job-search engine not found at {path}")
        if self.job_search_dir not in sys.path:
            sys.path.insert(0, self.job_search_dir)
        spec = importlib.util.spec_from_file_location("job_search_api_bridge", path)
        if spec is None or spec.loader is None:
            raise JobsUnavailable("cannot load job-search api_bridge")
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod

    def bridge(self) -> Any:
        if self._bridge is not None:
            return self._bridge
        with self._bridge_lock:
            if self._bridge is not None:
                return self._bridge
            if self._bridge_error and self._clock() - self._bridge_failed_at < BRIDGE_RETRY_SEC:
                raise JobsUnavailable(self._bridge_error)
            try:
                self._bridge = self._bridge_loader()
                self._bridge_error = None
            except Exception as e:  # ImportError, SyntaxError, missing deps...
                self._bridge_error = f"job-search engine unavailable: {type(e).__name__}: {e}"[:300]
                self._bridge_failed_at = self._clock()
                raise JobsUnavailable(self._bridge_error) from e
            return self._bridge

    def _err_cls(self, name: str) -> type[BaseException]:
        cls = getattr(self._bridge, name, None) if self._bridge is not None else None
        return cls if isinstance(cls, type) and issubclass(cls, BaseException) else _NeverRaised

    def _db_path(self) -> str:
        p = getattr(self._bridge, "DEFAULT_DB_PATH", None) if self._bridge is not None else None
        return str(p) if p else os.path.join(self.job_search_dir, "jobs.db")

    def resumes_dir(self) -> str:
        p = getattr(self._bridge, "DEFAULT_RESUMES_DIR", None) if self._bridge is not None else None
        return os.path.realpath(str(p) if p else os.path.join(self.job_search_dir, "resumes"))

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
        payload = {**event, "poll": self.poll_state()}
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
        comp_aligned = _truthy(_q(qs, "comp_aligned"), True)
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

        res = b.list_jobs(
            {
                "limit": 0,  # 0 = everything; remote/city/sort/pagination happen below
                "offset": 0,
                "min_score": min_score,
                "comp_aligned": comp_aligned,
                "dedupe": dedupe,
                "statuses": db_statuses,
                "comp_tiers": tiers or None,
                "search": search,
            }
        )
        jobs = list(res.get("jobs") or [])
        if remote:
            jobs = [j for j in jobs if _matches_remote(j, remote)]
        if city:
            jobs = [j for j in jobs if _matches_city(j, city)]
        if sort == "salary":
            jobs.sort(key=_sort_key_salary)
        elif sort == "newest":
            jobs.sort(key=_sort_key_newest, reverse=True)
        total = len(jobs)
        page = jobs[offset : offset + limit]
        tailored = self._tailored_job_ids()
        out = [present_job(j, tailored_ids=tailored) for j in page]
        return 200, {
            "available": True,
            "jobs": out,
            "count": len(out),
            "total": total,
            "limit": limit,
            "offset": offset,
            "sort": sort,
        }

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
        return 200, {
            "available": True,
            "total": int(jobs.get("total") or 0),
            "india_eligible": int(jobs.get("india_eligible") or 0),
            "comp_aligned": int(jobs.get("comp_aligned") or 0),
            "top_matches": int(jobs.get("comp_aligned_top") or 0),
            "jd_salary_count": int(jobs.get("jd_salary_count") or 0),
            "tiers": {t: int(tiers_raw.get(t) or 0) for t in COMP_TIERS},
            "status_funnel": funnel,
            "last_poll_at": self._last_poll_at(),
            "active_companies": int(comps.get("active") or 0),
            "blocked_companies": int(comps.get("blocked") or 0),
            "comp_floor": st.get("comp_floor") or {},
            "poll": self.poll_state(),
        }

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
            "pdf_url": f"/pc/api/jobs/{job_id}/pdf?resume_id={rid}",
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
        out = present_job(job, tailored_ids={job_id} if resumes else set())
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
        out = present_job(job, tailored_ids=self._tailored_job_ids()) if job else None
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
            res = b.tailor_job(job_id, track=track)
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
            "pdf_url": f"/pc/api/jobs/{job_id}/pdf?resume_id={rid}" if rid else f"/pc/api/jobs/{job_id}/pdf",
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
        if role not in ("hm", "recruiter"):
            return 400, {"error": "role_type must be 'hm' or 'recruiter'"}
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
        if ats:
            if ats not in ATS_TYPES:
                return 400, {"error": f"ats_type must be one of {', '.join(ATS_TYPES)}"}
            opts["ats_type"] = ats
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
                res = b.trigger_poll(use_llm_score=False, **opts)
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
        return "jobs", {"type": "snapshot", "poll": self.poll_state()}


class _NeverRaised(Exception):
    """Placeholder exception type used when the engine doesn't define an error class."""
