// Shapes returned by the private /pc/api/jobs/* endpoints (see docs/JOBS_API.md).

export type JobStatus = 'new' | 'saved' | 'applied' | 'interviewing' | 'offer' | 'rejected' | 'skipped';
export type CompTier = 'S' | 'A' | 'B' | 'C';
export type RemoteType = 'remote_global' | 'remote_india' | 'onsite' | 'hybrid' | 'unknown';
export type JobSort = 'score' | 'salary' | 'newest';

export const JOB_STATUSES: JobStatus[] = ['new', 'saved', 'applied', 'interviewing', 'offer', 'rejected', 'skipped'];

export interface ScoreComponent {
  key: string;
  label: string;
  value: number;
  min: number;
  max: number;
}

export interface JobSummary {
  id: number;
  company_domain: string;
  company_name: string;
  company_tier: number;
  title: string;
  department: string;
  location: string;
  remote_type: RemoteType | string;
  apply_url: string;
  salary_display: string;
  salary_source: 'jd' | 'est';
  salary_min_lpa: number | null;
  salary_max_lpa: number | null;
  comp_tier: CompTier;
  meets_comp_floor: boolean;
  fit_score: number;
  fit_notes: string;
  score_components: ScoreComponent[];
  matched_skills: string[];
  matched_domains: string[];
  stretch_flag: string | null;
  min_yoe: number | null;
  status: JobStatus;
  db_status: string;
  similar_req_count: number;
  similar_job_ids: number[];
  has_tailored_pdf: boolean;
  posted_at: string | null;
  discovered_at: string | null;
  updated_at: string | null;
  applied_at: string | null;
}

export interface JobResume {
  id: number;
  page_count: number;
  tailor_notes: string;
  created_at: string | null;
  pdf_url: string;
  pdf_name: string;
}

export interface JobOutreach {
  id: number;
  step: string;
  status: string;
  subject: string;
  body: string;
  recipient_name: string | null;
  recipient_email: string | null;
  role_type: string | null;
  verify_status: string | null;
  gmail_draft_id: string | null;
  created_at: string | null;
  followup_due_at: string | null;
}

export interface SimilarReq {
  id: number;
  title: string;
  location: string;
  remote_type: string;
  apply_url: string;
  fit_score: number;
  status: string;
}

export interface JobDetail extends JobSummary {
  jd_text: string;
  similar_reqs: SimilarReq[];
  resumes: JobResume[];
  latest_pdf: {
    resume_id: number;
    pdf_url: string;
    pdf_name: string;
    page_count: number;
    created_at: string | null;
  } | null;
  outreach: JobOutreach[];
}

export interface JobsListResponse {
  available: boolean;
  jobs: JobSummary[];
  count: number;
  total: number;
  limit: number;
  offset: number;
  sort: JobSort;
}

export interface PollState {
  running: boolean;
  started_at: number | null;
  finished_at: number | null;
  last_result: {
    companies_polled?: number;
    companies_failed?: number;
    jobs_inserted?: number;
    jobs_updated?: number;
    error_count?: number;
    errors?: string[];
  } | null;
  error: string | null;
}

export interface JobsStats {
  available: boolean;
  total: number;
  india_eligible: number;
  comp_aligned: number;
  top_matches: number;
  jd_salary_count: number;
  tiers: Record<CompTier, number>;
  status_funnel: Record<JobStatus, number>;
  last_poll_at: string | null;
  active_companies: number;
  blocked_companies: number;
  comp_floor: { min_tc_lpa?: number; min_fixed_lpa?: number; [k: string]: unknown };
  poll: PollState;
}

export interface TailorResponse {
  ok: boolean;
  job_id: number;
  track: string;
  page_count: number;
  tailor_notes: string;
  resume_id: number;
  pdf_url: string;
  pdf_name: string;
}

export interface DraftOutreachRequest {
  recipient_name: string;
  recipient_email: string;
  role_type: 'hm' | 'recruiter';
  recipient_title?: string;
  custom_hook?: string;
}

export interface DraftOutreachResponse {
  ok: boolean;
  outreach_id: number;
  job_id: number;
  step: string;
  subject: string;
  body: string;
  warning: string | null;
  gmail_draft_id: string | null;
  sent: false;
}

export interface JobsEvent {
  type: 'poll_started' | 'poll_done' | 'poll_failed' | 'job_updated' | 'rescored' | 'company_blocked' | 'tailored' | 'snapshot';
  poll?: PollState;
  job_id?: number;
  status?: JobStatus;
  domain?: string;
}

export interface JobsQuery {
  compAligned: boolean;
  scope: 'all' | 'tier_s' | 'remote_global' | 'remote_india' | 'bengaluru';
  status: 'open' | JobStatus;
  sort: JobSort;
  search: string;
}
