import { ApiError, apiFetchJson, authHeaders } from './api';
import {
  DEFAULT_JOBS_PROFILE,
  type AnyJobsQuery,
  type DraftOutreachRequest,
  type DraftOutreachResponse,
  type FirmTier,
  type JobDetail,
  type JobsListResponse,
  type JobsProfileId,
  type JobsProfilesResponse,
  type JobsStats,
  type JobStatus,
  type JobSummary,
  type LawSourceType,
  type OpportunityType,
  type PollState,
  type TailorResponse,
} from '../types/jobs';

/** Append `profile=` to an API path (handles paths that already carry a query string). */
export function withProfile(path: string, profile: JobsProfileId = DEFAULT_JOBS_PROFILE): string {
  return `${path}${path.includes('?') ? '&' : '?'}profile=${encodeURIComponent(profile)}`;
}

export function buildJobsListPath(
  q: AnyJobsQuery,
  limit = 300,
  profile: JobsProfileId = DEFAULT_JOBS_PROFILE,
): string {
  const p = new URLSearchParams();
  p.set('profile', profile);
  if (q.kind === 'law') {
    // Never hide law roles behind the SWE comp floor.
    p.set('comp_aligned', 'false');
    p.set('dedupe', 'true');
    p.set('sort', q.sort);
    p.set('limit', String(limit));
    if (q.status !== 'open') p.set('status', q.status);
    if (q.eligibility !== 'all') p.set('eligibility', q.eligibility);
    if (q.sourceType !== 'all') p.set('source_type', q.sourceType);
    if (q.opportunityTypes.length) p.set('opportunity_type', q.opportunityTypes.join(','));
    if (q.firmTiers.length) p.set('firm_tier', q.firmTiers.join(','));
    if (q.city) p.set('city', q.city);
    const practice = q.practice.trim();
    if (practice) p.set('practice', practice);
  } else {
    p.set('comp_aligned', q.compAligned ? 'true' : 'false');
    p.set('dedupe', 'true');
    p.set('sort', q.sort);
    p.set('limit', String(limit));
    if (q.status !== 'open') p.set('status', q.status);
    if (q.scope === 'tier_s') p.set('comp_tier', 'S');
    if (q.scope === 'remote_global') p.set('remote_type', 'remote_global');
    if (q.scope === 'remote_india') p.set('remote_type', 'remote_india');
    if (q.scope === 'bengaluru') p.set('city', 'bengaluru');
  }
  const s = q.search.trim();
  if (s) p.set('search', s);
  return `/pc/api/jobs?${p.toString()}`;
}

export const jobsApi = {
  profiles: (signal?: AbortSignal) => apiFetchJson<JobsProfilesResponse>('/pc/api/jobs/profiles', { signal }),

  list: (profile: JobsProfileId, q: AnyJobsQuery, signal?: AbortSignal) =>
    apiFetchJson<JobsListResponse>(buildJobsListPath(q, 300, profile), { signal }),

  stats: (profile: JobsProfileId, signal?: AbortSignal) =>
    apiFetchJson<JobsStats>(withProfile('/pc/api/jobs/stats', profile), { signal }),

  detail: (profile: JobsProfileId, id: number, signal?: AbortSignal) =>
    apiFetchJson<JobDetail>(withProfile(`/pc/api/jobs/${id}`, profile), { signal }),

  setStatus: (profile: JobsProfileId, id: number, status: JobStatus) =>
    apiFetchJson<{ ok: boolean; job: JobSummary | null; status: JobStatus }>(
      withProfile(`/pc/api/jobs/${id}/status`, profile),
      {
        method: 'POST',
        body: { status },
      },
    ),

  tailor: (profile: JobsProfileId, id: number) =>
    apiFetchJson<TailorResponse>(withProfile(`/pc/api/jobs/${id}/tailor`, profile), {
      method: 'POST',
      body: {},
      timeoutMs: 180_000,
    }),

  draftOutreach: (profile: JobsProfileId, id: number, req: DraftOutreachRequest) =>
    apiFetchJson<DraftOutreachResponse>(withProfile(`/pc/api/jobs/${id}/draft-outreach`, profile), {
      method: 'POST',
      body: { ...req, create_gmail_draft: false },
      timeoutMs: 60_000,
    }),

  blockCompany: (profile: JobsProfileId, domain: string) =>
    apiFetchJson<{ ok: boolean; domain: string; skipped_jobs: number }>(
      withProfile('/pc/api/jobs/block-company', profile),
      {
        method: 'POST',
        body: { domain, reason: 'Blocked from PC Control Jobs' },
      },
    ),

  poll: (profile: JobsProfileId) =>
    apiFetchJson<{ ok: boolean; started: boolean; poll: PollState }>(withProfile('/pc/api/jobs/poll', profile), {
      method: 'POST',
      body: {},
    }),

  rescore: (profile: JobsProfileId) =>
    apiFetchJson<{ ok: boolean; rescored: number; comp_aligned: number }>(
      withProfile('/pc/api/jobs/rescore', profile),
      {
        method: 'POST',
        body: {},
        timeoutMs: 120_000,
      },
    ),
};

/** Fetch the tailored PDF with bearer auth and return an object URL usable by <iframe>/<a download>. */
export async function fetchPdfObjectUrl(path: string, signal?: AbortSignal): Promise<string> {
  const res = await fetch(path, { headers: authHeaders(), credentials: 'same-origin', signal });
  if (!res.ok) {
    let msg = `HTTP ${res.status}`;
    try {
      const j = (await res.json()) as { error?: string };
      if (j?.error) msg = j.error;
    } catch {
      // not JSON
    }
    throw new ApiError(msg, res.status);
  }
  const blob = await res.blob();
  return URL.createObjectURL(new Blob([blob], { type: 'application/pdf' }));
}

// ---------------------------------------------------------------- formatting

/** 82 → "₹82L", 118 → "₹1.18Cr". */
export function formatLpa(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '';
  if (v >= 100) {
    const cr = v / 100;
    return `₹${parseFloat(cr.toFixed(cr >= 10 ? 1 : 2))}Cr`;
  }
  return `₹${Math.round(v)}L`;
}

/** Compact TC range for list rows; falls back to the engine's display string. */
export function compactSalary(job: Pick<JobSummary, 'salary_min_lpa' | 'salary_max_lpa' | 'salary_display'>): string {
  const lo = job.salary_min_lpa;
  const hi = job.salary_max_lpa;
  if (lo != null && hi != null && hi > 0) {
    if (Math.abs(hi - lo) < 0.5) return formatLpa(hi);
    const a = formatLpa(lo);
    const b = formatLpa(hi);
    // "₹82L–₹1.18Cr" → "₹82L–1.18Cr"
    return `${a}–${b.replace(/^₹/, '')}`;
  }
  if (hi != null && hi > 0) return `≤ ${formatLpa(hi)}`;
  return stripEstPrefix(job.salary_display) || 'Salary n/a';
}

export function stripEstPrefix(s: string): string {
  return (s || '').replace(/^\s*(est\.?|estimated)\s*/i, '').trim();
}

export function remoteLabel(rt: string): string {
  switch (rt) {
    case 'remote_global':
      return 'Global remote';
    case 'remote_india':
      return 'India remote';
    case 'hybrid':
      return 'Hybrid';
    case 'onsite':
      return 'Onsite';
    default:
      return '';
  }
}

export function statusLabel(s: JobStatus | string): string {
  const map: Record<string, string> = {
    new: 'New',
    saved: 'Saved',
    applied: 'Applied',
    interviewing: 'Interviewing',
    offer: 'Offer',
    rejected: 'Rejected',
    skipped: 'Skipped',
  };
  return map[s] || s;
}

// ---------------------------------------------------------------- law labels

export function firmTierLabel(tier: FirmTier | string | null | undefined): string {
  switch (tier) {
    case 'tier1':
      return 'Tier 1';
    case 'tier2':
      return 'Tier 2';
    case 'boutique':
      return 'Boutique';
    case 'inhouse':
      return 'In-House';
    default:
      return '';
  }
}

export function opportunityTypeLabel(t: OpportunityType | string | null | undefined): string {
  switch (t) {
    case 'assessment_internship':
      return 'Assessment';
    case 'internship':
      return 'Internship';
    case 'fresher':
      return 'Fresher A0';
    case 'inhouse':
      return 'In-House';
    default:
      return '';
  }
}

/** Source badge text: engine's source name, else a generic label for the source type. */
export function sourceLabel(job: { source_name?: string | null; source_type?: LawSourceType | string | null }): string {
  const name = (job.source_name || '').trim();
  if (name) return name;
  if (job.source_type === 'firm_portal') return 'Direct Portal';
  if (job.source_type === 'live_posting') return 'Live posting';
  return '';
}

/** Stipend / A0 comp for law rows: stipend, else the salary string, else "Stipend n/a". */
export function stipendText(job: Pick<JobSummary, 'stipend_display' | 'salary_display'>): string {
  return (job.stipend_display || '').trim() || stripEstPrefix(job.salary_display) || 'Stipend n/a';
}

export function relativeTime(iso: string | number | null | undefined, now = Date.now()): string {
  if (iso == null || iso === '') return 'never';
  const t = typeof iso === 'number' ? iso * 1000 : Date.parse(iso);
  if (!Number.isFinite(t)) return '—';
  const sec = Math.max(0, Math.round((now - t) / 1000));
  if (sec < 45) return 'just now';
  const min = Math.round(sec / 60);
  if (min < 60) return `${min}m ago`;
  const hr = Math.round(min / 60);
  if (hr < 36) return `${hr}h ago`;
  const d = Math.round(hr / 24);
  if (d < 60) return `${d}d ago`;
  return new Date(t).toLocaleDateString(undefined, { month: 'short', day: 'numeric' });
}

export function shortDate(iso: string | null | undefined): string {
  if (!iso) return '';
  const t = Date.parse(iso);
  if (!Number.isFinite(t)) return '';
  return new Date(t).toLocaleDateString(undefined, { month: 'short', day: 'numeric' });
}

// ---------------------------------------------------------------- JD formatting

export type JdBlock =
  | { kind: 'heading'; text: string }
  | { kind: 'para'; text: string }
  | { kind: 'list'; items: string[] };

const BULLET_RE = /^\s*(?:[•·▪◦‣●○■□\-–—*]|\d{1,2}[.)])\s+/;

function looksLikeHeading(line: string, next: string | undefined): boolean {
  const t = line.trim();
  if (!t || t.length > 64) return false;
  if (BULLET_RE.test(t)) return false;
  if (/:$/.test(t)) return true;
  if (/[.!?,;]$/.test(t)) return false;
  const words = t.split(/\s+/);
  if (words.length > 8) return false;
  // Req codes like "GAQ226R75" are not section titles.
  if (words.length === 1 && /\d/.test(t)) return false;
  // Followed by real content and mostly capitalised words → treat as a section title
  const caps = words.filter((w) => /^[A-Z0-9&(]/.test(w)).length;
  return Boolean(next && next.trim().length > 0) && caps / words.length >= 0.5;
}

/**
 * Turn ATS plain-text JDs into readable blocks: headings, paragraphs, and bullet lists.
 * Handles explicit bullet glyphs and the common "Heading:\nsentence.\nsentence." pattern where
 * the ATS stripped the list markup.
 */
export function formatJd(raw: string): JdBlock[] {
  const text = (raw || '')
    .replace(/\r\n?/g, '\n')
    .replace(/\u00a0/g, ' ')
    .replace(/[ \t]+\n/g, '\n')
    .trim();
  if (!text) return [];
  // Collapse "•\n\nItem" spacing that some boards emit between every bullet.
  const lines = text.split('\n').map((l) => l.trim());
  const nonEmpty: string[] = [];
  for (const l of lines) {
    if (l) nonEmpty.push(l);
    else if (nonEmpty.length && nonEmpty[nonEmpty.length - 1] !== '') nonEmpty.push('');
  }

  const blocks: JdBlock[] = [];
  let list: string[] | null = null;
  let afterHeading = false;
  const flushList = () => {
    if (list && list.length) blocks.push({ kind: 'list', items: list });
    list = null;
  };

  for (let i = 0; i < nonEmpty.length; i += 1) {
    const line = nonEmpty[i];
    if (line === '') {
      // Blank lines end implicit lists but not explicit bullet runs.
      continue;
    }
    const nextNonBlank = nonEmpty.slice(i + 1).find((l) => l !== '');
    if (BULLET_RE.test(line)) {
      if (!list) list = [];
      list.push(line.replace(BULLET_RE, '').trim());
      afterHeading = false;
      continue;
    }
    if (looksLikeHeading(line, nextNonBlank)) {
      flushList();
      blocks.push({ kind: 'heading', text: line.replace(/:$/, '') });
      afterHeading = true;
      continue;
    }
    // Implicit list: ≥2 consecutive short single-line sentences directly under a heading.
    if (afterHeading || list) {
      const run: string[] = [];
      let j = i;
      while (j < nonEmpty.length) {
        const l = nonEmpty[j];
        if (l === '' || BULLET_RE.test(l) || looksLikeHeading(l, nonEmpty.slice(j + 1).find((x) => x !== ''))) break;
        if (l.length > 280) break;
        run.push(l);
        j += 1;
      }
      if (run.length >= 2) {
        flushList();
        blocks.push({ kind: 'list', items: run });
        i = j - 1;
        afterHeading = false;
        continue;
      }
    }
    flushList();
    blocks.push({ kind: 'para', text: line });
    afterHeading = false;
  }
  flushList();
  return blocks;
}
