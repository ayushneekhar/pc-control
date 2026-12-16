// URL <-> Jobs profile mapping. Kept dependency-free so App.tsx can import it without pulling in the
// lazily loaded Jobs page.
//
// Accepted shapes (all serve the same SPA shell):
//   /jobs, /pc/jobs, /pc/watch/jobs                 → default profile (ayush)
//   /jobs/{profile}, /pc/jobs/{profile}, /pc/watch/jobs/{profile}
//   any of the above with ?profile={profile}
// The default profile is always written back without a suffix (plain /jobs).

import { DEFAULT_JOBS_PROFILE, JOBS_PROFILE_IDS, type JobsProfileId } from '../types/jobs';

const FALLBACK_JOBS_BASE = '/pc/watch/jobs';
const PROFILE_SUFFIX_RE = /\/jobs\/([a-z0-9_-]+)$/i;

export function isJobsProfileId(v: unknown): v is JobsProfileId {
  return typeof v === 'string' && (JOBS_PROFILE_IDS as string[]).includes(v);
}

function cleanPath(pathname: string): string {
  return pathname.replace(/\/+$/, '') || '/';
}

/** True for any jobs shell path, with or without a known profile suffix. */
export function isJobsPath(pathname: string): boolean {
  const clean = cleanPath(pathname);
  if (clean.endsWith('/jobs')) return true;
  const m = PROFILE_SUFFIX_RE.exec(clean);
  return Boolean(m && isJobsProfileId(m[1].toLowerCase()));
}

/** The jobs path without a profile suffix: /jobs, /pc/jobs or /pc/watch/jobs. */
export function jobsBasePath(pathname: string): string {
  const clean = cleanPath(pathname);
  const m = PROFILE_SUFFIX_RE.exec(clean);
  const base = m && isJobsProfileId(m[1].toLowerCase()) ? clean.slice(0, m.index + '/jobs'.length) : clean;
  if (base === '/jobs' || base === '/pc/jobs' || base === FALLBACK_JOBS_BASE) return base;
  return FALLBACK_JOBS_BASE;
}

/** Profile selected by the URL: path suffix wins, then ?profile=, else the default. */
export function profileFromLocation(pathname: string, search: string): JobsProfileId {
  const m = PROFILE_SUFFIX_RE.exec(cleanPath(pathname));
  const fromPath = m?.[1].toLowerCase();
  if (isJobsProfileId(fromPath)) return fromPath;
  const fromQuery = (new URLSearchParams(search).get('profile') || '').trim().toLowerCase();
  if (isJobsProfileId(fromQuery)) return fromQuery;
  return DEFAULT_JOBS_PROFILE;
}

/**
 * Canonical URL (path + search) for `profile`, keeping the jobs base the user arrived on and any
 * unrelated query params. Non-default profiles use the path suffix; `?profile=` is always dropped.
 */
export function jobsUrlForProfile(pathname: string, search: string, profile: JobsProfileId): string {
  const base = jobsBasePath(pathname);
  const params = new URLSearchParams(search);
  params.delete('profile');
  const qs = params.toString();
  const path = profile === DEFAULT_JOBS_PROFILE ? base : `${base}/${profile}`;
  return qs ? `${path}?${qs}` : path;
}
