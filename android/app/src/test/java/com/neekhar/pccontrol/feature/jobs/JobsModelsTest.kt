package com.neekhar.pccontrol.feature.jobs

import com.neekhar.pccontrol.core.network.PcApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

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
                JdBlock("About us", bullet = false, heading = true),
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
            "/pc/api/jobs?profile=ayush&comp_aligned=true&dedupe=true&sort=score&limit=100",
            buildJobsListPath(JobsFilters()),
        )
        assertEquals(
            "/pc/api/jobs?profile=ayush&comp_aligned=false&dedupe=true&sort=score&limit=100&remote_type=remote&city=bengaluru&status=saved,applied",
            buildJobsListPath(
                JobsFilters(compAligned = false, remote = true, bengaluru = true, saved = true, applied = true),
            ),
        )
    }

    @Test
    fun buildsLawListPathFromFilters() {
        val defaults = JobsFilters.defaultsFor(profile = JobsProfileIds.AMRITA, isLaw = true)
        assertFalse(defaults.compAligned)
        assertFalse(defaults.isNarrowed)
        assertEquals(LawEligibility.MY_YEAR, defaults.eligibility)
        assertEquals(
            "/pc/api/jobs?profile=amrita&comp_aligned=false&dedupe=true&sort=score&limit=100&eligibility=my_year",
            buildJobsListPath(defaults),
        )
        val narrowed = defaults.copy(
            sourceType = LawSourceType.FIRM_PORTAL,
            opportunityTypes = setOf(LawOpportunityType.FRESHER, LawOpportunityType.ASSESSMENT),
            firmTiers = setOf(LawFirmTier.BOUTIQUE, LawFirmTier.TIER1),
            lawCity = "delhi ncr",
            saved = true,
        )
        assertTrue(narrowed.isNarrowed)
        assertEquals(
            "/pc/api/jobs?profile=amrita&comp_aligned=false&dedupe=true&sort=score&limit=100&status=saved" +
                "&eligibility=my_year&source_type=firm_portal&opportunity_type=assessment_internship,fresher&firm_tier=tier1,boutique&city=delhi%20ncr",
            buildJobsListPath(narrowed),
        )
        assertTrue(JobsFilters.defaultsFor(profile = JobsProfileIds.AYUSH, isLaw = false).compAligned)
    }

    @Test
    fun lawEligibilityFilterPath() {
        val defaults = JobsFilters.defaultsFor(profile = JobsProfileIds.AMRITA, isLaw = true)
        // "All" sends no eligibility param, but differs from the My Year default.
        val all = defaults.copy(eligibility = LawEligibility.ALL)
        assertEquals(
            "/pc/api/jobs?profile=amrita&comp_aligned=false&dedupe=true&sort=score&limit=100",
            buildJobsListPath(all),
        )
        assertTrue(all.isNarrowed)
        val finalYear = defaults.copy(eligibility = LawEligibility.FINAL_YEAR)
        assertTrue(buildJobsListPath(finalYear).endsWith("&eligibility=final_year"))
        assertEquals(
            listOf("my_year", "internships", "assessment", "final_year", "all"),
            LawEligibility.OPTIONS.map { it.first },
        )
        assertEquals("My Year (4th Yr)", LawEligibility.OPTIONS.first().second)
        // SWE never carries a year filter.
        val swe = JobsFilters.defaultsFor(profile = JobsProfileIds.AYUSH, isLaw = false)
        assertNull(swe.eligibility)
        assertFalse(buildJobsListPath(swe).contains("eligibility"))
    }

    @Test
    fun decodesEligibilityFieldsAndCounts() {
        val body = sampleJob.trimEnd().removeSuffix("}") + """,
          "eligibility_stage": "penultimate_assessment", "eligible_for_current_year": 1,
          "eligibility_label": "4th Yr → 2027 Assessment"
        }"""
        val job = json.decodeFromString(JobSummary.serializer(), body)
        assertEquals("penultimate_assessment", job.eligibilityStage)
        assertTrue(job.isEligibleNow)
        assertEquals("4th Yr → 2027 Assessment", job.eligibilityBadge)

        val grad = json.decodeFromString(
            JobSummary.serializer(),
            sampleJob.trimEnd().removeSuffix("}") + """,
              "eligibility_stage": "fresher_pqe", "eligible_for_current_year": 0, "eligibility_label": "Graduates / Freshers"
            }""",
        )
        assertFalse(grad.isEligibleNow)

        // Old payloads and SWE rows (absent or explicit nulls) decode with safe defaults.
        val old = json.decodeFromString(JobSummary.serializer(), sampleJob)
        assertNull(old.eligibilityStage)
        assertNull(old.eligibilityBadge)
        assertFalse(old.isEligibleNow)
        val nulls = json.decodeFromString(
            JobSummary.serializer(),
            sampleJob.trimEnd().removeSuffix("}") + """,
              "eligibility_stage": null, "eligible_for_current_year": null, "eligibility_label": "  "
            }""",
        )
        assertNull(nulls.eligibilityBadge)
        assertFalse(nulls.isEligibleNow)

        val stats = json.decodeFromString(
            JobsStats.serializer(),
            """{"available": true, "by_eligibility": {"my_year": 150, "internships": 165, "assessment": 19, "final_year": 84, "all": 234}}""",
        )
        assertEquals(150, stats.byEligibility?.get(LawEligibility.MY_YEAR))
        val list = json.decodeFromString(
            JobsListResponse.serializer(),
            """{"available": true, "jobs": [], "count": 0, "total": 0, "eligibility": "my_year"}""",
        )
        assertEquals("my_year", list.eligibility)
    }

    @Test
    fun appendsProfileParamOnce() {
        assertEquals("/pc/api/jobs/stats?profile=amrita", withProfileParam("/pc/api/jobs/stats", "amrita"))
        assertEquals(
            "/pc/api/jobs/9/pdf?resume_id=3&profile=ayush",
            withProfileParam("/pc/api/jobs/9/pdf?resume_id=3", "ayush"),
        )
        assertEquals(
            "/pc/api/jobs/9/pdf?resume_id=3&profile=amrita",
            withProfileParam("/pc/api/jobs/9/pdf?resume_id=3&profile=amrita", "amrita"),
        )
    }

    @Test
    fun decodesSweJobWithoutLawFieldsUsingDefaults() {
        val job = json.decodeFromString(JobSummary.serializer(), sampleJob)
        assertNull(job.firmTier)
        assertNull(job.firmTierLabel)
        assertNull(job.opportunityType)
        assertNull(job.opportunityLabel)
        assertNull(job.sourceType)
        assertNull(job.sourceName)
        assertNull(job.sourceLabel)
        assertFalse(job.isFirmPortal)
        assertTrue(job.practices.isEmpty())
        assertTrue(job.months.isEmpty())
        assertNull(job.deadline)
        assertNull(job.email)
        assertNull(job.priorRelation)
        assertNull(job.stipendDisplay)
        // Law stipend line falls back to the SWE salary text.
        assertEquals("Est. ₹60–82L base · ₹82L–1.18Cr TC", job.stipendText)
    }

    @Test
    fun decodesSweJobWithExplicitNullLawFields() {
        val body = sampleJob.trimEnd().removeSuffix("}") + """,
          "firm_tier": null, "opportunity_type": null, "source_type": null, "source_name": null,
          "practice_areas": [], "application_deadline": null, "contact_email": null,
          "prior_relationship": null, "stipend_display": null, "target_months": []
        }"""
        val job = json.decodeFromString(JobSummary.serializer(), body)
        assertEquals(9L, job.id)
        assertNull(job.firmTierLabel)
        assertTrue(job.practices.isEmpty())
        assertTrue(job.months.isEmpty())
        assertEquals("A", job.tier)
    }

    private val lawJob = """
        {
          "id": 41, "company_domain": "trilegal.com", "company_name": "Trilegal", "company_tier": 1,
          "title": "Corporate Internship (May 2027)", "department": null,
          "location": "Mumbai", "remote_type": "onsite",
          "apply_url": "https://trilegal.com/careers/internships",
          "salary_display": null, "salary_source": null, "salary_min_lpa": null, "salary_max_lpa": null,
          "comp_tier": null, "meets_comp_floor": null,
          "fit_score": 88, "fit_notes": "Practice: Corporate | Tier 1",
          "score_breakdown": {},
          "score_components": [
            { "key": "role_level", "label": "Role & stage", "value": 20.0, "max": 23.0, "min": 0.0 },
            { "key": "stack_match", "label": "Practice fit", "value": 30.0, "max": 35.0, "min": 0.0 },
            { "key": "comp_adjustment", "label": "Stipend / A0", "value": -4.0, "max": 12.0, "min": -35.0 }
          ],
          "matched_skills": ["Corporate"], "matched_domains": [],
          "stretch_flag": null, "min_yoe": null,
          "status": "new", "db_status": "new",
          "similar_req_count": 0, "similar_job_ids": [],
          "has_tailored_pdf": true,
          "posted_at": null, "discovered_at": "2026-12-10T08:00:00+00:00", "updated_at": null, "applied_at": null,
          "firm_tier": "tier1",
          "opportunity_type": "assessment_internship",
          "source_type": "firm_portal",
          "source_name": "Direct Portal",
          "practice_areas": ["Corporate", "M&A", " "],
          "application_deadline": "2027-01-15",
          "contact_email": "internships@trilegal.com",
          "prior_relationship": "Trilegal · Oct 2026",
          "stipend_display": "₹25k / month",
          "target_months": ["May 2027"]
        }
    """.trimIndent()

    @Test
    fun decodesLawJobWithAllLawFields() {
        val job = json.decodeFromString(JobSummary.serializer(), lawJob)
        assertEquals(41L, job.id)
        assertEquals("Trilegal", job.displayCompany)
        assertEquals(88, job.score)
        assertEquals("tier1", job.firmTier)
        assertEquals("Tier 1", job.firmTierLabel)
        assertEquals("assessment_internship", job.opportunityType)
        assertEquals("Assessment", job.opportunityLabel)
        assertEquals("firm_portal", job.sourceType)
        assertTrue(job.isFirmPortal)
        assertEquals("Direct Portal", job.sourceLabel)
        assertEquals(listOf("Corporate", "M&A"), job.practices)
        assertEquals("2027-01-15", job.deadline)
        assertEquals("internships@trilegal.com", job.email)
        assertEquals("Trilegal · Oct 2026", job.priorRelation)
        assertEquals("₹25k / month", job.stipendText)
        assertEquals(listOf("May 2027"), job.months)
        assertNull(job.tier)
        assertEquals("https://trilegal.com/careers/internships", job.apply)
        assertEquals(listOf("Role & stage", "Practice fit", "Stipend / A0"), job.components.map { it.label })
        assertEquals(-4.0, job.components[2].value!!, 0.0001)
    }

    @Test
    fun lawStipendFallsBackToSalaryDisplay() {
        val job = JobSummary(id = 1, salaryDisplay = "A0 ₹15–18L", stipendDisplay = " ")
        assertEquals("A0 ₹15–18L", job.stipendText)
        assertNull(JobSummary(id = 2).stipendText)
    }

    @Test
    fun decodesLawListAndStatsResponses() {
        val list = json.decodeFromString(
            JobsListResponse.serializer(),
            """{"available": true, "profile": "amrita", "kind": "law", "jobs": [$lawJob], "count": 1, "total": 44,
               "limit": 100, "offset": 0, "sort": "score"}""",
        )
        assertEquals("amrita", list.profile)
        assertEquals("law", list.kind)
        assertEquals("tier1", list.jobs?.single()?.firmTier)

        val stats = json.decodeFromString(
            JobsStats.serializer(),
            """{"available": true, "total": 44, "comp_aligned": 0, "top_matches": 6, "profile": "amrita", "kind": "law",
               "by_firm_tier": {"tier1": 12, "tier2": 9, "boutique": 15, "inhouse": 8},
               "by_opportunity_type": {"internship": 9, "fresher": 4},
               "by_source_type": {"live_posting": 30, "firm_portal": 14},
               "profile_meta": {"subtitle": "Law · Tier 1/2 & Boutiques", "nested": {"a": [1, 2]}},
               "poll": {"running": false, "started_at": null, "finished_at": 1765868000.5, "last_result": {"jobs_inserted": 3}, "error": null}}""",
        )
        assertEquals("amrita", stats.profile)
        assertEquals("law", stats.kind)
        assertEquals(12, stats.byFirmTier?.get("tier1"))
        assertEquals(4, stats.byOpportunityType?.get("fresher"))
        assertEquals(14, stats.bySourceType?.get("firm_portal"))
        assertTrue(stats.profileMeta?.containsKey("subtitle") == true)
        assertFalse(stats.poll?.isRunning == true)
    }

    @Test
    fun decodesProfilesResponse() {
        val res = json.decodeFromString(
            JobsProfilesResponse.serializer(),
            """{ "default": "ayush", "profiles": [
                 { "id": "ayush", "label": "Ayush", "subtitle": "SWE · ₹80L+ TC", "kind": "swe", "available": true,
                   "total": 176, "top_matches": 18,
                   "poll": {"running": false, "started_at": null, "finished_at": null, "last_result": null, "error": null} },
                 { "id": "amrita", "label": "Amrita", "subtitle": "Law · Tier 1/2 & Boutiques", "kind": "law",
                   "available": false, "total": 0, "top_matches": 0, "error": "engine missing" } ] }""",
        )
        assertEquals("ayush", res.defaultId)
        val profiles = res.profiles.orEmpty()
        assertEquals(listOf("ayush", "amrita"), profiles.map { it.id })
        val ayush = profiles[0]
        assertFalse(ayush.isLaw)
        assertEquals("Ayush", ayush.displayLabel)
        assertEquals(true, ayush.available)
        assertEquals(176, ayush.total)
        assertEquals(18, ayush.topMatches)
        assertFalse(ayush.poll?.isRunning == true)
        val amrita = profiles[1]
        assertTrue(amrita.isLaw)
        assertEquals(false, amrita.available)
        assertEquals("engine missing", amrita.error)
        assertNull(amrita.poll)
    }

    @Test
    fun profileIdsAndFallbacks() {
        assertEquals("amrita", JobsProfileIds.normalize(" Amrita "))
        assertEquals("ayush", JobsProfileIds.normalize("ayush"))
        assertNull(JobsProfileIds.normalize("bob"))
        assertNull(JobsProfileIds.normalize(null))
        assertEquals(listOf("ayush", "amrita"), FallbackJobsProfiles.map { it.id })
        assertTrue(JobsProfile(id = "amrita").isLaw)
        assertFalse(JobsProfile(id = "ayush").isLaw)
        assertEquals("Amrita", JobsProfile(id = "amrita").displayLabel)
    }

    @Test
    fun sseEventProfileDefaultsToAyush() {
        val legacy = json.decodeFromString(JobsSseEvent.serializer(), """{"type": "poll_done", "poll": {"running": false}}""")
        assertEquals("ayush", legacy.profileId)
        val law = json.decodeFromString(
            JobsSseEvent.serializer(),
            """{"type": "snapshot", "profile": "ayush", "poll": {"running": false},
               "polls": {"ayush": {"running": false}, "amrita": {"running": true}}}""",
        )
        assertEquals("ayush", law.profileId)
        assertTrue(law.polls?.get("amrita")?.isRunning == true)
    }

    @Test
    fun formatsDeadlines() {
        val today = LocalDate.of(2027, 1, 10)
        assertNull(deadlineInfo(null, today))
        assertEquals(DeadlineInfo("Apply by 15 Jan 2027 · 5d left", DeadlineUrgency.Soon), deadlineInfo("2027-01-15", today))
        assertEquals(DeadlineInfo("Closes today", DeadlineUrgency.Soon), deadlineInfo("2027-01-10", today))
        assertEquals(DeadlineInfo("Closed 9 Jan 2027", DeadlineUrgency.Passed), deadlineInfo("2027-01-09", today))
        assertEquals(DeadlineInfo("Apply by 28 Feb 2027", DeadlineUrgency.Later), deadlineInfo("2027-02-28T00:00:00", today))
        assertEquals(DeadlineInfo("Apply by Rolling", DeadlineUrgency.Later), deadlineInfo("Rolling", today))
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

    @Test
    fun jdParserFormatsHeadingsListsAndDropsAtsTags() {
        val raw = "ABOUT SUPABASE\n\nSupabase is the Postgres platform.\n\nWHAT YOU'LL DO\n\nIn this role, you'll:\n\n" +
            " - Ship it.\n\n - Own evals.\n#LI-Remote\n\nBenefits\nHealth insurance\nAnnual leave\nRSU grants\n\n" +
            "What we offer colleagues\n\nAnnual compensation review\n\nRecognition rewards\n\nAnnual holiday leave"
        assertEquals(
            listOf(
                JdBlock("About Supabase", bullet = false, heading = true),
                JdBlock("Supabase is the Postgres platform.", bullet = false),
                JdBlock("What You'll Do", bullet = false, heading = true),
                JdBlock("In this role, you'll:", bullet = false),
                JdBlock("Ship it.", bullet = true),
                JdBlock("Own evals.", bullet = true),
                JdBlock("Benefits", bullet = false, heading = true),
                JdBlock("Health insurance", bullet = true),
                JdBlock("Annual leave", bullet = true),
                JdBlock("RSU grants", bullet = true),
                JdBlock("What we offer colleagues", bullet = false, heading = true),
                JdBlock("Annual compensation review", bullet = false),
                JdBlock("Recognition rewards", bullet = false),
                JdBlock("Annual holiday leave", bullet = false),
            ),
            parseJdBlocks(raw),
        )
        // Key/value lines and req codes are not headings.
        assertFalse(looksLikeJdHeading("Offices: Mumbai, Delhi NCR", "Long description follows here."))
        assertFalse(looksLikeJdHeading("GAQ226R75", "Something"))
        assertTrue(looksLikeJdHeading("Number of Vacancies", "2."))
    }

    @Test
    fun titleCasesShoutyHeadingsKeepingAcronyms() {
        assertEquals("About Supabase", titleCaseHeading("ABOUT SUPABASE"))
        assertEquals("What You'll Be Responsible for", titleCaseHeading("WHAT YOU'LL BE RESPONSIBLE FOR"))
        assertEquals("About the Role", titleCaseHeading("ABOUT THE ROLE"))
        assertEquals("M&A and AI Practice", titleCaseHeading("M&A AND AI PRACTICE"))
        assertEquals("APIs for LLMs", titleCaseHeading("APIS FOR LLMS"))
        assertEquals("Why Work with Us", titleCaseHeading("WHY WORK WITH US"))
        assertEquals("Requirements", cleanJdHeading("REQUIREMENTS:"))
        assertEquals("What you'll do", cleanJdHeading("What you'll do:"))
    }

    @Test
    fun splitsInlineLinksWithShortLabels() {
        assertEquals(
            listOf(
                JdTextRun("Compute ("),
                JdTextRun("supabase.com/compute", url = "https://supabase.com/compute"),
                JdTextRun(") is great. See "),
                JdTextRun("example.com/a/b", url = "https://www.example.com/a/b/"),
                JdTextRun(". Or http://x"),
            ),
            splitJdLinks("Compute (https://supabase.com/compute) is great. See https://www.example.com/a/b/. Or http://x"),
        )
        assertEquals(listOf(JdTextRun("No links here")), splitJdLinks("No links here"))
        assertEquals("supabase.com/compute", shortUrlLabel("https://www.supabase.com/compute/"))
        assertTrue(shortUrlLabel("https://example.com/" + "a".repeat(80)).endsWith("…"))
    }

    @Test
    fun hidesZeroPenaltyOnlyScoreComponents() {
        val scope0 = JobScoreComponent(key = "scope_penalty", label = "Scope", value = 0.0, max = 0.0, min = -18.0)
        val scopeHit = scope0.copy(value = -18.0)
        val yoe0 = JobScoreComponent(key = "yoe_adjustment", label = "YOE fit", value = 0.0, max = 2.0, min = -25.0)
        assertEquals(listOf(scopeHit, yoe0), visibleScoreComponents(listOf(scope0, scopeHit, yoe0)))
    }

    @Test
    fun humanizesAndDedupesSweFitNotes() {
        val job = JobSummary(
            salaryDisplay = "Est. $111k–$152k base",
            meetsCompFloor = false,
            matchedSkills = listOf("TypeScript"),
            fitNotes = "Track: platform/ai | Loc: global_remote (remote_global) | Comp: Tier S (Est. $111k–$152k base) | " +
                "Below comp floor | YOE: 5+ | Skills: TypeScript, MCP | Domain: Fintech/Spend/Payments, AI/Agentic Tooling | " +
                "Note: partial stack mismatch | AI(+3): strong agent infra overlap",
        )
        assertEquals(
            listOf(
                FitSignal("Track", "Platform / AI"),
                FitSignal("Location", "Global Remote"),
                FitSignal("Experience", "5+ yrs"),
                FitSignal("Domain", "Fintech / Spend / Payments, AI / Agentic Tooling"),
                FitSignal("Note", "Partial stack mismatch", FitSignalTone.Warn),
                FitSignal("AI review", "+3 · strong agent infra overlap"),
            ),
            fitSignals(job, isLaw = false),
        )
        // Nothing else on screen shows skills / comp: keep them.
        val bare = JobSummary(fitNotes = "Loc: bengaluru (onsite) | Comp: Tier A (Est. ₹60L) | Skills: Go | Stretch: 7+ YOE req")
        assertEquals(
            listOf(
                FitSignal("Location", "Bengaluru · Onsite"),
                FitSignal("Comp", "Tier A (Est. ₹60L)"),
                FitSignal("Skills", "Go"),
                FitSignal("Stretch", "7+ YOE req", FitSignalTone.Warn),
            ),
            fitSignals(bare, isLaw = false),
        )
        assertEquals("Bengaluru · Remote", humanizeFitLocation("bengaluru (remote_india)"))
        assertEquals("Remote · India", humanizeFitLocation("remote (remote_india)"))
        assertEquals("Delhi NCR · Hybrid", humanizeFitLocation("delhi_ncr (hybrid)"))
    }

    @Test
    fun humanizesAndDedupesLawFitNotes() {
        val notes = "Stage: assessment internship | Tier: tier1 | Loc: bengaluru (onsite) | Comp: Tier S (Est. ₹20k–35k/mo) | " +
            "Elig: 4th Yr → 2027 Assessment | Rel: Prior intern (Mar 2026) | Stretch: 1-2 PQE | Practice: M&A, PE/VC"
        val shown = JobSummary(
            fitNotes = notes,
            opportunityType = "assessment_internship",
            firmTier = "tier1",
            stipendDisplay = "₹20k–35k/mo",
            eligibilityLabel = "4th Yr → 2027 Assessment",
            priorRelationship = "Prior intern (Mar 2026)",
            practiceAreas = listOf("M&A", "PE/VC"),
        )
        assertEquals(
            listOf(
                FitSignal("Location", "Bengaluru · Onsite"),
                FitSignal("Stretch", "1-2 PQE", FitSignalTone.Warn),
            ),
            fitSignals(shown, isLaw = true),
        )
        val bare = JobSummary(fitNotes = "Stage: fresher | Tier: other | Loc: delhi_ncr (onsite) | Elig: Final Yr Only")
        assertEquals(
            listOf(
                FitSignal("Stage", "Fresher"),
                FitSignal("Firm tier", "Other"),
                FitSignal("Location", "Delhi NCR · Onsite"),
                FitSignal("Eligibility", "Final Yr Only"),
            ),
            fitSignals(bare, isLaw = true),
        )
    }
}
