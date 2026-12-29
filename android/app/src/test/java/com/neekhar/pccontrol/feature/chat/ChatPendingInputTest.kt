package com.neekhar.pccontrol.feature.chat

import com.neekhar.pccontrol.core.storage.ChatBusySendMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPendingInputTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun obj(raw: String): JsonObject = json.parseToJsonElement(raw).jsonObject

    private val questionRaw = """
        {"id":"question:mcp:p1:req-1","kind":"question","threadId":"mcp:p1","requestId":"req-1",
         "threadTitle":"PC Agent","isChild":false,
         "questions":[
           {"id":"deploy","header":"Deploy","question":"Ship now?","multiSelect":false,"allowCustomAnswer":false,
            "options":[{"label":"Yes","description":"Ship it"},{"label":"No"}]},
           {"id":"targets","question":"Which targets?","multiSelect":true,
            "options":[{"label":"phone"},{"label":"tv","value":"tv-box"}]}
         ]}
    """.trimIndent()

    private val multiSecretRaw = """
        {"id":"secret:child:item-1","kind":"secret","threadId":"child","requestId":"item-1",
         "threadTitle":"Build agent","isChild":true,"label":"GitHub login","reason":"Sign in to push",
         "url":"https://github.com/login",
         "fields":[{"name":"email","label":"Email","secret":false,"optional":false},
                   {"name":"password","label":"Password","secret":true,"optional":false},
                   {"name":"otp","label":"OTP","secret":true,"optional":true}]}
    """.trimIndent()

    private val singleSecretRaw = """
        {"id":"secret:mcp:p1:item-2","kind":"secret","threadId":"mcp:p1","requestId":"item-2",
         "label":"Sudo password","reason":"Restart the service","url":"javascript:alert(1)","fields":[]}
    """.trimIndent()

    @Test
    fun parsesQuestionCardWithOptionsMultiSelectAndCustomAnswerFlag() {
        val req = PendingInputParser.parse(obj(questionRaw))
        assertNotNull(req)
        req!!
        assertEquals(PendingRequestKind.QUESTION, req.kind)
        assertEquals("mcp:p1", req.threadId)
        assertEquals("req-1", req.requestId)
        assertEquals(2, req.questions.size)
        assertFalse(req.questions[0].allowCustomAnswer)
        assertEquals("Ship it", req.questions[0].options[0].description)
        assertTrue(req.questions[1].multiSelect)
        assertEquals("tv-box", req.questions[1].options[1].value)
        assertEquals("QUESTION:mcp:p1:req-1", req.key)
    }

    @Test
    fun parsesMultiFieldSecretCardWithPlainSecretAndOptionalFields() {
        val req = PendingInputParser.parse(obj(multiSecretRaw))!!
        assertEquals(PendingRequestKind.SECRET, req.kind)
        assertEquals("GitHub login", req.title)
        assertEquals("https://github.com/login", req.url)
        assertTrue(req.isChild)
        assertEquals(listOf("email", "password", "otp"), req.secretFields.map { it.name })
        assertFalse(req.secretFields[0].isSecret)
        assertTrue(req.secretFields[1].isSecret)
        assertTrue(req.secretFields[2].optional)
    }

    @Test
    fun singleSecretModeUsesOneMaskedFieldAndDropsNonHttpUrl() {
        val req = PendingInputParser.parse(obj(singleSecretRaw))!!
        assertNull(req.url)
        assertEquals(1, req.secretFields.size)
        assertEquals(PendingInputParser.SINGLE_SECRET_FIELD, req.secretFields[0].name)
        assertTrue(req.secretFields[0].isSecret)
    }

    @Test
    fun unknownKindsAndMissingIdsAreIgnored() {
        assertNull(PendingInputParser.parse(obj("""{"kind":"approval","threadId":"t","requestId":"r"}""")))
        assertNull(PendingInputParser.parse(obj("""{"kind":"secret","threadId":"t"}""")))
        val all = PendingInputParser.parseAll(listOf(obj(questionRaw), obj(questionRaw), obj("""{"kind":"x"}""")))
        assertEquals(1, all.size)
    }

    @Test
    fun questionAnswersSendStringForSingleAndListForMulti() {
        val req = PendingInputParser.parse(obj(questionRaw))!!
        val answers = PendingInputParser.questionAnswers(
            questions = req.questions,
            selections = mapOf("deploy" to setOf("Yes"), "targets" to setOf("phone", "tv-box")),
            customText = mapOf("targets" to "laptop"),
        )
        assertEquals("Yes", answers["deploy"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("phone", "tv-box", "laptop"),
            answers["targets"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val empty = PendingInputParser.questionAnswers(req.questions, emptyMap(), emptyMap())
        assertTrue(empty.isEmpty())
    }

    @Test
    fun secretAnswerBodiesForSingleMultiAndDecline() {
        val single = PendingInputParser.parse(obj(singleSecretRaw))!!
        val singleBody = PendingInputParser.secretAnswerBody(single, mapOf(PendingInputParser.SINGLE_SECRET_FIELD to "s3cr3t"))
        assertEquals("secret", singleBody["kind"]!!.jsonPrimitive.content)
        assertEquals("save", singleBody["action"]!!.jsonPrimitive.content)
        assertEquals("s3cr3t", singleBody["secret"]!!.jsonPrimitive.content)
        assertNull(singleBody["values"])

        val multi = PendingInputParser.parse(obj(multiSecretRaw))!!
        val multiBody = PendingInputParser.secretAnswerBody(
            multi,
            mapOf("email" to "a@b.c", "password" to "pw", "otp" to ""),
        )
        val values = multiBody["values"]!!.jsonObject
        assertEquals(setOf("email", "password"), values.keys)
        assertNull(multiBody["secret"])

        val decline = PendingInputParser.secretAnswerBody(multi, null)
        assertEquals("decline", decline["action"]!!.jsonPrimitive.content)
        assertNull(decline["values"])
        assertEquals("item-1", decline["requestId"]!!.jsonPrimitive.content)
        assertEquals("child", decline["threadId"]!!.jsonPrimitive.content)
    }

    @Test
    fun canSaveRequiresAllNonOptionalFields() {
        val multi = PendingInputParser.parse(obj(multiSecretRaw))!!
        assertFalse(PendingInputParser.canSave(multi.secretFields, mapOf("email" to "a@b.c")))
        assertTrue(PendingInputParser.canSave(multi.secretFields, mapOf("email" to "a@b.c", "password" to "pw")))
        assertFalse(PendingInputParser.canSave(emptyList(), emptyMap()))
    }

    @Test
    fun visibleOrdersSecretsFirstAndHidesDismissed() {
        val q = PendingInputParser.parse(obj(questionRaw))!!
        val s = PendingInputParser.parse(obj(multiSecretRaw))!!
        val state = ChatUiState(pendingRequests = listOf(q, s))
        assertEquals(listOf(s.key, q.key), state.visiblePendingInputs.map { it.key })
        assertEquals(s, state.visibleSecretRequest)
        assertNull(state.visiblePendingQuestion)

        val dismissed = state.copy(dismissedRequestIds = setOf(s.key))
        assertNull(dismissed.visibleSecretRequest)
        assertEquals(q, dismissed.visiblePendingQuestion)
    }

    @Test
    fun onPendingInputsReplacesCardsPrunesDismissedAndKeepsBackgroundAgentsWhileRunning() {
        val q = PendingInputParser.parse(obj(questionRaw))!!
        val s = PendingInputParser.parse(obj(multiSecretRaw))!!
        val bg = ChatBackgroundTask(taskId = "t1", title = "Build agent", threadId = "child", model = "opus", latestStep = "$ ls")
        val running = ChatUiState(running = true, pendingRequests = listOf(q, s), dismissedRequestIds = setOf(q.key, "stale"))
        val next = ChatReducer.onPendingInputs(running, listOf(q), listOf(bg))
        assertEquals(listOf(q), next.pendingRequests)
        assertEquals(setOf(q.key), next.dismissedRequestIds)
        assertEquals(listOf(bg), next.backgroundTasks)

        val idle = ChatReducer.onPendingInputs(ChatUiState(running = false), emptyList(), listOf(bg))
        assertTrue(idle.backgroundTasks.isEmpty())

        assertTrue(ChatReducer.onPendingInputs(next, listOf(q), listOf(bg)) === next)
    }

    @Test
    fun sseParsesPendingInputsEventAndSnapshotField() {
        val inputs = JsonArray(listOf(obj(multiSecretRaw)))
        val bg = """[{"task_id":"t1","title":"Build agent","thread_id":"child","model":"opus","status":"running","latest_step":"$ ./gradlew test"}]"""
        val payload = """{"threadId":"mcp:p1","pendingInputs":$inputs,"backgroundTasks":$bg,"ts":5}"""
        val raw = "event: pending_inputs\ndata: $payload\n\n" +
            "event: snapshot\ndata: {\"engine\":\"claude\",\"running\":true,\"pendingInputs\":$inputs}\n\n"
        val parsed = ChatLogic.parseChatSseBlocks(raw)
        val ev = parsed.events.filterIsInstance<ChatSseEvent.PendingInputs>().single()
        assertEquals("item-1", ev.inputs.single().requestId)
        assertEquals("$ ./gradlew test", ev.backgroundTasks.single().latestStep)
        assertEquals("running", ev.backgroundTasks.single().status)
        val snap = parsed.events.filterIsInstance<ChatSseEvent.Snapshot>().single()
        assertEquals(1, snap.pendingInputs?.size)

        val next = ChatReducer.onSseEvent(ChatUiState(running = true), ev, emptySet(), true)
        assertEquals(PendingRequestKind.SECRET, next.visibleSecretRequest?.kind)
        assertEquals("opus", next.backgroundTasks.single().model)
    }

    @Test
    fun backgroundWaitLabelNamesTheKindOfWork() {
        val agent = ChatBackgroundTask(kind = "subagent")
        val command = ChatBackgroundTask(kind = "command")
        val timer = ChatBackgroundTask(kind = "timer")
        assertEquals("Waiting on background agent", ChatLogic.backgroundWaitLabel(listOf(agent)))
        assertEquals("Waiting on 2 background agents", ChatLogic.backgroundWaitLabel(listOf(agent, agent)))
        assertEquals("Waiting on background command", ChatLogic.backgroundWaitLabel(listOf(command)))
        assertEquals("Waiting on 2 background tasks", ChatLogic.backgroundWaitLabel(listOf(command, command)))
        assertEquals("Waiting on scheduled timer", ChatLogic.backgroundWaitLabel(listOf(timer)))
        assertEquals("Waiting on 3 background tasks", ChatLogic.backgroundWaitLabel(listOf(agent, command, timer)))
        assertEquals("Waiting on background task", ChatLogic.backgroundWaitLabel(listOf(ChatBackgroundTask())))
        assertEquals("Background command", ChatLogic.backgroundTaskTitle(command))
        assertEquals("pytest", ChatLogic.backgroundTaskTitle(command.copy(title = "pytest")))
    }

    @Test
    fun finishedReplyNeverShowsStreamingCursorWhileWaiting() {
        val done = ChatMessage(id = "a1", role = ChatRoles.ASSISTANT, text = "Timer set.", createdAt = 1.0, status = ChatStatuses.DONE)
        val streaming = done.copy(status = ChatStatuses.STREAMING)
        assertTrue(ChatLogic.showStreamingCursor(streaming, ChatBusyKinds.RUNNING))
        assertFalse(ChatLogic.showStreamingCursor(streaming, ChatBusyKinds.WAITING_FOR_CHILDREN))
        assertFalse(ChatLogic.showStreamingCursor(done, ChatBusyKinds.RUNNING))

        // A late live snapshot must not reopen the completed reply.
        val next = ChatReducer.onSseEvent(
            ChatUiState(messages = listOf(done), running = true),
            ChatSseEvent.Snapshot(
                engine = ChatEngines.GEMINI,
                running = true,
                progress = null,
                queuedIds = emptyList(),
                ts = 1L,
                streaming = streaming,
            ),
        )
        assertEquals(ChatStatuses.DONE, next.messages.single().status)
    }

    private val timerTask = ChatBackgroundTask(taskId = "t1", kind = "timer")

    private val oneStep = ChatProgress(
        engine = ChatEngines.GEMINI,
        started = 1.0,
        steps = listOf(ChatProgressStep(t = 1.0, text = "Run schedule")),
    )

    private fun assistant(id: String, status: String) =
        ChatMessage(id = id, role = ChatRoles.ASSISTANT, text = "Timer set.", createdAt = 1.0, status = status)

    @Test
    fun activityPhaseIsReplyingOrBackgroundNeverBoth() {
        val waiting = ChatBusyKinds.WAITING_FOR_CHILDREN
        assertEquals(ChatActivityPhase.IDLE, ChatLogic.activityPhase(running = false, sending = false, busyKind = null))
        assertEquals(ChatActivityPhase.REPLYING, ChatLogic.activityPhase(true, false, ChatBusyKinds.RUNNING))
        assertEquals(ChatActivityPhase.REPLYING, ChatLogic.activityPhase(true, false, null))
        assertEquals(ChatActivityPhase.BACKGROUND, ChatLogic.activityPhase(true, false, waiting))
        // Sending a message starts a reply even while background work is still running.
        assertEquals(ChatActivityPhase.REPLYING, ChatLogic.activityPhase(true, true, waiting))
    }

    @Test
    fun backgroundPhaseShowsFinishedReplyAndOneCardWithoutWorkLog() {
        val state = ChatUiState(
            messages = listOf(assistant("a1", ChatStatuses.STREAMING)),
            running = true,
            busyKind = ChatBusyKinds.WAITING_FOR_CHILDREN,
            backgroundTasks = listOf(timerTask),
            activeProgress = oneStep,
        )
        val items = state.listItems
        assertEquals(listOf(ChatStatuses.DONE, ChatStatuses.PENDING), items.map { it.status })
        assertNull(items.last().progress)

        // Replying again brings the live text back and drops the card.
        val replying = state.copy(busyKind = ChatBusyKinds.RUNNING)
        assertEquals(listOf(ChatStatuses.STREAMING), replying.listItems.map { it.status })
    }

    @Test
    fun replyingLabelNeverUsesGenericServerTextOrWaitLabel() {
        val running = ChatBusyKinds.RUNNING
        assertEquals("Thinking…", ChatLogic.replyingLabel(null, running, "Agent is working…"))
        assertEquals("Thinking…", ChatLogic.replyingLabel(null, running, "Waiting on scheduled timer…"))
        assertEquals("Run schedule", ChatLogic.replyingLabel(oneStep, running, "Agent is working…"))
        assertEquals(
            "Waiting for input…",
            ChatLogic.replyingLabel(null, ChatBusyKinds.WAITING_FOR_INPUT, "Waiting for input…"),
        )
    }

    @Test
    fun newStepLeavesBackgroundPhaseButRepeatedStepDoesNot() {
        val waiting = ChatUiState(
            running = true,
            busyKind = ChatBusyKinds.WAITING_FOR_CHILDREN,
            busyReason = "Waiting on scheduled timer…",
            backgroundTasks = listOf(timerTask),
            activeProgress = oneStep,
        )
        fun after(progress: ChatProgress) =
            ChatReducer.onSseEvent(waiting, ChatSseEvent.Progress(running = true, progress = progress, ts = 2L), emptySet(), true)

        assertEquals(ChatActivityPhase.BACKGROUND, after(oneStep).activityPhase)
        val resumed = after(oneStep.copy(steps = oneStep.steps + ChatProgressStep(t = 2.0, text = "Run pytest")))
        assertEquals(ChatActivityPhase.REPLYING, resumed.activityPhase)
        assertNull(resumed.busyReason)
    }

    @Test
    fun backgroundTaskSubtitlePrefersLiveStepAndFlagsNeedsInput() {
        assertEquals("$ ls", ChatLogic.backgroundTaskSubtitle(ChatBackgroundTask(latestStep = "$ ls\nmore")))
        assertEquals("Needs your input", ChatLogic.backgroundTaskSubtitle(ChatBackgroundTask(status = "needs_input", latestStep = "$ ls")))
        assertEquals(
            "Waiting for secret: API key",
            ChatLogic.backgroundTaskSubtitle(ChatBackgroundTask(status = "needs_input", latestStep = "Waiting for secret: API key")),
        )
        assertNull(ChatLogic.backgroundTaskSubtitle(ChatBackgroundTask(status = "running")))
        assertEquals("Waiting…", ChatLogic.backgroundTaskSubtitle(ChatBackgroundTask(status = "waiting")))
    }

    @Test
    fun duplicateOrBlankDescriptionsAreHidden() {
        assertFalse(QuestionComposerLogic.showDescription(PendingQuestionOption("Yes", "Yes", "Yes")))
        assertFalse(QuestionComposerLogic.showDescription(PendingQuestionOption("Ship it", "ship", "  ship IT ")))
        assertFalse(QuestionComposerLogic.showDescription(PendingQuestionOption("No", "No", null)))
        assertFalse(QuestionComposerLogic.showDescription(PendingQuestionOption("No", "No", "   ")))
        assertTrue(QuestionComposerLogic.showDescription(PendingQuestionOption("Yes", "Yes", "Ship it")))
    }

    @Test
    fun composerTextIsSubmittedAsTheCustomAnswerForASingleQuestion() {
        val q = PendingQuestion(
            key = "deploy",
            question = "Ship now?",
            options = listOf(PendingQuestionOption("Yes", "Yes"), PendingQuestionOption("No", "No")),
        )
        assertFalse(QuestionComposerLogic.canSend(q, emptyMap(), hasTypedText = false))
        assertTrue(QuestionComposerLogic.canSend(q, emptyMap(), hasTypedText = true))
        assertTrue(QuestionComposerLogic.canSend(q, mapOf("deploy" to setOf("Yes")), hasTypedText = false))

        val typed = QuestionComposerLogic.onSend(listOf(q), 0, emptyMap(), emptyMap(), "  Ship tomorrow ")
        typed as QuestionComposerLogic.SendResult.Submit
        assertEquals("Ship tomorrow", typed.answers["deploy"]!!.jsonPrimitive.content)

        val picked = QuestionComposerLogic.onSend(listOf(q), 0, mapOf("deploy" to setOf("No")), emptyMap(), "")
        picked as QuestionComposerLogic.SendResult.Submit
        assertEquals("No", picked.answers["deploy"]!!.jsonPrimitive.content)

        assertEquals(
            QuestionComposerLogic.SendResult.None,
            QuestionComposerLogic.onSend(listOf(q), 0, emptyMap(), emptyMap(), "   "),
        )

        // Questions that disallow custom answers ignore composer text.
        val strict = q.copy(allowCustomAnswer = false)
        assertFalse(QuestionComposerLogic.canSend(strict, emptyMap(), hasTypedText = true))
        assertEquals(
            QuestionComposerLogic.SendResult.None,
            QuestionComposerLogic.onSend(listOf(strict), 0, emptyMap(), emptyMap(), "maybe"),
        )
        assertEquals("Pick an option above…", QuestionComposerLogic.placeholder(strict, "Gemini", true, ChatBusySendMode.STEER))
    }

    @Test
    fun composerSendAdvancesMultiQuestionPromptsThenSubmitsAll() {
        val req = PendingInputParser.parse(obj(questionRaw))!!
        val qs = req.questions
        val first = QuestionComposerLogic.onSend(qs, 0, mapOf("deploy" to setOf("Yes")), emptyMap(), "")
        first as QuestionComposerLogic.SendResult.Advance
        assertEquals(1, first.index)

        val last = QuestionComposerLogic.onSend(qs, 1, mapOf("deploy" to setOf("Yes")), first.customText, "laptop")
        last as QuestionComposerLogic.SendResult.Submit
        assertEquals("Yes", last.answers["deploy"]!!.jsonPrimitive.content)
        assertEquals(listOf("laptop"), last.answers["targets"]!!.jsonArray.map { it.jsonPrimitive.content })

        // Submitting on the last question with an earlier one unanswered jumps back to it.
        val jump = QuestionComposerLogic.onSend(qs, 1, mapOf("targets" to setOf("phone")), emptyMap(), "")
        jump as QuestionComposerLogic.SendResult.Advance
        assertEquals(0, jump.index)
    }

    @Test
    fun dismissingViaLaterRevertsComposerToNormalModeAndReopenRestoresIt() {
        val q = PendingInputParser.parse(obj(questionRaw))!!
        val active = ChatUiState(running = true, pendingRequests = listOf(q))
        assertEquals(q, active.visiblePendingQuestion)
        assertNull(active.dismissedPendingQuestion)
        assertEquals(
            "Or type another answer…",
            QuestionComposerLogic.placeholder(active.visiblePendingQuestion?.questions?.get(1), "Gemini", true, ChatBusySendMode.STEER),
        )

        val later = ChatReducer.dismissPendingRequest(active, q.key)
        assertNull(later.visiblePendingQuestion)
        assertEquals(q, later.dismissedPendingQuestion)
        assertEquals(
            "Steer Gemini…",
            QuestionComposerLogic.placeholder(later.visiblePendingQuestion?.questions?.get(1), "Gemini", true, ChatBusySendMode.STEER),
        )
        assertEquals("Message Gemini", QuestionComposerLogic.placeholder(null, "Gemini", false, ChatBusySendMode.STEER))

        val reopened = ChatReducer.reopenPendingRequest(later, q.key)
        assertEquals(q, reopened.visiblePendingQuestion)
        assertNull(reopened.dismissedPendingQuestion)

        // Once answered on the server, nothing is left to reopen.
        val answered = ChatReducer.onPendingInputs(later, emptyList(), emptyList())
        assertNull(answered.dismissedPendingQuestion)
    }
}
