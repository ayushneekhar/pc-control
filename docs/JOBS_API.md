# PC Control `/pc/api/jobs/*` contract (private, same auth as every other /pc/api route)

All responses are JSON unless noted. Errors: `{ "error": "message" }` with HTTP 400/404/409/429/503.
503 `{ "error": "...", "available": false }` means the job-search engine could not be imported.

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
`score_components` keys/labels (in order): role_level "Role & seniority" (0..23), stack_match "Stack match" (0..35),
domain_synergy "Domain synergy" (0..15), location_priority "Location" (0..15), comp_adjustment "Comp fit" (-35..12),
yoe_adjustment "YOE fit" (-20..2), scope_penalty "Scope" (-18..0). Values can be negative for the last three.

## Endpoints
- `GET /pc/api/jobs?min_score=&comp_aligned=true&dedupe=true&status=&remote_type=&comp_tier=&search=&city=&limit=50&offset=0&sort=score`
  - `status`: one API status, CSV, or `all` (default excludes skipped). `remote_type`: `remote` (= global+india), `remote_global`, `remote_india`, `onsite`, `hybrid` (CSV ok).
  - `comp_tier`: CSV of S/A/B/C. `city`: substring; `bengaluru` also matches "bangalore". `sort`: `score` | `salary` | `newest`.
  - Response: `{ "available": true, "jobs": [JobSummary], "count": 25, "total": 107, "limit": 50, "offset": 0, "sort": "score" }`
- `GET /pc/api/jobs/stats` →
  ```
  { "available": true, "total": 176, "comp_aligned": 107, "india_eligible": 176, "top_matches": 18,
    "tiers": {"S": 65, "A": 42, "B": 35, "C": 34},
    "status_funnel": {"new": 175, "saved": 1, "applied": 0, "interviewing": 0, "offer": 0, "rejected": 0, "skipped": 0},
    "last_poll_at": "2026-12-16T06:50:59+00:00" | null, "active_companies": 141, "blocked_companies": 2,
    "comp_floor": {"min_tc_lpa": 80.0, ...},
    "poll": PollState }
  ```
- `GET /pc/api/jobs/{id}` → JobSummary fields + `"jd_text": "..."` (plain text, may contain newlines / bullet glyphs),
  `"similar_reqs": [{id,title,location,remote_type,apply_url,fit_score,status}]`,
  `"resumes": [{id, page_count, tailor_notes, created_at, pdf_url, pdf_name}]` (newest first),
  `"latest_pdf": {resume_id, pdf_url, pdf_name, page_count, created_at} | null`,
  `"outreach": [{id, step, status, subject, body, recipient_name, recipient_email, role_type, verify_status, gmail_draft_id, created_at, followup_due_at}]`.
- `POST /pc/api/jobs/{id}/status` body `{ "status": "saved" }` → `{ "ok": true, "job_id": 9, "status": "saved", "job": JobSummary }`
- `POST /pc/api/jobs/{id}/tailor` body `{}` or `{ "track": "auto" }` → `{ "ok": true, "job_id": 9, "track": "platform", "page_count": 1, "tailor_notes": "...", "resume_id": 3, "pdf_url": "/pc/api/jobs/9/pdf", "pdf_name": "sarvam_ai_9.pdf" }` (takes a few seconds; use ≥90s timeout)
- `GET /pc/api/jobs/{id}/pdf[?resume_id=N]` → `application/pdf` bytes, `Content-Disposition: inline; filename="..."`. 404 if none.
- `POST /pc/api/jobs/{id}/draft-outreach` body `{ "recipient_name": "...", "recipient_email": "...", "role_type": "hm"|"recruiter", "recipient_title"?: "", "custom_hook"?: "", "verify_status"?: "unverified"|"verified", "create_gmail_draft"?: false }`
  → `{ "ok": true, "outreach_id": 1, "subject": "...", "body": "...", "warning": "..."|null, "gmail_draft_id": null, "sent": false }`  (NEVER sends)
- `POST /pc/api/jobs/block-company` body `{ "domain": "example.com", "reason"?: "..." }` → `{ "ok": true, "domain": "example.com", "skipped_jobs": 3 }`
- `POST /pc/api/jobs/poll` body `{}` → 202 `{ "ok": true, "started": true|false, "poll": PollState }` (`started:false` = one already running)
- `GET /pc/api/jobs/poll` → `{ "poll": PollState }`
  PollState = `{ "running": bool, "started_at": float|null (unix s), "finished_at": float|null, "last_result": {companies_polled, jobs_inserted, jobs_updated, companies_failed, ...}|null, "error": string|null }`
- `POST /pc/api/jobs/rescore` → `{ "ok": true, "rescored": 176, "comp_aligned": 107, "by_tier": {...} }` (409 while a poll runs)

## SSE
Unified bus `GET /pc/api/stream?topics=jobs`: event name `jobs`, data
`{ "type": "poll_started"|"poll_done"|"poll_failed"|"job_updated"|"rescored"|"company_blocked"|"tailored"|"snapshot", "poll": PollState, "job_id"?: int, ... }`.
On any `jobs` event clients should refresh list + stats (and detail if `job_id` matches).
