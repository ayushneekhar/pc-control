package com.neekhar.pccontrol.feature.jobs

import androidx.compose.runtime.Immutable
import com.neekhar.pccontrol.feature.chat.ChatJobAttachment
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

/*
 * Wire models for `/pc/api/jobs` endpoints (see docs/JOBS_API.md).
 *
 * `PcApiClient.DefaultJson` ignores unknown keys but does NOT coerce JSON `null` into non-null
 * defaults, so every scalar the engine may leave empty is nullable here and exposed through
 * non-null convenience getters. `score_breakdown` and `comp_floor` are heterogeneous and ignored.
 */

/** Known Jobs profile ids (`?profile=` on every `/pc/api/jobs` endpoint). */
object JobsProfileIds {
    const val AYUSH = "ayush"
    const val AMRITA = "amrita"
    const val DEFAULT = AYUSH
    val KNOWN: Set<String> = setOf(AYUSH, AMRITA)

    /** Lower-cased known id, or null for blank / unknown values. */
    fun normalize(raw: String?): String? = raw?.trim()?.lowercase()?.takeIf { it in KNOWN }
}

/** Engine kind of a profile: `swe` (Ayush) or `law` (Amrita). */
object JobsProfileKind {
    const val SWE = "swe"
    const val LAW = "law"
}

/** One entry of `GET /pc/api/jobs/profiles`. */
@Immutable
@Serializable
data class JobsProfile(
    val id: String = JobsProfileIds.DEFAULT,
    val label: String? = null,
    val subtitle: String? = null,
    val kind: String? = null,
    val available: Boolean? = null,
    val total: Int? = null,
    @SerialName("top_matches") val topMatches: Int? = null,
    val poll: JobsPollState? = null,
    val error: String? = null,
) {
    val isLaw: Boolean
        get() = kind?.trim()?.lowercase()?.let { it == JobsProfileKind.LAW } ?: (id == JobsProfileIds.AMRITA)
    val displayLabel: String
        get() = label?.takeIf { it.isNotBlank() } ?: id.replaceFirstChar { it.titlecase(Locale.ROOT) }
}

@Immutable
@Serializable
data class JobsProfilesResponse(
    @SerialName("default") val defaultId: String? = null,
    val profiles: List<JobsProfile>? = null,
)

/** Used until (or if) `GET /pc/api/jobs/profiles` answers, e.g. on an older server. */
val FallbackJobsProfiles: List<JobsProfile> = listOf(
    JobsProfile(id = JobsProfileIds.AYUSH, label = "Ayush", subtitle = "SWE · ₹80L+ TC", kind = JobsProfileKind.SWE),
    JobsProfile(id = JobsProfileIds.AMRITA, label = "Amrita", subtitle = "Law · Intern & Fresher", kind = JobsProfileKind.LAW),
)

/** API-level status vocabulary, in pipeline order. */
enum class JobStatus(val wire: String, val label: String) {
    New("new", "New"),
    Saved("saved", "Saved"),
    Applied("applied", "Applied"),
    Interviewing("interviewing", "Interviewing"),
    Offer("offer", "Offer"),
    Rejected("rejected", "Rejected"),
    Skipped("skipped", "Skipped"),
    ;

    companion object {
        /** Maps API and raw engine (DB) statuses to [JobStatus]; unknown values fall back to [New]. */
        fun fromWire(raw: String?): JobStatus = when (raw?.trim()?.lowercase()) {
            "saved", "shortlisted", "tailored" -> Saved
            "applied" -> Applied
            "interviewing", "interview" -> Interviewing
            "offer" -> Offer
            "rejected" -> Rejected
            "skipped" -> Skipped
            else -> New
        }
    }
}

@Immutable
@Serializable
data class JobScoreComponent(
    val key: String? = null,
    val label: String? = null,
    val value: Double? = null,
    val max: Double? = null,
    val min: Double? = null,
)

@Immutable
@Serializable
data class JobSummary(
    val id: Long = 0L,
    @SerialName("company_domain") val companyDomain: String? = null,
    @SerialName("company_name") val companyName: String? = null,
    @SerialName("company_tier") val companyTier: Double? = null,
    val title: String? = null,
    val department: String? = null,
    val location: String? = null,
    @SerialName("remote_type") val remoteType: String? = null,
    @SerialName("apply_url") val applyUrl: String? = null,
    @SerialName("salary_display") val salaryDisplay: String? = null,
    @SerialName("salary_source") val salarySource: String? = null,
    @SerialName("salary_min_lpa") val salaryMinLpa: Double? = null,
    @SerialName("salary_max_lpa") val salaryMaxLpa: Double? = null,
    @SerialName("comp_tier") val compTier: String? = null,
    @SerialName("meets_comp_floor") val meetsCompFloor: Boolean? = null,
    @SerialName("fit_score") val fitScore: Double? = null,
    @SerialName("fit_notes") val fitNotes: String? = null,
    @SerialName("score_components") val scoreComponents: List<JobScoreComponent>? = null,
    @SerialName("matched_skills") val matchedSkills: List<String>? = null,
    @SerialName("matched_domains") val matchedDomains: List<String>? = null,
    @SerialName("stretch_flag") val stretchFlag: String? = null,
    @SerialName("min_yoe") val minYoe: Double? = null,
    val status: String? = null,
    @SerialName("db_status") val dbStatus: String? = null,
    @SerialName("similar_req_count") val similarReqCount: Int? = null,
    @SerialName("similar_job_ids") val similarJobIds: List<Long>? = null,
    @SerialName("has_tailored_pdf") val hasTailoredPdf: Boolean? = null,
    @SerialName("posted_at") val postedAt: String? = null,
    @SerialName("discovered_at") val discoveredAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("applied_at") val appliedAt: String? = null,
    // Law-profile fields (null / [] on SWE jobs; absent on older servers).
    @SerialName("firm_tier") val firmTier: String? = null,
    @SerialName("opportunity_type") val opportunityType: String? = null,
    @SerialName("source_type") val sourceType: String? = null,
    @SerialName("source_name") val sourceName: String? = null,
    @SerialName("practice_areas") val practiceAreas: List<String>? = null,
    @SerialName("application_deadline") val applicationDeadline: String? = null,
    @SerialName("contact_email") val contactEmail: String? = null,
    @SerialName("prior_relationship") val priorRelationship: String? = null,
    @SerialName("stipend_display") val stipendDisplay: String? = null,
    @SerialName("target_months") val targetMonths: List<String>? = null,
    // Year-of-study eligibility (law engine; null on SWE jobs and older servers).
    @SerialName("eligibility_stage") val eligibilityStage: String? = null,
    @SerialName("eligible_for_current_year") val eligibleForCurrentYear: Int? = null,
    @SerialName("eligibility_label") val eligibilityLabel: String? = null,
) {
    val displayCompany: String
        get() = companyName?.takeIf { it.isNotBlank() } ?: companyDomain?.takeIf { it.isNotBlank() } ?: "Unknown company"
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: "Untitled role"
    val score: Int get() = fitScore?.takeIf { it.isFinite() }?.roundToInt() ?: 0
    val jobStatus: JobStatus get() = JobStatus.fromWire(status ?: dbStatus)
    val isVerifiedSalary: Boolean get() = salarySource?.lowercase() == "jd"
    val salaryTag: String get() = if (isVerifiedSalary) "JD" else "Est."
    val tier: String? get() = compTier?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
    val similarCount: Int get() = similarReqCount ?: 0
    val components: List<JobScoreComponent> get() = scoreComponents.orEmpty()
    val skills: List<String> get() = matchedSkills.orEmpty()
    val stretch: String? get() = stretchFlag?.takeIf { it.isNotBlank() }
    val remoteLabel: String? get() = remoteTypeLabel(remoteType)
    val isRemote: Boolean get() = remoteType?.lowercase()?.startsWith("remote") == true
    val apply: String? get() = applyUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

    val firmTierLabel: String? get() = firmTierLabelFor(firmTier)
    val opportunityLabel: String? get() = opportunityTypeLabel(opportunityType)
    val isFirmPortal: Boolean get() = sourceType?.trim()?.lowercase() == LawSourceType.FIRM_PORTAL
    val sourceLabel: String?
        get() = sourceName?.trim()?.takeIf { it.isNotEmpty() } ?: sourceTypeLabel(sourceType)
    val practices: List<String> get() = practiceAreas.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
    val months: List<String> get() = targetMonths.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
    val email: String? get() = contactEmail?.trim()?.takeIf { it.contains('@') && !it.contains(' ') }
    val priorRelation: String? get() = priorRelationship?.trim()?.takeIf { it.isNotEmpty() }
    val deadline: String? get() = applicationDeadline?.trim()?.takeIf { it.isNotEmpty() }

    /** Badge text such as "4th Yr · 2028 OK" or "Graduates / Freshers"; null when the server sent none. */
    val eligibilityBadge: String? get() = eligibilityLabel?.trim()?.takeIf { it.isNotEmpty() }

    /** True when the candidate can apply in her current year of study. */
    val isEligibleNow: Boolean get() = eligibleForCurrentYear == 1

    /** Stipend / A0 text for law roles, falling back to the generic salary line. */
    val stipendText: String?
        get() = stipendDisplay?.trim()?.takeIf { it.isNotEmpty() } ?: salaryDisplay?.trim()?.takeIf { it.isNotEmpty() }
}

@Immutable
@Serializable
data class JobsListResponse(
    val available: Boolean? = null,
    val jobs: List<JobSummary>? = null,
    val count: Int? = null,
    val total: Int? = null,
    val limit: Int? = null,
    val offset: Int? = null,
    val sort: String? = null,
    val profile: String? = null,
    val kind: String? = null,
    /** Law profile only: the eligibility filter the server applied. */
    val eligibility: String? = null,
)

@Immutable
@Serializable
data class JobsPollState(
    val running: Boolean? = null,
    @SerialName("started_at") val startedAt: Double? = null,
    @SerialName("finished_at") val finishedAt: Double? = null,
    @SerialName("last_result") val lastResult: JsonObject? = null,
    val error: String? = null,
) {
    val isRunning: Boolean get() = running == true
}

@Immutable
@Serializable
data class JobsStats(
    val available: Boolean? = null,
    val total: Int? = null,
    @SerialName("comp_aligned") val compAligned: Int? = null,
    @SerialName("india_eligible") val indiaEligible: Int? = null,
    @SerialName("top_matches") val topMatches: Int? = null,
    val tiers: Map<String, Int>? = null,
    @SerialName("status_funnel") val statusFunnel: Map<String, Int>? = null,
    @SerialName("last_poll_at") val lastPollAt: String? = null,
    @SerialName("active_companies") val activeCompanies: Int? = null,
    @SerialName("blocked_companies") val blockedCompanies: Int? = null,
    val poll: JobsPollState? = null,
    val profile: String? = null,
    val kind: String? = null,
    @SerialName("by_firm_tier") val byFirmTier: Map<String, Int>? = null,
    @SerialName("by_opportunity_type") val byOpportunityType: Map<String, Int>? = null,
    @SerialName("by_source_type") val bySourceType: Map<String, Int>? = null,
    /** Open-board counts keyed by [LawEligibility] wire value (law profile only). */
    @SerialName("by_eligibility") val byEligibility: Map<String, Int>? = null,
    @SerialName("profile_meta") val profileMeta: JsonObject? = null,
)

@Immutable
@Serializable
data class JobSimilarReq(
    val id: Long = 0L,
    val title: String? = null,
    val location: String? = null,
    @SerialName("remote_type") val remoteType: String? = null,
    @SerialName("apply_url") val applyUrl: String? = null,
    @SerialName("fit_score") val fitScore: Double? = null,
    val status: String? = null,
)

@Immutable
@Serializable
data class JobResume(
    val id: Long? = null,
    @SerialName("page_count") val pageCount: Int? = null,
    @SerialName("tailor_notes") val tailorNotes: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("pdf_url") val pdfUrl: String? = null,
    @SerialName("pdf_name") val pdfName: String? = null,
)

@Immutable
@Serializable
data class JobLatestPdf(
    @SerialName("resume_id") val resumeId: Long? = null,
    @SerialName("pdf_url") val pdfUrl: String? = null,
    @SerialName("pdf_name") val pdfName: String? = null,
    @SerialName("page_count") val pageCount: Int? = null,
    @SerialName("created_at") val createdAt: String? = null,
)

/** Detail-only fields of `GET /pc/api/jobs/{id}`; the same body also decodes as [JobSummary]. */
@Immutable
@Serializable
data class JobDetailExtras(
    @SerialName("jd_text") val jdText: String? = null,
    @SerialName("similar_reqs") val similarReqs: List<JobSimilarReq>? = null,
    val resumes: List<JobResume>? = null,
    @SerialName("latest_pdf") val latestPdf: JobLatestPdf? = null,
)

@Immutable
data class JobDetail(
    val summary: JobSummary,
    val extras: JobDetailExtras = JobDetailExtras(),
)

@Serializable
data class JobStatusRequest(val status: String)

@Immutable
@Serializable
data class JobStatusResponse(
    val ok: Boolean? = null,
    @SerialName("job_id") val jobId: Long? = null,
    val status: String? = null,
    val job: JobSummary? = null,
)

@Immutable
@Serializable
data class JobTailorResponse(
    val ok: Boolean? = null,
    @SerialName("job_id") val jobId: Long? = null,
    val track: String? = null,
    @SerialName("page_count") val pageCount: Int? = null,
    @SerialName("tailor_notes") val tailorNotes: String? = null,
    @SerialName("resume_id") val resumeId: Long? = null,
    @SerialName("pdf_url") val pdfUrl: String? = null,
    @SerialName("pdf_name") val pdfName: String? = null,
)

@Serializable
data class JobBlockCompanyRequest(val domain: String)

@Immutable
@Serializable
data class JobBlockCompanyResponse(
    val ok: Boolean? = null,
    val domain: String? = null,
    @SerialName("skipped_jobs") val skippedJobs: Int? = null,
)

@Immutable
@Serializable
data class JobsPollResponse(
    val ok: Boolean? = null,
    val started: Boolean? = null,
    val poll: JobsPollState? = null,
)

/** Payload of the unified-bus `jobs` SSE event. */
@Immutable
@Serializable
data class JobsSseEvent(
    val type: String? = null,
    val poll: JobsPollState? = null,
    @SerialName("job_id") val jobId: Long? = null,
    val profile: String? = null,
    /** Only on `snapshot`: every loaded profile's poll state keyed by profile id. */
    val polls: Map<String, JobsPollState>? = null,
) {
    /** Profile this event belongs to; missing means the default profile. */
    val profileId: String get() = profile?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: JobsProfileIds.DEFAULT
}

/** Wire values of the law-only list filters. */
object LawFirmTier {
    const val TIER1 = "tier1"
    const val TIER2 = "tier2"
    const val BOUTIQUE = "boutique"
    const val INHOUSE = "inhouse"
    val ALL: List<String> = listOf(TIER1, TIER2, BOUTIQUE, INHOUSE)
}

object LawOpportunityType {
    const val ASSESSMENT = "assessment_internship"
    const val INTERNSHIP = "internship"
    const val FRESHER = "fresher"
    const val INHOUSE = "inhouse"
    val ALL: List<String> = listOf(ASSESSMENT, INTERNSHIP, FRESHER, INHOUSE)
}

object LawSourceType {
    const val LIVE_POSTING = "live_posting"
    const val FIRM_PORTAL = "firm_portal"
}

/** `?eligibility=` year-of-study filter for the law board (Amrita is a 4th-year student). */
object LawEligibility {
    const val MY_YEAR = "my_year"
    const val INTERNSHIPS = "internships"
    const val ASSESSMENT = "assessment"
    const val FINAL_YEAR = "final_year"
    const val ALL = "all"

    /** Wire value to chip label, in display order. */
    val OPTIONS: List<Pair<String, String>> = listOf(
        MY_YEAR to "My Year (4th Yr)",
        INTERNSHIPS to "Internships",
        ASSESSMENT to "Assessment / PPO",
        FINAL_YEAR to "Final Yr & Freshers",
        ALL to "All",
    )
}

/** City filter values accepted by the server for the law profile. */
object LawCity {
    val ALL: List<Pair<String, String>> = listOf(
        "bengaluru" to "Bengaluru",
        "mumbai" to "Mumbai",
        "pune" to "Pune",
        "delhi ncr" to "Delhi NCR",
        "remote" to "Remote",
    )
}

/**
 * Filter chips on the Jobs list. [profile] is part of the filters so a response for another
 * profile is dropped like any other stale response. SWE-only: [compAligned], [remote],
 * [bengaluru]. Law-only: [eligibility] ([LawEligibility] wire value; null on SWE),
 * [sourceType] (null = all), [opportunityTypes], [firmTiers], [lawCity].
 */
@Immutable
data class JobsFilters(
    val compAligned: Boolean = true,
    val remote: Boolean = false,
    val bengaluru: Boolean = false,
    val saved: Boolean = false,
    val applied: Boolean = false,
    val profile: String = JobsProfileIds.DEFAULT,
    val sourceType: String? = null,
    val opportunityTypes: Set<String> = emptySet(),
    val firmTiers: Set<String> = emptySet(),
    val lawCity: String? = null,
    val eligibility: String? = null,
) {
    val hasLawFilters: Boolean
        get() = sourceType != null || opportunityTypes.isNotEmpty() || firmTiers.isNotEmpty() || lawCity != null ||
            (eligibility != null && eligibility != LawEligibility.MY_YEAR)

    /** True when any chip beyond the profile defaults narrows the list. */
    val isNarrowed: Boolean get() = remote || bengaluru || saved || applied || hasLawFilters

    companion object {
        /**
         * Default filters for a profile: SWE keeps the comp floor on and has no year filter; law turns
         * the comp floor off and opens on [LawEligibility.MY_YEAR].
         */
        fun defaultsFor(profile: String, isLaw: Boolean): JobsFilters =
            if (isLaw) {
                JobsFilters(compAligned = false, profile = profile, eligibility = LawEligibility.MY_YEAR)
            } else {
                JobsFilters(profile = profile)
            }
    }
}

/** Appends `profile=<id>` to [path] (keeps an existing `profile=` untouched). */
fun withProfileParam(path: String, profile: String): String {
    if (Regex("""[?&]profile=""").containsMatchIn(path)) return path
    val sep = if (path.contains('?')) "&" else "?"
    return path + sep + "profile=" + URLEncoder.encode(profile, "UTF-8")
}

/** Builds the `GET /pc/api/jobs` path for [filters]. Pure so it is unit-testable. */
fun buildJobsListPath(filters: JobsFilters, limit: Int = 100): String {
    val params = buildList {
        add("profile=${URLEncoder.encode(filters.profile, "UTF-8")}")
        add("comp_aligned=${filters.compAligned}")
        add("dedupe=true")
        add("sort=score")
        add("limit=$limit")
        if (filters.remote) add("remote_type=remote")
        if (filters.bengaluru) add("city=bengaluru")
        val statuses = buildList {
            if (filters.saved) add(JobStatus.Saved.wire)
            if (filters.applied) add(JobStatus.Applied.wire)
        }
        if (statuses.isNotEmpty()) add("status=${statuses.joinToString(",")}")
        val eligibility = filters.eligibility
        if (eligibility != null && eligibility != LawEligibility.ALL) add("eligibility=$eligibility")
        filters.sourceType?.let { add("source_type=$it") }
        if (filters.opportunityTypes.isNotEmpty()) {
            add("opportunity_type=" + LawOpportunityType.ALL.filter { it in filters.opportunityTypes }.joinToString(","))
        }
        if (filters.firmTiers.isNotEmpty()) {
            add("firm_tier=" + LawFirmTier.ALL.filter { it in filters.firmTiers }.joinToString(","))
        }
        val lawCity = filters.lawCity
        if (lawCity != null && !filters.bengaluru) {
            add("city=" + URLEncoder.encode(lawCity, "UTF-8").replace("+", "%20"))
        }
    }
    return "/pc/api/jobs?" + params.joinToString("&")
}

fun firmTierLabelFor(raw: String?): String? = when (raw?.trim()?.lowercase()) {
    LawFirmTier.TIER1 -> "Tier 1"
    LawFirmTier.TIER2 -> "Tier 2"
    LawFirmTier.BOUTIQUE -> "Boutique"
    LawFirmTier.INHOUSE -> "In-House"
    else -> null
}

fun opportunityTypeLabel(raw: String?): String? = when (raw?.trim()?.lowercase()) {
    LawOpportunityType.ASSESSMENT -> "Assessment"
    LawOpportunityType.INTERNSHIP -> "Internship"
    LawOpportunityType.FRESHER -> "Fresher"
    LawOpportunityType.INHOUSE -> "In-House"
    else -> null
}

fun sourceTypeLabel(raw: String?): String? = when (raw?.trim()?.lowercase()) {
    LawSourceType.LIVE_POSTING -> "Live posting"
    LawSourceType.FIRM_PORTAL -> "Firm portal"
    else -> null
}

/** How close an application deadline is: drives the pill tone. */
enum class DeadlineUrgency { Passed, Soon, Later }

@Immutable
data class DeadlineInfo(val label: String, val urgency: DeadlineUrgency)

private val DEADLINE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/**
 * Formats an ISO date (`2027-01-15`, optionally with a time part) as "Apply by 15 Jan 2027".
 * Within 7 days is [DeadlineUrgency.Soon]; before [today] is [DeadlineUrgency.Passed]. Unparseable
 * values are shown verbatim.
 */
fun deadlineInfo(raw: String?, today: LocalDate = LocalDate.now()): DeadlineInfo? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val date = runCatching { LocalDate.parse(trimmed.take(10)) }.getOrNull()
        ?: return DeadlineInfo("Apply by $trimmed", DeadlineUrgency.Later)
    val days = ChronoUnit.DAYS.between(today, date)
    val formatted = date.format(DEADLINE_FORMAT)
    return when {
        days < 0 -> DeadlineInfo("Closed $formatted", DeadlineUrgency.Passed)
        days == 0L -> DeadlineInfo("Closes today", DeadlineUrgency.Soon)
        days <= 7 -> DeadlineInfo("Apply by $formatted · ${days}d left", DeadlineUrgency.Soon)
        else -> DeadlineInfo("Apply by $formatted", DeadlineUrgency.Later)
    }
}

fun remoteTypeLabel(raw: String?): String? = when (raw?.trim()?.lowercase()) {
    "remote_global" -> "Remote · Global"
    "remote_india" -> "Remote · India"
    "remote" -> "Remote"
    "hybrid" -> "Hybrid"
    "onsite" -> "Onsite"
    else -> null
}

/** Fit-score band used by the badge: 0 = top (>= 85), 1 = good (75-84), 2 = low. */
fun fitScoreBand(score: Int): Int = when {
    score >= 85 -> 0
    score >= 75 -> 1
    else -> 2
}

/** Parses an ISO-8601 timestamp (with offset) to epoch seconds, or null. */
fun parseIsoEpochSeconds(raw: String?): Double? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { OffsetDateTime.parse(trimmed).toEpochSecond().toDouble() }.getOrNull()
}

/**
 * Score components worth drawing in "Fit breakdown". Penalty-only components (`max <= 0`, e.g.
 * Scope) are dropped unless the penalty actually fired (`value < 0`).
 */
fun visibleScoreComponents(components: List<JobScoreComponent>): List<JobScoreComponent> =
    components.filterNot { (it.max ?: 0.0) <= 0.0 && (it.value ?: 0.0) == 0.0 }

enum class FitSignalTone { Neutral, Warn }

/** One humanized `fit_notes` entry, e.g. `Track` → `Platform / AI`. */
@Immutable
data class FitSignal(val label: String, val value: String, val tone: FitSignalTone = FitSignalTone.Neutral)

private val AI_NOTE_KEY = Regex("""^AI\s*\(([+\-−]?\d+)\)$""", RegexOption.IGNORE_CASE)

/**
 * Parses the engine's `fit_notes` (`Track: platform/ai | Loc: global_remote (remote_global) | …`)
 * into humanized rows, dropping entries the detail screen already shows elsewhere: `Skills`
 * (matched-skill pills), `Comp` (salary / stipend card), `Below comp floor` (SWE comp card),
 * `Stretch` (SWE meta pill) and, for law roles, `Stage` / `Tier` / `Elig` / `Rel` / `Practice`
 * (law meta pills and practice areas).
 */
fun fitSignals(job: JobSummary, isLaw: Boolean): List<FitSignal> {
    val parts = job.fitNotes?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    if (parts.isEmpty()) return emptyList()
    val compShown = if (isLaw) job.stipendText != null else !job.salaryDisplay.isNullOrBlank()
    val out = mutableListOf<FitSignal>()
    for (part in parts) {
        val colon = part.indexOf(':')
        val key = if (colon > 0) part.substring(0, colon).trim() else ""
        val value = if (colon > 0) part.substring(colon + 1).trim() else part
        val aiMatch = AI_NOTE_KEY.find(key)
        val signal: FitSignal? = when {
            aiMatch != null -> {
                val delta = aiMatch.groupValues[1].replace('−', '-')
                val signed = if (delta.startsWith("-") || delta.startsWith("+")) delta else "+$delta"
                FitSignal("AI review", listOf(signed, value).filter { it.isNotBlank() }.joinToString(" · "))
            }
            key.isEmpty() && part.equals("Below comp floor", ignoreCase = true) ->
                if (!isLaw && job.meetsCompFloor == false) null else FitSignal("Comp", "Below floor", FitSignalTone.Warn)
            key.isEmpty() -> FitSignal("Note", capitalizeFirst(part))
            else -> when (key.lowercase(Locale.ROOT)) {
                "track" -> FitSignal("Track", humanizeTrack(value))
                "loc", "location" -> FitSignal("Location", humanizeFitLocation(value))
                "comp" -> if (compShown) null else FitSignal("Comp", value)
                "yoe" -> FitSignal("Experience", humanizeYoe(value))
                "skills" -> if (job.skills.isNotEmpty()) null else FitSignal("Skills", value)
                "domain" -> FitSignal("Domain", spaceSlashes(value))
                "stretch" -> if (!isLaw && job.stretch != null) null else FitSignal("Stretch", value, FitSignalTone.Warn)
                "note" -> FitSignal("Note", capitalizeFirst(value), FitSignalTone.Warn)
                "stage" -> if (job.opportunityLabel != null) null else FitSignal("Stage", capitalizeFirst(value.replace('_', ' ')))
                "tier" -> if (job.firmTierLabel != null) {
                    null
                } else {
                    FitSignal("Firm tier", firmTierLabelFor(value) ?: capitalizeFirst(value.replace('_', ' ')))
                }
                "elig" -> if (job.eligibilityBadge != null) null else FitSignal("Eligibility", value)
                "rel" -> if (job.priorRelation != null) null else FitSignal("Relationship", value)
                "practice" -> if (job.practices.isNotEmpty() || job.skills.isNotEmpty()) null else FitSignal("Practice", value)
                else -> FitSignal(capitalizeFirst(key), value)
            }
        }
        if (signal != null && signal.value.isNotBlank()) out += signal
    }
    return out.distinct()
}

private val TRACK_LABELS: Map<String, String> = mapOf(
    "ai" to "AI",
    "ml" to "ML",
    "fullstack" to "Full-stack",
    "frontend" to "Frontend",
    "backend" to "Backend",
    "platform" to "Platform",
    "systems" to "Systems",
    "mobile" to "Mobile",
    "infra" to "Infra",
    "data" to "Data",
)

/** `platform/ai` → `Platform / AI`. */
fun humanizeTrack(raw: String): String =
    raw.split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" / ") { token ->
        TRACK_LABELS[token.lowercase(Locale.ROOT)] ?: capitalizeFirst(token.replace('_', ' '))
    }

private val LOCATION_BUCKET_LABELS: Map<String, String> = mapOf(
    "global_remote" to "Global Remote",
    "remote" to "Remote",
    "bengaluru" to "Bengaluru",
    "india" to "India",
    "india_other" to "India",
    "mumbai" to "Mumbai",
    "pune" to "Pune",
    "delhi_ncr" to "Delhi NCR",
    "excluded" to "Excluded",
)

private val FIT_LOCATION = Regex("""^([^()]+?)\s*(?:\(([^)]*)\))?$""")

/** `global_remote (remote_global)` → `Global Remote`; `bengaluru (onsite)` → `Bengaluru · Onsite`. */
fun humanizeFitLocation(raw: String): String {
    val m = FIT_LOCATION.find(raw.trim()) ?: return raw.trim()
    val bucketRaw = m.groupValues[1].trim().lowercase(Locale.ROOT)
    val remoteRaw = m.groupValues[2].trim().lowercase(Locale.ROOT)
    val bucket = LOCATION_BUCKET_LABELS[bucketRaw]
        ?: bucketRaw.split('_', ' ').filter { it.isNotEmpty() }.joinToString(" ") { capitalizeFirst(it) }
    val bucketIsRemote = bucketRaw == "global_remote" || bucketRaw == "remote"
    val suffix = when (remoteRaw) {
        "onsite" -> "Onsite"
        "hybrid" -> "Hybrid"
        "remote_india" -> if (bucketIsRemote) "India" else "Remote"
        "remote_global" -> if (bucketIsRemote) null else "Remote (global)"
        "remote" -> if (bucketIsRemote) null else "Remote"
        else -> null
    }
    return listOfNotNull(bucket.takeIf { it.isNotEmpty() }, suffix).joinToString(" · ")
}

/** `5+` / `5.0+` → `5+ yrs`. */
fun humanizeYoe(raw: String): String {
    val t = raw.trim()
    val m = Regex("""^(\d+(?:\.\d+)?)\s*\+?$""").find(t) ?: return t
    val n = m.groupValues[1].removeSuffix(".0")
    return "$n+ ${if (n == "1") "yr" else "yrs"}"
}

/** `Fintech/Spend/Payments, AI/Agentic Tooling` → `Fintech / Spend / Payments, AI / Agentic Tooling`. */
fun spaceSlashes(raw: String): String = raw.replace(Regex("""\s*/\s*"""), " / ").trim()

private fun capitalizeFirst(s: String): String = s.trim().replaceFirstChar { it.titlecase(Locale.ROOT) }

/** A JD block: paragraph, bullet item, or section heading. */
@Immutable
data class JdBlock(val text: String, val bullet: Boolean, val heading: Boolean = false)

private val BULLET_PREFIX = Regex("""^\s*(?:[•·▪◦‣●○■□\-–—*]|\d{1,2}[.)])\s+""")
private val ATS_TAG_LINE = Regex("""^#LI-[\w-]+$""", RegexOption.IGNORE_CASE)
private val HEADING_END_PUNCT = Regex("""[.!?,;]$""")
private val WHITESPACE = Regex("""\s+""")
private const val IMPLICIT_LIST_MAX_LINE = 280

/** Common JD section titles that read as headings even in sentence case ("About the team"). */
private val JD_SECTION_TITLE = Regex(
    """^(?:about\b|what\b|who\b|why\b|how\b|where\b|your\b|our\b|the (?:role|team|opportunity)\b|role\b|""" +
        """responsibilities|requirements|required\b|qualifications|preferred\b|basic\b|minimum\b|key\b|benefits|""" +
        """perks|compensation|nice[- ]to[- ]have|bonus\b|overview|skills|experience|education|we offer|""" +
        """you will|you['’]ll|a day in the life|location\b|job description|summary|duties|eligibility|""" +
        """selection process|stipend|internship)""",
    RegexOption.IGNORE_CASE,
)

private fun mostlyCapitalised(words: List<String>): Boolean {
    val caps = words.count { w ->
        val c = w.firstOrNull()
        c != null && (c.isUpperCase() || c.isDigit() || c == '&' || c == '(')
    }
    return caps * 2 >= words.size
}

/** Short (≤ 8 words, ≤ 64 chars), unpunctuated, non-bullet line: a title or a terse list item. */
private fun isTerseLine(line: String?): Boolean {
    val t = line?.trim().orEmpty()
    if (t.isEmpty() || t.length > 64 || BULLET_PREFIX.containsMatchIn(t)) return false
    if (HEADING_END_PUNCT.containsMatchIn(t) || t.endsWith(':')) return false
    return t.split(WHITESPACE).size <= 8
}

private fun isShouty(t: String): Boolean = t.count { it.isLetter() } >= 2 && t.none { it.isLowerCase() }

/**
 * True when [line] reads like a JD section title: a short line ending with `:` (no comma), or a
 * short unpunctuated line followed by more content ([next]) that is ALL CAPS, a common section
 * title ("About the team"), or mostly capitalised and not followed by another terse line (a run of
 * terse lines such as "Annual holiday leave" is a list, not a stack of headings).
 */
fun looksLikeJdHeading(line: String, next: String?): Boolean {
    val t = line.trim()
    if (t.isEmpty() || t.length > 64) return false
    if (BULLET_PREFIX.containsMatchIn(t)) return false
    val words = t.split(WHITESPACE)
    if (words.size > 8) return false
    if (t.endsWith(':')) return !t.contains(',')
    // "Offices: Mumbai, Pune" is a key/value line, not a title.
    if (HEADING_END_PUNCT.containsMatchIn(t) || t.contains(':')) return false
    // Req codes like "GAQ226R75" are not section titles.
    if (words.size == 1 && t.any { it.isDigit() }) return false
    if (next.isNullOrBlank()) return false
    if (isShouty(t) || JD_SECTION_TITLE.containsMatchIn(t)) return true
    return mostlyCapitalised(words) && !isTerseLine(next)
}

/**
 * Splits plain-text JD into readable blocks: headings (see [looksLikeJdHeading]), bullets (lines
 * starting with `•`, `-`, `*`, `1.` …), and paragraphs (one per line). Two or more consecutive short
 * lines right under a heading or bullet run become bullets (ATS-stripped list markup). LinkedIn
 * tracking tags such as `#LI-Remote` are dropped. Mirrors `formatJd` in `web/src/lib/jobsApi.ts`.
 */
fun parseJdBlocks(raw: String?): List<JdBlock> {
    val text = raw?.replace("\r\n", "\n")?.replace('\r', '\n')?.replace('\u00A0', ' ')?.trim().orEmpty()
    if (text.isEmpty()) return emptyList()
    val lines = text.split('\n').map { it.trim() }.map { if (ATS_TAG_LINE.matches(it)) "" else it }
    fun nextNonBlank(from: Int): String? {
        for (j in from until lines.size) if (lines[j].isNotEmpty()) return lines[j]
        return null
    }
    val out = mutableListOf<JdBlock>()
    var afterHeading = false
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        var nextIndex = i + 1
        when {
            line.isEmpty() -> Unit
            BULLET_PREFIX.containsMatchIn(line) -> {
                val body = line.replaceFirst(BULLET_PREFIX, "").trim()
                if (body.isNotEmpty()) out += JdBlock(body, bullet = true)
                afterHeading = false
            }
            looksLikeJdHeading(line, nextNonBlank(i + 1)) -> {
                out += JdBlock(cleanJdHeading(line), bullet = false, heading = true)
                afterHeading = true
            }
            else -> {
                val run = mutableListOf<String>()
                if (afterHeading || out.lastOrNull()?.bullet == true) {
                    var j = i
                    while (j < lines.size) {
                        val l = lines[j]
                        if (l.isEmpty() || BULLET_PREFIX.containsMatchIn(l) || looksLikeJdHeading(l, nextNonBlank(j + 1))) break
                        if (l.length > IMPLICIT_LIST_MAX_LINE) break
                        run += l
                        j++
                    }
                }
                if (run.size >= 2) {
                    run.forEach { out += JdBlock(it, bullet = true) }
                    nextIndex = i + run.size
                } else {
                    out += JdBlock(line, bullet = false)
                }
                afterHeading = false
            }
        }
        i = nextIndex
    }
    return out
}

/** Heading display text: trailing `:` removed, shouty ALL-CAPS converted with [titleCaseHeading]. */
fun cleanJdHeading(raw: String): String {
    val t = raw.trim().removeSuffix(":").trim()
    return if (isShouty(t)) titleCaseHeading(t) else t
}

/** Upper-case tokens kept as-is (or with their canonical casing) when title-casing headings. */
private val HEADING_ACRONYMS: Map<String, String> = listOf(
    "AI", "API", "SQL", "LLM", "M&A", "IPO", "SWE", "ML", "UI", "UX", "USA", "UK", "EU", "EEO",
    "CEO", "CTO", "CFO", "COO", "HR", "QA", "SDK", "AWS", "GCP", "B2B", "B2C", "PE", "VC", "GTM",
    "R&D", "DEI", "ESOP", "RSU", "PTO", "OKR", "KPI", "CI", "CD", "SRE", "ETL", "NLP", "LLP", "GST",
    "FEMA", "RBI", "SEBI", "NCLT", "TMT", "IP", "IPR", "PQE", "CV", "FAQ", "EEOC", "APAC", "EMEA", "NYC",
).associateWith { it } + mapOf(
    "APIS" to "APIs",
    "LLMS" to "LLMs",
    "SAAS" to "SaaS",
    "DEVOPS" to "DevOps",
    "IOS" to "iOS",
    "MLOPS" to "MLOps",
    "GENAI" to "GenAI",
)

private val HEADING_SMALL_WORDS = setOf(
    "a", "an", "and", "as", "at", "but", "by", "for", "in", "of", "on", "or", "the", "to", "via", "vs", "with",
)

private val HEADING_WORD = Regex("""[\p{L}\p{N}&]+(?:['’][\p{L}]+)?""")

/** `ABOUT SUPABASE` → `About Supabase`, `WHAT YOU'LL DO` → `What You'll Do`, keeps `AI`, `M&A`… */
fun titleCaseHeading(raw: String): String {
    val firstStart = HEADING_WORD.find(raw)?.range?.first ?: return raw
    return HEADING_WORD.replace(raw) { m ->
        val word = m.value
        val upper = word.uppercase(Locale.ROOT)
        val lower = word.lowercase(Locale.ROOT)
        HEADING_ACRONYMS[upper]
            ?: if (m.range.first != firstStart && lower in HEADING_SMALL_WORDS) {
                lower
            } else {
                lower.replaceFirstChar { it.titlecase(Locale.ROOT) }
            }
    }
}

/** A run of JD text; [url] is set for an inline link whose display text is shortened. */
@Immutable
data class JdTextRun(val text: String, val url: String? = null)

private val JD_URL = Regex("""https?://[^\s<>"'`{}|\\^\[\]]+""", RegexOption.IGNORE_CASE)
private const val URL_TRAILING_PUNCT = ".,;:!?'\"”’"

/** Splits [text] into plain runs and `http(s)://` link runs (trailing punctuation stays outside the link). */
fun splitJdLinks(text: String): List<JdTextRun> {
    if (!text.contains("http", ignoreCase = true)) return listOf(JdTextRun(text))
    val out = mutableListOf<JdTextRun>()
    var cursor = 0
    for (m in JD_URL.findAll(text)) {
        var url = m.value
        while (url.isNotEmpty()) {
            val last = url.last()
            val unbalancedParen = last == ')' && url.count { it == ')' } > url.count { it == '(' }
            if (last in URL_TRAILING_PUNCT || unbalancedParen) url = url.dropLast(1) else break
        }
        if (url.length <= "https://".length) continue
        val start = m.range.first
        if (start > cursor) out += JdTextRun(text.substring(cursor, start))
        out += JdTextRun(shortUrlLabel(url), url = url)
        cursor = start + url.length
    }
    if (cursor < text.length) out += JdTextRun(text.substring(cursor))
    return out
}

private const val SHORT_URL_MAX = 48

/** Builds a lightweight `GET /pc/api/jobs` search path for the Chat "Attach Job" picker. */
fun buildJobsSearchPath(
    profile: String = JobsProfileIds.DEFAULT,
    query: String = "",
    savedOnly: Boolean = false,
    compAligned: Boolean = false,
    limit: Int = 30,
): String {
    val normProfile = JobsProfileIds.normalize(profile) ?: JobsProfileIds.DEFAULT
    val params = buildList {
        add("profile=${URLEncoder.encode(normProfile, "UTF-8")}")
        add("comp_aligned=$compAligned")
        add("dedupe=true")
        add("sort=score")
        add("limit=${limit.coerceIn(1, 100)}")
        if (savedOnly) add("status=${JobStatus.Saved.wire}")
        val cleanQuery = query.trim().take(120)
        if (cleanQuery.isNotEmpty()) {
            add("search=" + URLEncoder.encode(cleanQuery, "UTF-8").replace("+", "%20"))
        }
    }
    return "/pc/api/jobs?" + params.joinToString("&")
}

/** Converts a Jobs board row into a structured [ChatJobAttachment] snapshot for Chat. */
fun JobSummary.toChatJobAttachment(profile: String): ChatJobAttachment {
    val normProfile = JobsProfileIds.normalize(profile) ?: JobsProfileIds.DEFAULT
    val isLawProfile = normProfile == JobsProfileIds.AMRITA
    val compText = if (isLawProfile) {
        stipendText.orEmpty()
    } else {
        salaryDisplay?.trim().orEmpty()
    }
    return ChatJobAttachment(
        profile = normProfile,
        jobId = id,
        title = displayTitle,
        company = displayCompany,
        location = location?.trim().orEmpty(),
        remoteType = remoteType?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) },
        salary = compText,
        score = fitScore?.takeIf { it.isFinite() }?.roundToInt(),
        status = jobStatus.wire,
        url = apply.orEmpty(),
    )
}

/** `https://www.supabase.com/compute/` → `supabase.com/compute` (long URLs end in `…`). */
fun shortUrlLabel(url: String): String {
    val bare = url.trim()
        .replaceFirst(Regex("""^https?://""", RegexOption.IGNORE_CASE), "")
        .replaceFirst(Regex("""^www\.""", RegexOption.IGNORE_CASE), "")
        .trimEnd('/')
    return if (bare.length > SHORT_URL_MAX) bare.take(SHORT_URL_MAX - 1).trimEnd('/', '?', '&', '-') + "…" else bare
}
