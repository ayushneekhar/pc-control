package com.neekhar.pccontrol.feature.jobs

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.time.OffsetDateTime
import kotlin.math.roundToInt

/*
 * Wire models for `/pc/api/jobs` endpoints (see docs/JOBS_API.md).
 *
 * `PcApiClient.DefaultJson` ignores unknown keys but does NOT coerce JSON `null` into non-null
 * defaults, so every scalar the engine may leave empty is nullable here and exposed through
 * non-null convenience getters. `score_breakdown` and `comp_floor` are heterogeneous and ignored.
 */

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
)

/** Filter chips on the Jobs list. */
@Immutable
data class JobsFilters(
    val compAligned: Boolean = true,
    val remote: Boolean = false,
    val bengaluru: Boolean = false,
    val saved: Boolean = false,
    val applied: Boolean = false,
)

/** Builds the `GET /pc/api/jobs` path for [filters]. Pure so it is unit-testable. */
fun buildJobsListPath(filters: JobsFilters, limit: Int = 100): String {
    val params = buildList {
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
    }
    return "/pc/api/jobs?" + params.joinToString("&")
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
