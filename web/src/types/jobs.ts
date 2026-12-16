// Shapes returned by the private /pc/api/jobs/* endpoints (see docs/JOBS_API.md).

export type JobStatus = 'new' | 'saved' | 'applied' | 'interviewing' | 'offer' | 'rejected' | 'skipped';
export type CompTier = 'S' | 'A' | 'B' | 'C';
export type RemoteType = 'remote_global' | 'remote_india' | 'onsite' | 'hybrid' | 'unknown';
export type JobSort = 'score' | 'salary' | 'newest';

// ---------------------------------------------------------------- profiles

export type JobsProfileId = 'ayush' | 'amrita';
export type JobsProfileKind = 'swe' | 'law';

export const JOBS_PROFILE_IDS: JobsProfileId[] = ['ayush', 'amrita'];
export const DEFAULT_JOBS_PROFILE: JobsProfileId = 'ayush';

export interface JobsProfileInfo {
  id: JobsProfileId;
  label: string;
  subtitle: string;
  kind: JobsProfileKind;
  available: boolean;
  total: number;
  top_matches: number;
  poll?: PollState;
  error?: string;
}

export interface JobsProfilesResponse {
  default: JobsProfileId;
  profiles: JobsProfileInfo[];
}

// ---------------------------------------------------------------- law vocabulary (kind == "law")

export type FirmTier = 'tier1' | 'tier2' | 'boutique' | 'inhouse';
export type OpportunityType = 'assessment_internship' | 'internship' | 'fresher' | 'inhouse';
export type LawSourceType = 'live_posting' | 'firm_portal';
export type LawCity = 'bengaluru' | 'mumbai' | 'pune' | 'delhi ncr' | 'remote';

/** Year-of-study eligibility stage the law engine assigns to each posting. */
export type EligibilityStage = 'current_year' | 'penultimate_assessment' | 'final_year_only' | 'fresher_pqe';
/** `?eligibility=` board filter (law profile only). */
export type LawEligibility = 'my_year' | 'internships' | 'assessment' | 'final_year' | 'all';
export const LAW_ELIGIBILITIES: LawEligibility[] = ['my_year', 'internships', 'assessment', 'final_year', 'all'];

export const FIRM_TIERS: FirmTier[] = ['tier1', 'tier2', 'boutique', 'inhouse'];
export const OPPORTUNITY_TYPES: OpportunityType[] = ['assessment_internship', 'internship', 'fresher', 'inhouse'];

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
  // Law fields: always sent by the server (null / [] on SWE jobs), optional here so older payloads stay valid.
  firm_tier?: FirmTier | null;
  opportunity_type?: OpportunityType | null;
  source_type?: LawSourceType | null;
  source_name?: string | null;
  practice_areas?: string[];
  application_deadline?: string | null;
  contact_email?: string | null;
  prior_relationship?: string | null;
  stipend_display?: string | null;
  target_months?: string[];
  eligibility_stage?: EligibilityStage | null;
  /** 1 when the candidate can apply in her current year of study. */
  eligible_for_current_year?: 0 | 1 | null;
  eligibility_label?: string | null;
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
  profile?: JobsProfileId;
  kind?: JobsProfileKind;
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
  profile?: JobsProfileId;
  kind?: JobsProfileKind;
  jobs: JobSummary[];
  count: number;
  total: number;
  limit: number;
  offset: number;
  sort: JobSort;
  /** Law profile only: the eligibility filter that was applied. */
  eligibility?: LawEligibility;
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
  profile?: JobsProfileId;
  kind?: JobsProfileKind;
  // Law profile only (canonical keys as in FirmTier / OpportunityType / LawSourceType).
  by_firm_tier?: Partial<Record<FirmTier, number>>;
  by_opportunity_type?: Partial<Record<OpportunityType, number>>;
  by_source_type?: Partial<Record<LawSourceType, number>>;
  /** Open-board counts per eligibility filter (absent on engines without year data). */
  by_eligibility?: Partial<Record<LawEligibility, number>>;
  profile_meta?: { subtitle?: string; [k: string]: unknown };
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

export type OutreachRoleType = 'hm' | 'recruiter' | 'hr' | 'partner';

export interface DraftOutreachRequest {
  recipient_name: string;
  recipient_email: string;
  /** SWE: hm | recruiter. Law: hr | partner | recruiter. */
  role_type: OutreachRoleType;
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
  /** Profile the event belongs to; missing means "ayush" (pre-profile servers). */
  profile?: JobsProfileId;
  poll?: PollState;
  /** snapshot only: poll state per profile id. */
  polls?: Partial<Record<JobsProfileId, PollState>>;
  job_id?: number;
  status?: JobStatus;
  domain?: string;
}

export interface JobsQuery {
  kind?: 'swe';
  compAligned: boolean;
  scope: 'all' | 'tier_s' | 'remote_global' | 'remote_india' | 'bengaluru';
  status: 'open' | JobStatus;
  sort: JobSort;
  search: string;
}

/** List filters for a law profile (kind == "law"). */
export interface LawJobsQuery {
  kind: 'law';
  eligibility: LawEligibility;
  sourceType: 'all' | LawSourceType;
  opportunityTypes: OpportunityType[];
  firmTiers: FirmTier[];
  city: LawCity | null;
  practice: string;
  status: 'open' | JobStatus;
  sort: JobSort;
  search: string;
}

export type AnyJobsQuery = JobsQuery | LawJobsQuery;
