package com.neekhar.pccontrol.feature.jobs

import androidx.compose.runtime.Immutable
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

/** A JD paragraph block: plain text, or a bullet item. */
@Immutable
data class JdBlock(val text: String, val bullet: Boolean)

private val BULLET_PREFIX = Regex("""^\s*(?:[•\-*·▪◦‣]|\d{1,2}[.)])\s+""")

/**
 * Splits plain-text JD into readable blocks: blank lines separate paragraphs, lines starting
 * with `•`, `-`, `*` (or similar glyphs / `1.`) become bullets, other consecutive lines join.
 */
fun parseJdBlocks(raw: String?): List<JdBlock> {
    val text = raw?.replace("\r\n", "\n")?.replace('\r', '\n')?.trim().orEmpty()
    if (text.isEmpty()) return emptyList()
    val out = mutableListOf<JdBlock>()
    val para = StringBuilder()
    fun flush() {
        val p = para.toString().trim()
        if (p.isNotEmpty()) out += JdBlock(p, bullet = false)
        para.setLength(0)
    }
    for (line in text.split('\n')) {
        val trimmed = line.trim()
        when {
            trimmed.isEmpty() -> flush()
            BULLET_PREFIX.containsMatchIn(trimmed) -> {
                flush()
                val body = trimmed.replaceFirst(BULLET_PREFIX, "").trim()
                if (body.isNotEmpty()) out += JdBlock(body, bullet = true)
            }
            else -> {
                if (para.isNotEmpty()) para.append(' ')
                para.append(trimmed)
            }
        }
    }
    flush()
    return out
}
