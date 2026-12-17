package com.neekhar.pccontrol.feature.chat

import com.neekhar.pccontrol.feature.jobs.JobSummary
import com.neekhar.pccontrol.feature.jobs.JobsProfileIds
import com.neekhar.pccontrol.feature.jobs.buildJobsSearchPath
import com.neekhar.pccontrol.feature.jobs.toChatJobAttachment
import com.neekhar.pccontrol.navigation.DeepLinkParser
import com.neekhar.pccontrol.navigation.DeepLinkTarget
import com.neekhar.pccontrol.navigation.PcRoute
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatJobAttachmentTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private fun sampleJob(
        profile: String = JobsProfileIds.AYUSH,
        jobId: Long = 9L,
        company: String = "Sarvam AI",
        title: String = "Software Development Engineer 3, Samvaad",
        salary: String = "Est. ₹82L–1.18Cr TC",
        location: String = "Bengaluru",
        score: Int? = 95,
    ) = ChatJobAttachment(
        profile = profile,
        jobId = jobId,
        title = title,
        company = company,
        location = location,
        remoteType = "onsite",
        salary = salary,
        score = score,
        status = "saved",
        url = "https://jobs.ashbyhq.com/sarvam/$jobId",
    )

    @Test
    fun chatMessageAndSendRequest_serializeAndDeserializeJobAttachments() {
        val job = sampleJob()
        val req = ChatSendRequest(
            text = "Evaluate this role",
            clientId = "cid-1",
            jobAttachments = listOf(job),
        )
        val encodedReq = json.encodeToString(req)
        assertTrue(encodedReq.contains("\"job_attachments\""))
        assertTrue(encodedReq.contains("\"job_id\":9"))
        assertTrue(encodedReq.contains("\"remote_type\":\"onsite\""))

        val decodedReq = json.decodeFromString<ChatSendRequest>(encodedReq)
        assertEquals(listOf(job), decodedReq.jobAttachments)

        // Authoritative message payload from server (history or SSE)
        val rawMsg = """
            {
              "id": "m-42",
              "role": "user",
              "engine": "claude",
              "text": "Should I apply?",
              "created_at": 1700000100.0,
              "status": "done",
              "job_attachments": [
                {
                  "profile": "ayush",
                  "job_id": 9,
                  "title": "Software Development Engineer 3, Samvaad",
                  "company": "Sarvam AI",
                  "location": "Bengaluru",
                  "remote_type": "onsite",
                  "salary": "Est. ₹82L–1.18Cr TC",
                  "score": 95,
                  "status": "saved",
                  "url": "https://jobs.ashbyhq.com/sarvam/9"
                }
              ]
            }
        """.trimIndent()
        val parsed = json.decodeFromString<ChatMessage>(rawMsg)
        assertEquals("Should I apply?", parsed.text)
        assertEquals(1, parsed.jobAttachments?.size)
        assertEquals(job, parsed.jobAttachments?.first())

        // SSE message block preserves job_attachments (SSE data: lines must be single-line)
        val compactMsg = rawMsg.lines().joinToString("") { it.trim() }
        val sse = "event: message\ndata: {\"message\":$compactMsg,\"running\":true,\"engine\":\"claude\",\"ts\":1700000100}\n\n"
        val sseResult = ChatLogic.parseChatSseBlocks(sse, json)
        assertEquals(1, sseResult.events.size)
        val msgEvent = sseResult.events.first() as ChatSseEvent.Message
        assertEquals(listOf(job), msgEvent.message.jobAttachments)
    }

    @Test
    fun chatMessage_withoutJobAttachmentsRemainsBackwardCompatible() {
        val raw = """{"id":"m-1","role":"user","text":"Legacy message","created_at":10.0}"""
        val parsed = json.decodeFromString<ChatMessage>(raw)
        assertEquals("Legacy message", parsed.text)
        assertNull(parsed.jobAttachments)
    }

    @Test
    fun chatReducer_attachDedupeLimitRemoveSendAndFailureRestore() {
        val job1 = sampleJob(jobId = 1L, company = "Sarvam AI")
        val job1Updated = job1.copy(status = "applied", score = 97)
        val job2 = sampleJob(jobId = 2L, company = "Stripe")
        val job3 = sampleJob(jobId = 3L, company = "OpenAI")
        val job4 = sampleJob(jobId = 4L, company = "Anthropic")
        val job5 = sampleJob(profile = JobsProfileIds.AMRITA, jobId = 1L, company = "Trilegal")

        var state = ChatUiState()
        assertFalse(state.canSend)

        // Attaching a job enables send even with empty draft and requests composer focus
        state = ChatReducer.onAttachJob(state, job1)
        assertTrue(state.canSend)
        assertTrue(state.hasActiveDraft)
        assertTrue(state.pendingFocusComposer)
        assertEquals(listOf(job1), state.pendingJobAttachments)

        // Re-attaching the same (profile, jobId) deduplicates and refreshes snapshot
        state = ChatReducer.onAttachJob(state, job1Updated)
        assertEquals(listOf(job1Updated), state.pendingJobAttachments)

        // Attaching distinct jobs (including same jobId on another profile) caps at MAX_JOB_ATTACHMENTS (4)
        state = ChatReducer.onAttachJob(state, job2)
        state = ChatReducer.onAttachJob(state, job3)
        state = ChatReducer.onAttachJob(state, job4)
        state = ChatReducer.onAttachJob(state, job5)
        assertEquals(MAX_JOB_ATTACHMENTS, state.pendingJobAttachments.size)
        assertEquals(listOf(job2, job3, job4, job5), state.pendingJobAttachments)

        // Removing a job removes only the matching (profile, jobId)
        state = ChatReducer.onRemoveJobAttachment(state, JobsProfileIds.AMRITA, 1L)
        assertEquals(listOf(job2, job3, job4), state.pendingJobAttachments)

        // Optimistic send clears pendingJobAttachments when clearComposer = true
        val optUser = ChatMessage(
            id = "opt-u-1",
            role = ChatRoles.USER,
            text = "Compare these roles",
            createdAt = 100.0,
            jobAttachments = state.pendingJobAttachments,
            optimistic = true,
        )
        val sentJobs = state.pendingJobAttachments
        val sending = ChatReducer.onOptimisticSend(state, optUser, clearComposer = true)
        assertTrue(sending.pendingJobAttachments.isEmpty())
        assertEquals(sentJobs, sending.messages.last().jobAttachments)

        // Send failure restores pendingJobAttachments to composer
        val failed = ChatReducer.onSendFailure(
            state = sending,
            optUserId = optUser.id,
            wasRunning = false,
            restoreComposer = true,
            restoreDraft = "Compare these roles",
            restoreAttachments = emptyList(),
            restoreEdit = null,
            restoreReply = null,
            error = "Network offline",
            restoreJobAttachments = sentJobs,
        )
        assertEquals(sentJobs, failed.pendingJobAttachments)
        assertEquals("Compare these roles", failed.draft)
        assertTrue(failed.messages.none { it.id == optUser.id })
    }

    @Test
    fun chatLogic_previewReplySearchAndQueuedRunsSupportJobAttachments() {
        val job = sampleJob(jobId = 9L, company = "Sarvam AI", title = "SDE 3", location = "Bengaluru")
        val jobOnlyMsg = ChatMessage(
            id = "u-job-only",
            role = ChatRoles.USER,
            text = "",
            createdAt = 50.0,
            jobAttachments = listOf(job),
        )
        val errMsg = ChatMessage(
            id = "a-err",
            role = ChatRoles.ASSISTANT,
            text = "",
            error = "Timeout",
            status = ChatStatuses.ERROR,
            createdAt = 51.0,
        )

        assertTrue(ChatLogic.isReplyableMessage(jobOnlyMsg))
        assertEquals("Sarvam AI · SDE 3", ChatLogic.formatMessagePreview(jobOnlyMsg))
        assertEquals("Sarvam AI · SDE 3", ChatLogic.buildReplyRef(jobOnlyMsg).text)

        // Retry finds preceding job-only user message
        val preceding = ChatLogic.findPrecedingUserMessage(listOf(jobOnlyMsg, errMsg), 1)
        assertNotNull(preceding)
        assertEquals("u-job-only", preceding?.id)

        // Local search matches attached job company/title/location
        val hits = ChatLogic.findLocalSearchHits(listOf(jobOnlyMsg), "Sarvam")
        assertEquals(1, hits.size)
        assertEquals("u-job-only", hits.first().messageId)

        // Queued job-only user message surfaces in displayQueuedRuns with jobAttachments
        val queuedState = ChatUiState(
            messages = listOf(jobOnlyMsg.copy(queued = true)),
            queuedIds = setOf("u-job-only"),
            running = true,
        )
        assertEquals(1, queuedState.displayQueuedRuns.size)
        assertEquals(listOf(job), queuedState.displayQueuedRuns.first().jobAttachments)
        assertEquals(1, queuedState.displayQueuedRuns.first().attachmentCount)
    }

    @Test
    fun jobSummaryConversion_searchPathAndDeepLinkJobIdWorkForSweAndLaw() {
        val sweSummary = JobSummary(
            id = 42L,
            companyName = "Sarvam AI",
            title = "Staff Engineer",
            location = "Bengaluru",
            remoteType = "hybrid",
            salaryDisplay = "Est. ₹1.1Cr TC",
            fitScore = 94.4,
            status = "saved",
            applyUrl = "https://jobs.ashbyhq.com/sarvam/42",
        )
        val sweAtt = sweSummary.toChatJobAttachment(JobsProfileIds.AYUSH)
        assertEquals("ayush", sweAtt.profile)
        assertEquals(42L, sweAtt.jobId)
        assertEquals("Sarvam AI", sweAtt.company)
        assertEquals("Staff Engineer", sweAtt.title)
        assertEquals("Est. ₹1.1Cr TC", sweAtt.salary)
        assertEquals(94, sweAtt.score)
        assertEquals("saved", sweAtt.status)
        assertEquals("Est. ₹1.1Cr TC · Bengaluru", sweAtt.metaLine)

        val lawSummary = JobSummary(
            id = 7L,
            companyName = "Trilegal",
            title = "Assessment Internship",
            location = "Mumbai",
            stipendDisplay = "₹35k / month",
            fitScore = 91.0,
            status = "new",
        )
        val lawAtt = lawSummary.toChatJobAttachment(JobsProfileIds.AMRITA)
        assertEquals("amrita", lawAtt.profile)
        assertEquals("₹35k / month", lawAtt.salary)
        assertEquals("Trilegal", lawAtt.toSeedSummary().companyName)

        assertEquals(
            "/pc/api/jobs?profile=ayush&comp_aligned=true&dedupe=true&sort=score&limit=30&status=saved&search=Sarvam%20AI",
            buildJobsSearchPath(profile = "ayush", query = "Sarvam AI", savedOnly = true, compAligned = true, limit = 30),
        )

        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = "ayush", initialJobId = 9L)),
            DeepLinkParser.parseUri("pccontrol://jobs/ayush/9"),
        )
        assertEquals(
            DeepLinkTarget.Route(PcRoute.Jobs(initialProfile = "amrita", initialJobId = 7L)),
            DeepLinkParser.parseUri("pccontrol://jobs?profile=amrita&jobId=7"),
        )
    }
}
