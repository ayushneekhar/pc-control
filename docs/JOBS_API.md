# PC Control `/pc/api/jobs/*` contract (private, same auth as every other /pc/api route)

All responses are JSON unless noted. Errors: `{ "error": "message" }` with HTTP 400/404/409/429/503.
503 `{ "error": "...", "available": false }` means that profile's job-search engine could not be imported.

## Profiles
Every endpoint below takes `?profile=ayush|amrita` (POST endpoints also accept `"profile"` in the JSON body;
the query string wins). Omitted = `ayush`, so every pre-profile client keeps working unchanged.
Unknown id → 400 `{ "error": "unknown profile" }`.

| id | engine | kind | label | subtitle |
|---|---|---|---|---|
| `ayush` (default) | `~/agent/job-search/api_bridge.py` (`PCAPI_JOB_SEARCH_DIR`) | `swe` | Ayush | SWE · ₹80L+ TC |
| `amrita` | `~/agent/law-job-search/api_bridge.py` (`PCAPI_LAW_JOB_SEARCH_DIR`) | `law` | Amrita | Law · Intern & Fresher |

Each profile is a fully isolated `JobsService`: its own module import (sibling modules such as `db`/`scorer`
never leak between engines), SQLite DB, resumes-dir PDF confinement, tailor lock and single-flight poll state.
A profile whose engine file is missing answers 503 and activates on the first request after `api_bridge.py` appears.
pc-api refuses to activate a profile whose engine reports the same DB or resumes dir as another loaded profile.

- `GET /pc/api/jobs/profiles` →
  ```
  { "default": "ayush", "profiles": [
    { "id": "ayush", "label": "Ayush", "subtitle": "SWE · ₹80L+ TC", "kind": "swe", "available": true, "total": 176, "top_matches": 18, "poll": PollState },
    { "id": "amrita", "label": "Amrita", "subtitle": "Law · Tier 1/2 & Boutiques", "kind": "law", "available": false, "total": 0, "top_matches": 0, "error": "..." } ] }
  ```
  `subtitle` is overridden by the engine's `profile_meta.subtitle` when it provides one. `poll` only when available.

## Status vocabulary (API-level)
`new | saved | applied | interviewing | offer | rejected | skipped`
(DB "shortlisted"/"tailored" map to `saved`; DB "interview" maps to `interviewing`.)
Each job also carries `db_status` (raw engine status) — display `status`.

## JobSummary (list rows)
```
{
  "id": 9, "company_domain": "sarvam.ai", "company_name": "Sarvam AI", "company_tier": 1,
  "title": "Software Development Engineer 3, Samvaad", "department": "Engineering",
  "location": "Bengaluru", "remote_type": "onsite",          // remote_global | remote_india | onsite | hybrid | unknown
  "apply_url": "https://jobs.ashbyhq.com/...",
  "salary_display": "Est. ₹60–82L base · ₹82L–1.18Cr TC",   // ALWAYS show prominently
  "salary_source": "est",                                     // "jd" (verified, from JD) | "est" (estimate)
  "salary_min_lpa": 82.0, "salary_max_lpa": 118.0,            // nullable numbers (TC, lakhs per annum)
  "comp_tier": "A",                                           // S | A | B | C
  "meets_comp_floor": true,
  "fit_score": 95, "fit_notes": "Track: ... | Loc: ... | ...",
  "score_breakdown": { ...heterogeneous object, may be ignored by clients... },
  "score_components": [ { "key": "stack_match", "label": "Stack match", "value": 35.0, "max": 35.0, "min": 0.0 }, ... ],
  "matched_skills": ["TypeScript", "React"], "matched_domains": ["AI/Agentic Tooling"],
  "stretch_flag": "Stretch: 7+ YOE req" | null, "min_yoe": 5 | null,
  "status": "new", "db_status": "new",
  "similar_req_count": 0, "similar_job_ids": [],
  "has_tailored_pdf": false,
  "posted_at": "2026-11-04T11:59:46+00:00" | null, "discovered_at": "...", "updated_at": "...", "applied_at": null
}
```
Law fields (always present; `null` / `[]` on SWE jobs):
```
  "firm_tier": "tier1" | "tier2" | "boutique" | "inhouse" | null,
  "opportunity_type": "assessment_internship" | "internship" | "fresher" | "inhouse" | null,
  "source_type": "live_posting" | "firm_portal" | null,
  "source_name": "Lawctopus" | "LawBhoomi" | "Direct Portal" | null,
  "practice_areas": ["Corporate", "M&A"],
  "application_deadline": "2027-01-15" | null,
  "contact_email": "internships@firm.com" | null,          // only when it is a syntactically valid address
  "prior_relationship": "Trilegal · Oct 2026" | null,      // engine dicts are flattened to one display string
  "stipend_display": "₹25k / month" | "A0 ₹15–18L" | null,
  "target_months": ["May 2027"],
  "eligibility_stage": "current_year" | "penultimate_assessment" | "final_year_only" | "fresher_pqe" | null,
  "eligible_for_current_year": 1 | 0 | null,                // 1 = the candidate can apply in her current year
  "eligibility_label": "4th Yr · 2028 OK" | "4th Yr → 2027 Assessment" | "Final Yr Only (5th Yr)" | "Graduates / Freshers" | null
```
Engine values are normalised (`"Tier 1"`/`"tier_1"` → `tier1`, `"in-house"` → `inhouse`, `"A0"` → `fresher`, `"live"` → `live_posting`, `"portal"` → `firm_portal`).

`score_components` keys/labels (in order): role_level "Role & seniority" (0..23), stack_match "Stack match" (0..35),
domain_synergy "Domain synergy" (0..15), location_priority "Location" (0..15), comp_adjustment "Comp fit" (-35..12),
yoe_adjustment "YOE fit" (-20..2), scope_penalty "Scope" (-18..0). Values can be negative for the last three.
For `kind == "law"` the same keys are relabelled: role_level "Role & stage", stack_match "Practice fit",
domain_synergy "Firm prestige", location_priority "Location", comp_adjustment "Stipend / A0",
yoe_adjustment "Eligibility fit"; `min`/`max` widen to include the value.

## Endpoints
- `GET /pc/api/jobs?min_score=&comp_aligned=true&dedupe=true&status=&remote_type=&comp_tier=&search=&city=&limit=50&offset=0&sort=score`
  - `status`: one API status, CSV, or `all` (default excludes skipped). `remote_type`: `remote` (= global+india), `remote_global`, `remote_india`, `onsite`, `hybrid` (CSV ok).
  - `comp_tier`: CSV of S/A/B/C. `city`: substring; `bengaluru` also matches "bangalore". `sort`: `score` | `salary` | `newest`.
  - `city` aliases: `bengaluru`/`bangalore`, `mumbai`/`bombay`, `delhi ncr` (= Delhi, Gurugram/Gurgaon, Noida), `remote`.
  - Law-only filters (ignored for `ayush`; 400 on unknown values): `firm_tier` CSV of `tier1,tier2,boutique,inhouse`;
    `opportunity_type` CSV of `assessment_internship,internship,fresher,inhouse`; `source_type` `live_posting|firm_portal|all`;
    `practice` CSV of substrings matched against `practice_areas`, `matched_skills` and `title`;
    `eligibility` one of `my_year` (eligible_for_current_year = 1), `internships` (internship + assessment_internship),
    `assessment` (assessment_internship), `final_year` (stage final_year_only / fresher_pqe), `all` (default).
    Law responses echo `"eligibility": "<value>"`.
  - For `amrita`, `comp_aligned` defaults to `false` (no SWE comp floor hides law roles); pass `comp_aligned=true` to opt in.
  - Response: `{ "available": true, "profile": "ayush", "kind": "swe", "jobs": [JobSummary], "count": 25, "total": 107, "limit": 50, "offset": 0, "sort": "score" }`
- `GET /pc/api/jobs/stats` →
  ```
  { "available": true, "total": 176, "comp_aligned": 107, "india_eligible": 176, "top_matches": 18,
    "tiers": {"S": 65, "A": 42, "B": 35, "C": 34},
    "status_funnel": {"new": 175, "saved": 1, "applied": 0, "interviewing": 0, "offer": 0, "rejected": 0, "skipped": 0},
    "last_poll_at": "2026-12-16T06:50:59+00:00" | null, "active_companies": 141, "blocked_companies": 2,
    "comp_floor": {"min_tc_lpa": 80.0, ...},
    "profile": "ayush", "kind": "swe",
    "poll": PollState }
  ```
  Law adds `"by_firm_tier": {"tier1": 12, ...}`, `"by_opportunity_type": {"internship": 9, ...}`,
  `"by_source_type": {"live_posting": 30, "firm_portal": 14}` (keys normalised as above),
  `"by_eligibility": {"my_year": 150, "internships": 165, "assessment": 19, "final_year": 84, "all": 234}`
  (deduped open-board counts per `eligibility` filter; `{}` from engines without year data) and `"profile_meta": {...}`.
- `GET /pc/api/jobs/{id}` → JobSummary fields + `"profile"`, `"kind"`, `"jd_text": "..."` (plain text, may contain newlines / bullet glyphs),
  `"similar_reqs": [{id,title,location,remote_type,apply_url,fit_score,status}]`,
  `"resumes": [{id, page_count, tailor_notes, created_at, pdf_url, pdf_name}]` (newest first),
  `"latest_pdf": {resume_id, pdf_url, pdf_name, page_count, created_at} | null`,
  `"outreach": [{id, step, status, subject, body, recipient_name, recipient_email, role_type, verify_status, gmail_draft_id, created_at, followup_due_at}]`.
- `POST /pc/api/jobs/{id}/status` body `{ "status": "saved" }` → `{ "ok": true, "job_id": 9, "status": "saved", "job": JobSummary }`
- `POST /pc/api/jobs/{id}/tailor` body `{}` or `{ "track": "auto" }` → `{ "ok": true, "job_id": 9, "track": "platform", "page_count": 1, "tailor_notes": "...", "resume_id": 3, "pdf_url": "/pc/api/jobs/9/pdf", "pdf_name": "sarvam_ai_9.pdf" }` (takes a few seconds; use ≥90s timeout)
- `GET /pc/api/jobs/{id}/pdf[?resume_id=N][&profile=amrita]` → `application/pdf` bytes, `Content-Disposition: inline; filename="..."`. 404 if none.
- `POST /pc/api/jobs/{id}/draft-outreach` body `{ "recipient_name": "...", "recipient_email": "...", "role_type": "hm"|"recruiter", "recipient_title"?: "", "custom_hook"?: "", "verify_status"?: "unverified"|"verified", "create_gmail_draft"?: false }`
  (law profile: `role_type` is `"hr"` | `"partner"` | `"recruiter"`)
  → `{ "ok": true, "outreach_id": 1, "subject": "...", "body": "...", "warning": "..."|null, "gmail_draft_id": null, "sent": false }`  (NEVER sends)
- `POST /pc/api/jobs/block-company` body `{ "domain": "example.com", "reason"?: "..." }` → `{ "ok": true, "domain": "example.com", "skipped_jobs": 3 }`
- `POST /pc/api/jobs/poll` body `{}` (law: optional `"source_type": "live_posting"|"firm_portal"`; SWE: optional `"ats_type"`) → 202 `{ "ok": true, "started": true|false, "poll": PollState }` (`started:false` = one already running)
- `GET /pc/api/jobs/poll` → `{ "poll": PollState }`
  PollState = `{ "running": bool, "started_at": float|null (unix s), "finished_at": float|null, "last_result": {companies_polled, jobs_inserted, jobs_updated, companies_failed, ...}|null, "error": string|null }`
- `POST /pc/api/jobs/rescore` → `{ "ok": true, "rescored": 176, "comp_aligned": 107, "by_tier": {...} }` (409 while a poll runs)

## SSE
Unified bus `GET /pc/api/stream?topics=jobs`: event name `jobs`, data
`{ "type": "poll_started"|"poll_done"|"poll_failed"|"job_updated"|"rescored"|"company_blocked"|"tailored"|"snapshot", "profile": "ayush"|"amrita", "poll": PollState, "job_id"?: int, ... }`.
`poll` is that profile's state. The `snapshot` event carries the default profile's `poll` plus `"polls": {profile_id: PollState}`.
On a `jobs` event for the profile on screen, clients refresh list + stats (and detail if `job_id` matches); events for another profile can just badge.

## Desktop SPA
`/jobs`, `/pc/jobs` (Ayush) and `/jobs/{profile}`, `/pc/jobs/{profile}` serve the same shell; `?profile=amrita` also works.
