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
  type ScoreComponent,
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
const ATS_TAG_LINE_RE = /^#LI-[\w-]+$/i;
const HEADING_END_PUNCT_RE = /[.!?,;]$/;

/** Common JD section titles that read as headings even in sentence case ("About the team"). */
const JD_SECTION_TITLE_RE =
  /^(?:about\b|what\b|who\b|why\b|how\b|where\b|your\b|our\b|the (?:role|team|opportunity)\b|role\b|responsibilities|requirements|required\b|qualifications|preferred\b|basic\b|minimum\b|key\b|benefits|perks|compensation|nice[- ]to[- ]have|bonus\b|overview|skills|experience|education|we offer|you will|you['’]ll|a day in the life|location\b|job description|summary|duties|eligibility|selection process|stipend|internship)/i;

function mostlyCapitalised(words: string[]): boolean {
  const caps = words.filter((w) => /^[\p{Lu}0-9&(]/u.test(w)).length;
  return caps * 2 >= words.length;
}

/** Short (≤ 8 words, ≤ 64 chars), unpunctuated, non-bullet line: a title or a terse list item. */
function isTerseLine(line: string | undefined): boolean {
  const t = (line || '').trim();
  if (!t || t.length > 64 || BULLET_RE.test(t)) return false;
  if (HEADING_END_PUNCT_RE.test(t) || t.endsWith(':')) return false;
  return t.split(/\s+/).length <= 8;
}

function isShouty(t: string): boolean {
  return (t.match(/\p{L}/gu) || []).length >= 2 && !/\p{Ll}/u.test(t);
}

/**
 * True when `line` reads like a JD section title: a short line ending with `:` (no comma), or a
 * short unpunctuated line followed by more content that is ALL CAPS, a common section title
 * ("About the team"), or mostly capitalised and not followed by another terse line (a run of terse
 * lines such as "Annual holiday leave" is a list, not a stack of headings).
 * Mirrors `looksLikeJdHeading` in the Android `JobsModels.kt`.
 */
function looksLikeHeading(line: string, next: string | undefined): boolean {
  const t = line.trim();
  if (!t || t.length > 64) return false;
  if (BULLET_RE.test(t)) return false;
  const words = t.split(/\s+/);
  if (words.length > 8) return false;
  if (t.endsWith(':')) return !t.includes(',');
  // "Offices: Mumbai, Pune" is a key/value line, not a title.
  if (HEADING_END_PUNCT_RE.test(t) || t.includes(':')) return false;
  // Req codes like "GAQ226R75" are not section titles.
  if (words.length === 1 && /\d/.test(t)) return false;
  if (!next || !next.trim()) return false;
  if (isShouty(t) || JD_SECTION_TITLE_RE.test(t)) return true;
  return mostlyCapitalised(words) && !isTerseLine(next);
}

/** Upper-case tokens kept as-is (or with canonical casing) when title-casing shouty headings. */
const HEADING_ACRONYMS: Record<string, string> = Object.fromEntries([
  ...[
    'AI', 'API', 'SQL', 'LLM', 'M&A', 'IPO', 'SWE', 'ML', 'UI', 'UX', 'USA', 'UK', 'EU', 'EEO',
    'CEO', 'CTO', 'CFO', 'COO', 'HR', 'QA', 'SDK', 'AWS', 'GCP', 'B2B', 'B2C', 'PE', 'VC', 'GTM',
    'R&D', 'DEI', 'ESOP', 'RSU', 'PTO', 'OKR', 'KPI', 'CI', 'CD', 'SRE', 'ETL', 'NLP', 'LLP', 'GST',
    'FEMA', 'RBI', 'SEBI', 'NCLT', 'TMT', 'IP', 'IPR', 'PQE', 'CV', 'FAQ', 'EEOC', 'APAC', 'EMEA', 'NYC',
  ].map((a) => [a, a]),
  ['APIS', 'APIs'],
  ['LLMS', 'LLMs'],
  ['SAAS', 'SaaS'],
  ['DEVOPS', 'DevOps'],
  ['IOS', 'iOS'],
  ['MLOPS', 'MLOps'],
  ['GENAI', 'GenAI'],
]);

const HEADING_SMALL_WORDS = new Set([
  'a', 'an', 'and', 'as', 'at', 'but', 'by', 'for', 'in', 'of', 'on', 'or', 'the', 'to', 'via', 'vs', 'with',
]);

/** `ABOUT SUPABASE` → `About Supabase`, `WHAT YOU'LL DO` → `What You'll Do`, keeps `AI`, `M&A`… */
export function titleCaseHeading(raw: string): string {
  let first = true;
  return raw.replace(/[\p{L}\p{N}&]+(?:['’]\p{L}+)?/gu, (word) => {
    const upper = word.toUpperCase();
    const lower = word.toLowerCase();
    const isFirst = first;
    first = false;
    if (HEADING_ACRONYMS[upper]) return HEADING_ACRONYMS[upper];
    if (!isFirst && HEADING_SMALL_WORDS.has(lower)) return lower;
    return lower.charAt(0).toUpperCase() + lower.slice(1);
  });
}

/** Heading display text: trailing `:` removed, shouty ALL-CAPS title-cased. */
function cleanHeading(raw: string): string {
  const t = raw.trim().replace(/:$/, '').trim();
  return isShouty(t) ? titleCaseHeading(t) : t;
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
  // LinkedIn tracking tags ("#LI-Remote") carry no meaning for the reader.
  const lines = text.split('\n').map((l) => l.trim()).map((l) => (ATS_TAG_LINE_RE.test(l) ? '' : l));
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
      blocks.push({ kind: 'heading', text: cleanHeading(line) });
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

// ---------------------------------------------------------------- inline JD links

export type JdTextRun = { text: string; url?: string };

const JD_URL_RE = /https?:\/\/[^\s<>"'`{}|\\^[\]]+/gi;
const URL_TRAILING_PUNCT = `.,;:!?'"”’`;
const SHORT_URL_MAX = 48;

/** `https://www.supabase.com/compute/` → `supabase.com/compute` (long URLs end in `…`). */
export function shortUrlLabel(url: string): string {
  const bare = url
    .trim()
    .replace(/^https?:\/\//i, '')
    .replace(/^www\./i, '')
    .replace(/\/+$/, '');
  return bare.length > SHORT_URL_MAX ? `${bare.slice(0, SHORT_URL_MAX - 1).replace(/[/?&-]+$/, '')}…` : bare;
}

/** Splits text into plain runs and `http(s)://` link runs; trailing punctuation stays outside the link. */
export function splitJdLinks(text: string): JdTextRun[] {
  if (!/http/i.test(text)) return [{ text }];
  const out: JdTextRun[] = [];
  let cursor = 0;
  for (const m of text.matchAll(JD_URL_RE)) {
    let url = m[0];
    while (url) {
      const last = url[url.length - 1];
      const unbalancedParen = last === ')' && (url.match(/\)/g) || []).length > (url.match(/\(/g) || []).length;
      if (URL_TRAILING_PUNCT.includes(last) || unbalancedParen) url = url.slice(0, -1);
      else break;
    }
    if (url.length <= 'https://'.length) continue;
    const start = m.index ?? 0;
    if (start > cursor) out.push({ text: text.slice(cursor, start) });
    out.push({ text: shortUrlLabel(url), url });
    cursor = start + url.length;
  }
  if (cursor < text.length) out.push({ text: text.slice(cursor) });
  return out;
}

// ---------------------------------------------------------------- fit breakdown / signals

/** Drops penalty-only components (max ≤ 0, e.g. Scope) unless the penalty actually fired. */
export function visibleScoreComponents(components: ScoreComponent[]): ScoreComponent[] {
  return components.filter((c) => !((c.max ?? 0) <= 0 && (c.value ?? 0) === 0));
}

export type FitSignal = { label: string; value: string; warn?: boolean };

const TRACK_LABELS: Record<string, string> = {
  ai: 'AI',
  ml: 'ML',
  fullstack: 'Full-stack',
  frontend: 'Frontend',
  backend: 'Backend',
  platform: 'Platform',
  systems: 'Systems',
  mobile: 'Mobile',
  infra: 'Infra',
  data: 'Data',
};

const LOCATION_BUCKET_LABELS: Record<string, string> = {
  global_remote: 'Global Remote',
  remote: 'Remote',
  bengaluru: 'Bengaluru',
  india: 'India',
  india_other: 'India',
  mumbai: 'Mumbai',
  pune: 'Pune',
  delhi_ncr: 'Delhi NCR',
  excluded: 'Excluded',
};

const capFirst = (s: string) => {
  const t = s.trim();
  return t.charAt(0).toUpperCase() + t.slice(1);
};

/** `platform/ai` → `Platform / AI`. */
export function humanizeTrack(raw: string): string {
  return raw
    .split('/')
    .map((t) => t.trim())
    .filter(Boolean)
    .map((t) => TRACK_LABELS[t.toLowerCase()] || capFirst(t.replace(/_/g, ' ')))
    .join(' / ');
}

/** `global_remote (remote_global)` → `Global Remote`; `bengaluru (onsite)` → `Bengaluru · Onsite`. */
export function humanizeFitLocation(raw: string): string {
  const m = /^([^()]+?)\s*(?:\(([^)]*)\))?$/.exec(raw.trim());
  if (!m) return raw.trim();
  const bucketRaw = m[1].trim().toLowerCase();
  const remoteRaw = (m[2] || '').trim().toLowerCase();
  const bucket =
    LOCATION_BUCKET_LABELS[bucketRaw] ||
    bucketRaw
      .split(/[_ ]/)
      .filter(Boolean)
      .map(capFirst)
      .join(' ');
  const bucketIsRemote = bucketRaw === 'global_remote' || bucketRaw === 'remote';
  const suffix =
    remoteRaw === 'onsite'
      ? 'Onsite'
      : remoteRaw === 'hybrid'
        ? 'Hybrid'
        : remoteRaw === 'remote_india'
          ? bucketIsRemote
            ? 'India'
            : 'Remote'
          : remoteRaw === 'remote_global'
            ? bucketIsRemote
              ? null
              : 'Remote (global)'
            : remoteRaw === 'remote' && !bucketIsRemote
              ? 'Remote'
              : null;
  return [bucket, suffix].filter(Boolean).join(' · ');
}

/** `5+` / `5.0+` → `5+ yrs`. */
export function humanizeYoe(raw: string): string {
  const t = raw.trim();
  const m = /^(\d+(?:\.\d+)?)\s*\+?$/.exec(t);
  if (!m) return t;
  const n = m[1].replace(/\.0$/, '');
  return `${n}+ ${n === '1' ? 'yr' : 'yrs'}`;
}

/**
 * Humanized `fit_notes` rows for the inspector, minus what it already shows: the salary / stipend
 * header (`Comp`, floor pill), matched-skill pills, the stretch flag and, for law roles, the law tags
 * (`Stage`, `Tier`, `Elig`, `Rel`, `Practice`). Mirrors `fitSignals` in the Android `JobsModels.kt`.
 */
export function fitSignals(job: JobSummary, isLaw: boolean): FitSignal[] {
  const parts = (job.fit_notes || '')
    .split('|')
    .map((p) => p.trim())
    .filter(Boolean);
  const skillsShown = (job.matched_skills || []).length > 0;
  const out: FitSignal[] = [];
  for (const part of parts) {
    const colon = part.indexOf(':');
    const key = colon > 0 ? part.slice(0, colon).trim() : '';
    const value = colon > 0 ? part.slice(colon + 1).trim() : part;
    const ai = /^AI\s*\(([+\-−]?\d+)\)$/i.exec(key);
    let sig: FitSignal | null;
    if (ai) {
      const delta = ai[1].replace('−', '-');
      const signed = /^[+-]/.test(delta) ? delta : `+${delta}`;
      sig = { label: 'AI review', value: [signed, value].filter(Boolean).join(' · ') };
    } else if (!key && /^below comp floor$/i.test(part)) {
      sig = isLaw ? { label: 'Comp', value: 'Below floor', warn: true } : null;
    } else if (!key) {
      sig = { label: 'Note', value: capFirst(part) };
    } else {
      switch (key.toLowerCase()) {
        case 'track':
          sig = { label: 'Track', value: humanizeTrack(value) };
          break;
        case 'loc':
        case 'location':
          sig = { label: 'Location', value: humanizeFitLocation(value) };
          break;
        case 'comp':
          sig = null; // salary / stipend header
          break;
        case 'yoe':
          sig = { label: 'Experience', value: humanizeYoe(value) };
          break;
        case 'skills':
          sig = skillsShown ? null : { label: 'Skills', value };
          break;
        case 'domain':
          sig = { label: 'Domain', value: value.replace(/\s*\/\s*/g, ' / ') };
          break;
        case 'stretch':
          sig = job.stretch_flag ? null : { label: 'Stretch', value, warn: true };
          break;
        case 'note':
          sig = { label: 'Note', value: capFirst(value), warn: true };
          break;
        case 'stage':
          sig = opportunityTypeLabel(job.opportunity_type) ? null : { label: 'Stage', value: capFirst(value.replace(/_/g, ' ')) };
          break;
        case 'tier':
          sig = firmTierLabel(job.firm_tier)
            ? null
            : { label: 'Firm tier', value: firmTierLabel(value) || capFirst(value.replace(/_/g, ' ')) };
          break;
        case 'elig':
          sig = (job.eligibility_label || '').trim() ? null : { label: 'Eligibility', value };
          break;
        case 'rel':
          sig = (job.prior_relationship || '').trim() ? null : { label: 'Relationship', value };
          break;
        case 'practice':
          sig = (job.practice_areas || []).length > 0 || skillsShown ? null : { label: 'Practice', value };
          break;
        default:
          sig = { label: capFirst(key), value };
      }
    }
    if (sig && sig.value.trim() && !out.some((o) => o.label === sig!.label && o.value === sig!.value)) out.push(sig);
  }
  return out;
}
