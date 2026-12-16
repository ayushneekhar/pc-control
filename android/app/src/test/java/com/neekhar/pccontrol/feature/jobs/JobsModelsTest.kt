package com.neekhar.pccontrol.feature.jobs

import com.neekhar.pccontrol.core.network.PcApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobsModelsTest {

    private val json = PcApiClient.DefaultJson

    private val sampleJob = """
        {
          "id": 9, "company_domain": "sarvam.ai", "company_name": "Sarvam AI", "company_tier": 1,
          "title": "Software Development Engineer 3, Samvaad", "department": "Engineering",
          "location": "Bengaluru", "remote_type": "onsite",
          "apply_url": "https://jobs.ashbyhq.com/sarvam/123",
          "salary_display": "Est. ₹60–82L base · ₹82L–1.18Cr TC",
          "salary_source": "est", "salary_min_lpa": 82.0, "salary_max_lpa": 118.0,
          "comp_tier": "A", "meets_comp_floor": true,
          "fit_score": 95, "fit_notes": "Track: platform | Loc: Bengaluru",
          "score_breakdown": { "stack_match": 35.0, "matched_skills": ["TypeScript"], "nested": { "x": [1, 2] } },
          "score_components": [
            { "key": "stack_match", "label": "Stack match", "value": 35.0, "max": 35.0, "min": 0.0 },
            { "key": "comp_adjustment", "label": "Comp fit", "value": -12.5, "max": 12, "min": -35 }
          ],
          "matched_skills": ["TypeScript", "React"], "matched_domains": ["AI/Agentic Tooling"],
          "stretch_flag": null, "min_yoe": 5,
          "status": "saved", "db_status": "shortlisted",
          "similar_req_count": 2, "similar_job_ids": [10, 11],
          "has_tailored_pdf": false,
          "posted_at": "2026-11-04T11:59:46+00:00", "discovered_at": "2026-11-04T12:00:00+00:00",
          "updated_at": null, "applied_at": null,
          "some_future_field": { "ignored": true }
        }
    """.trimIndent()

    @Test
    fun decodesJobSummaryWithNullsAndUnknownFields() {
        val job = json.decodeFromString(JobSummary.serializer(), sampleJob)
        assertEquals(9L, job.id)
        assertEquals("Sarvam AI", job.displayCompany)
        assertEquals(95, job.score)
        assertEquals(JobStatus.Saved, job.jobStatus)
        assertEquals("A", job.tier)
        assertEquals("Est.", job.salaryTag)
        assertFalse(job.isVerifiedSalary)
        assertEquals(2, job.similarCount)
        assertNull(job.stretch)
        assertEquals("Onsite", job.remoteLabel)
        assertEquals(2, job.components.size)
        assertEquals(-12.5, job.components[1].value!!, 0.0001)
        assertEquals("https://jobs.ashbyhq.com/sarvam/123", job.apply)
    }

    @Test
    fun decodesDetailBodyAsSummaryAndExtras() {
        val body = sampleJob.trimEnd().removeSuffix("}") + """,
          "jd_text": "About us\n\nWe build.\n• Ship APIs\n- Own infra",
          "similar_reqs": [{"id": 10, "title": "SDE 2", "location": null, "remote_type": "hybrid", "apply_url": "https://x", "fit_score": 88.5, "status": "new"}],
          "resumes": [{"id": 3, "page_count": 1, "tailor_notes": "", "created_at": "2026-12-01T00:00:00", "pdf_url": "/pc/api/jobs/9/pdf?resume_id=3", "pdf_name": "sarvam_ai_9.pdf"}],
          "latest_pdf": {"resume_id": 3, "pdf_url": "/pc/api/jobs/9/pdf?resume_id=3", "pdf_name": "sarvam_ai_9.pdf", "page_count": 1, "created_at": "2026-12-01T00:00:00"},
          "outreach": []
        }"""
        val summary = json.decodeFromString(JobSummary.serializer(), body)
        val extras = json.decodeFromString(JobDetailExtras.serializer(), body)
        assertEquals(9L, summary.id)
        assertEquals(3L, extras.latestPdf?.resumeId)
        assertEquals(1, extras.similarReqs?.size)
        val blocks = parseJdBlocks(extras.jdText)
        assertEquals(
            listOf(
                JdBlock("About us", bullet = false),
                JdBlock("We build.", bullet = false),
                JdBlock("Ship APIs", bullet = true),
                JdBlock("Own infra", bullet = true),
            ),
            blocks,
        )
    }

    @Test
    fun decodesListAndStatsResponses() {
        val list = json.decodeFromString(
            JobsListResponse.serializer(),
            """{"available": true, "jobs": [$sampleJob], "count": 1, "total": 107, "limit": 50, "offset": 0, "sort": "score"}""",
        )
        assertEquals(1, list.jobs?.size)
        assertEquals(107, list.total)

        val stats = json.decodeFromString(
            JobsStats.serializer(),
            """{"available": true, "total": 176, "comp_aligned": 107, "tiers": {"S": 65, "A": 42},
               "status_funnel": {"new": 175}, "last_poll_at": "2026-12-16T06:50:59+00:00",
               "comp_floor": {"min_tc_lpa": 80.0},
               "poll": {"running": true, "started_at": 1765868000.5, "finished_at": null, "last_result": null, "error": null}}""",
        )
        assertEquals(107, stats.compAligned)
        assertTrue(stats.poll?.isRunning == true)
        assertEquals(1797403859.0, parseIsoEpochSeconds(stats.lastPollAt)!!, 0.5)
    }

    @Test
    fun mapsApiAndDbStatuses() {
        assertEquals(JobStatus.Saved, JobStatus.fromWire("shortlisted"))
        assertEquals(JobStatus.Saved, JobStatus.fromWire("tailored"))
        assertEquals(JobStatus.Interviewing, JobStatus.fromWire("interview"))
        assertEquals(JobStatus.Interviewing, JobStatus.fromWire("interviewing"))
        assertEquals(JobStatus.Skipped, JobStatus.fromWire("SKIPPED"))
        assertEquals(JobStatus.New, JobStatus.fromWire(null))
        assertEquals(JobStatus.New, JobStatus.fromWire("weird"))
    }

    @Test
    fun buildsListPathFromFilters() {
        assertEquals(
            "/pc/api/jobs?comp_aligned=true&dedupe=true&sort=score&limit=100",
            buildJobsListPath(JobsFilters()),
        )
        assertEquals(
            "/pc/api/jobs?comp_aligned=false&dedupe=true&sort=score&limit=100&remote_type=remote&city=bengaluru&status=saved,applied",
            buildJobsListPath(
                JobsFilters(compAligned = false, remote = true, bengaluru = true, saved = true, applied = true),
            ),
        )
    }

    @Test
    fun scoreBandsAndPdfNames() {
        assertEquals(0, fitScoreBand(85))
        assertEquals(1, fitScoreBand(84))
        assertEquals(1, fitScoreBand(75))
        assertEquals(2, fitScoreBand(74))
        assertEquals("sarvam_ai_9.pdf", safePdfName("sarvam_ai_9.pdf", 9))
        assertEquals("job_9.pdf", safePdfName(null, 9))
        assertEquals("a_b.pdf", safePdfName("../a b", 9))
    }
}
