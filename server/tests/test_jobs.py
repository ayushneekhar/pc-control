"""Tests for the private /pc/api/jobs/* backend (server/jobs.py + pcapi wiring).

The real job-search engine is replaced by an in-memory fake bridge plus a throwaway SQLite file,
so these tests never touch ~/agent/job-search/jobs.db, never run tectonic, and never hit an ATS.
"""
import json
import os
import sqlite3
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import jobs as jobs_mod  # noqa: E402
import pcapi  # noqa: E402


class BlockedEmployerError(RuntimeError):
    pass


class OutreachGuardError(RuntimeError):
    pass


class BudgetExceededError(RuntimeError):
    pass


def _job(jid, **kw):
    base = {
        "id": jid,
        "company_domain": kw.pop("domain", "acme.dev"),
        "company_name": kw.pop("company", "Acme"),
        "company_tier": 1,
        "title": kw.pop("title", f"Software Engineer {jid}"),
        "department": "Engineering",
        "location": kw.pop("location", "Bengaluru"),
        "remote_type": kw.pop("remote_type", "onsite"),
        "india_eligible": True,
        "apply_url": f"https://jobs.example.com/{jid}",
        "salary_display": kw.pop("salary_display", "Est. ₹80L–1.2Cr TC"),
        "salary_source": kw.pop("salary_source", "est"),
        "salary_min_lpa": kw.pop("salary_min_lpa", 80.0),
        "salary_max_lpa": kw.pop("salary_max_lpa", 120.0),
        "comp_tier": kw.pop("comp_tier", "A"),
        "meets_comp_floor": kw.pop("meets_comp_floor", True),
        "fit_score": kw.pop("fit_score", 80),
        "fit_notes": "Track: platform",
        "score_breakdown": kw.pop(
            "score_breakdown",
            {
                "role_level": 22.0,
                "stack_match": 30.0,
                "domain_synergy": 10,
                "location_priority": 15,
                "comp_adjustment": 8,
                "yoe_adjustment": 0,
                "scope_penalty": 0,
                "matched_skills": ["Python", "React"],
                "matched_domains": ["DevTools"],
                "stretch_flag": None,
                "min_yoe": 5,
            },
        ),
        "status": kw.pop("status", "new"),
        "similar_req_count": 0,
        "similar_job_ids": [],
        "posted_at": kw.pop("posted_at", "2026-11-01T00:00:00+00:00"),
        "discovered_at": "2026-12-01T00:00:00+00:00",
        "updated_at": "2026-12-01T00:00:00+00:00",
        "applied_at": None,
    }
    base.update(kw)
    return base


class FakeBridge:
    BlockedEmployerError = BlockedEmployerError
    OutreachGuardError = OutreachGuardError
    BudgetExceededError = BudgetExceededError

    def __init__(self, root):
        self.root = root
        self.DEFAULT_DB_PATH = os.path.join(root, "jobs.db")
        self.DEFAULT_RESUMES_DIR = os.path.join(root, "resumes")
        os.makedirs(self.DEFAULT_RESUMES_DIR, exist_ok=True)
        self.jobs = {
            1: _job(1, fit_score=92, salary_max_lpa=150.0, posted_at="2026-11-02T00:00:00+00:00"),
            2: _job(2, company="Globex", domain="globex.io", remote_type="remote_global", location="Remote",
                    fit_score=88, salary_max_lpa=200.0, comp_tier="S", salary_source="jd",
                    posted_at="2026-11-05T00:00:00+00:00"),
            3: _job(3, company="Initech", domain="initech.in", remote_type="remote_india", location="India (Remote)",
                    fit_score=76, salary_max_lpa=95.0, status="shortlisted", posted_at="2026-10-01T00:00:00+00:00"),
            4: _job(4, company="Umbrella", domain="umbrella.co", location="Bangalore, India", fit_score=70,
                    status="tailored", salary_max_lpa=None, salary_min_lpa=None),
        }
        self.calls = []
        self.poll_gate = None
        self.poll_result = {"ok": True, "companies_polled": 3, "jobs_inserted": 2, "jobs_updated": 1, "errors": ["x"]}
        self.tailor_exc = None
        self.outreach_exc = None
        conn = sqlite3.connect(self.DEFAULT_DB_PATH)
        conn.executescript(
            """
            CREATE TABLE companies (domain TEXT PRIMARY KEY, blocked INTEGER NOT NULL DEFAULT 0, last_polled_at TEXT);
            CREATE TABLE resumes (id INTEGER PRIMARY KEY, job_id INTEGER, tex_path TEXT, pdf_path TEXT,
                                  page_count INTEGER, tailor_notes TEXT, created_at TEXT);
            CREATE TABLE outreach (id INTEGER PRIMARY KEY, job_id INTEGER, body TEXT);
            INSERT INTO companies VALUES ('acme.dev', 0, '2026-12-16T06:00:00+00:00'),
                                         ('globex.io', 0, '2026-12-16T07:00:00+00:00'),
                                         ('rippling.com', 1, '2027-01-01T00:00:00+00:00');
            """
        )
        conn.commit()
        conn.close()

    # --- helpers for tests
    def add_resume(self, job_id, pdf_path, rid=None):
        conn = sqlite3.connect(self.DEFAULT_DB_PATH)
        cur = conn.execute(
            "INSERT INTO resumes (id, job_id, tex_path, pdf_path, page_count, tailor_notes, created_at) "
            "VALUES (?, ?, '', ?, 1, 'notes', '2026-12-16T00:00:00+00:00')",
            (rid, job_id, pdf_path),
        )
        conn.commit()
        conn.close()
        return cur.lastrowid

    # --- bridge API
    def list_jobs(self, filters):
        self.calls.append(("list_jobs", filters))
        statuses = filters.get("statuses")
        out = []
        for j in sorted(self.jobs.values(), key=lambda x: -x["fit_score"]):
            if statuses:
                if j["status"] not in statuses:
                    continue
            elif j["status"] == "skipped":
                continue
            if filters.get("comp_aligned") and not j["meets_comp_floor"]:
                continue
            if j["fit_score"] < filters.get("min_score", 0):
                continue
            if filters.get("comp_tiers") and j["comp_tier"] not in filters["comp_tiers"]:
                continue
            s = filters.get("search")
            if s and s.lower() not in (j["title"] + j["company_name"]).lower():
                continue
            out.append(dict(j))
        return {"jobs": out, "count": len(out), "total": len(out)}

    def get_job(self, job_id):
        j = self.jobs.get(int(job_id))
        if not j:
            return None
        conn = sqlite3.connect(self.DEFAULT_DB_PATH)
        conn.row_factory = sqlite3.Row
        resumes = [dict(r) for r in conn.execute(
            "SELECT id, tex_path, pdf_path, page_count, tailor_notes, created_at FROM resumes WHERE job_id = ? ORDER BY id DESC",
            (job_id,),
        ).fetchall()]
        outreach = [
            {"id": r["id"], "step": "initial", "status": "drafted", "subject": "Hi", "recipient_name": "Pat",
             "recipient_email": "pat@acme.dev", "role_type": "hm", "verify_status": "unverified",
             "gmail_draft_id": None, "created_at": "x", "followup_due_at": None}
            for r in conn.execute("SELECT id FROM outreach WHERE job_id = ?", (job_id,)).fetchall()
        ]
        conn.close()
        return {**j, "jd_text": "About the role\n\n• Build things.", "similar_reqs": [
            {"id": 99, "title": j["title"], "location": "Pune", "remote_type": "onsite", "apply_url": "u",
             "fit_score": 70, "status": "interview"}
        ], "resumes": resumes, "outreach": outreach}

    def update_status(self, job_id, status):
        self.calls.append(("update_status", job_id, status))
        if status not in ("new", "shortlisted", "skipped", "tailored", "applied", "interview", "rejected", "offer"):
            raise ValueError("bad status")
        self.jobs[job_id]["status"] = status
        return {"ok": True, "job_id": job_id, "status": status, "job": dict(self.jobs[job_id])}

    def block_company(self, domain, reason="User blocked"):
        self.calls.append(("block_company", domain, reason))
        return {"ok": True, "domain": domain, "reason": reason, "skipped_jobs": 2}

    def tailor_job(self, job_id, track="auto"):
        self.calls.append(("tailor_job", job_id, track))
        if self.tailor_exc:
            raise self.tailor_exc
        if int(job_id) not in self.jobs:
            raise ValueError(f"Job ID {job_id} not found in database.")
        pdf = os.path.join(self.DEFAULT_RESUMES_DIR, f"acme_{job_id}.pdf")
        with open(pdf, "wb") as f:
            f.write(b"%PDF-1.5\n%fake\n")
        rid = self.add_resume(job_id, pdf)
        return {"ok": True, "job_id": job_id, "track": "platform", "tex_path": pdf[:-4] + ".tex",
                "pdf_path": pdf, "page_count": 1, "tailor_notes": "reordered", "resume_record_id": rid}

    def draft_outreach(self, job_id, payload):
        self.calls.append(("draft_outreach", job_id, payload))
        if self.outreach_exc:
            raise self.outreach_exc
        return {"ok": True, "outreach_id": 7, "contact_id": 3, "job_id": job_id, "step": payload["step"],
                "subject": "Platform role", "body": "Hi Pat,", "preview_path": "/tmp/x.txt",
                "gmail_draft_id": None, "warning": "Dry-run preview only", "sent": False}

    def get_stats(self):
        return {
            "companies": {"active": 141, "blocked": 2},
            "jobs": {"total": 176, "india_eligible": 170, "comp_aligned": 107, "comp_aligned_top": 18, "jd_salary_count": 10},
            "jobs_by_comp_tier": {"S": 65, "A": 42, "B": 35, "C": 34},
            "jobs_by_status": {"new": 170, "shortlisted": 2, "tailored": 1, "interview": 1, "skipped": 2},
            "comp_floor": {"min_tc_lpa": 80.0},
        }

    def trigger_poll(self, **kw):
        self.calls.append(("trigger_poll", kw))
        if self.poll_gate is not None:
            self.poll_gate.wait(5)
        if isinstance(self.poll_result, Exception):
            raise self.poll_result
        return dict(self.poll_result)

    def rescore_jobs(self):
        self.calls.append(("rescore_jobs",))
        return {"ok": True, "rescored": 4, "comp_aligned": 3, "by_tier": {"S": 1, "A": 3, "B": 0, "C": 0}}


def _law_job(jid, **kw):
    bd = {
        "role_level": 20.0, "stack_match": 28.0, "domain_synergy": 18.0, "location_priority": 12.0,
        "comp_adjustment": 4.0, "yoe_adjustment": 2.0, "scope_penalty": 0.0,
        "matched_skills": kw.pop("matched_skills", ["Corporate M&A"]),
    }
    return _job(
        jid,
        domain=kw.pop("domain", "trilegal.com"),
        company=kw.pop("company", "Trilegal"),
        title=kw.pop("title", f"Law Intern {jid}"),
        location=kw.pop("location", "Mumbai"),
        meets_comp_floor=False,
        salary_display="",
        salary_min_lpa=None,
        salary_max_lpa=None,
        score_breakdown=bd,
        firm_tier=kw.pop("firm_tier", "Tier 1"),
        opportunity_type=kw.pop("opportunity_type", "internship"),
        source_type=kw.pop("source_type", "live_posting"),
        source_name=kw.pop("source_name", "Lawctopus"),
        practice_areas=kw.pop("practice_areas", ["Corporate", "M&A"]),
        application_deadline=kw.pop("application_deadline", "2027-01-15"),
        contact_email=kw.pop("contact_email", "internships@trilegal.com"),
        prior_relationship=kw.pop("prior_relationship", None),
        stipend_display=kw.pop("stipend_display", "₹25k / month"),
        target_months=kw.pop("target_months", ["May 2027"]),
        **kw,
    )


class FakeLawBridge(FakeBridge):
    """Same engine surface as the SWE fake, with law-shaped jobs and stats."""

    def __init__(self, root):
        super().__init__(root)
        self.jobs = {
            101: _law_job(101, prior_relationship={"firm": "Trilegal", "when": "Oct 2026"},
                          eligibility_stage="current_year", eligible_for_current_year=1,
                          eligibility_label="4th Yr · 2028 OK"),
            102: _law_job(102, company="SAM", domain="amsshardul.com", firm_tier="tier_1",
                          opportunity_type="assessment_internship", source_type="firm_portal",
                          source_name="Direct Portal", location="New Delhi", practice_areas="Disputes, Arbitration",
                          contact_email="not-an-email", fit_score=90,
                          eligibility_stage="penultimate_assessment", eligible_for_current_year=1,
                          eligibility_label="4th Yr → 2027 Assessment"),
            103: _law_job(103, company="Khaitan Legal Boutique", domain="boutique.law", firm_tier="Boutique",
                          opportunity_type="Fresher (A0)", location="Bengaluru", practice_areas=["IP", "Tech"],
                          stipend_display="A0 ₹12–15L", fit_score=70,
                          eligibility_stage="fresher_pqe", eligible_for_current_year=0,
                          eligibility_label="Graduates / Freshers"),
            104: _law_job(104, company="Infosys Legal", domain="infosys.com", firm_tier="in-house",
                          opportunity_type="inhouse", source_type="live", source_name="LawBhoomi",
                          location="Pune", practice_areas=[], matched_skills=["Contracts"], fit_score=60),
        }

    def get_stats(self):
        return {
            "companies": {"active": 40, "blocked": 0},
            "jobs": {"total": 4, "top_matches": 2},
            "jobs_by_status": {"new": 3, "shortlisted": 1},
            "by_firm_tier": {"Tier 1": 2, "boutique": 1, "in-house": 1},
            "by_opportunity_type": {"internship": 1, "assessment_internship": 1, "fresher": 1, "inhouse": 1},
            "by_source_type": {"live_posting": 3, "firm_portal": 1},
            "by_eligibility": {"my_year": 2, "internships": 2, "assessment": 1, "final_year": 2, "all": 4, "bogus": 9},
            "profile_meta": {"name": "Amrita Nandi", "subtitle": "Law · Tier 1/2 & Boutiques"},
        }

    def trigger_poll(self, *, source_type=None, domain=None):  # no use_llm_score / ats_type
        self.calls.append(("trigger_poll", {"source_type": source_type, "domain": domain}))
        return {"ok": True, "jobs_inserted": 1, "errors": []}

    def tailor_job(self, job_id):  # no `track` kwarg: _call_compat must drop it
        return super().tailor_job(job_id)


class JobsServiceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.bridge = FakeBridge(self.tmp.name)
        self.events = []
        self.svc = jobs_mod.JobsService(
            job_search_dir=self.tmp.name,
            bridge_loader=lambda: self.bridge,
            publish=lambda topic, payload: self.events.append((topic, payload)),
            spawn=lambda fn: fn(),  # run polls inline
        )

    def get(self, path, **qs):
        return self.svc.route_get(path, {k: [str(v)] for k, v in qs.items()})

    # ---------------------------------------------------------- list

    def test_list_defaults_and_shape(self):
        code, res = self.get("/api/jobs")
        self.assertEqual(code, 200)
        self.assertEqual(res["total"], 4)
        self.assertEqual([j["id"] for j in res["jobs"]], [1, 2, 3, 4])
        call = self.bridge.calls[0][1]
        self.assertTrue(call["comp_aligned"])
        self.assertTrue(call["dedupe"])
        self.assertEqual(call["limit"], 0)
        j = res["jobs"][0]
        for key in ("salary_display", "salary_source", "comp_tier", "meets_comp_floor", "score_components", "db_status"):
            self.assertIn(key, j)
        self.assertEqual(j["score_components"][0]["key"], "role_level")
        self.assertEqual(j["matched_skills"], ["Python", "React"])
        self.assertEqual(j["min_yoe"], 5)

    def test_status_vocabulary_mapping(self):
        code, res = self.get("/api/jobs")
        by_id = {j["id"]: j for j in res["jobs"]}
        self.assertEqual(by_id[3]["status"], "saved")
        self.assertEqual(by_id[3]["db_status"], "shortlisted")
        self.assertEqual(by_id[4]["status"], "saved")
        self.assertTrue(by_id[4]["has_tailored_pdf"])

        code, res = self.get("/api/jobs", status="saved")
        self.assertEqual(sorted(j["id"] for j in res["jobs"]), [3, 4])
        self.assertEqual(self.bridge.calls[-1][1]["statuses"], ["shortlisted", "tailored"])

        self.get("/api/jobs", status="interviewing,applied")
        self.assertEqual(self.bridge.calls[-1][1]["statuses"], ["interview", "applied"])

        self.get("/api/jobs", status="all")
        self.assertIn("skipped", self.bridge.calls[-1][1]["statuses"])

    def test_remote_city_and_tier_filters(self):
        _, res = self.get("/api/jobs", remote_type="remote")
        self.assertEqual(sorted(j["id"] for j in res["jobs"]), [2, 3])
        _, res = self.get("/api/jobs", remote_type="remote_global")
        self.assertEqual([j["id"] for j in res["jobs"]], [2])
        _, res = self.get("/api/jobs", city="bengaluru")
        self.assertEqual(sorted(j["id"] for j in res["jobs"]), [1, 4])  # Bangalore alias matches
        self.get("/api/jobs", comp_tier="s,a")
        self.assertEqual(self.bridge.calls[-1][1]["comp_tiers"], ["S", "A"])

    def test_sorts_and_pagination(self):
        _, res = self.get("/api/jobs", sort="salary")
        self.assertEqual([j["id"] for j in res["jobs"]], [2, 1, 3, 4])
        _, res = self.get("/api/jobs", sort="newest")
        self.assertEqual([j["id"] for j in res["jobs"]][:2], [2, 1])
        _, res = self.get("/api/jobs", limit=2, offset=1)
        self.assertEqual([j["id"] for j in res["jobs"]], [2, 3])
        self.assertEqual(res["total"], 4)
        self.assertEqual(res["count"], 2)

    def test_comp_aligned_false_and_min_score_pass_through(self):
        self.get("/api/jobs", comp_aligned="false", min_score=75, dedupe="0")
        call = self.bridge.calls[-1][1]
        self.assertFalse(call["comp_aligned"])
        self.assertFalse(call["dedupe"])
        self.assertEqual(call["min_score"], 75)

    def test_invalid_query_params_are_400(self):
        for qs in ({"sort": "random"}, {"status": "hired"}, {"comp_tier": "Z"}, {"remote_type": "moon"}, {"limit": "abc"}):
            code, res = self.get("/api/jobs", **qs)
            self.assertEqual(code, 400, qs)
            self.assertIn("error", res)

    # ---------------------------------------------------------- stats / detail

    def test_stats_funnel_and_last_poll(self):
        code, st = self.get("/api/jobs/stats")
        self.assertEqual(code, 200)
        self.assertEqual(st["comp_aligned"], 107)
        self.assertEqual(st["tiers"], {"S": 65, "A": 42, "B": 35, "C": 34})
        self.assertEqual(st["status_funnel"]["saved"], 3)
        self.assertEqual(st["status_funnel"]["interviewing"], 1)
        self.assertEqual(st["status_funnel"]["applied"], 0)
        # MAX over non-blocked companies only
        self.assertEqual(st["last_poll_at"], "2026-12-16T07:00:00+00:00")
        self.assertEqual(st["active_companies"], 141)
        self.assertFalse(st["poll"]["running"])

    def test_detail_includes_jd_pdf_and_outreach_bodies(self):
        pdf = os.path.join(self.bridge.DEFAULT_RESUMES_DIR, "acme_1.pdf")
        with open(pdf, "wb") as f:
            f.write(b"%PDF-1.5")
        rid = self.bridge.add_resume(1, pdf)
        # A resume row pointing outside resumes/ must be hidden from the payload
        outside = os.path.join(self.tmp.name, "evil.pdf")
        with open(outside, "wb") as f:
            f.write(b"%PDF")
        self.bridge.add_resume(1, outside)
        conn = sqlite3.connect(self.bridge.DEFAULT_DB_PATH)
        conn.execute("INSERT INTO outreach (id, job_id, body) VALUES (5, 1, 'Hello there')")
        conn.commit()
        conn.close()

        code, d = self.get("/api/jobs/1")
        self.assertEqual(code, 200)
        self.assertIn("Build things", d["jd_text"])
        self.assertEqual(len(d["resumes"]), 1)
        self.assertEqual(d["latest_pdf"]["resume_id"], rid)
        self.assertEqual(d["latest_pdf"]["pdf_url"], f"/pc/api/jobs/1/pdf?resume_id={rid}")
        self.assertNotIn("pdf_path", d["resumes"][0])
        self.assertEqual(d["outreach"][0]["body"], "Hello there")
        self.assertEqual(d["similar_reqs"][0]["status"], "interviewing")
        self.assertTrue(d["has_tailored_pdf"])

    def test_detail_404(self):
        code, _ = self.get("/api/jobs/12345")
        self.assertEqual(code, 404)
        code, _ = self.get("/api/jobs/abc")
        self.assertEqual(code, 404)

    # ---------------------------------------------------------- pdf confinement

    def test_pdf_served_only_from_resumes_dir(self):
        self.assertEqual(self.svc.pdf_file(1, None)[0], 404)
        good = os.path.join(self.bridge.DEFAULT_RESUMES_DIR, "acme_1.pdf")
        with open(good, "wb") as f:
            f.write(b"%PDF-1.5")
        rid = self.bridge.add_resume(1, good)
        code, (path, name) = self.svc.pdf_file(1, None)
        self.assertEqual(code, 200)
        self.assertEqual(name, "acme_1.pdf")
        self.assertEqual(self.svc.pdf_file(1, str(rid))[0], 200)
        self.assertEqual(self.svc.pdf_file(1, "abc")[0], 400)
        self.assertEqual(self.svc.pdf_file(2, str(rid))[0], 404)  # resume belongs to another job

        # Traversal via a crafted DB row
        traversal = os.path.join(self.bridge.DEFAULT_RESUMES_DIR, "..", "secret.pdf")
        with open(os.path.join(self.tmp.name, "secret.pdf"), "wb") as f:
            f.write(b"%PDF secret")
        self.bridge.add_resume(2, traversal)
        self.assertEqual(self.svc.pdf_file(2, None)[0], 403)

        # Symlink inside resumes/ escaping to an outside file
        os.symlink(os.path.join(self.tmp.name, "secret.pdf"), os.path.join(self.bridge.DEFAULT_RESUMES_DIR, "link.pdf"))
        self.bridge.add_resume(3, os.path.join(self.bridge.DEFAULT_RESUMES_DIR, "link.pdf"))
        self.assertEqual(self.svc.pdf_file(3, None)[0], 403)

        # Non-PDF extension inside resumes/
        tex = os.path.join(self.bridge.DEFAULT_RESUMES_DIR, "acme_4.tex")
        with open(tex, "w") as f:
            f.write("x")
        self.bridge.add_resume(4, tex)
        self.assertEqual(self.svc.pdf_file(4, None)[0], 403)

    def test_match_pdf_path(self):
        self.assertEqual(jobs_mod.JobsService.match_pdf_path("/api/jobs/12/pdf"), 12)
        self.assertIsNone(jobs_mod.JobsService.match_pdf_path("/api/jobs/12"))
        self.assertIsNone(jobs_mod.JobsService.match_pdf_path("/api/jobs/../pdf"))

    # ---------------------------------------------------------- writes

    def test_update_status_maps_and_publishes(self):
        code, res = self.svc.route_post("/api/jobs/1/status", {"status": "saved"})
        self.assertEqual(code, 200)
        self.assertEqual(self.bridge.calls[-1], ("update_status", 1, "shortlisted"))
        self.assertEqual(res["job"]["status"], "saved")
        self.assertEqual(self.events[-1][0], "jobs")
        self.assertEqual(self.events[-1][1]["type"], "job_updated")

        self.svc.route_post("/api/jobs/1/status", {"status": "interviewing"})
        self.assertEqual(self.bridge.calls[-1], ("update_status", 1, "interview"))

        # saving an already-tailored job keeps 'tailored'
        self.svc.route_post("/api/jobs/4/status", {"status": "saved"})
        self.assertEqual(self.bridge.calls[-1], ("update_status", 4, "tailored"))

    def test_update_status_validation(self):
        self.assertEqual(self.svc.route_post("/api/jobs/1/status", {"status": "hired"})[0], 400)
        self.assertEqual(self.svc.route_post("/api/jobs/1/status", {})[0], 400)
        self.assertEqual(self.svc.route_post("/api/jobs/999/status", {"status": "saved"})[0], 404)

    def test_tailor_returns_pdf_metadata(self):
        code, res = self.svc.route_post("/api/jobs/1/tailor", {})
        self.assertEqual(code, 200, res)
        self.assertEqual(res["pdf_name"], "acme_1.pdf")
        self.assertTrue(res["pdf_url"].startswith("/pc/api/jobs/1/pdf"))
        self.assertNotIn("pdf_path", res)
        self.assertEqual(self.bridge.calls[-1], ("tailor_job", 1, "auto"))
        self.assertEqual(self.events[-1][1]["type"], "tailored")

    def test_tailor_errors(self):
        self.assertEqual(self.svc.route_post("/api/jobs/1/tailor", {"track": "../../x"})[0], 400)
        self.assertEqual(self.svc.route_post("/api/jobs/999/tailor", {})[0], 404)
        self.bridge.tailor_exc = BlockedEmployerError("Refusing to tailor resume for blocked employer: rippling.com")
        self.assertEqual(self.svc.route_post("/api/jobs/1/tailor", {})[0], 409)
        self.bridge.tailor_exc = RuntimeError("Tailored resume must be strictly 1 page")
        code, res = self.svc.route_post("/api/jobs/1/tailor", {})
        self.assertEqual(code, 500)
        self.assertIn("1 page", res["error"])

    def test_draft_outreach_never_sends(self):
        body = {"recipient_name": "Pat Lee", "recipient_email": "pat@acme.dev", "role_type": "HM",
                "custom_hook": "  loved your talk  ", "send": True, "create_gmail_draft": False}
        code, res = self.svc.route_post("/api/jobs/1/draft-outreach", body)
        self.assertEqual(code, 200, res)
        self.assertFalse(res["sent"])
        self.assertEqual(res["subject"], "Platform role")
        payload = self.bridge.calls[-1][2]
        self.assertEqual(payload["role_type"], "hm")
        self.assertEqual(payload["custom_hook"], "loved your talk")
        self.assertFalse(payload["create_gmail_draft"])
        self.assertNotIn("send", payload)

    def test_draft_outreach_validation_and_guards(self):
        ok = {"recipient_name": "Pat", "recipient_email": "pat@acme.dev", "role_type": "recruiter"}
        self.assertEqual(self.svc.route_post("/api/jobs/1/draft-outreach", {**ok, "recipient_email": "nope"})[0], 400)
        self.assertEqual(self.svc.route_post("/api/jobs/1/draft-outreach", {**ok, "role_type": "ceo"})[0], 400)
        self.assertEqual(self.svc.route_post("/api/jobs/1/draft-outreach", {**ok, "recipient_name": ""})[0], 400)
        self.assertEqual(self.svc.route_post("/api/jobs/1/draft-outreach", {**ok, "step": "followup_2"})[0], 400)
        self.bridge.outreach_exc = OutreachGuardError("Duplicate outreach blocked")
        self.assertEqual(self.svc.route_post("/api/jobs/1/draft-outreach", ok)[0], 409)
        self.bridge.outreach_exc = BlockedEmployerError("Blocked employer guard")
        self.assertEqual(self.svc.route_post("/api/jobs/1/draft-outreach", ok)[0], 409)
        self.bridge.outreach_exc = BudgetExceededError("daily cap")
        self.assertEqual(self.svc.route_post("/api/jobs/1/draft-outreach", ok)[0], 429)

    def test_block_company_normalizes_and_validates(self):
        code, res = self.svc.route_post("/api/jobs/block-company", {"domain": "https://www.Acme.dev/careers"})
        self.assertEqual(code, 200)
        self.assertEqual(self.bridge.calls[-1][1], "acme.dev")
        self.assertEqual(res["skipped_jobs"], 2)
        self.assertEqual(self.events[-1][1]["type"], "company_blocked")
        for bad in ("", "localhost", "a b.com", "../etc"):
            self.assertEqual(self.svc.route_post("/api/jobs/block-company", {"domain": bad})[0], 400, bad)

    def test_poll_runs_and_publishes(self):
        code, res = self.svc.route_post("/api/jobs/poll", {})
        self.assertEqual(code, 202)
        self.assertTrue(res["started"])
        types = [e[1]["type"] for e in self.events]
        self.assertEqual(types, ["poll_started", "poll_done"])
        st = self.svc.poll_state()
        self.assertFalse(st["running"])
        self.assertEqual(st["last_result"]["jobs_inserted"], 2)
        self.assertEqual(st["last_result"]["error_count"], 1)
        self.assertFalse(self.bridge.calls[-1][1]["use_llm_score"])

    def test_poll_failure_is_reported(self):
        self.bridge.poll_result = RuntimeError("network down")
        self.svc.route_post("/api/jobs/poll", {})
        self.assertEqual(self.events[-1][1]["type"], "poll_failed")
        self.assertIn("network down", self.svc.poll_state()["error"])
        # Lock released: a second poll can start
        self.bridge.poll_result = {"ok": True, "errors": []}
        self.assertTrue(self.svc.route_post("/api/jobs/poll", {})[1]["started"])

    def test_poll_single_flight_and_rescore_conflict(self):
        threaded = jobs_mod.JobsService(
            job_search_dir=self.tmp.name,
            bridge_loader=lambda: self.bridge,
            publish=lambda t, p: self.events.append((t, p)),
        )
        self.bridge.poll_gate = threading.Event()
        code, first = threaded.route_post("/api/jobs/poll", {})
        self.assertTrue(first["started"])
        code, second = threaded.route_post("/api/jobs/poll", {})
        self.assertEqual(code, 202)
        self.assertFalse(second["started"])
        self.assertTrue(second["poll"]["running"])
        self.assertEqual(threaded.route_post("/api/jobs/rescore", {})[0], 409)
        self.bridge.poll_gate.set()
        for _ in range(100):
            if not threaded.poll_state()["running"]:
                break
            threading.Event().wait(0.02)
        self.assertFalse(threaded.poll_state()["running"])
        self.assertEqual(sum(1 for c in self.bridge.calls if c[0] == "trigger_poll"), 1)
        self.assertEqual(threaded.route_post("/api/jobs/rescore", {})[0], 200)

    def test_poll_option_validation(self):
        self.assertEqual(self.svc.route_post("/api/jobs/poll", {"ats_type": "workday"})[0], 400)
        self.assertEqual(self.svc.route_post("/api/jobs/poll", {"domain": "not a domain"})[0], 400)
        self.svc.route_post("/api/jobs/poll", {"ats_type": "ashby", "domain": "acme.dev"})
        self.assertEqual(self.bridge.calls[-1][1]["ats_type"], "ashby")
        self.assertEqual(self.bridge.calls[-1][1]["domain"], "acme.dev")

    def test_rescore(self):
        code, res = self.svc.route_post("/api/jobs/rescore", {})
        self.assertEqual(code, 200)
        self.assertEqual(res["rescored"], 4)
        self.assertEqual(self.events[-1][1]["type"], "rescored")

    def test_unavailable_engine_is_503_and_retries_later(self):
        now = [1000.0]
        attempts = []

        def loader():
            attempts.append(1)
            raise ImportError("No module named 'yaml'")

        svc = jobs_mod.JobsService(job_search_dir=self.tmp.name, bridge_loader=loader, clock=lambda: now[0])
        code, res = svc.route_get("/api/jobs", {})
        self.assertEqual(code, 503)
        self.assertFalse(res["available"])
        self.assertIn("yaml", res["error"])
        svc.route_get("/api/jobs/stats", {})
        self.assertEqual(len(attempts), 1)  # cached failure
        now[0] += jobs_mod.BRIDGE_RETRY_SEC + 1
        svc.route_post("/api/jobs/rescore", {})
        self.assertEqual(len(attempts), 2)
        self.assertEqual(svc.pdf_file(1, None)[0], 503)

    def test_missing_engine_dir(self):
        svc = jobs_mod.JobsService(job_search_dir=os.path.join(self.tmp.name, "nope"))
        code, res = svc.route_get("/api/jobs", {})
        self.assertEqual(code, 503)

    def test_unrelated_paths_fall_through(self):
        self.assertIsNone(self.svc.route_get("/api/jobsx", {}))
        self.assertIsNone(self.svc.route_get("/api/space", {}))
        self.assertIsNone(self.svc.route_post("/api/jobs", {}))
        self.assertEqual(self.svc.route_post("/api/jobs/1/apply", {})[0], 404)  # no auto-apply endpoint

    def test_sse_topic_registered(self):
        self.assertEqual(pcapi.event_bus_mod.parse_topics("jobs"), ["jobs"])
        name, payload = self.svc.sse_snapshot({})
        self.assertEqual(name, "jobs")
        self.assertEqual(payload["type"], "snapshot")


class JobsRegistryTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.swe_root = os.path.join(self.tmp.name, "swe")
        self.law_root = os.path.join(self.tmp.name, "law")
        os.makedirs(self.swe_root)
        os.makedirs(self.law_root)
        self.swe = FakeBridge(self.swe_root)
        self.law = FakeLawBridge(self.law_root)
        self.events = []
        pub = lambda t, p: self.events.append((t, p))  # noqa: E731
        self.reg = jobs_mod.JobsRegistry({
            "ayush": jobs_mod.JobsService(job_search_dir=self.swe_root, bridge_loader=lambda: self.swe,
                                          publish=pub, spawn=lambda fn: fn()),
            "amrita": jobs_mod.JobsService(profile="amrita", job_search_dir=self.law_root,
                                           bridge_loader=lambda: self.law, publish=pub, spawn=lambda fn: fn()),
        })

    def get(self, path, **qs):
        return self.reg.route_get(path, {k: [str(v)] for k, v in qs.items()})

    def test_default_registry_profiles(self):
        with mock.patch.dict(os.environ, {"PCAPI_JOB_SEARCH_DIR": "", "PCAPI_LAW_JOB_SEARCH_DIR": ""}):
            reg = jobs_mod.JobsRegistry()
        self.assertEqual(list(reg.services), ["ayush", "amrita"])
        self.assertEqual(reg.service().profile_id, "ayush")
        self.assertEqual(reg.service().job_search_dir, os.path.realpath(jobs_mod.DEFAULT_JOB_SEARCH_DIR))
        self.assertEqual(reg.service("amrita").job_search_dir, os.path.realpath(jobs_mod.DEFAULT_LAW_JOB_SEARCH_DIR))
        self.assertEqual(reg.service("amrita").kind, "law")
        self.assertEqual(reg.service("amrita").profile.subtitle, "Law · Intern & Fresher")
        self.assertEqual(reg.service("ayush").profile.subtitle, "SWE · ₹80L+ TC")

    def test_default_profile_is_ayush(self):
        code, res = self.get("/api/jobs")
        self.assertEqual(code, 200)
        self.assertEqual(res["profile"], "ayush")
        self.assertEqual([j["id"] for j in res["jobs"]], [1, 2, 3, 4])
        self.assertTrue(self.swe.calls[-1][1]["comp_aligned"])
        self.assertEqual(self.law.calls, [])

    def test_unknown_profile_is_400(self):
        for bad in ("bob", "../x", "AYUSH!"):
            code, res = self.get("/api/jobs", profile=bad)
            self.assertEqual(code, 400, bad)
            self.assertEqual(res, {"error": "unknown profile"})
        self.assertEqual(self.reg.route_post("/api/jobs/1/status", {"status": "saved", "profile": "bob"})[0], 400)
        self.assertEqual(self.reg.route_post("/api/jobs/poll", {}, {"profile": ["bob"]})[0], 400)
        self.assertEqual(self.reg.pdf_file(1, None, {"profile": ["bob"]})[0], 400)
        self.assertEqual(self.get("/api/jobs/stats", profile="AYUSH")[1]["profile"], "ayush")  # case-insensitive

    def test_law_list_defaults_and_fields(self):
        code, res = self.get("/api/jobs", profile="amrita")
        self.assertEqual(code, 200)
        self.assertEqual(res["profile"], "amrita")
        self.assertEqual(res["kind"], "law")
        self.assertFalse(self.law.calls[-1][1]["comp_aligned"])  # law never hides by SWE comp floor
        self.assertEqual(res["total"], 4)
        by_id = {j["id"]: j for j in res["jobs"]}
        j = by_id[101]
        self.assertEqual(j["firm_tier"], "tier1")
        self.assertEqual(j["opportunity_type"], "internship")
        self.assertEqual(j["source_type"], "live_posting")
        self.assertEqual(j["source_name"], "Lawctopus")
        self.assertEqual(j["practice_areas"], ["Corporate", "M&A"])
        self.assertEqual(j["application_deadline"], "2027-01-15")
        self.assertEqual(j["contact_email"], "internships@trilegal.com")
        self.assertEqual(j["prior_relationship"], "Trilegal · Oct 2026")
        self.assertEqual(j["stipend_display"], "₹25k / month")
        self.assertEqual(j["target_months"], ["May 2027"])
        labels = {c["key"]: c["label"] for c in j["score_components"]}
        self.assertEqual(labels["role_level"], "Role & stage")
        self.assertEqual(labels["stack_match"], "Practice fit")
        self.assertEqual(labels["domain_synergy"], "Firm prestige")
        self.assertEqual(labels["location_priority"], "Location")
        self.assertEqual(labels["comp_adjustment"], "Stipend / A0")
        self.assertEqual(labels["yoe_adjustment"], "Eligibility fit")
        prestige = next(c for c in j["score_components"] if c["key"] == "domain_synergy")
        self.assertGreaterEqual(prestige["max"], prestige["value"])  # range widened to fit
        # Normalisation of messy engine values
        self.assertEqual(by_id[102]["firm_tier"], "tier1")
        self.assertEqual(by_id[102]["practice_areas"], ["Disputes", "Arbitration"])
        self.assertIsNone(by_id[102]["contact_email"])  # invalid email dropped
        self.assertEqual(by_id[103]["opportunity_type"], "fresher")
        self.assertEqual(by_id[104]["firm_tier"], "inhouse")
        self.assertEqual(by_id[104]["source_type"], "live_posting")
        # explicit comp_aligned still honoured
        self.get("/api/jobs", profile="amrita", comp_aligned="true")
        self.assertTrue(self.law.calls[-1][1]["comp_aligned"])

    def test_swe_jobs_keep_shape_with_null_law_fields(self):
        _, res = self.get("/api/jobs")
        j = res["jobs"][0]
        self.assertEqual(j["score_components"][0]["label"], "Role & seniority")
        self.assertIsNone(j["firm_tier"])
        self.assertEqual(j["practice_areas"], [])
        self.assertIsNone(j["contact_email"])

    def test_law_filters(self):
        ids = lambda res: sorted(j["id"] for j in res[1]["jobs"])  # noqa: E731
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", firm_tier="tier1")), [101, 102])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", firm_tier="boutique,inhouse")), [103, 104])
        self.assertEqual(self.law.calls[-1][1]["firm_tier"], "boutique,inhouse")  # passed through to the engine
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", opportunity_type="assessment_internship")), [102])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", opportunity_type="fresher,inhouse")), [103, 104])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", source_type="firm_portal")), [102])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", source_type="live_posting")), [101, 103, 104])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", source_type="all")), [101, 102, 103, 104])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", practice="arbitration")), [102])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", practice="ip,contracts")), [103, 104])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", city="delhi ncr")), [102])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", city="bengaluru")), [103])
        for bad in ({"firm_tier": "tier9"}, {"opportunity_type": "partner"}, {"source_type": "rss"}):
            self.assertEqual(self.get("/api/jobs", profile="amrita", **bad)[0], 400, bad)
        # SWE profile ignores law filters entirely
        _, res = self.get("/api/jobs", firm_tier="tier9", source_type="rss")
        self.assertEqual(res["total"], 4)
        self.assertNotIn("firm_tier", self.swe.calls[-1][1])

    def test_law_eligibility_fields_and_filter(self):
        _, res = self.get("/api/jobs", profile="amrita")
        self.assertEqual(res["eligibility"], "all")
        by_id = {j["id"]: j for j in res["jobs"]}
        self.assertEqual(
            (by_id[101]["eligibility_stage"], by_id[101]["eligible_for_current_year"], by_id[101]["eligibility_label"]),
            ("current_year", 1, "4th Yr · 2028 OK"),
        )
        self.assertEqual(by_id[102]["eligibility_label"], "4th Yr → 2027 Assessment")
        self.assertEqual(by_id[103]["eligible_for_current_year"], 0)
        # 104 comes from an engine row without year data: fields stay null.
        self.assertIsNone(by_id[104]["eligibility_stage"])
        self.assertIsNone(by_id[104]["eligible_for_current_year"])
        self.assertIsNone(by_id[104]["eligibility_label"])
        self.assertNotIn("eligibility", self.law.calls[-1][1])  # "all" is not forwarded

        ids = lambda res: sorted(j["id"] for j in res[1]["jobs"])  # noqa: E731
        r = self.get("/api/jobs", profile="amrita", eligibility="my_year")
        self.assertEqual(ids(r), [101, 102])
        self.assertEqual(r[1]["eligibility"], "my_year")
        self.assertEqual(self.law.calls[-1][1]["eligibility"], "my_year")  # forwarded to the engine
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", eligibility="internships")), [101, 102])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", eligibility="assessment")), [102])
        # 104 (inhouse, no year data) falls back to opportunity_type and lands in final_year.
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", eligibility="final_year")), [103, 104])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", eligibility="final-year")), [103, 104])
        self.assertEqual(ids(self.get("/api/jobs", profile="amrita", eligibility="ALL")), [101, 102, 103, 104])
        self.assertEqual(self.get("/api/jobs", profile="amrita", eligibility="sophomore")[0], 400)

    def test_swe_ignores_eligibility(self):
        code, res = self.get("/api/jobs", eligibility="my_year")
        self.assertEqual(code, 200)
        self.assertEqual(res["total"], 4)
        self.assertNotIn("eligibility", res)
        self.assertNotIn("eligibility", self.swe.calls[-1][1])
        self.assertEqual(self.get("/api/jobs", eligibility="sophomore")[0], 200)  # never validated for SWE
        j = res["jobs"][0]
        self.assertIsNone(j["eligibility_stage"])
        self.assertIsNone(j["eligible_for_current_year"])
        self.assertIsNone(j["eligibility_label"])
        _, st = self.get("/api/jobs/stats")
        self.assertNotIn("by_eligibility", st)

    def test_law_stats_breakdowns(self):
        code, st = self.get("/api/jobs/stats", profile="amrita")
        self.assertEqual(code, 200)
        self.assertEqual(st["profile"], "amrita")
        self.assertEqual(st["kind"], "law")
        self.assertEqual(st["top_matches"], 2)
        self.assertEqual(st["by_firm_tier"], {"tier1": 2, "boutique": 1, "inhouse": 1})
        self.assertEqual(st["by_source_type"], {"live_posting": 3, "firm_portal": 1})
        self.assertEqual(st["by_opportunity_type"]["assessment_internship"], 1)
        self.assertEqual(st["profile_meta"]["name"], "Amrita Nandi")
        self.assertEqual(st["by_eligibility"], {"my_year": 2, "internships": 2, "assessment": 1, "final_year": 2, "all": 4})
        code, st = self.get("/api/jobs/stats")
        self.assertEqual((st["profile"], st["kind"]), ("ayush", "swe"))
        self.assertNotIn("by_firm_tier", st)

    def test_profiles_endpoint(self):
        code, res = self.get("/api/jobs/profiles", profile="bob")  # profile param ignored here
        self.assertEqual(code, 200)
        self.assertEqual(res["default"], "ayush")
        a, m = res["profiles"]
        self.assertEqual((a["id"], a["label"], a["kind"], a["available"]), ("ayush", "Ayush", "swe", True))
        self.assertEqual((a["subtitle"], a["total"], a["top_matches"]), ("SWE · ₹80L+ TC", 176, 18))
        self.assertEqual((m["id"], m["label"], m["kind"], m["available"]), ("amrita", "Amrita", "law", True))
        self.assertEqual(m["subtitle"], "Law · Tier 1/2 & Boutiques")  # engine profile_meta overrides
        self.assertEqual(m["total"], 4)

    def test_profiles_endpoint_with_missing_law_engine(self):
        missing = os.path.join(self.tmp.name, "law-not-built-yet")
        reg = jobs_mod.JobsRegistry({
            "ayush": self.reg.service("ayush"),
            "amrita": jobs_mod.JobsService(profile="amrita", job_search_dir=missing),
        })
        code, res = reg.route_get("/api/jobs/profiles", {})
        self.assertEqual(code, 200)
        self.assertTrue(res["profiles"][0]["available"])
        self.assertFalse(res["profiles"][1]["available"])
        self.assertEqual(res["profiles"][1]["subtitle"], "Law · Intern & Fresher")
        code, res = reg.route_get("/api/jobs", {"profile": ["amrita"]})
        self.assertEqual(code, 503)
        self.assertFalse(res["available"])
        self.assertEqual(reg.route_post("/api/jobs/poll", {"profile": "amrita"})[0], 503)
        self.assertEqual(reg.pdf_file(1, None, {"profile": ["amrita"]})[0], 503)
        # Ayush is unaffected
        self.assertEqual(reg.route_get("/api/jobs", {})[0], 200)

    def test_missing_engine_activates_as_soon_as_file_appears(self):
        root = os.path.join(self.tmp.name, "law-late")
        os.makedirs(root)
        svc = jobs_mod.JobsService(profile="amrita", job_search_dir=root, clock=lambda: 1000.0)
        self.assertEqual(svc.route_get("/api/jobs/stats", {})[0], 503)
        with open(os.path.join(root, "api_bridge.py"), "w") as f:
            f.write("def get_stats():\n    return {'jobs': {'total': 3}}\n")
        code, st = svc.route_get("/api/jobs/stats", {})  # same clock: no 30 s cooldown for a newly created file
        self.assertEqual(code, 200)
        self.assertEqual(st["total"], 3)

    def test_post_profile_from_query_or_body(self):
        self.reg.route_post("/api/jobs/101/status", {"status": "saved", "profile": "amrita"})
        self.assertEqual(self.law.calls[-1], ("update_status", 101, "shortlisted"))
        self.assertEqual(self.events[-1][1]["profile"], "amrita")
        self.reg.route_post("/api/jobs/102/status", {"status": "applied"}, {"profile": ["amrita"]})
        self.assertEqual(self.law.calls[-1], ("update_status", 102, "applied"))
        # query string wins over body
        self.reg.route_post("/api/jobs/1/status", {"status": "applied", "profile": "amrita"}, {"profile": ["ayush"]})
        self.assertEqual(self.swe.calls[-1], ("update_status", 1, "applied"))
        self.assertEqual(self.events[-1][1]["profile"], "ayush")
        self.assertEqual(self.reg.route_post("/api/jobs/1/status", {"status": "saved"}, {"profile": ["amrita"]})[0], 404)

    def test_law_detail_tailor_pdf_and_confinement(self):
        code, res = self.reg.route_post("/api/jobs/101/tailor", {}, {"profile": ["amrita"]})
        self.assertEqual(code, 200, res)
        self.assertEqual(res["pdf_url"], f"/pc/api/jobs/101/pdf?resume_id={res['resume_id']}&profile=amrita")
        self.assertEqual(self.events[-1][1], {**self.events[-1][1], "type": "tailored", "profile": "amrita"})
        code, d = self.get("/api/jobs/101", profile="amrita")
        self.assertEqual(code, 200)
        self.assertEqual(d["profile"], "amrita")
        self.assertTrue(d["latest_pdf"]["pdf_url"].endswith("&profile=amrita"))
        self.assertEqual(self.reg.pdf_file(101, None, {"profile": ["amrita"]})[0], 200)
        # The SWE profile has no job 101 PDF and can't reach the law resumes dir
        self.assertEqual(self.reg.pdf_file(101, None, {})[0], 404)
        # A SWE DB row pointing into the *law* resumes dir is outside ayush's confinement root
        law_pdf = os.path.join(self.law.DEFAULT_RESUMES_DIR, "acme_101.pdf")
        self.swe.add_resume(1, law_pdf)
        self.assertEqual(self.reg.pdf_file(1, None, {})[0], 403)
        # ...and vice versa
        swe_pdf = os.path.join(self.swe.DEFAULT_RESUMES_DIR, "acme_1.pdf")
        with open(swe_pdf, "wb") as f:
            f.write(b"%PDF-1.5")
        self.law.add_resume(103, swe_pdf)
        self.assertEqual(self.reg.pdf_file(103, None, {"profile": ["amrita"]})[0], 403)
        # ayush tailor URLs stay exactly as before (no profile param)
        code, res = self.reg.route_post("/api/jobs/1/tailor", {})
        self.assertEqual(res["pdf_url"], f"/pc/api/jobs/1/pdf?resume_id={res['resume_id']}")

    def test_law_outreach_roles(self):
        ok = {"recipient_name": "HR Team", "recipient_email": "internships@trilegal.com", "profile": "amrita"}
        self.assertEqual(self.reg.route_post("/api/jobs/101/draft-outreach", {**ok, "role_type": "hr"})[0], 200)
        self.assertEqual(self.reg.route_post("/api/jobs/101/draft-outreach", {**ok, "role_type": "partner"})[0], 200)
        self.assertEqual(self.reg.route_post("/api/jobs/101/draft-outreach", {**ok, "role_type": "hm"})[0], 400)
        swe = {**ok, "profile": "ayush", "role_type": "hr"}
        self.assertEqual(self.reg.route_post("/api/jobs/1/draft-outreach", swe)[0], 400)

    def test_poll_state_isolated_per_profile(self):
        code, res = self.reg.route_post("/api/jobs/poll", {"source_type": "firm_portal", "ats_type": "ashby"},
                                        {"profile": ["amrita"]})
        self.assertEqual(code, 202)
        self.assertTrue(res["started"])
        # law engine's trigger_poll has no use_llm_score/ats_type: dropped by signature, no TypeError
        self.assertEqual(self.law.calls[-1], ("trigger_poll", {"source_type": "firm_portal", "domain": None}))
        self.assertEqual([e[1]["profile"] for e in self.events], ["amrita", "amrita"])
        self.assertEqual(self.events[-1][1]["type"], "poll_done")
        self.assertIsNotNone(self.reg.service("amrita").poll_state()["finished_at"])
        self.assertIsNone(self.reg.service("ayush").poll_state()["finished_at"])
        self.assertFalse(any(c[0] == "trigger_poll" for c in self.swe.calls))
        _, snap = self.reg.sse_snapshot({})
        self.assertEqual(set(snap["polls"]), {"ayush", "amrita"})

    def test_single_flight_lock_is_per_profile(self):
        reg = jobs_mod.JobsRegistry({
            "ayush": jobs_mod.JobsService(job_search_dir=self.swe_root, bridge_loader=lambda: self.swe),
            "amrita": jobs_mod.JobsService(profile="amrita", job_search_dir=self.law_root,
                                           bridge_loader=lambda: self.law, spawn=lambda fn: fn()),
        })
        self.swe.poll_gate = threading.Event()
        self.assertTrue(reg.route_post("/api/jobs/poll", {})[1]["started"])
        # ayush is mid-poll; amrita can still poll and rescore
        self.assertTrue(reg.route_post("/api/jobs/poll", {"profile": "amrita"})[1]["started"])
        self.assertEqual(reg.route_post("/api/jobs/rescore", {"profile": "amrita"})[0], 200)
        self.assertEqual(reg.route_post("/api/jobs/rescore", {})[0], 409)
        self.swe.poll_gate.set()

    def test_shared_db_between_profiles_is_refused(self):
        reg = jobs_mod.JobsRegistry({
            "ayush": jobs_mod.JobsService(job_search_dir=self.swe_root, bridge_loader=lambda: self.swe),
            "amrita": jobs_mod.JobsService(profile="amrita", job_search_dir=self.law_root,
                                           bridge_loader=lambda: self.swe),
        })
        self.assertEqual(reg.route_get("/api/jobs", {})[0], 200)
        code, res = reg.route_get("/api/jobs", {"profile": ["amrita"]})
        self.assertEqual(code, 503)
        self.assertIn("shares its jobs DB", res["error"])

    def test_spa_paths(self):
        paths = self.reg.spa_paths()
        for p in ("/jobs", "/jobs/", "/pc/jobs", "/pc/jobs/", "/jobs/amrita", "/pc/jobs/amrita/", "/jobs/ayush"):
            self.assertIn(p, paths)
        self.assertNotIn("/jobs/bob", paths)


class EngineIsolationTests(unittest.TestCase):
    """Two real engines on disk with same-named sibling modules must not share them."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def _engine(self, name, tag):
        root = os.path.join(self.tmp.name, name)
        os.makedirs(root)
        with open(os.path.join(root, "db.py"), "w") as f:
            f.write(f"TAG = {tag!r}\n")
        with open(os.path.join(root, "api_bridge.py"), "w") as f:
            f.write(
                "import os\nfrom db import TAG\n"
                "DEFAULT_DB_PATH = os.path.join(os.path.dirname(__file__), 'jobs.db')\n"
                "def get_stats():\n    return {'jobs': {'total': 1}, 'tag': TAG}\n"
            )
        return root

    def test_same_named_siblings_stay_separate(self):
        a = self._engine("swe", "swe")
        b = self._engine("law", "law")
        path_before = list(sys.path)
        had_db = sys.modules.get("db")
        mod_a = jobs_mod.load_engine_isolated(a, "iso_test_a")
        mod_b = jobs_mod.load_engine_isolated(b, "iso_test_b")
        self.assertEqual(mod_a.get_stats()["tag"], "swe")
        self.assertEqual(mod_b.get_stats()["tag"], "law")
        self.assertEqual(sys.path, path_before)
        self.assertIs(sys.modules.get("db"), had_db)

    def test_registry_loads_real_engines(self):
        a = self._engine("swe", "swe")
        b = self._engine("law", "law")
        reg = jobs_mod.JobsRegistry({
            "ayush": jobs_mod.JobsService(job_search_dir=a),
            "amrita": jobs_mod.JobsService(profile="amrita", job_search_dir=b),
        })
        self.assertEqual(reg.service("ayush").bridge().get_stats()["tag"], "swe")
        self.assertEqual(reg.service("amrita").bridge().get_stats()["tag"], "law")
        self.assertNotEqual(reg.service("ayush").db_realpath(), reg.service("amrita").db_realpath())


class JobsHttpTests(unittest.TestCase):
    """End-to-end through pcapi.H: auth, JSON routes, PDF headers, and the /jobs SPA shell."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        ayush_root = os.path.join(self.tmp.name, "swe")
        law_root = os.path.join(self.tmp.name, "law")
        os.makedirs(ayush_root)
        os.makedirs(law_root)
        self.bridge = FakeBridge(ayush_root)
        self.law_bridge = FakeLawBridge(law_root)
        self.published = []
        svc = jobs_mod.JobsService(
            job_search_dir=ayush_root,
            bridge_loader=lambda: self.bridge,
            publish=lambda t, p: self.published.append((t, p)),
            spawn=lambda fn: fn(),
        )
        law_svc = jobs_mod.JobsService(
            profile="amrita",
            job_search_dir=law_root,
            bridge_loader=lambda: self.law_bridge,
            publish=lambda t, p: self.published.append((t, p)),
            spawn=lambda fn: fn(),
        )
        registry = jobs_mod.JobsRegistry({"ayush": svc, "amrita": law_svc})
        self.local_tok_file = os.path.join(self.tmp.name, "local-token")
        self.api_tok_file = os.path.join(self.tmp.name, "api-token")
        with open(self.api_tok_file, "w") as f:
            f.write("public-api-token\n")
        self.dist = os.path.join(self.tmp.name, "dist")
        os.makedirs(self.dist)
        with open(os.path.join(self.dist, "index.html"), "w") as f:
            f.write("<!doctype html><div id=root></div>")

        patches = [
            mock.patch.object(pcapi, "JOBS", registry),
            mock.patch.object(pcapi, "LOCAL_TOKEN_FILE", self.local_tok_file),
            mock.patch.object(pcapi, "API_TOKEN_FILE", self.api_tok_file),
            mock.patch.object(pcapi, "ALLOWED_LOGINS", {"owner@example.com"}),
            mock.patch.dict(os.environ, {"PCAPI_WATCH_WEB_DIST": self.dist}),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        os.environ.pop("PCAPI_API_TOKEN", None)
        self.local_tok = pcapi.local_token()

        self.srv = pcapi.Server(("127.0.0.1", 0), pcapi.H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        self.base = f"http://127.0.0.1:{self.srv.server_address[1]}"

    def _req(self, method, path, body=None, headers=None):
        data = json.dumps(body).encode() if body is not None else None
        hdrs = dict(headers or {})
        if data is not None:
            hdrs["Content-Type"] = "application/json"
        req = urllib.request.Request(self.base + path, data=data, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as e:
            raw = e.read()
            hdr = dict(e.headers) if e.headers else {}
            e.close()
            return e.code, hdr, raw

    def auth(self):
        return {"Authorization": f"Bearer {self.local_tok}"}

    def test_every_jobs_endpoint_requires_auth(self):
        endpoints = [
            ("GET", "/pc/api/jobs", None),
            ("GET", "/pc/api/jobs/stats", None),
            ("GET", "/pc/api/jobs/poll", None),
            ("GET", "/pc/api/jobs/1", None),
            ("GET", "/pc/api/jobs/1/pdf", None),
            ("POST", "/pc/api/jobs/1/status", {"status": "saved"}),
            ("POST", "/pc/api/jobs/1/tailor", {}),
            ("POST", "/pc/api/jobs/1/draft-outreach", {"recipient_name": "a", "recipient_email": "a@b.co", "role_type": "hm"}),
            ("POST", "/pc/api/jobs/block-company", {"domain": "acme.dev"}),
            ("POST", "/pc/api/jobs/poll", {}),
            ("POST", "/pc/api/jobs/rescore", {}),
        ]
        bad_headers = [
            {},
            {"Authorization": "Bearer wrong"},
            {"Tailscale-User-Login": "stranger@example.com"},
            {"X-Forwarded-For": "203.0.113.9", "Authorization": "Bearer wrong"},
        ]
        for method, path, body in endpoints:
            for hdrs in bad_headers:
                code, _, _ = self._req(method, path, body, hdrs)
                self.assertEqual(code, 403, (method, path, hdrs))
        self.assertEqual(self.bridge.calls, [])  # nothing reached the engine

    def test_authenticated_routes(self):
        code, _, raw = self._req("GET", "/pc/api/jobs?sort=salary&limit=2", headers=self.auth())
        self.assertEqual(code, 200)
        self.assertEqual([j["id"] for j in json.loads(raw)["jobs"]], [2, 1])

        cf = {"X-Forwarded-For": "203.0.113.9", "Authorization": "Bearer public-api-token"}
        code, _, raw = self._req("GET", "/pc/api/jobs/stats", headers=cf)
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(raw)["comp_aligned"], 107)

        ts = {"Tailscale-User-Login": "owner@example.com", "X-Forwarded-For": "100.64.0.2"}
        code, _, raw = self._req("POST", "/pc/api/jobs/2/status", {"status": "applied"}, headers=ts)
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(raw)["status"], "applied")
        self.assertEqual(self.published[-1][1]["type"], "job_updated")

    def test_tailor_then_pdf_headers(self):
        code, _, raw = self._req("POST", "/pc/api/jobs/1/tailor", {}, headers=self.auth())
        self.assertEqual(code, 200)
        pdf_url = json.loads(raw)["pdf_url"]
        code, hdrs, body = self._req("GET", pdf_url, headers=self.auth())
        self.assertEqual(code, 200)
        self.assertEqual(hdrs.get("Content-Type"), "application/pdf")
        self.assertEqual(hdrs.get("Content-Disposition"), 'inline; filename="acme_1.pdf"')
        self.assertEqual(hdrs.get("X-Content-Type-Options"), "nosniff")
        self.assertTrue(body.startswith(b"%PDF"))

        code, _, _ = self._req("GET", "/pc/api/jobs/2/pdf", headers=self.auth())
        self.assertEqual(code, 404)
        code, _, _ = self._req("GET", "/pc/api/jobs/1/pdf/../../../etc/passwd", headers=self.auth())
        self.assertIn(code, (400, 404))

    def test_jobs_spa_shell(self):
        for path in ("/jobs", "/jobs/", "/pc/jobs", "/pc/watch/jobs"):
            code, hdrs, body = self._req("GET", path)
            self.assertEqual(code, 200, path)
            self.assertIn("text/html", hdrs.get("Content-Type", ""))
            self.assertIn(b"id=root", body)
        code, _, _ = self._req("GET", "/jobs/../etc/passwd")
        self.assertNotEqual(code, 200)


    def test_amrita_http_routes(self):
        code, _, raw = self._req("GET", "/pc/api/jobs/profiles", headers=self.auth())
        self.assertEqual(code, 200)
        self.assertEqual([p["id"] for p in json.loads(raw)["profiles"]], ["ayush", "amrita"])
        code, _, _ = self._req("GET", "/pc/api/jobs/profiles")
        self.assertEqual(code, 403)

        code, _, raw = self._req("GET", "/pc/api/jobs?profile=amrita&firm_tier=tier1", headers=self.auth())
        self.assertEqual(code, 200)
        self.assertEqual(sorted(j["id"] for j in json.loads(raw)["jobs"]), [101, 102])
        code, _, raw = self._req("GET", "/pc/api/jobs?profile=nobody", headers=self.auth())
        self.assertEqual(code, 400)
        self.assertEqual(json.loads(raw), {"error": "unknown profile"})

        code, _, raw = self._req("POST", "/pc/api/jobs/101/status?profile=amrita", {"status": "saved"}, headers=self.auth())
        self.assertEqual(code, 200)
        self.assertEqual(self.published[-1][1]["profile"], "amrita")
        code, _, raw = self._req("POST", "/pc/api/jobs/102/status", {"status": "applied", "profile": "amrita"},
                                 headers=self.auth())
        self.assertEqual(code, 200)
        code, _, _ = self._req("POST", "/pc/api/jobs/poll?profile=nobody", {}, headers=self.auth())
        self.assertEqual(code, 400)

        code, _, raw = self._req("POST", "/pc/api/jobs/101/tailor?profile=amrita", {}, headers=self.auth())
        self.assertEqual(code, 200)
        pdf_url = json.loads(raw)["pdf_url"]
        self.assertIn("profile=amrita", pdf_url)
        code, hdrs, body = self._req("GET", pdf_url, headers=self.auth())
        self.assertEqual(code, 200)
        self.assertEqual(hdrs.get("Content-Type"), "application/pdf")
        # Same job id under the default profile does not exist there
        code, _, _ = self._req("GET", "/pc/api/jobs/101/pdf", headers=self.auth())
        self.assertEqual(code, 404)
        code, _, _ = self._req("GET", "/pc/api/jobs/101/pdf?profile=nobody", headers=self.auth())
        self.assertEqual(code, 400)
        code, _, _ = self._req("GET", "/pc/api/jobs/101/pdf?profile=amrita")
        self.assertEqual(code, 403)

    def test_profile_spa_shells(self):
        for path in ("/jobs/amrita", "/jobs/amrita/", "/pc/jobs/amrita", "/jobs/ayush", "/pc/jobs/ayush/"):
            code, hdrs, body = self._req("GET", path)
            self.assertEqual(code, 200, path)
            self.assertIn("text/html", hdrs.get("Content-Type", ""))
            self.assertIn(b"id=root", body)
        code, _, _ = self._req("GET", "/jobs/nobody")
        self.assertNotEqual(code, 200)


if __name__ == "__main__":
    unittest.main()
