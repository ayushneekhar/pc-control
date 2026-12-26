import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowUpRight,
  Ban,
  Check,
  Clock,
  Copy,
  Download,
  ExternalLink,
  FileText,
  Mail,
  RefreshCw,
  Scale,
  Search,
  SkipForward,
  X,
} from 'lucide-react';
import { usePageActivity } from '../hooks/usePageActivity';
import { ApiError, connectSse } from '../lib/api';
import {
  compactSalary,
  fetchPdfObjectUrl,
  firmTierLabel,
  fitSignals,
  formatJd,
  jobsApi,
  opportunityTypeLabel,
  relativeTime,
  remoteLabel,
  shortDate,
  sourceLabel,
  splitJdLinks,
  statusLabel,
  stipendText,
  stripEstPrefix,
  visibleScoreComponents,
} from '../lib/jobsApi';
import { isJobsPath, isJobsProfileId, jobsUrlForProfile, profileFromLocation } from '../lib/jobsRoute';
import type { WhoAmIResponse } from '../types/api';
import {
  JOB_STATUSES,
  type AnyJobsQuery,
  type DraftOutreachResponse,
  type FirmTier,
  type JobDetail,
  type JobsEvent,
  type JobsProfileId,
  type JobsProfileInfo,
  type JobsProfileKind,
  type JobsQuery,
  type JobsStats,
  type JobStatus,
  type JobSummary,
  type LawCity,
  type LawEligibility,
  type LawJobsQuery,
  type OpportunityType,
  type OutreachRoleType,
  type PollState,
  type ScoreComponent,
} from '../types/jobs';
import '../styles/jobs.css';

interface JobsPageProps {
  onNotify: (msg: string) => void;
  whoami?: WhoAmIResponse | null;
}

type InspectorTab = 'jd' | 'pdf' | 'outreach';

const DEFAULT_QUERY: JobsQuery = {
  compAligned: true,
  scope: 'all',
  status: 'open',
  sort: 'score',
  search: '',
};

const SCOPES: { id: JobsQuery['scope']; label: string }[] = [
  { id: 'all', label: 'All' },
  { id: 'tier_s', label: 'Tier S' },
  { id: 'remote_global', label: 'Global remote' },
  { id: 'remote_india', label: 'India remote' },
  { id: 'bengaluru', label: 'Bengaluru' },
];

const STATUS_FILTERS: { id: JobsQuery['status']; label: string }[] = [
  { id: 'open', label: 'Open' },
  { id: 'new', label: 'New' },
  { id: 'saved', label: 'Saved' },
  { id: 'applied', label: 'Applied' },
  { id: 'interviewing', label: 'Interviewing' },
  { id: 'skipped', label: 'Skipped' },
];

const SORTS: { id: JobsQuery['sort']; label: string }[] = [
  { id: 'score', label: 'Fit score' },
  { id: 'salary', label: 'Max salary' },
  { id: 'newest', label: 'Newest' },
];

// ---------------------------------------------------------------- profiles + law filters

/** Rendered immediately; the profiles endpoint refines labels, availability and counts. */
const STATIC_PROFILES: Record<JobsProfileId, { label: string; kind: JobsProfileKind }> = {
  ayush: { label: 'Ayush', kind: 'swe' },
  amrita: { label: 'Amrita', kind: 'law' },
};

const DEFAULT_LAW_QUERY: LawJobsQuery = {
  kind: 'law',
  // Amrita is a 4th-year student: open on what she can apply to right now.
  eligibility: 'my_year',
  sourceType: 'all',
  opportunityTypes: [],
  firmTiers: [],
  city: null,
  practice: '',
  status: 'open',
  sort: 'score',
  search: '',
};

const LAW_ELIGIBILITY_FILTERS: { id: LawEligibility; label: string; title: string }[] = [
  { id: 'my_year', label: 'My Year (4th Yr)', title: 'Internships and assessment portals a 4th-year student can apply to now' },
  { id: 'internships', label: 'Internships', title: 'All student internships, including assessment / PPO' },
  { id: 'assessment', label: 'Assessment / PPO', title: 'Assessment internships and PPO-track portals' },
  { id: 'final_year', label: 'Final Yr & Freshers', title: 'Final-year-only internships and graduate / fresher jobs' },
  { id: 'all', label: 'All', title: 'Every open posting' },
];

const LAW_SOURCES: { id: LawJobsQuery['sourceType']; label: string }[] = [
  { id: 'all', label: 'All' },
  { id: 'live_posting', label: 'Live Postings' },
  { id: 'firm_portal', label: 'Firm Portals' },
];

const LAW_OPPORTUNITY_FILTERS: { id: OpportunityType; label: string }[] = [
  { id: 'assessment_internship', label: 'Assessment' },
  { id: 'internship', label: 'Internship' },
  { id: 'fresher', label: 'Fresher (A0)' },
  { id: 'inhouse', label: 'In-House' },
];

const LAW_TIER_FILTERS: { id: FirmTier; label: string }[] = [
  { id: 'tier1', label: 'Tier 1' },
  { id: 'tier2', label: 'Tier 2' },
  { id: 'boutique', label: 'Boutique' },
  { id: 'inhouse', label: 'In-House' },
];

const LAW_CITIES: { id: LawCity; label: string }[] = [
  { id: 'bengaluru', label: 'Bengaluru' },
  { id: 'mumbai', label: 'Mumbai' },
  { id: 'pune', label: 'Pune' },
  { id: 'delhi ncr', label: 'Delhi NCR' },
  { id: 'remote', label: 'Remote' },
];

const LAW_STATUS_FILTERS: { id: LawJobsQuery['status']; label: string }[] = [
  { id: 'open', label: 'Open' },
  { id: 'new', label: 'New' },
  { id: 'saved', label: 'Saved' },
  { id: 'applied', label: 'Applied' },
  { id: 'interviewing', label: 'Interviewing' },
  { id: 'offer', label: 'Offer' },
  { id: 'skipped', label: 'Skipped' },
];

const LAW_SORTS: { id: LawJobsQuery['sort']; label: string }[] = [
  { id: 'score', label: 'Fit score' },
  { id: 'salary', label: 'Stipend' },
  { id: 'newest', label: 'Newest' },
];

function toggleIn<T>(list: T[], v: T): T[] {
  return list.includes(v) ? list.filter((x) => x !== v) : [...list, v];
}

function errMsg(err: unknown): string {
  if (err instanceof ApiError || err instanceof Error) return err.message;
  return 'Something went wrong';
}

function matchesStatusFilter(filter: AnyJobsQuery['status'], status: JobStatus): boolean {
  if (filter === 'open') return status !== 'skipped';
  return filter === status;
}

function useMediaQuery(query: string): boolean {
  const [matches, setMatches] = useState(() => window.matchMedia(query).matches);
  useEffect(() => {
    const mql = window.matchMedia(query);
    const onChange = () => setMatches(mql.matches);
    onChange();
    mql.addEventListener('change', onChange);
    return () => mql.removeEventListener('change', onChange);
  }, [query]);
  return matches;
}

function isTypingTarget(el: EventTarget | null): boolean {
  if (!(el instanceof HTMLElement)) return false;
  const tag = el.tagName;
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable;
}

function openExternal(url: string) {
  if (!/^https?:\/\//i.test(url)) return;
  window.open(url, '_blank', 'noopener,noreferrer');
}

async function copyText(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    return false;
  }
}

// ---------------------------------------------------------------- small presentational pieces

const ScoreBadge: React.FC<{ score: number; size?: 'sm' | 'lg' }> = ({ score, size = 'sm' }) => {
  const tone = score >= 85 ? 'high' : score >= 75 ? 'mid' : 'low';
  return (
    <span className={`job-score job-score-${tone} job-score-${size} tabular`} title={`Fit score ${score}/100`}>
      {score}
    </span>
  );
};

const TierBadge: React.FC<{ tier: string }> = ({ tier }) => (
  <span className={`job-tier job-tier-${tier.toLowerCase()}`} title={`Comp tier ${tier}`}>
    {tier}
  </span>
);

const SourceTag: React.FC<{ source: 'jd' | 'est' }> = ({ source }) =>
  source === 'jd' ? (
    <span className="job-src job-src-jd" title="Salary stated in the job description">
      JD
    </span>
  ) : (
    <span className="job-src" title="Estimated from comp bands for this company and level">
      Est.
    </span>
  );

const SalaryPill: React.FC<{ job: JobSummary }> = ({ job }) => (
  <span className={`job-salary ${job.meets_comp_floor ? '' : 'job-salary-below'}`} title={job.salary_display}>
    <span className="job-salary-value tabular">{compactSalary(job)}</span>
    <SourceTag source={job.salary_source} />
    <TierBadge tier={job.comp_tier} />
  </span>
);

const StatusPill: React.FC<{ status: JobStatus }> = ({ status }) => {
  if (status === 'new') return null;
  const tone =
    status === 'offer' || status === 'interviewing'
      ? 'pill-ok'
      : status === 'rejected'
        ? 'pill-bad'
        : '';
  return <span className={`pill job-status-pill ${tone}`}>{statusLabel(status)}</span>;
};

function locationText(job: JobSummary): string {
  const rl = remoteLabel(job.remote_type);
  const loc = (job.location || '').trim();
  if (job.remote_type === 'remote_global' || job.remote_type === 'remote_india') {
    return loc && !/^remote$/i.test(loc) ? `${rl} · ${loc}` : rl;
  }
  if (!loc) return rl;
  return rl ? `${loc} · ${rl}` : loc;
}

function stretchShort(flag: string | null): string | null {
  if (!flag) return null;
  return flag.replace(/^Stretch:\s*/i, '').replace(/\s*req$/i, '');
}

// ---------------------------------------------------------------- law pieces

function deadlineInfo(raw: string | null | undefined, now = Date.now()): { text: string; tone: '' | 'soon' | 'past' } | null {
  const v = (raw || '').trim();
  if (!v) return null;
  // Date-only deadlines close at the end of that local day.
  const t = Date.parse(/^\d{4}-\d{2}-\d{2}$/.test(v) ? `${v}T23:59:59` : v);
  if (!Number.isFinite(t)) return { text: `Due ${v}`, tone: '' };
  const date = new Date(t).toLocaleDateString(undefined, { month: 'short', day: 'numeric' });
  if (t < now) return { text: `Closed ${date}`, tone: 'past' };
  const days = (t - now) / 86_400_000;
  return { text: `Due ${date}`, tone: days <= 7 ? 'soon' : '' };
}

const DeadlinePill: React.FC<{ deadline: string | null | undefined }> = ({ deadline }) => {
  const info = deadlineInfo(deadline);
  if (!info) return null;
  return (
    <span
      className={`law-deadline ${info.tone === 'soon' ? 'law-deadline-soon' : info.tone === 'past' ? 'law-deadline-past' : ''}`}
      title={`Application deadline ${deadline}`}
    >
      <Clock size={11} /> {info.text}
    </span>
  );
};

const StipendPill: React.FC<{ job: JobSummary }> = ({ job }) => {
  const text = stipendText(job);
  const missing = !(job.stipend_display || '').trim() && !stripEstPrefix(job.salary_display);
  return (
    <span className={`job-salary law-stipend ${missing ? 'job-salary-below' : ''}`} title={text}>
      <span className="job-salary-value tabular truncate">{text}</span>
    </span>
  );
};

/** Year-of-study badge: "4th Yr · 2028 OK", "4th Yr → 2027 Assessment", "Final Yr Only (5th Yr)", "Graduates / Freshers". */
const EligibilityBadge: React.FC<{ job: JobSummary }> = ({ job }) => {
  const label = (job.eligibility_label || '').trim();
  if (!label) return null;
  const ok = job.eligible_for_current_year === 1;
  return (
    <span
      className={`law-badge law-badge-elig ${ok ? 'law-badge-elig-ok' : ''}`}
      title={ok ? 'You can apply in your current year' : 'Not open to your current year yet'}
    >
      {label}
    </span>
  );
};

/** Eligibility · firm tier · opportunity type · source · prior relationship · practice areas. */
const LawTags: React.FC<{ job: JobSummary; practiceLimit?: number; className?: string }> = ({
  job,
  practiceLimit,
  className = '',
}) => {
  const tier = firmTierLabel(job.firm_tier);
  const opp = opportunityTypeLabel(job.opportunity_type);
  const src = sourceLabel(job);
  const practice = job.practice_areas || [];
  const shown = practiceLimit != null ? practice.slice(0, practiceLimit) : practice;
  const more = practice.length - shown.length;
  if (!tier && !opp && !src && !job.prior_relationship && !practice.length && !job.eligibility_label) return null;
  return (
    <span className={`law-tags ${className}`}>
      <EligibilityBadge job={job} />
      {tier && (
        <span className={`law-badge law-badge-${job.firm_tier}`} title="Firm tier">
          {tier}
        </span>
      )}
      {opp && (
        <span className="law-badge" title="Opportunity type">
          {opp}
        </span>
      )}
      {src && (
        <span className="law-badge law-badge-outline" title={job.source_type === 'firm_portal' ? 'Firm portal' : 'Live posting'}>
          {src}
        </span>
      )}
      {job.prior_relationship && (
        <span className="law-badge law-badge-rel" title="Prior relationship">
          {job.prior_relationship}
        </span>
      )}
      {shown.map((p) => (
        <span key={p} className="law-badge law-badge-practice">
          {p}
        </span>
      ))}
      {more > 0 && <span className="law-badge law-badge-practice tabular">+{more}</span>}
    </span>
  );
};

const LawJobRow = React.memo(function LawJobRow({
  job,
  selected,
  onSelect,
}: {
  job: JobSummary;
  selected: boolean;
  onSelect: (id: number) => void;
}) {
  return (
    <button
      type="button"
      data-job-id={job.id}
      className={`job-row job-row-law ${selected ? 'selected' : ''}`}
      onClick={() => onSelect(job.id)}
      aria-selected={selected}
      role="option"
    >
      <ScoreBadge score={job.fit_score} />
      <span className="job-row-main">
        <span className="job-row-title truncate">{job.title}</span>
        <span className="job-row-sub">
          <span className="job-row-company truncate">{job.company_name}</span>
          {job.similar_req_count > 0 && (
            <span className="job-similar tabular" title={`${job.similar_req_count} more roles with the same title`}>
              +{job.similar_req_count} similar
            </span>
          )}
          <span className="job-row-dot">·</span>
          <span className="job-row-loc truncate">{locationText(job)}</span>
        </span>
        <LawTags job={job} practiceLimit={2} />
      </span>
      <span className="job-row-side">
        <StipendPill job={job} />
        <span className="job-row-flags">
          <DeadlinePill deadline={job.application_deadline} />
          {job.has_tailored_pdf && (
            <span className="job-flag" title="Tailored CV PDF ready">
              <FileText size={11} /> CV
            </span>
          )}
          <StatusPill status={job.status} />
        </span>
      </span>
    </button>
  );
});

// ---------------------------------------------------------------- list row

const JobRow = React.memo(function JobRow({
  job,
  selected,
  onSelect,
}: {
  job: JobSummary;
  selected: boolean;
  onSelect: (id: number) => void;
}) {
  const stretch = stretchShort(job.stretch_flag);
  return (
    <button
      type="button"
      data-job-id={job.id}
      className={`job-row ${selected ? 'selected' : ''}`}
      onClick={() => onSelect(job.id)}
      aria-selected={selected}
      role="option"
    >
      <ScoreBadge score={job.fit_score} />
      <span className="job-row-main">
        <span className="job-row-title truncate">{job.title}</span>
        <span className="job-row-sub">
          <span className="job-row-company truncate">{job.company_name}</span>
          {job.similar_req_count > 0 && (
            <span className="job-similar tabular" title={`${job.similar_req_count} more reqs with the same title`}>
              +{job.similar_req_count} similar
            </span>
          )}
          <span className="job-row-dot">·</span>
          <span className="job-row-loc truncate">{locationText(job)}</span>
        </span>
      </span>
      <span className="job-row-side">
        <SalaryPill job={job} />
        <span className="job-row-flags">
          {stretch && (
            <span className="job-flag-warn" title={job.stretch_flag || ''}>
              {stretch}
            </span>
          )}
          {!job.meets_comp_floor && <span className="job-flag-warn">Below floor</span>}
          {job.has_tailored_pdf && (
            <span className="job-flag" title="Tailored resume PDF ready">
              <FileText size={11} /> PDF
            </span>
          )}
          <StatusPill status={job.status} />
        </span>
      </span>
    </button>
  );
});

// ---------------------------------------------------------------- score bars

const ScoreBars: React.FC<{ components: ScoreComponent[] }> = ({ components }) => (
  <div className="score-bars">
    {components.map((c) => {
      const neg = c.value < 0;
      const span = neg ? Math.abs(c.min) || 1 : c.max || 1;
      const pct = Math.max(0, Math.min(100, (Math.abs(c.value) / span) * 100));
      const isAdjustment = c.min < 0;
      return (
        <div key={c.key} className="score-bar-row">
          <span className="score-bar-label">{c.label}</span>
          <span className="score-bar-track">
            <span
              className={`score-bar-fill ${neg ? 'neg' : ''} ${!neg && c.value >= c.max && c.max > 0 ? 'full' : ''}`}
              style={{ width: `${pct}%` }}
            />
          </span>
          <span className={`score-bar-value tabular ${neg ? 'text-bad' : ''}`}>
            {isAdjustment ? (c.value > 0 ? `+${c.value}` : `${c.value}`) : c.value}
            {!isAdjustment && <span className="text-faint">/{c.max}</span>}
          </span>
        </div>
      );
    })}
  </div>
);

// ---------------------------------------------------------------- JD

/** JD text with inline `http(s)://` URLs as links showing a shortened label. */
const JdText: React.FC<{ text: string }> = ({ text }) => (
  <>
    {splitJdLinks(text).map((run, i) =>
      run.url ? (
        <a key={i} href={run.url} target="_blank" rel="noopener noreferrer" title={run.url}>
          {run.text}
        </a>
      ) : (
        <React.Fragment key={i}>{run.text}</React.Fragment>
      ),
    )}
  </>
);

const JobDescription: React.FC<{ text: string }> = ({ text }) => {
  const blocks = useMemo(() => formatJd(text), [text]);
  if (!blocks.length) {
    return <div className="jobs-empty-inline">This board didn't include a description. Open the posting for details.</div>;
  }
  return (
    <article className="jd">
      {blocks.map((b, i) => {
        if (b.kind === 'heading') return <h3 key={i}>{b.text}</h3>;
        if (b.kind === 'list')
          return (
            <ul key={i}>
              {b.items.map((it, j) => (
                <li key={j}>
                  <JdText text={it} />
                </li>
              ))}
            </ul>
          );
        return (
          <p key={i}>
            <JdText text={b.text} />
          </p>
        );
      })}
    </article>
  );
};

// ---------------------------------------------------------------- PDF

const PdfPreview: React.FC<{ url: string; name: string; pageCount: number; createdAt: string | null }> = ({
  url,
  name,
  pageCount,
  createdAt,
}) => {
  const [objUrl, setObjUrl] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const ctrl = new AbortController();
    let created: string | null = null;
    setObjUrl(null);
    setError(null);
    fetchPdfObjectUrl(url, ctrl.signal)
      .then((u) => {
        if (ctrl.signal.aborted) {
          URL.revokeObjectURL(u);
          return;
        }
        created = u;
        setObjUrl(u);
      })
      .catch((e) => {
        if (!ctrl.signal.aborted) setError(errMsg(e));
      });
    return () => {
      ctrl.abort();
      if (created) URL.revokeObjectURL(created);
    };
  }, [url]);

  return (
    <div className="pdf-pane">
      <div className="pdf-toolbar">
        <span className="fs-13 text-dim truncate">
          {name} · <span className="tabular">{pageCount}</span> page{pageCount === 1 ? '' : 's'}
          {createdAt ? ` · ${relativeTime(createdAt)}` : ''}
        </span>
        <span className="row" style={{ gap: 8 }}>
          {objUrl && (
            <>
              <a className="btn btn-subtle btn-xs" href={objUrl} target="_blank" rel="noopener noreferrer">
                <ExternalLink size={14} /> Open
              </a>
              <a className="btn btn-subtle btn-xs" href={objUrl} download={name}>
                <Download size={14} /> Download
              </a>
            </>
          )}
        </span>
      </div>
      {error ? (
        <div className="banner banner-bad">{error}</div>
      ) : objUrl ? (
        <iframe className="pdf-frame" src={`${objUrl}#view=FitH&toolbar=0`} title={`Tailored resume ${name}`} />
      ) : (
        <div className="pdf-frame pdf-loading">
          <span className="spinner" />
        </div>
      )}
    </div>
  );
};

// ---------------------------------------------------------------- outreach

const LAW_DEFAULT_RECIPIENT = 'Hiring Team';

const OutreachPanel: React.FC<{
  job: JobDetail;
  profile: JobsProfileId;
  kind: JobsProfileKind;
  onNotify: (msg: string) => void;
  onDrafted: () => void;
  nameRef: React.RefObject<HTMLInputElement>;
}> = ({ job, profile, kind, onNotify, onDrafted, nameRef }) => {
  const isLaw = kind === 'law';
  const [name, setName] = useState(isLaw ? LAW_DEFAULT_RECIPIENT : '');
  const [email, setEmail] = useState(isLaw ? job.contact_email || '' : '');
  const [role, setRole] = useState<OutreachRoleType>(isLaw ? 'hr' : 'hm');
  const [title, setTitle] = useState('');
  const [hook, setHook] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<DraftOutreachResponse | null>(null);

  useEffect(() => {
    setResult(null);
    setError(null);
  }, [job.id]);

  // Law: cover emails go to the firm's listed contact, so re-prefill per role.
  useEffect(() => {
    if (!isLaw) return;
    setName(LAW_DEFAULT_RECIPIENT);
    setEmail(job.contact_email || '');
    setRole('hr');
    setTitle('');
    setHook('');
  }, [isLaw, job.id, job.contact_email]);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const res = await jobsApi.draftOutreach(profile, job.id, {
        recipient_name: name.trim(),
        recipient_email: email.trim(),
        role_type: role,
        recipient_title: title.trim() || undefined,
        custom_hook: hook.trim() || undefined,
      });
      setResult(res);
      onDrafted();
      onNotify(isLaw ? 'Cover email drafted. Nothing was sent.' : 'Outreach draft created. Nothing was sent.');
    } catch (err) {
      setError(errMsg(err));
    } finally {
      setBusy(false);
    }
  };

  const copy = async (label: string, text: string) => {
    onNotify((await copyText(text)) ? `${label} copied` : 'Clipboard unavailable');
  };

  const drafts = job.outreach;

  return (
    <div className="outreach">
      <div className="outreach-note">
        <Mail size={14} />
        <span>
          Drafts only. PC Control never sends email; copy the draft into your mail client or review it in Gmail
          drafts before sending yourself.
        </span>
      </div>

      <form className="outreach-form" onSubmit={submit}>
        <div className="outreach-grid">
          <label className="field">
            <span>Recipient name</span>
            <input
              ref={nameRef}
              className="input input-sm"
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder={isLaw ? LAW_DEFAULT_RECIPIENT : 'Priya Sharma'}
              required
              maxLength={120}
            />
          </label>
          <label className="field">
            <span>Email</span>
            <input
              className="input input-sm"
              type="email"
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              placeholder={isLaw ? `careers@${job.company_domain || 'firm.com'}` : `priya@${job.company_domain}`}
              required
            />
          </label>
          <label className="field">
            <span>Role</span>
            <select className="input input-sm" value={role} onChange={(e) => setRole(e.target.value as OutreachRoleType)}>
              {isLaw ? (
                <>
                  <option value="hr">HR / Recruitment</option>
                  <option value="partner">Partner</option>
                </>
              ) : (
                <>
                  <option value="hm">Hiring manager</option>
                  <option value="recruiter">Recruiter</option>
                </>
              )}
            </select>
          </label>
          <label className="field">
            <span>Their title (optional)</span>
            <input
              className="input input-sm"
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              placeholder={isLaw ? 'Partner, Corporate M&A' : 'Engineering Manager, Platform'}
              maxLength={160}
            />
          </label>
        </div>
        <label className="field">
          <span>Personal hook (optional)</span>
          <textarea
            className="input input-area"
            value={hook}
            onChange={(e) => setHook(e.target.value)}
            placeholder={
              isLaw
                ? 'One line on why this firm, e.g. a matter, partner, or practice you follow.'
                : 'One line on why this team, e.g. a talk, post, or product you use.'
            }
            maxLength={600}
            rows={2}
          />
        </label>
        {error && <div className="banner banner-bad">{error}</div>}
        <div className="row" style={{ gap: 8 }}>
          <button type="submit" className="btn btn-subtle btn-sm" disabled={busy || !name.trim() || !email.trim()}>
            {busy ? <span className="spinner" /> : <Mail size={15} />}
            {isLaw ? 'Draft cover email' : 'Generate draft'}
          </button>
        </div>
      </form>

      {result && (
        <DraftCard
          subject={result.subject}
          body={result.body}
          meta={result.warning || 'Draft saved locally'}
          onCopy={copy}
          fresh
        />
      )}

      {drafts.length > 0 && (
        <>
          <div className="section-label" style={{ marginTop: 20, marginBottom: 8 }}>
            Previous drafts
          </div>
          {drafts
            .filter((d) => !result || d.id !== result.outreach_id)
            .map((d) => (
              <DraftCard
                key={d.id}
                subject={d.subject}
                body={d.body}
                meta={`${d.recipient_name || ''} <${d.recipient_email || ''}> · ${d.step === 'followup_1' ? 'Follow-up' : 'Initial'} · ${d.status}${d.created_at ? ` · ${relativeTime(d.created_at)}` : ''}`}
                onCopy={copy}
              />
            ))}
        </>
      )}
    </div>
  );
};

const DraftCard: React.FC<{
  subject: string;
  body: string;
  meta: string;
  fresh?: boolean;
  onCopy: (label: string, text: string) => void;
}> = ({ subject, body, meta, fresh, onCopy }) => (
  <div className={`draft-card ${fresh ? 'fresh' : ''}`}>
    <div className="draft-head">
      <div className="draft-subject">{subject || '(no subject)'}</div>
      <div className="row" style={{ gap: 6 }}>
        <button type="button" className="btn btn-ghost btn-xs" onClick={() => onCopy('Subject', subject)}>
          <Copy size={13} /> Subject
        </button>
        <button type="button" className="btn btn-ghost btn-xs" onClick={() => onCopy('Body', body)}>
          <Copy size={13} /> Body
        </button>
        <button
          type="button"
          className="btn btn-subtle btn-xs"
          onClick={() => onCopy('Draft', `Subject: ${subject}\n\n${body}`)}
        >
          <Copy size={13} /> Copy all
        </button>
      </div>
    </div>
    <div className="draft-meta">{meta}</div>
    <pre className="draft-body">{body || 'Body unavailable for this draft.'}</pre>
  </div>
);

// ---------------------------------------------------------------- inspector

interface InspectorProps {
  profile: JobsProfileId;
  kind: JobsProfileKind;
  job: JobSummary | null;
  detail: JobDetail | null;
  loading: boolean;
  error: string | null;
  tab: InspectorTab;
  setTab: (t: InspectorTab) => void;
  tailoring: boolean;
  floorLabel: string;
  onStatus: (s: JobStatus) => void;
  onTailor: () => void;
  onBlock: () => void;
  onDraft: () => void;
  onClose?: () => void;
  onNotify: (msg: string) => void;
  onReloadDetail: () => void;
  outreachNameRef: React.RefObject<HTMLInputElement>;
}

const Inspector: React.FC<InspectorProps> = ({
  profile,
  kind,
  job,
  detail,
  loading,
  error,
  tab,
  setTab,
  tailoring,
  floorLabel,
  onStatus,
  onTailor,
  onBlock,
  onDraft,
  onClose,
  onNotify,
  onReloadDetail,
  outreachNameRef,
}) => {
  if (!job) {
    return (
      <div className="inspector-empty">
        <div className="fs-15 fw-500">Select a job</div>
        <div className="fs-13 text-faint mt-8">
          Use <kbd>j</kbd> / <kbd>k</kbd> to move, <kbd>s</kbd> save, <kbd>x</kbd> skip, <kbd>o</kbd> open apply,{' '}
          <kbd>t</kbd> tailor, <kbd>/</kbd> search.
        </div>
      </div>
    );
  }
  const d = detail && detail.id === job.id ? detail : null;
  const view: JobSummary = d || job;
  const isLaw = kind === 'law';
  const signals = fitSignals(view, isLaw);
  const components = visibleScoreComponents(view.score_components);
  const contactEmail = isLaw ? (view.contact_email || '').trim() : '';
  const targetMonths = isLaw ? view.target_months || [] : [];
  const copyEmail = async () => {
    onNotify((await copyText(contactEmail)) ? `Copied ${contactEmail}` : 'Clipboard unavailable');
  };

  return (
    <div className="inspector">
      <header className="inspector-head">
        <div className="row-between" style={{ alignItems: 'flex-start', gap: 12 }}>
          <div style={{ minWidth: 0 }}>
            <div className="inspector-company">
              {view.company_name}
              {view.company_domain && <span className="text-faint"> · {view.company_domain}</span>}
            </div>
            <h2 className="inspector-title">{view.title}</h2>
            <div className="inspector-meta">
              <span>{locationText(view)}</span>
              {view.department && <span className="text-faint">{view.department}</span>}
              {view.posted_at && <span className="text-faint">Posted {shortDate(view.posted_at)}</span>}
              {view.similar_req_count > 0 && (
                <span className="job-similar tabular">+{view.similar_req_count} similar</span>
              )}
              {view.stretch_flag && <span className="job-flag-warn">{view.stretch_flag}</span>}
              {isLaw && <DeadlinePill deadline={view.application_deadline} />}
              {targetMonths.length > 0 && <span className="text-faint">For {targetMonths.join(', ')}</span>}
            </div>
            {isLaw && <LawTags job={view} className="law-tags-lg" />}
          </div>
          {onClose && (
            <button type="button" className="btn-icon" onClick={onClose} aria-label="Close job">
              <X size={18} />
            </button>
          )}
        </div>

        {isLaw ? (
          <div className="inspector-salary">
            <div className="inspector-salary-main">
              <span className="law-comp-label">{view.opportunity_type === 'fresher' ? 'A0 comp' : 'Stipend'}</span>
              <span className="inspector-salary-value tabular">{stipendText(view)}</span>
            </div>
            {contactEmail ? (
              <button
                type="button"
                className="btn btn-ghost btn-xs law-email"
                onClick={() => void copyEmail()}
                title="Copy contact email"
              >
                <Mail size={13} />
                <span className="mono truncate">{contactEmail}</span>
                <Copy size={13} />
              </button>
            ) : (
              <span className="fs-12 text-faint">No contact email listed</span>
            )}
          </div>
        ) : (
        <div className="inspector-salary">
          <div className="inspector-salary-main">
            <span className="inspector-salary-value tabular">{stripEstPrefix(view.salary_display) || compactSalary(view)}</span>
            <SourceTag source={view.salary_source} />
            <TierBadge tier={view.comp_tier} />
          </div>
          <span className={`pill ${view.meets_comp_floor ? 'pill-ok' : 'pill-warn'}`}>
            {view.meets_comp_floor ? `Meets ${floorLabel} floor` : `Below ${floorLabel} floor`}
          </span>
        </div>
        )}

        {isLaw ? (
        <div className="inspector-actions">
          <a
            className="btn btn-primary btn-sm"
            href={view.apply_url}
            target="_blank"
            rel="noopener noreferrer"
            title="Opens the posting or firm portal in a new tab. Nothing is submitted for you."
          >
            Apply / Portal <ArrowUpRight size={15} />
          </a>
          <button type="button" className="btn btn-subtle btn-sm" onClick={onTailor} disabled={tailoring}>
            {tailoring ? <span className="spinner" /> : <FileText size={15} />}
            {tailoring ? 'Tailoring…' : view.has_tailored_pdf ? 'Re-tailor Law CV' : 'Tailor Law CV'}
          </button>
          <button type="button" className="btn btn-subtle btn-sm" onClick={onDraft}>
            <Mail size={15} /> Draft Cover Email
          </button>
          <select
            className="status-select"
            value={view.status}
            onChange={(e) => onStatus(e.target.value as JobStatus)}
            aria-label="Status"
          >
            {JOB_STATUSES.map((s) => (
              <option key={s} value={s}>
                {statusLabel(s)}
              </option>
            ))}
          </select>
          <span className="inspector-actions-end">
            <button
              type="button"
              className="btn btn-ghost btn-sm"
              onClick={() => onStatus('skipped')}
              disabled={view.status === 'skipped'}
              title="Skip (x)"
            >
              <SkipForward size={15} /> Skip
            </button>
            <button
              type="button"
              className="btn btn-ghost btn-sm btn-ghost-bad"
              onClick={onBlock}
              disabled={!view.company_domain}
              title={view.company_domain ? 'Block firm' : 'No firm domain to block'}
            >
              <Ban size={15} /> Block firm
            </button>
          </span>
        </div>
        ) : (
        <div className="inspector-actions">
          <a
            className="btn btn-primary btn-sm"
            href={view.apply_url}
            target="_blank"
            rel="noopener noreferrer"
            title="Opens the company's application page in a new tab. Nothing is submitted for you."
          >
            Open apply <ArrowUpRight size={15} />
          </a>
          <button type="button" className="btn btn-subtle btn-sm" onClick={onTailor} disabled={tailoring}>
            {tailoring ? <span className="spinner" /> : <FileText size={15} />}
            {tailoring ? 'Tailoring…' : view.has_tailored_pdf ? 'Re-tailor PDF' : 'Tailor resume PDF'}
          </button>
          <button type="button" className="btn btn-subtle btn-sm" onClick={onDraft}>
            <Mail size={15} /> Draft outreach
          </button>
          <select
            className="status-select"
            value={view.status}
            onChange={(e) => onStatus(e.target.value as JobStatus)}
            aria-label="Status"
          >
            {JOB_STATUSES.map((s) => (
              <option key={s} value={s}>
                {statusLabel(s)}
              </option>
            ))}
          </select>
          <span className="inspector-actions-end">
          <button
            type="button"
            className="btn btn-ghost btn-sm"
            onClick={() => onStatus('skipped')}
            disabled={view.status === 'skipped'}
            title="Skip (x)"
          >
            <SkipForward size={15} /> Skip
          </button>
          <button type="button" className="btn btn-ghost btn-sm btn-ghost-bad" onClick={onBlock} title="Block company">
            <Ban size={15} /> Block
          </button>
          </span>
        </div>
        )}
      </header>

      <section className="inspector-score">
        <div className="inspector-score-head">
          <ScoreBadge score={view.fit_score} size="lg" />
          <div style={{ minWidth: 0 }}>
            <div className="fs-13 fw-500">Why it scored {view.fit_score}</div>
            {signals.length > 0 && (
              <dl className="fit-signals">
                {signals.map((sig) => (
                  <div key={`${sig.label}:${sig.value}`} className="fit-signal">
                    <dt>{sig.label}</dt>
                    <dd className={sig.warn ? 'text-warn' : undefined}>{sig.value}</dd>
                  </div>
                ))}
              </dl>
            )}
          </div>
        </div>
        {components.length > 0 && <ScoreBars components={components} />}
        {view.matched_skills.length > 0 && (
          <div className="skill-row">
            {view.matched_skills.map((s) => (
              <span key={s} className="skill-pill">
                {s}
              </span>
            ))}
          </div>
        )}
        {d && d.similar_reqs.length > 0 && (
          <details className="similar">
            <summary>
              {d.similar_reqs.length} similar req{d.similar_reqs.length === 1 ? '' : 's'} at {view.company_name}
            </summary>
            <ul>
              {d.similar_reqs.map((s) => (
                <li key={s.id}>
                  <span className="tabular text-faint">{s.fit_score}</span>
                  <span className="truncate">{s.location || remoteLabel(s.remote_type)}</span>
                  <a href={s.apply_url} target="_blank" rel="noopener noreferrer" className="text-dim">
                    Open <ArrowUpRight size={12} />
                  </a>
                </li>
              ))}
            </ul>
          </details>
        )}
      </section>

      <nav className="inspector-tabs" role="tablist">
        {(
          [
            ['jd', isLaw ? 'Posting' : 'Job description'],
            ['pdf', isLaw ? 'Tailored CV' : 'Tailored PDF'],
            [
              'outreach',
              isLaw
                ? d && d.outreach.length
                  ? `Cover emails · ${d.outreach.length}`
                  : 'Cover emails'
                : d && d.outreach.length
                  ? `Outreach drafts · ${d.outreach.length}`
                  : 'Outreach drafts',
            ],
          ] as [InspectorTab, string][]
        ).map(([id, label]) => (
          <button
            key={id}
            type="button"
            role="tab"
            aria-selected={tab === id}
            className={`inspector-tab ${tab === id ? 'active' : ''}`}
            onClick={() => setTab(id)}
          >
            {label}
            {id === 'pdf' && d?.latest_pdf && <Check size={13} className="text-accent" />}
          </button>
        ))}
      </nav>

      <section className="inspector-body">
        {error && !d ? (
          <div className="banner banner-bad">
            <span>{error}</span>
            <button type="button" className="btn btn-ghost btn-xs" onClick={onReloadDetail}>
              Retry
            </button>
          </div>
        ) : !d ? (
          <div className="inspector-loading">{loading && <span className="spinner" />}</div>
        ) : tab === 'jd' ? (
          <JobDescription text={d.jd_text} />
        ) : tab === 'pdf' ? (
          d.latest_pdf ? (
            <PdfPreview
              url={d.latest_pdf.pdf_url}
              name={d.latest_pdf.pdf_name}
              pageCount={d.latest_pdf.page_count}
              createdAt={d.latest_pdf.created_at}
            />
          ) : isLaw ? (
            <div className="jobs-empty-inline">
              <div className="fs-15 fw-500" style={{ color: 'var(--text)' }}>
                No tailored CV yet
              </div>
              <div className="mt-8">
                Builds a 1-page law CV for this firm and role, reordering experience and practice highlights. Takes a few
                seconds.
              </div>
              <button type="button" className="btn btn-subtle btn-sm mt-16" onClick={onTailor} disabled={tailoring}>
                {tailoring ? <span className="spinner" /> : <FileText size={15} />}
                Tailor Law CV
              </button>
            </div>
          ) : (
            <div className="jobs-empty-inline">
              <div className="fs-15 fw-500" style={{ color: 'var(--text)' }}>
                No tailored resume yet
              </div>
              <div className="mt-8">
                Builds a 1-page PDF from your canonical LaTeX resume, reordering bullets and skills for this JD. Takes a
                few seconds.
              </div>
              <button type="button" className="btn btn-subtle btn-sm mt-16" onClick={onTailor} disabled={tailoring}>
                {tailoring ? <span className="spinner" /> : <FileText size={15} />}
                Tailor resume PDF
              </button>
            </div>
          )
        ) : (
          <OutreachPanel
            job={d}
            profile={profile}
            kind={kind}
            onNotify={onNotify}
            onDrafted={onReloadDetail}
            nameRef={outreachNameRef}
          />
        )}
      </section>
    </div>
  );
};

// ---------------------------------------------------------------- page

function PollElapsed({ startedAt }: { startedAt?: number | null }) {
  const active = usePageActivity();
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (!active || !startedAt) return;
    setNow(Date.now());
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [active, startedAt]);
  const elapsed = startedAt ? Math.max(0, Math.round(now / 1000 - startedAt)) : 0;
  return <span className="tabular text-dim">{Math.floor(elapsed / 60)}:{String(elapsed % 60).padStart(2, '0')}</span>;
}

export const JobsPage: React.FC<JobsPageProps> = ({ onNotify, whoami }) => {
  const canSwitchProfiles =
    whoami?.role !== 'member' && (whoami?.capabilities?.jobsAllProfiles ?? true);
  const userDefaultProfile: JobsProfileId = isJobsProfileId(whoami?.job_profile)
    ? whoami.job_profile
    : 'ayush';

  const [profile, setProfile] = useState<JobsProfileId>(() => {
    if (!canSwitchProfiles) return userDefaultProfile;
    const urlProf = profileFromLocation(window.location.pathname, window.location.search);
    const hasExplicit =
      /\/jobs\/([a-z0-9_-]+)\/?$/i.test(window.location.pathname) ||
      new URLSearchParams(window.location.search).has('profile');
    return hasExplicit ? urlProf : userDefaultProfile;
  });
  const [profiles, setProfiles] = useState<JobsProfileInfo[] | null>(null);
  const [sweQuery, setSweQuery] = useState<JobsQuery>(DEFAULT_QUERY);
  const [lawQuery, setLawQuery] = useState<LawJobsQuery>(DEFAULT_LAW_QUERY);
  const [searchInput, setSearchInput] = useState('');
  const [practiceInput, setPracticeInput] = useState('');
  const [jobs, setJobs] = useState<JobSummary[]>([]);
  const [total, setTotal] = useState(0);
  const [listLoading, setListLoading] = useState(true);
  const [listError, setListError] = useState<string | null>(null);
  const [unavailable, setUnavailable] = useState<string | null>(null);
  const [stats, setStats] = useState<JobsStats | null>(null);
  const [poll, setPoll] = useState<PollState | null>(null);
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const [detail, setDetail] = useState<JobDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);
  const [tab, setTab] = useState<InspectorTab>('jd');
  const [tailoring, setTailoring] = useState<{ profile: JobsProfileId; id: number } | null>(null);
  const [rescoring, setRescoring] = useState(false);
  const [confirmBlock, setConfirmBlock] = useState<JobSummary | null>(null);
  const [blocking, setBlocking] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const pageActive = usePageActivity();

  const profileInfo = profiles?.find((p) => p.id === profile) || null;
  const kind: JobsProfileKind = profileInfo?.kind || STATIC_PROFILES[profile].kind;
  const isLaw = kind === 'law';
  const profileLabel = profileInfo?.label || STATIC_PROFILES[profile].label;
  const query: AnyJobsQuery = isLaw ? lawQuery : sweQuery;

  const narrow = useMediaQuery('(max-width: 1023px)');
  const searchRef = useRef<HTMLInputElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const outreachNameRef = useRef<HTMLInputElement>(null);
  const statsAbort = useRef<AbortController | null>(null);
  const profilesAbort = useRef<AbortController | null>(null);
  const listAbort = useRef<AbortController | null>(null);
  const detailAbort = useRef<AbortController | null>(null);
  const jobsRef = useRef<JobSummary[]>([]);
  const selectedRef = useRef<number | null>(null);
  const queryRef = useRef<AnyJobsQuery>(query);
  const narrowRef = useRef(narrow);
  // Updated synchronously on switch so responses for the previous profile are dropped.
  const profileRef = useRef(profile);
  const kindRef = useRef(kind);
  jobsRef.current = jobs;
  selectedRef.current = selectedId;
  queryRef.current = query;
  narrowRef.current = narrow;
  profileRef.current = profile;
  kindRef.current = kind;

  // Debounced search → query
  useEffect(() => {
    const t = window.setTimeout(() => {
      if (kindRef.current === 'law') {
        setLawQuery((q) => (q.search === searchInput ? q : { ...q, search: searchInput }));
      } else {
        setSweQuery((q) => (q.search === searchInput ? q : { ...q, search: searchInput }));
      }
    }, 180);
    return () => window.clearTimeout(t);
  }, [searchInput]);

  // Debounced practice filter → law query
  useEffect(() => {
    const t = window.setTimeout(() => {
      setLawQuery((q) => (q.practice === practiceInput ? q : { ...q, practice: practiceInput }));
    }, 220);
    return () => window.clearTimeout(t);
  }, [practiceInput]);

  const loadProfiles = useCallback(async () => {
    try {
      profilesAbort.current?.abort();
      const ctrl = new AbortController();
      profilesAbort.current = ctrl;
      const res = await jobsApi.profiles(ctrl.signal);
      if (!ctrl.signal.aborted && Array.isArray(res.profiles)) setProfiles(res.profiles);
    } catch {
      // Static labels keep the switcher usable.
    }
  }, []);

  useEffect(() => {
    if (!pageActive) return;
    void loadProfiles();
    return () => {
      profilesAbort.current?.abort();
      statsAbort.current?.abort();
      listAbort.current?.abort();
      detailAbort.current?.abort();
    };
  }, [loadProfiles, pageActive]);

  const loadList = useCallback(async (opts?: { quiet?: boolean }) => {
    listAbort.current?.abort();
    const ctrl = new AbortController();
    listAbort.current = ctrl;
    if (!opts?.quiet) setListLoading(true);
    const reqProfile = profileRef.current;
    try {
      const res = await jobsApi.list(reqProfile, queryRef.current, ctrl.signal);
      if (ctrl.signal.aborted || profileRef.current !== reqProfile) return;
      setJobs(res.jobs);
      setTotal(res.total);
      setListError(null);
      setUnavailable(null);
      const sel = selectedRef.current;
      if (!narrowRef.current && (sel == null || !res.jobs.some((j) => j.id === sel)) && res.jobs.length) {
        // Keep the inspector populated on desktop: keep a selection that fell out of the filter
        // only if nothing else is selected yet.
        if (sel == null) setSelectedId(res.jobs[0].id);
      }
    } catch (err) {
      if (ctrl.signal.aborted || profileRef.current !== reqProfile) return;
      if (err instanceof ApiError && err.status === 503) setUnavailable(err.message);
      setListError(errMsg(err));
    } finally {
      if (!ctrl.signal.aborted) setListLoading(false);
    }
  }, []);

  const loadStats = useCallback(async () => {
    const reqProfile = profileRef.current;
    try {
      statsAbort.current?.abort();
      const ctrl = new AbortController();
      statsAbort.current = ctrl;
      const st = await jobsApi.stats(reqProfile, ctrl.signal);
      if (ctrl.signal.aborted || profileRef.current !== reqProfile) return;
      setStats(st);
      setPoll(st.poll);
    } catch {
      // list error banner covers outages
    }
  }, []);

  const loadDetail = useCallback(async (id: number, opts?: { quiet?: boolean }) => {
    detailAbort.current?.abort();
    const ctrl = new AbortController();
    detailAbort.current = ctrl;
    if (!opts?.quiet) {
      setDetailLoading(true);
      setDetailError(null);
    }
    const reqProfile = profileRef.current;
    try {
      const d = await jobsApi.detail(reqProfile, id, ctrl.signal);
      if (ctrl.signal.aborted || profileRef.current !== reqProfile) return;
      setDetail(d);
      setDetailError(null);
      // keep list row in sync with fresher detail data
      setJobs((list) => list.map((j) => (j.id === d.id ? { ...j, ...stripDetail(d) } : j)));
    } catch (err) {
      if (!ctrl.signal.aborted && profileRef.current === reqProfile) setDetailError(errMsg(err));
    } finally {
      if (!ctrl.signal.aborted) setDetailLoading(false);
    }
  }, []);

  useEffect(() => {
    if (pageActive) void loadList();
  }, [query, profile, loadList, pageActive]);

  useEffect(() => {
    if (pageActive) void loadStats();
  }, [profile, loadStats, pageActive]);

  /** Switch profile: reset that profile's filters, clear selection/detail/PDF, reload stats + list. */
  const applyProfile = useCallback((next: JobsProfileId) => {
    if (next === profileRef.current) return;
    listAbort.current?.abort();
    detailAbort.current?.abort();
    profileRef.current = next;
    setProfile(next);
    setSweQuery(DEFAULT_QUERY);
    setLawQuery(DEFAULT_LAW_QUERY);
    setSearchInput('');
    setPracticeInput('');
    setJobs([]);
    setTotal(0);
    setListError(null);
    setUnavailable(null);
    setListLoading(true);
    setStats(null);
    setPoll(null);
    setSelectedId(null);
    setDetail(null);
    setDetailError(null);
    setDetailLoading(false);
    setTab('jd');
    setConfirmBlock(null);
  }, []);

  const switchProfile = useCallback(
    (next: JobsProfileId) => {
      if (!canSwitchProfiles && next !== userDefaultProfile) return;
      if (next === profileRef.current) return;
      const { pathname, search } = window.location;
      const url = jobsUrlForProfile(pathname, search, next);
      if (`${pathname}${search}` !== url) window.history.pushState({ tab: 'jobs', profile: next }, '', url);
      applyProfile(next);
      void loadProfiles();
    },
    [canSwitchProfiles, userDefaultProfile, applyProfile, loadProfiles],
  );

  // URL → profile: enforce member confinement, canonicalise admin deep links, and follow back/forward.
  useEffect(() => {
    if (!canSwitchProfiles) {
      if (profileRef.current !== userDefaultProfile) {
        applyProfile(userDefaultProfile);
      }
      return;
    }
    const { pathname, search } = window.location;
    if (isJobsPath(pathname)) {
      const url = jobsUrlForProfile(pathname, search, profileRef.current);
      if (`${pathname}${search}` !== url) window.history.replaceState(window.history.state, '', url);
    }
    const onPop = () => {
      if (!isJobsPath(window.location.pathname)) return;
      applyProfile(profileFromLocation(window.location.pathname, window.location.search));
    };
    window.addEventListener('popstate', onPop);
    return () => window.removeEventListener('popstate', onPop);
  }, [canSwitchProfiles, userDefaultProfile, applyProfile]);

  useEffect(() => {
    if (selectedId == null) {
      setDetail(null);
      return;
    }
    if (pageActive) void loadDetail(selectedId);
    return () => detailAbort.current?.abort();
  }, [selectedId, loadDetail, pageActive]);

  // Live updates over the unified SSE bus
  useEffect(() => {
    if (!pageActive) return;
    let missedUpdates = false;
    let timer = 0;
    let profilesTimer = 0;
    let pendingDetail = false;
    const flush = () => {
      timer = 0;
      void loadList({ quiet: true });
      void loadStats();
      const sel = selectedRef.current;
      if (pendingDetail && sel != null) void loadDetail(sel, { quiet: true });
      pendingDetail = false;
    };
    const refreshProfiles = () => {
      if (!profilesTimer)
        profilesTimer = window.setTimeout(() => {
          profilesTimer = 0;
          void loadProfiles();
        }, 800);
    };
    const stop = connectSse('/pc/api/stream?topics=jobs', {
      onError: () => { missedUpdates = true; },
      onOpen: () => {
        // The snapshot covers poll state only. Reconcile changes missed while disconnected.
        if (!missedUpdates) return;
        missedUpdates = false;
        pendingDetail = true;
        refreshProfiles();
        if (!timer) timer = window.setTimeout(flush, 450);
      },
      onEvent: (event, data) => {
        if (event !== 'jobs') return;
        let ev: JobsEvent;
        try {
          ev = JSON.parse(data) as JobsEvent;
        } catch {
          return;
        }
        const active = profileRef.current;
        const evProfile: JobsProfileId = ev.profile || 'ayush';
        if (ev.type === 'snapshot') {
          const polls = ev.polls || {};
          const mine = polls[active] || (evProfile === active ? ev.poll : undefined);
          if (mine) setPoll(mine);
          setProfiles((ps) => ps && ps.map((p) => (polls[p.id] ? { ...p, poll: polls[p.id] } : p)));
          return;
        }
        if (ev.poll) {
          const pollState = ev.poll;
          setProfiles((ps) => ps && ps.map((p) => (p.id === evProfile ? { ...p, poll: pollState } : p)));
        }
        // Other profile: only its switcher badge/counts update.
        if (evProfile !== active) {
          if (ev.type !== 'poll_started') refreshProfiles();
          return;
        }
        if (ev.poll) setPoll(ev.poll);
        const law = kindRef.current === 'law';
        if (ev.type === 'poll_done') {
          const r = ev.poll?.last_result;
          onNotify(
            law
              ? `Law poll done · ${r?.jobs_inserted ?? 0} new, ${r?.jobs_updated ?? 0} updated across ${r?.companies_polled ?? 0} sources`
              : `ATS poll done · ${r?.jobs_inserted ?? 0} new, ${r?.jobs_updated ?? 0} updated across ${r?.companies_polled ?? 0} boards`,
          );
        } else if (ev.type === 'poll_failed') {
          onNotify(`${law ? 'Law' : 'ATS'} poll failed: ${ev.poll?.error || 'unknown error'}`);
        }
        if (ev.type === 'poll_started') return;
        refreshProfiles();
        if (ev.job_id == null || ev.job_id === selectedRef.current) pendingDetail = true;
        if (!timer) timer = window.setTimeout(flush, 450);
      },
    });
    return () => {
      stop();
      if (timer) window.clearTimeout(timer);
      if (profilesTimer) window.clearTimeout(profilesTimer);
    };
  }, [loadList, loadStats, loadDetail, loadProfiles, onNotify, pageActive]);

  // Only the small elapsed label needs a one-second clock.
  useEffect(() => {
    if (!pageActive) return;
    setNow(Date.now());
    const t = window.setInterval(() => setNow(Date.now()), 30_000);
    return () => window.clearInterval(t);
  }, [pageActive]);

  const selectedJob = useMemo(
    () => jobs.find((j) => j.id === selectedId) || (detail && detail.id === selectedId ? detail : null),
    [jobs, selectedId, detail],
  );

  const select = useCallback((id: number) => {
    setSelectedId(id);
    setTab((t) => (t === 'outreach' ? 'jd' : t));
  }, []);

  // Scroll selected row into view
  useEffect(() => {
    if (selectedId == null || !listRef.current) return;
    const el = listRef.current.querySelector<HTMLElement>(`[data-job-id="${selectedId}"]`);
    el?.scrollIntoView({ block: 'nearest' });
  }, [selectedId]);

  const moveSelection = useCallback(
    (delta: number) => {
      const list = jobsRef.current;
      if (!list.length) return;
      const idx = list.findIndex((j) => j.id === selectedRef.current);
      const next = idx < 0 ? 0 : Math.max(0, Math.min(list.length - 1, idx + delta));
      select(list[next].id);
    },
    [select],
  );

  const changeStatus = useCallback(
    async (job: JobSummary, status: JobStatus) => {
      if (job.status === status) return;
      const list = jobsRef.current;
      const idx = list.findIndex((j) => j.id === job.id);
      const keep = matchesStatusFilter(queryRef.current.status, status);
      // Optimistic update; advance selection if the row leaves the current filter.
      if (keep) {
        setJobs(list.map((j) => (j.id === job.id ? { ...j, status } : j)));
      } else {
        const remaining = list.filter((j) => j.id !== job.id);
        setJobs(remaining);
        setTotal((t) => Math.max(0, t - 1));
        if (selectedRef.current === job.id) {
          const nextJob = remaining[Math.min(idx, remaining.length - 1)];
          if (narrowRef.current) setSelectedId(null);
          else setSelectedId(nextJob ? nextJob.id : null);
        }
      }
      setDetail((d) => (d && d.id === job.id ? { ...d, status } : d));
      const reqProfile = profileRef.current;
      try {
        await jobsApi.setStatus(reqProfile, job.id, status);
        onNotify(`${job.company_name} · ${statusLabel(status)}`);
        if (profileRef.current === reqProfile) void loadStats();
      } catch (err) {
        onNotify(`Couldn't update status: ${errMsg(err)}`);
        if (profileRef.current === reqProfile) void loadList({ quiet: true });
      }
    },
    [loadList, loadStats, onNotify],
  );

  const tailor = useCallback(
    async (job: JobSummary) => {
      if (tailoring != null) return;
      const reqProfile = profileRef.current;
      const law = kindRef.current === 'law';
      setTailoring({ profile: reqProfile, id: job.id });
      try {
        const res = await jobsApi.tailor(reqProfile, job.id);
        onNotify(
          law
            ? `Tailored law CV ready · ${job.company_name} · ${res.page_count} page`
            : `Tailored PDF ready · ${res.page_count} page · ${res.track}`,
        );
        if (profileRef.current === reqProfile) {
          setJobs((list) => list.map((j) => (j.id === job.id ? { ...j, has_tailored_pdf: true } : j)));
          if (selectedRef.current === job.id) {
            setTab('pdf');
            void loadDetail(job.id, { quiet: true });
          }
        }
      } catch (err) {
        onNotify(`Tailoring failed: ${errMsg(err)}`);
      } finally {
        setTailoring(null);
      }
    },
    [tailoring, loadDetail, onNotify],
  );

  const startPoll = useCallback(async () => {
    try {
      const reqProfile = profileRef.current;
      const res = await jobsApi.poll(reqProfile);
      if (profileRef.current === reqProfile) setPoll(res.poll);
      if (!res.started) onNotify('A poll is already running');
    } catch (err) {
      onNotify(`Couldn't start poll: ${errMsg(err)}`);
    }
  }, [onNotify]);

  const rescore = useCallback(async () => {
    setRescoring(true);
    const reqProfile = profileRef.current;
    try {
      const res = await jobsApi.rescore(reqProfile);
      onNotify(
        kindRef.current === 'law'
          ? `Rescored ${res.rescored} roles`
          : `Rescored ${res.rescored} jobs · ${res.comp_aligned} comp-aligned`,
      );
      if (profileRef.current !== reqProfile) return;
      void loadList({ quiet: true });
      void loadStats();
      const sel = selectedRef.current;
      if (sel != null) void loadDetail(sel, { quiet: true });
    } catch (err) {
      onNotify(`Rescore failed: ${errMsg(err)}`);
    } finally {
      setRescoring(false);
    }
  }, [loadDetail, loadList, loadStats, onNotify]);

  const doBlock = useCallback(async () => {
    const job = confirmBlock;
    if (!job) return;
    setBlocking(true);
    try {
      const reqProfile = profileRef.current;
      const res = await jobsApi.blockCompany(reqProfile, job.company_domain);
      onNotify(`Blocked ${res.domain} · ${res.skipped_jobs} open job${res.skipped_jobs === 1 ? '' : 's'} skipped`);
      setConfirmBlock(null);
      if (profileRef.current !== reqProfile) return;
      const remaining = jobsRef.current.filter((j) => j.company_domain !== job.company_domain);
      setJobs(remaining);
      if (selectedRef.current != null && !remaining.some((j) => j.id === selectedRef.current)) {
        setSelectedId(narrowRef.current ? null : remaining[0]?.id ?? null);
      }
      void loadList({ quiet: true });
      void loadStats();
    } catch (err) {
      onNotify(`Couldn't block: ${errMsg(err)}`);
    } finally {
      setBlocking(false);
    }
  }, [confirmBlock, loadList, loadStats, onNotify]);

  const openDraft = useCallback(() => {
    setTab('outreach');
    window.setTimeout(() => outreachNameRef.current?.focus(), 60);
  }, []);

  // Keyboard shortcuts
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.metaKey || e.ctrlKey || e.altKey) return;
      if (confirmBlock) {
        if (e.key === 'Escape') setConfirmBlock(null);
        return;
      }
      if (isTypingTarget(e.target)) {
        if (e.key === 'Escape' && e.target instanceof HTMLElement) e.target.blur();
        return;
      }
      const job = jobsRef.current.find((j) => j.id === selectedRef.current) || null;
      switch (e.key) {
        case 'j':
          e.preventDefault();
          moveSelection(1);
          break;
        case 'k':
          e.preventDefault();
          moveSelection(-1);
          break;
        case '/':
          e.preventDefault();
          searchRef.current?.focus();
          searchRef.current?.select();
          break;
        case 's':
          if (job) void changeStatus(job, job.status === 'saved' ? 'new' : 'saved');
          break;
        case 'x':
          if (job) void changeStatus(job, 'skipped');
          break;
        case 'o':
          if (job) openExternal(job.apply_url);
          break;
        case 't':
          if (job) void tailor(job);
          break;
        case 'Escape':
          if (narrowRef.current && selectedRef.current != null) setSelectedId(null);
          break;
        default:
          break;
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [changeStatus, confirmBlock, moveSelection, tailor]);

  const floorLpa = Number(stats?.comp_floor?.min_tc_lpa ?? 80);
  const floorLabel = `₹${Math.round(floorLpa)}L`;
  const pollRunning = Boolean(poll?.running);
  const lastPolled = stats?.last_poll_at ? relativeTime(stats.last_poll_at, now) : 'never';
  const saved = stats?.status_funnel.saved ?? 0;
  const applied = (stats?.status_funnel.applied ?? 0) + (stats?.status_funnel.interviewing ?? 0) + (stats?.status_funnel.offer ?? 0);

  const setQ = (patch: Partial<JobsQuery>) => setSweQuery((q) => ({ ...q, ...patch }));
  const setLawQ = (patch: Partial<LawJobsQuery>) => setLawQuery((q) => ({ ...q, ...patch }));
  const resetFilters = () => {
    setSearchInput('');
    setPracticeInput('');
    if (isLaw) setLawQuery(DEFAULT_LAW_QUERY);
    else setSweQuery(DEFAULT_QUERY);
  };
  const retryProfile = () => {
    void loadList();
    void loadStats();
    void loadProfiles();
  };

  const funnel = stats?.status_funnel;
  const statNum = (v: number | undefined) => (stats ? v ?? 0 : '—');
  const lawInternships = stats
    ? (stats.by_opportunity_type?.internship ?? 0) + (stats.by_opportunity_type?.assessment_internship ?? 0)
    : '—';

  const inspector = (
    <Inspector
      profile={profile}
      kind={kind}
      job={selectedJob}
      detail={detail}
      loading={detailLoading}
      error={detailError}
      tab={tab}
      setTab={setTab}
      tailoring={selectedJob != null && tailoring?.profile === profile && tailoring.id === selectedJob.id}
      floorLabel={floorLabel}
      onStatus={(s) => selectedJob && void changeStatus(selectedJob, s)}
      onTailor={() => selectedJob && void tailor(selectedJob)}
      onBlock={() => selectedJob && setConfirmBlock(selectedJob)}
      onDraft={openDraft}
      onClose={narrow ? () => setSelectedId(null) : undefined}
      onNotify={onNotify}
      onReloadDetail={() => selectedId != null && void loadDetail(selectedId)}
      outreachNameRef={outreachNameRef}
    />
  );

  return (
    <div className="jobs-page">
      <div className="jobs-top">
        <div className="page-header jobs-header">
          <div>
            <div className="status-line">
              <span
                className={`dot ${unavailable ? (isLaw ? 'dot-faint' : 'dot-bad') : pollRunning ? 'dot-warn' : 'dot-ok'}`}
              />
              <span>
                {unavailable
                  ? isLaw
                    ? 'Law engine not running yet'
                    : 'Job-search engine offline'
                  : pollRunning
                    ? `Polling ${stats?.active_companies ?? ''} ${isLaw ? 'sources' : 'boards'}…`
                    : `${stats?.active_companies ?? '—'} ${isLaw ? 'sources' : 'boards'} · polled ${lastPolled}`}
              </span>
            </div>
            <div className="jobs-title-row">
              <h1 className="page-title">Jobs</h1>
              {canSwitchProfiles && profile !== userDefaultProfile && (
                <span className="pill" style={{ background: 'var(--surface-raised)', color: 'var(--text-dim)' }}>
                  {profileLabel} · Law
                </span>
              )}
            </div>
          </div>
          <div className="row" style={{ gap: 8 }}>
            {canSwitchProfiles && (
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                style={{ color: 'var(--text-dim)' }}
                onClick={() => switchProfile(profile === 'ayush' ? 'amrita' : 'ayush')}
                title={profile === 'ayush' ? "Inspect Amrita's Law board" : 'Return to Ayush SWE board'}
              >
                <Scale size={14} />
                <span>{profile === 'ayush' ? 'View: Amrita (Law)' : 'Back to SWE'}</span>
              </button>
            )}
            <button
              type="button"
              className="btn btn-ghost btn-sm"
              onClick={rescore}
              disabled={rescoring || pollRunning || (isLaw && Boolean(unavailable))}
              title={isLaw ? 'Re-run scoring offline' : 'Re-run salary bands and scoring offline'}
            >
              {rescoring ? <span className="spinner" /> : <RefreshCw size={15} />}
              Rescore
            </button>
            <button
              type="button"
              className="btn btn-subtle btn-sm poll-btn"
              onClick={startPoll}
              disabled={pollRunning || (isLaw && Boolean(unavailable))}
            >
              {pollRunning ? (
                <>
                  <span className="spinner" />
                  <span>Polling</span>
                  <PollElapsed startedAt={poll?.started_at} />
                </>
              ) : (
                <>
                  <RefreshCw size={15} />
                  {isLaw ? 'Poll sources now' : 'Poll ATS now'}
                </>
              )}
            </button>
          </div>
        </div>

        {isLaw ? (
          <>
            <div className="jobs-stats jobs-stats-6">
              <div className="stat-cell">
                <div className="stat-label">Live Postings</div>
                <div className="stat-value">{statNum(stats?.by_source_type?.live_posting)}</div>
              </div>
              <div className="stat-cell">
                <div className="stat-label">Tier 1</div>
                <div className="stat-value">{statNum(stats?.by_firm_tier?.tier1)}</div>
              </div>
              <div className="stat-cell">
                <div className="stat-label">Internships</div>
                <div className="stat-value">{lawInternships}</div>
              </div>
              <div className="stat-cell">
                <div className="stat-label">Fresher (A0)</div>
                <div className="stat-value">{statNum(stats?.by_opportunity_type?.fresher)}</div>
              </div>
              <div className="stat-cell">
                <div className="stat-label">Firm Portals</div>
                <div className="stat-value">{statNum(stats?.by_source_type?.firm_portal)}</div>
              </div>
              <div className="stat-cell">
                <div className="stat-label">Shortlisted · Applied</div>
                <div className="stat-value">
                  {statNum(funnel?.saved)}
                  <span className="stat-unit">·</span> {stats ? applied : '—'}
                </div>
              </div>
            </div>

            <div className="chip-row jobs-elig-bar" role="radiogroup" aria-label="Year of study">
              {LAW_ELIGIBILITY_FILTERS.map((e) => {
                const on = lawQuery.eligibility === e.id;
                const count = stats?.by_eligibility?.[e.id];
                return (
                  <button
                    key={e.id}
                    type="button"
                    className={`chip ${on ? 'chip-selected' : ''}`}
                    onClick={() => setLawQ({ eligibility: e.id })}
                    aria-checked={on}
                    role="radio"
                    title={e.title}
                  >
                    {e.label}
                    {count != null && <span className="chip-count tabular">{count}</span>}
                  </button>
                );
              })}
            </div>

            <div className="jobs-filters jobs-filters-1">
              <div className="input-wrap jobs-search">
                <Search size={15} className="input-icon" />
                <input
                  ref={searchRef}
                  className="input input-with-icon input-sm"
                  placeholder="Search role, firm, location"
                  value={searchInput}
                  onChange={(e) => setSearchInput(e.target.value)}
                  aria-label="Search roles"
                />
                {searchInput ? (
                  <button type="button" className="jobs-search-clear" onClick={() => setSearchInput('')} aria-label="Clear search">
                    <X size={14} />
                  </button>
                ) : (
                  <kbd className="jobs-search-kbd">/</kbd>
                )}
              </div>
              <div className="input-wrap jobs-practice">
                <Scale size={15} className="input-icon" />
                <input
                  className="input input-with-icon input-sm"
                  placeholder="Practice area, e.g. M&A, Disputes"
                  value={practiceInput}
                  onChange={(e) => setPracticeInput(e.target.value)}
                  aria-label="Filter by practice area"
                />
                {practiceInput && (
                  <button
                    type="button"
                    className="jobs-search-clear"
                    onClick={() => setPracticeInput('')}
                    aria-label="Clear practice filter"
                  >
                    <X size={14} />
                  </button>
                )}
              </div>
              <span className="jobs-filter-sep" />
              <div className="segmented segmented-sm" role="radiogroup" aria-label="Source">
                {LAW_SOURCES.map((src) => (
                  <button
                    key={src.id}
                    type="button"
                    className={`segmented-btn ${lawQuery.sourceType === src.id ? 'active' : ''}`}
                    onClick={() => setLawQ({ sourceType: src.id })}
                    aria-checked={lawQuery.sourceType === src.id}
                    role="radio"
                  >
                    {src.label}
                  </button>
                ))}
              </div>
            </div>

            <div className="jobs-filters jobs-filters-law">
              <span className="jobs-filter-label">Type</span>
              {LAW_OPPORTUNITY_FILTERS.map((o) => {
                const on = lawQuery.opportunityTypes.includes(o.id);
                return (
                  <button
                    key={o.id}
                    type="button"
                    className={`chip chip-multi ${on ? 'chip-selected' : ''}`}
                    onClick={() => setLawQ({ opportunityTypes: toggleIn(lawQuery.opportunityTypes, o.id) })}
                    aria-pressed={on}
                  >
                    {on && <Check size={12} />}
                    {o.label}
                  </button>
                );
              })}
              <span className="jobs-filter-sep" />
              <span className="jobs-filter-label">Tier</span>
              {LAW_TIER_FILTERS.map((t) => {
                const on = lawQuery.firmTiers.includes(t.id);
                return (
                  <button
                    key={t.id}
                    type="button"
                    className={`chip chip-multi ${on ? 'chip-selected' : ''}`}
                    onClick={() => setLawQ({ firmTiers: toggleIn(lawQuery.firmTiers, t.id) })}
                    aria-pressed={on}
                  >
                    {on && <Check size={12} />}
                    {t.label}
                  </button>
                );
              })}
              <span className="jobs-filter-sep" />
              <span className="jobs-filter-label">City</span>
              {LAW_CITIES.map((c) => (
                <button
                  key={c.id}
                  type="button"
                  className={`chip ${lawQuery.city === c.id ? 'chip-selected' : ''}`}
                  onClick={() => setLawQ({ city: lawQuery.city === c.id ? null : c.id })}
                  aria-pressed={lawQuery.city === c.id}
                >
                  {c.label}
                </button>
              ))}
            </div>

            <div className="jobs-filters jobs-filters-2">
              <div className="segmented segmented-sm" role="radiogroup" aria-label="Status filter">
                {LAW_STATUS_FILTERS.map((st) => (
                  <button
                    key={st.id}
                    type="button"
                    className={`segmented-btn ${lawQuery.status === st.id ? 'active' : ''}`}
                    onClick={() => setLawQ({ status: st.id })}
                    aria-checked={lawQuery.status === st.id}
                    role="radio"
                  >
                    {st.label}
                  </button>
                ))}
              </div>
              <span className="grow" />
              <span className="fs-12 text-faint tabular">
                {listLoading ? 'Loading…' : `${total} role${total === 1 ? '' : 's'}`}
              </span>
              <div className="segmented segmented-sm" role="radiogroup" aria-label="Sort">
                {LAW_SORTS.map((so) => (
                  <button
                    key={so.id}
                    type="button"
                    className={`segmented-btn ${lawQuery.sort === so.id ? 'active' : ''}`}
                    onClick={() => setLawQ({ sort: so.id })}
                    aria-checked={lawQuery.sort === so.id}
                    role="radio"
                  >
                    {so.label}
                  </button>
                ))}
              </div>
            </div>
          </>
        ) : (
          <>
            <div className="jobs-stats">
              <div className="stat-cell">
                <div className="stat-label">Comp-aligned</div>
                <div className="stat-value">
                  {stats?.comp_aligned ?? '—'}
                  <span className="stat-unit">/ {stats?.total ?? '—'}</span>
                </div>
              </div>
              <div className="stat-cell">
                <div className="stat-label">Tier S</div>
                <div className="stat-value">{stats?.tiers.S ?? '—'}</div>
              </div>
              <div className="stat-cell">
                <div className="stat-label">Saved · Applied</div>
                <div className="stat-value">
                  {saved}
                  <span className="stat-unit">·</span> {applied}
                </div>
              </div>
              <div className="stat-cell">
                <div className="stat-label">Last polled</div>
                <div className="stat-value stat-value-sm">{lastPolled}</div>
              </div>
            </div>

            <div className="jobs-filters jobs-filters-1">
              <div className="input-wrap jobs-search">
                <Search size={15} className="input-icon" />
                <input
                  ref={searchRef}
                  className="input input-with-icon input-sm"
                  placeholder="Search title, company, location"
                  value={searchInput}
                  onChange={(e) => setSearchInput(e.target.value)}
                  aria-label="Search jobs"
                />
                {searchInput ? (
                  <button type="button" className="jobs-search-clear" onClick={() => setSearchInput('')} aria-label="Clear search">
                    <X size={14} />
                  </button>
                ) : (
                  <kbd className="jobs-search-kbd">/</kbd>
                )}
              </div>
              <button
                type="button"
                className={`chip ${sweQuery.compAligned ? 'active' : ''}`}
                onClick={() => setQ({ compAligned: !sweQuery.compAligned })}
                aria-pressed={sweQuery.compAligned}
                title="Only roles whose total comp meets your floor"
              >
                Comp ≥ {floorLabel}
              </button>
              <span className="jobs-filter-sep" />
              {SCOPES.map((s) => (
                <button
                  key={s.id}
                  type="button"
                  className={`chip ${sweQuery.scope === s.id ? 'chip-selected' : ''}`}
                  onClick={() => setQ({ scope: s.id })}
                  aria-pressed={sweQuery.scope === s.id}
                >
                  {s.label}
                </button>
              ))}
            </div>

            <div className="jobs-filters jobs-filters-2">
              <div className="segmented segmented-sm" role="radiogroup" aria-label="Status filter">
                {STATUS_FILTERS.map((s) => (
                  <button
                    key={s.id}
                    type="button"
                    className={`segmented-btn ${sweQuery.status === s.id ? 'active' : ''}`}
                    onClick={() => setQ({ status: s.id })}
                    aria-checked={sweQuery.status === s.id}
                    role="radio"
                  >
                    {s.label}
                  </button>
                ))}
              </div>
              <span className="grow" />
              <span className="fs-12 text-faint tabular">
                {listLoading ? 'Loading…' : `${total} job${total === 1 ? '' : 's'}`}
              </span>
              <div className="segmented segmented-sm" role="radiogroup" aria-label="Sort">
                {SORTS.map((s) => (
                  <button
                    key={s.id}
                    type="button"
                    className={`segmented-btn ${sweQuery.sort === s.id ? 'active' : ''}`}
                    onClick={() => setQ({ sort: s.id })}
                    aria-checked={sweQuery.sort === s.id}
                    role="radio"
                  >
                    {s.label}
                  </button>
                ))}
              </div>
            </div>
          </>
        )}
      </div>

      <div className="jobs-split">
        <div className="jobs-list-pane" ref={listRef} role="listbox" aria-label={isLaw ? 'Roles' : 'Jobs'}>
          {listError && jobs.length > 0 && (
            <div className="banner banner-warn" role="status">
              Showing the last results. {listError}
              <button type="button" className="btn btn-subtle btn-sm" onClick={() => void loadList()}>Retry</button>
            </div>
          )}
          {unavailable && !jobs.length && isLaw ? (
            <div className="jobs-empty" title={unavailable}>
              <Scale size={22} className="text-faint" />
              <div className="fs-15 fw-500 mt-8">{profileLabel}'s law engine isn't running yet</div>
              <div className="fs-13 text-faint mt-8">
                Roles, stats and CV tailoring show up here once it's online.
              </div>
              <button type="button" className="btn btn-subtle btn-sm mt-16" onClick={retryProfile}>
                Check again
              </button>
            </div>
          ) : unavailable && !jobs.length ? (
            <div className="jobs-empty">
              <div className="fs-15 fw-500">Job-search engine unavailable</div>
              <div className="fs-13 text-faint mt-8">{unavailable}</div>
              <button type="button" className="btn btn-subtle btn-sm mt-16" onClick={() => void loadList()}>
                Retry
              </button>
            </div>
          ) : listError && !jobs.length ? (
            <div className="jobs-empty">
              <div className="fs-15 fw-500">Couldn't load jobs</div>
              <div className="fs-13 text-faint mt-8">{listError}</div>
              <button type="button" className="btn btn-subtle btn-sm mt-16" onClick={() => void loadList()}>
                Retry
              </button>
            </div>
          ) : !listLoading && !jobs.length ? (
            <div className="jobs-empty">
              <div className="fs-15 fw-500">{isLaw ? 'No roles match' : 'No jobs match'}</div>
              <div className="fs-13 text-faint mt-8">
                {!isLaw && sweQuery.compAligned ? `Try turning off the ${floorLabel} comp filter or ` : 'Try '}
                clearing search and filters.
              </div>
              <button type="button" className="btn btn-subtle btn-sm mt-16" onClick={resetFilters}>
                Reset filters
              </button>
            </div>
          ) : isLaw ? (
            jobs.map((j) => <LawJobRow key={j.id} job={j} selected={j.id === selectedId} onSelect={select} />)
          ) : (
            jobs.map((j) => <JobRow key={j.id} job={j} selected={j.id === selectedId} onSelect={select} />)
          )}
          {listLoading && jobs.length === 0 && !listError && (
            <div className="jobs-empty">
              <span className="spinner" />
            </div>
          )}
        </div>

        {!narrow && <div className="jobs-inspector-pane">{inspector}</div>}
      </div>

      {narrow && selectedId != null && (
        <div className="jobs-sheet" role="dialog" aria-modal="true">
          {inspector}
        </div>
      )}

      {confirmBlock && (
        <div className="modal-backdrop" onClick={() => !blocking && setConfirmBlock(null)}>
          <div className="modal-sheet confirm-sheet" onClick={(e) => e.stopPropagation()}>
            <div className="card-pad">
              <div className="fs-15 fw-600">Block {confirmBlock.company_name}?</div>
              <div className="fs-13 text-dim mt-8">
                <span className="mono">{confirmBlock.company_domain}</span> will stop being polled, and its new and saved
                {isLaw ? 'roles' : 'jobs'} will be skipped. Tailoring and outreach for it will be refused.
              </div>
              <div className="row mt-16" style={{ gap: 8, justifyContent: 'flex-end' }}>
                <button type="button" className="btn btn-subtle btn-sm" onClick={() => setConfirmBlock(null)} disabled={blocking}>
                  Cancel
                </button>
                <button type="button" className="btn btn-danger btn-sm" onClick={doBlock} disabled={blocking}>
                  {blocking ? <span className="spinner" /> : <Ban size={15} />}
                  {isLaw ? 'Block firm' : 'Block company'}
                </button>
              </div>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};

/** Strip detail-only fields before merging fresher data back into a list row. */
function stripDetail(d: JobDetail): Partial<JobSummary> {
  const rest: Partial<JobDetail> = { ...d };
  delete rest.jd_text;
  delete rest.similar_reqs;
  delete rest.resumes;
  delete rest.latest_pdf;
  delete rest.outreach;
  return { ...rest, has_tailored_pdf: Boolean(d.latest_pdf) || d.has_tailored_pdf };
}

export default JobsPage;
