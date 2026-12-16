package com.neekhar.pccontrol.feature.jobs

import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import java.io.File

/**
 * Thin wrapper over `/pc/api/jobs` endpoints using the shared [PcApiClient] (same auth + transport
 * fallback as every other screen). Never sends email or submits applications: the only
 * write calls are status, tailor (PDF), block-company and poll.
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

    suspend fun stats(): ApiResult<JobsStats> =
        api.getJson<JobsStats>(
            pathOrUrl = "/pc/api/jobs/stats",
            timeoutMs = LIST_TIMEOUT_MS,
            retryOnTransportError = true,
        )

    suspend fun pollState(): ApiResult<JobsPollResponse> =
        api.getJson<JobsPollResponse>(pathOrUrl = "/pc/api/jobs/poll", timeoutMs = 10_000L)

    /** Decodes the detail body twice: once as [JobSummary], once for detail-only fields. */
    suspend fun detail(jobId: Long): ApiResult<JobDetail> {
        return when (
            val raw = api.getJson<String>(
                pathOrUrl = "/pc/api/jobs/$jobId",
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

    suspend fun setStatus(jobId: Long, status: JobStatus): ApiResult<JobStatusResponse> =
        api.postJson<JobStatusRequest, JobStatusResponse>(
            pathOrUrl = "/pc/api/jobs/$jobId/status",
            body = JobStatusRequest(status = status.wire),
        )

    suspend fun tailor(jobId: Long): ApiResult<JobTailorResponse> =
        api.postJson<JobTailorResponse>(
            pathOrUrl = "/pc/api/jobs/$jobId/tailor",
            bodyJson = "{}",
            timeoutMs = TAILOR_TIMEOUT_MS,
        )

    suspend fun blockCompany(domain: String): ApiResult<JobBlockCompanyResponse> =
        api.postJson<JobBlockCompanyRequest, JobBlockCompanyResponse>(
            pathOrUrl = "/pc/api/jobs/block-company",
            body = JobBlockCompanyRequest(domain = domain),
        )

    suspend fun startPoll(): ApiResult<JobsPollResponse> =
        api.postJson<JobsPollResponse>(
            pathOrUrl = "/pc/api/jobs/poll",
            bodyJson = "{}",
        )

    /**
     * Downloads a tailored PDF into `cacheDir/jobs-pdf/<jobId>/<resumeId>/<name>` (covered by the
     * FileProvider `cache_root` path). A copy for a known [resumeId] is reused.
     */
    suspend fun downloadPdf(
        jobId: Long,
        pdfUrl: String?,
        pdfName: String?,
        resumeId: Long?,
    ): ApiResult<File> {
        val url = pdfUrl?.trim()?.takeIf { it.isNotEmpty() } ?: "/pc/api/jobs/$jobId/pdf"
        val dest = File(
            cacheDir,
            "$PDF_CACHE_DIR/$jobId/${resumeId ?: "latest"}/${safePdfName(pdfName, jobId)}",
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

    /** Emits every `jobs` SSE event payload while collected (shared socket, ref-counted). */
    fun events(): Flow<JobsSseEvent> =
        api.sharedSseEventFlow(STREAM_PATH)
            .filter { it.event == "jobs" }
            .map { ev ->
                runCatching { api.json.decodeFromString<JobsSseEvent>(ev.data) }.getOrNull() ?: JobsSseEvent()
            }
}

internal fun safePdfName(raw: String?, jobId: Long): String {
    val base = raw?.substringAfterLast('/')?.trim().orEmpty()
        .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        .trim('.', '_')
        .take(96)
    val name = base.ifEmpty { "job_$jobId" }
    return if (name.endsWith(".pdf", ignoreCase = true)) name else "$name.pdf"
}
