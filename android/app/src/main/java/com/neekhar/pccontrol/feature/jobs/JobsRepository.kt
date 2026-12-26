package com.neekhar.pccontrol.feature.jobs

import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.network.SseMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import java.io.File

/**
 * Thin wrapper over `/pc/api/jobs` endpoints using the shared [PcApiClient] (same auth + transport
 * fallback as every other screen). Never sends email or submits applications: the only
 * write calls are status, tailor (PDF), block-company and poll.
 *
 * Every call takes a Jobs profile id (see [JobsProfileIds]) and always sends it as the
 * `profile` query parameter, POSTs included.
 */
class JobsRepository(
    private val api: PcApiClient,
    private val cacheDir: File,
) {
    companion object {
        const val STREAM_PATH = "/pc/api/stream?topics=jobs"
        private const val LIST_TIMEOUT_MS = 20_000L
        private const val DETAIL_TIMEOUT_MS = 20_000L
        private const val TAILOR_TIMEOUT_MS = 150_000L
        private const val PDF_TIMEOUT_MS = 60_000L
        private const val PDF_CACHE_DIR = "jobs-pdf"
    }

    suspend fun list(filters: JobsFilters): ApiResult<JobsListResponse> =
        api.getJson<JobsListResponse>(
            pathOrUrl = buildJobsListPath(filters),
            timeoutMs = LIST_TIMEOUT_MS,
            retryOnTransportError = true,
        )

    /** Lightweight searchable query used by the Chat "Attach Job" picker. */
    suspend fun search(
        profile: String = JobsProfileIds.DEFAULT,
        query: String = "",
        savedOnly: Boolean = false,
        compAligned: Boolean = false,
        limit: Int = 30,
    ): ApiResult<JobsListResponse> =
        api.getJson<JobsListResponse>(
            pathOrUrl = buildJobsSearchPath(
                profile = profile,
                query = query,
                savedOnly = savedOnly,
                compAligned = compAligned,
                limit = limit,
            ),
            timeoutMs = LIST_TIMEOUT_MS,
            retryOnTransportError = true,
        )

    suspend fun profiles(): ApiResult<JobsProfilesResponse> =
        api.getJson<JobsProfilesResponse>(
            pathOrUrl = "/pc/api/jobs/profiles",
            timeoutMs = 10_000L,
            retryOnTransportError = true,
        )

    suspend fun stats(profile: String = JobsProfileIds.DEFAULT): ApiResult<JobsStats> =
        api.getJson<JobsStats>(
            pathOrUrl = withProfileParam("/pc/api/jobs/stats", profile),
            timeoutMs = LIST_TIMEOUT_MS,
            retryOnTransportError = true,
        )

    suspend fun pollState(profile: String = JobsProfileIds.DEFAULT): ApiResult<JobsPollResponse> =
        api.getJson<JobsPollResponse>(
            pathOrUrl = withProfileParam("/pc/api/jobs/poll", profile),
            timeoutMs = 10_000L,
        )

    /** Decodes the detail body twice: once as [JobSummary], once for detail-only fields. */
    suspend fun detail(jobId: Long, profile: String = JobsProfileIds.DEFAULT): ApiResult<JobDetail> {
        return when (
            val raw = api.getJson<String>(
                pathOrUrl = withProfileParam("/pc/api/jobs/$jobId", profile),
                timeoutMs = DETAIL_TIMEOUT_MS,
                retryOnTransportError = true,
            )
        ) {
            is ApiResult.Error -> raw
            is ApiResult.Success -> {
                val decoded = runCatching {
                    JobDetail(
                        summary = api.json.decodeFromString<JobSummary>(raw.data),
                        extras = api.json.decodeFromString<JobDetailExtras>(raw.data),
                    )
                }
                val value = decoded.getOrNull()
                if (value != null) {
                    ApiResult.Success(value, raw.statusCode)
                } else {
                    ApiResult.Error(
                        statusCode = 0,
                        message = "Couldn't read job details",
                        rawBody = raw.data,
                        cause = decoded.exceptionOrNull(),
                    )
                }
            }
        }
    }

    suspend fun setStatus(
        jobId: Long,
        status: JobStatus,
        profile: String = JobsProfileIds.DEFAULT,
    ): ApiResult<JobStatusResponse> =
        api.postJson<JobStatusRequest, JobStatusResponse>(
            pathOrUrl = withProfileParam("/pc/api/jobs/$jobId/status", profile),
            body = JobStatusRequest(status = status.wire),
        )

    suspend fun tailor(jobId: Long, profile: String = JobsProfileIds.DEFAULT): ApiResult<JobTailorResponse> =
        api.postJson<JobTailorResponse>(
            pathOrUrl = withProfileParam("/pc/api/jobs/$jobId/tailor", profile),
            bodyJson = "{}",
            timeoutMs = TAILOR_TIMEOUT_MS,
        )

    suspend fun blockCompany(
        domain: String,
        profile: String = JobsProfileIds.DEFAULT,
    ): ApiResult<JobBlockCompanyResponse> =
        api.postJson<JobBlockCompanyRequest, JobBlockCompanyResponse>(
            pathOrUrl = withProfileParam("/pc/api/jobs/block-company", profile),
            body = JobBlockCompanyRequest(domain = domain),
        )

    suspend fun startPoll(profile: String = JobsProfileIds.DEFAULT): ApiResult<JobsPollResponse> =
        api.postJson<JobsPollResponse>(
            pathOrUrl = withProfileParam("/pc/api/jobs/poll", profile),
            bodyJson = "{}",
        )

    /**
     * Downloads a tailored PDF into `cacheDir/jobs-pdf/<profile>/<jobId>/<resumeId>/<name>` (covered
     * by the FileProvider `cache_root` path; job ids are per-profile so the profile is part of the
     * path). A copy for a known [resumeId] is reused. The server's `pdf_url` already carries the
     * profile for non-default profiles; [withProfileParam] adds it when missing.
     */
    suspend fun downloadPdf(
        jobId: Long,
        pdfUrl: String?,
        pdfName: String?,
        resumeId: Long?,
        profile: String = JobsProfileIds.DEFAULT,
    ): ApiResult<File> {
        val url = withProfileParam(pdfUrl?.trim()?.takeIf { it.isNotEmpty() } ?: "/pc/api/jobs/$jobId/pdf", profile)
        val dest = File(
            cacheDir,
            "$PDF_CACHE_DIR/${safePathSegment(profile)}/$jobId/${resumeId ?: "latest"}/${safePdfName(pdfName, jobId)}",
        )
        if (resumeId != null) {
            val cached = withContext(Dispatchers.IO) { dest.isFile && dest.length() > 0L }
            if (cached) return ApiResult.Success(dest)
        }
        return when (val res = api.getBytes(pathOrUrl = url, timeoutMs = PDF_TIMEOUT_MS)) {
            is ApiResult.Error -> res
            is ApiResult.Success -> {
                if (res.data.isEmpty()) {
                    ApiResult.Error(statusCode = 0, message = "The PDF was empty")
                } else {
                    val written = withContext(Dispatchers.IO) {
                        runCatching {
                            dest.parentFile?.mkdirs()
                            val tmp = File(dest.parentFile, "${dest.name}.part")
                            tmp.writeBytes(res.data)
                            if (dest.exists()) dest.delete()
                            if (!tmp.renameTo(dest)) {
                                tmp.copyTo(dest, overwrite = true)
                                tmp.delete()
                            }
                            dest
                        }
                    }
                    val file = written.getOrNull()
                    if (file != null) {
                        ApiResult.Success(file)
                    } else {
                        ApiResult.Error(
                            statusCode = 0,
                            message = "Couldn't save the PDF",
                            cause = written.exceptionOrNull(),
                        )
                    }
                }
            }
        }
    }

    /** Only a valid jobs event proves the server is publishing this topic. */
    fun events(onDisconnect: () -> Unit): Flow<JobsSseEvent> =
        api.sseStatusFlow(STREAM_PATH, maxRetryMs = 20_000L).mapNotNull { message ->
            if (message is SseMessage.Reconnecting) onDisconnect()
            if (message !is SseMessage.Event || message.event.event != "jobs") return@mapNotNull null
            runCatching { api.json.decodeFromString<JobsSseEvent>(message.event.data) }.getOrNull()
        }
}

internal fun safePathSegment(raw: String): String =
    raw.replace(Regex("""[^A-Za-z0-9_-]"""), "_").ifEmpty { JobsProfileIds.DEFAULT }

internal fun safePdfName(raw: String?, jobId: Long): String {
    val base = raw?.substringAfterLast('/')?.trim().orEmpty()
        .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        .trim('.', '_')
        .take(96)
    val name = base.ifEmpty { "job_$jobId" }
    return if (name.endsWith(".pdf", ignoreCase = true)) name else "$name.pdf"
}
