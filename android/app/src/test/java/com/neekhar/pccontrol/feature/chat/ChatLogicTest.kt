package com.neekhar.pccontrol.feature.chat

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLogicTest {

    // ---------------------------------------------------------------- Optimistic send & deduplication

    @Test
    fun mergeChatMessages_deduplicatesOptimisticByClientIdAndDropsPairedAssistantPlaceholder() {
        val optimisticUser = ChatMessage(
            id = "opt-u-1",
            role = ChatRoles.USER,
            engine = ChatEngines.GEMINI,
            text = "hello",
            createdAt = 100.0,
            status = ChatStatuses.DONE,
            clientId = "cid-1",
            optimistic = true,
        )
        val optimisticAsst = ChatMessage(
            id = "opt-a-1",
            role = ChatRoles.ASSISTANT,
            engine = ChatEngines.GEMINI,
            text = "",
            createdAt = 100.001,
            status = ChatStatuses.PENDING,
            replyTo = JsonPrimitive("cid-1"),
            optimistic = true,
        )

        val before = ChatLogic.mergeChatMessages(listOf(optimisticUser, optimisticAsst), emptyList())
        assertEquals(2, before.size)

        val serverMsgs = listOf(
            ChatMessage(
                id = "srv-u-1",
                role = ChatRoles.USER,
                engine = ChatEngines.GEMINI,
                text = "hello",
                createdAt = 100.2,
                status = ChatStatuses.DONE,
                clientId = "cid-1",
            ),
            ChatMessage(
                id = "srv-a-1",
                role = ChatRoles.ASSISTANT,
                engine = ChatEngines.GEMINI,
                text = "world",
                createdAt = 100.5,
                status = ChatStatuses.DONE,
                replyTo = JsonPrimitive("srv-u-1"),
            ),
        )
        val after = ChatLogic.mergeChatMessages(listOf(optimisticUser, optimisticAsst), serverMsgs)
        assertEquals(listOf("srv-u-1", "srv-a-1"), after.map { it.id })
        assertFalse(after[0].optimistic)
    }

    @Test
    fun getChatMessageKey_staysStableAcrossOptimisticAndServerConfirmedUserMessages() {
        val optimistic = ChatMessage(
            id = "opt-u-c-123",
            role = ChatRoles.USER,
            engine = ChatEngines.CLAUDE,
            text = "hi",
            createdAt = 10.0,
            status = ChatStatuses.DONE,
            clientId = "c-123",
            optimistic = true,
        )
        val confirmed = optimistic.copy(id = "msg-server-99", optimistic = false)
        val assistant = ChatMessage(
            id = "msg-asst-100",
            role = ChatRoles.ASSISTANT,
            engine = ChatEngines.CLAUDE,
            text = "hello",
            createdAt = 11.0,
            status = ChatStatuses.DONE,
            clientId = "c-123",
        )
        val legacyUser = ChatMessage(
            id = "msg-user-legacy",
            role = ChatRoles.USER,
            engine = ChatEngines.CLAUDE,
            text = "legacy",
            createdAt = 1.0,
            status = ChatStatuses.DONE,
        )

        assertEquals("u:c-123", ChatLogic.getChatMessageKey(optimistic))
        assertEquals("u:c-123", ChatLogic.getChatMessageKey(confirmed))
        assertEquals("msg-asst-100", ChatLogic.getChatMessageKey(assistant))
        assertEquals("msg-user-legacy", ChatLogic.getChatMessageKey(legacyUser))
    }

    @Test
    fun reducer_optimisticSendAndSuccessAndFailureRollback() {
        val initial = ChatUiState(
            engine = ChatEngines.GEMINI,
            draft = "check disk space",
            loadingInitial = false,
            running = false,
        )
        val optUser = ChatMessage(
            id = "opt-u-c1",
            role = ChatRoles.USER,
            engine = ChatEngines.GEMINI,
            text = "check disk space",
            createdAt = 50.0,
            status = ChatStatuses.DONE,
            clientId = "c1",
            optimistic = true,
            queued = false,
        )

        val sending = ChatReducer.onOptimisticSend(initial, optUser, clearComposer = true)
        assertTrue(sending.sending)
        assertTrue(sending.running)
        assertEquals("", sending.draft)
        assertEquals(listOf("opt-u-c1"), sending.messages.map { it.id })
        assertEquals(2, sending.listItems.size)
        assertEquals(THINKING_INDICATOR_ID, sending.listItems.last().id)

        val failed = ChatReducer.onSendFailure(
            state = sending,
            optUserId = optUser.id,
            wasRunning = false,
            restoreComposer = true,
            restoreDraft = "check disk space",
            restoreAttachments = emptyList(),
            restoreEdit = null,
            restoreReply = null,
            error = "Timed out",
        )
        assertFalse(failed.sending)
        assertFalse(failed.running)
        assertEquals("check disk space", failed.draft)
        assertTrue(failed.messages.isEmpty())
        assertEquals("Timed out", failed.error)

        val confirmed = ChatReducer.onSendSuccess(
            state = sending,
            optUserId = optUser.id,
            response = ChatSendResponse(
                ok = true,
                deduped = false,
                userMessage = optUser.copy(id = "srv-u-1", optimistic = false),
                assistantMessage = null,
                engine = ChatEngines.GEMINI,
                running = true,
            ),
        )
        assertFalse(confirmed.sending)
        assertTrue(confirmed.running)
        assertEquals(listOf("srv-u-1"), confirmed.messages.map { it.id })
    }

    // ---------------------------------------------------------------- Queued ordering & "Send now" steering

    @Test
    fun steeringLifecycle_optimisticSteerPreventsFlickerAndRollsBackCleanly() {
        val active = ChatMessage(
            id = "u1",
            role = ChatRoles.USER,
            engine = ChatEngines.CLAUDE,
            text = "first",
            createdAt = 10.0,
            status = ChatStatuses.DONE,
            queued = false,
        )
        val queued = ChatMessage(
            id = "u2",
            role = ChatRoles.USER,
            engine = ChatEngines.CLAUDE,
            text = "second",
            createdAt = 11.0,
            status = ChatStatuses.DONE,
            queued = true,
        )
        val thirdQueued = ChatMessage(
            id = "u3",
            role = ChatRoles.USER,
            engine = ChatEngines.CLAUDE,
            text = "third",
            createdAt = 12.0,
            status = ChatStatuses.DONE,
            queued = true,
        )

        assertTrue(ChatLogic.canSteerQueuedMessage(queued, running = true))
        assertFalse(ChatLogic.canSteerQueuedMessage(queued, running = false))
        assertFalse(ChatLogic.canSteerQueuedMessage(queued.copy(optimistic = true), running = true))
        assertFalse(ChatLogic.canSteerQueuedMessage(active, running = true))

        // Immediate optimistic transition on tapping "Send now"
        val afterTap = ChatLogic.applyOptimisticSteer(listOf(active, queued, thirdQueued), "u2")
        assertFalse(afterTap[1].queued)
        assertTrue(afterTap[1].steered)
        assertTrue(afterTap[2].queued)

        // In-flight steer set protects against polling/SSE snapshot flicker
        val inFlight = setOf("u2")
        val afterPoll = ChatLogic.preserveOptimisticSteers(
            ChatLogic.mergeChatMessages(afterTap, listOf(active, queued, thirdQueued)),
            inFlight,
        )
        assertFalse(afterPoll[1].queued)
        assertTrue(afterPoll[1].steered)
        assertTrue(afterPoll[2].queued)

        val afterSnapshot = ChatLogic.reconcileQueuedMessages(
            current = afterTap,
            queuedIds = listOf("u2", "u3"),
            running = true,
            optimisticSteeredIds = inFlight,
        )
        assertFalse(afterSnapshot[1].queued)
        assertTrue(afterSnapshot[2].queued)

        // Rollback when steer fails while still running restores queued=true
        val rolledBackRunning = ChatLogic.rollbackOptimisticSteer(afterTap, "u2", stillRunning = true)
        assertTrue(rolledBackRunning[1].queued)
        assertFalse(rolledBackRunning[1].steered)
        assertTrue(rolledBackRunning[2].queued)

        // Rollback when active turn finished clears stale queued flag
        val rolledBackIdle = ChatLogic.rollbackOptimisticSteer(afterTap, "u2", stillRunning = false)
        assertFalse(rolledBackIdle[1].queued)
        assertFalse(rolledBackIdle[1].steered)
    }

    @Test
    fun upsertChatMessage_preservesChronologicalQueueOrderAndRemovesSupersededPlaceholder() {
        val u1 = ChatMessage(id = "u1", role = ChatRoles.USER, text = "first", createdAt = 10.0, queued = false)
        val optU2 = ChatMessage(
            id = "opt-u-c2",
            role = ChatRoles.USER,
            text = "second",
            createdAt = 11.0,
            clientId = "c2",
            optimistic = true,
            queued = true,
        )
        val pendingA = ChatMessage(
            id = "a-pend",
            role = ChatRoles.ASSISTANT,
            text = "",
            createdAt = 12.0,
            status = ChatStatuses.PENDING,
            replyTo = JsonPrimitive("u2"),
        )
        val srvU2 = optU2.copy(id = "u2", optimistic = false, queued = true)

        val confirmed = ChatLogic.upsertChatMessage(listOf(u1, optU2, pendingA), srvU2)
        assertEquals(listOf("u1", "u2", "a-pend"), confirmed.map { it.id })
        assertFalse(confirmed[1].optimistic)

        val steered = ChatLogic.upsertChatMessage(
            current = confirmed,
            incoming = srvU2.copy(queued = false, steered = true),
            removedId = "a-pend",
        )
        assertEquals(listOf("u1", "u2"), steered.map { it.id })
        assertFalse(steered[1].queued)
        assertTrue(steered[1].steered)
    }

    // ---------------------------------------------------------------- SSE & Activity/Progress updates

    @Test
    fun parseChatSseBlocks_parsesSnapshotMessageProgressAndPreservesPartialTail() {
        val raw =
            ": ping\n\n" +
                "event: snapshot\ndata: {\"engine\":\"gemini\",\"running\":true,\"queued_ids\":[\"u2\"],\"ts\":100}\n\n" +
                "event: message\ndata: {\"message\":{\"id\":\"u2\",\"role\":\"user\",\"engine\":\"gemini\",\"text\":\"second\",\"created_at\":11,\"status\":\"done\",\"queued\":false,\"steered\":true},\"running\":true,\"steered\":true,\"ts\":101}\n\n" +
                "event: progress\ndata: {\"running\":true,\"progress\":{\"engine\":\"gemini\",\"started\":10,\"steps\":[{\"t\":11,\"text\":\"reading file\"}]},\"ts\":102}\n\n" +
                "event: message\ndata: {\"partial\":true"

        val parsed = ChatLogic.parseChatSseBlocks(raw)
        assertEquals(3, parsed.events.size)

        val snap = parsed.events[0] as ChatSseEvent.Snapshot
        assertEquals(ChatEngines.GEMINI, snap.engine)
        assertTrue(snap.running)
        assertEquals(listOf("u2"), snap.queuedIds)

        val msg = parsed.events[1] as ChatSseEvent.Message
        assertEquals(true, msg.steered)
        assertFalse(msg.message.queued)
        assertTrue(msg.message.steered)

        val prog = parsed.events[2] as ChatSseEvent.Progress
        assertTrue(prog.running)
        assertEquals("reading file", ChatLogic.currentProgressStepText(prog.progress))

        assertEquals("event: message\ndata: {\"partial\":true", parsed.rest)
    }

    @Test
    fun reducer_sseActivityProgressUpdatesAndUnreadCounterWhenScrolledUp() {
        val initial = ChatUiState(
            engine = ChatEngines.GEMINI,
            running = true,
            loadingInitial = false,
            unreadCount = 0,
        )

        val afterProgress = ChatReducer.onSseEvent(
            state = initial,
            event = ChatSseEvent.Progress(
                running = true,
                progress = ChatProgress(
                    engine = ChatEngines.GEMINI,
                    started = 100.0,
                    steps = listOf(
                        ChatProgressStep(101.0, "Reading ChatScreen.tsx"),
                        ChatProgressStep(102.0, "Running tests"),
                    ),
                ),
                ts = 102L,
            ),
            isNearBottom = false,
        )
        assertEquals("Running tests", ChatLogic.currentProgressStepText(afterProgress.activeProgress))
        assertEquals(2, afterProgress.activeProgress?.steps?.size)
        assertEquals(0, afterProgress.unreadCount)

        val afterReply = ChatReducer.onSseEvent(
            state = afterProgress,
            event = ChatSseEvent.Message(
                message = ChatMessage(
                    id = "a1",
                    role = ChatRoles.ASSISTANT,
                    engine = ChatEngines.GEMINI,
                    text = "All tests passed!",
                    createdAt = 105.0,
                    status = ChatStatuses.DONE,
                    progress = ChatProgress(
                        engine = ChatEngines.GEMINI,
                        started = 100.0,
                        durationS = 5.0,
                        stepCount = 2,
                        steps = listOf(ChatProgressStep(101.0, "Reading ChatScreen.tsx")),
                    ),
                ),
                running = false,
                engine = ChatEngines.GEMINI,
                progress = null,
                hasProgressField = true,
                steered = null,
                removedMessageId = null,
                ts = 105L,
            ),
            isNearBottom = false,
        )
        assertFalse(afterReply.running)
        assertNull(afterReply.activeProgress)
        assertEquals(1, afterReply.unreadCount)
        assertEquals("Worked for 5s · 2 steps", ChatLogic.formatProgressSummary(afterReply.messages.single().progress))
    }

    // ---------------------------------------------------------------- T3 & OG Link Extraction + Markdown

    @Test
    fun resolveT3ThreadUrl_andExtractT3ThreadLinks_handleCustomSchemeAndWebAppLinks() {
        assertEquals(
            "https://app.t3.codes/threads/env-123/thread-456",
            ChatLogic.resolveT3ThreadUrl("t3-thread://v2/env-123/thread-456"),
        )
        assertEquals(
            "https://app.t3.codes/threads/env%3A1/mcp%3A9a8fddd7-1c1a-4aab-a3ed-aed0696731e0",
            ChatLogic.resolveT3ThreadUrl("t3-thread://v2/env%3A1/mcp%3A9a8fddd7-1c1a-4aab-a3ed-aed0696731e0"),
        )
        assertNull(ChatLogic.resolveT3ThreadUrl("t3-thread://v2/only-one-segment"))
        assertNull(ChatLogic.resolveChatLinkUrl("javascript:alert(1)"))

        val links = ChatLogic.extractT3ThreadLinks(
            "Opened [Native Chat](t3-thread://v2/env-1/thr-2) and see https://app.t3.codes/threads/env-1/thr-3."
        )
        assertEquals(2, links.size)
        assertEquals("Native Chat" to "https://app.t3.codes/threads/env-1/thr-2", links[0])
        assertEquals("Open T3 thread" to "https://app.t3.codes/threads/env-1/thr-3", links[1])

        val escapedLinks = ChatLogic.extractT3ThreadLinks(
            "Check [Quant \\& systems audit](t3-thread://v2/env-1/thr-4) and `C:\\temp\\&raw`"
        )
        assertEquals(1, escapedLinks.size)
        assertEquals("Quant & systems audit" to "https://app.t3.codes/threads/env-1/thr-4", escapedLinks[0])
        val parsed = ChatLogic.parseInlineTokens("See [A \\& B](https://example.com) and `A \\& B`")
        val linkTok = parsed.filterIsInstance<InlineToken.Link>().single()
        assertEquals("A & B", linkTok.plainText())
        val codeTok = parsed.filterIsInstance<InlineToken.Code>().single()
        assertEquals("A \\& B", codeTok.code)
    }

    @Test
    fun extractPreviewUrl_findsExternalHttpUrlAndSkipsCodeImagesAndInternalSchemes() {
        assertEquals(
            "https://docs.example.com/guide",
            ChatLogic.extractPreviewUrl("Check [Thread](t3-thread://v2/e/t) and [Docs](https://docs.example.com/guide)."),
        )
        assertEquals(
            "https://example.com/page",
            ChatLogic.extractPreviewUrl("Bare link: https://example.com/page, and https://second.example.com"),
        )
        assertNull(
            ChatLogic.extractPreviewUrl("```\nhttps://in-codeblock.example.com\n```\nInline `https://in-code.example.com`"),
        )
        assertNull(ChatLogic.extractPreviewUrl("![Wallpaper](https://cdn.example.com/wall.png)"))
        assertEquals(
            "https://unsplash.com/photos/abc",
            ChatLogic.extractPreviewUrl("![Wallpaper](https://cdn.example.com/wall.png)\nSource: [Unsplash](https://unsplash.com/photos/abc)"),
        )
    }

    @Test
    fun parseMessageSegments_extractsTablesCodeBlocksAndImagesCleanly() {
        val md = listOf(
            "Summary:",
            "",
            "| Service | Status | CPU |",
            "| :--- | :---: | ---: |",
            "| pc-api | up | 1.2% |",
            "",
            "```kotlin",
            "val x = 1",
            "```",
            "",
            "![AMOLED](https://cdn.example.com/wall.png)",
        ).joinToString("\n")

        val segs = ChatLogic.parseMessageSegments(md)
        assertEquals(4, segs.size)
        assertEquals(MessageSegment.Text("Summary:"), segs[0])

        val table = segs[1] as MessageSegment.Table
        assertEquals(listOf("Service", "Status", "CPU"), table.headers)
        assertEquals(listOf(TableAlignment.LEFT, TableAlignment.CENTER, TableAlignment.RIGHT), table.alignments)
        assertEquals(listOf(listOf("pc-api", "up", "1.2%")), table.rows)

        assertEquals(MessageSegment.CodeBlock("kotlin", "val x = 1"), segs[2])
        assertEquals(MessageSegment.Image("AMOLED", "https://cdn.example.com/wall.png"), segs[3])
    }

    @Test
    fun buildChatAttachmentSource_sendsBearerTokenOnlyToChatOrigin() {
        val customUrl = "https://api.neekhar.dev/"
        val token = "tok-123"
        val defaultBase = "https://tailnet.ts.net/"

        val rel = ChatLogic.buildChatAttachmentSource("/pc/api/chat/file/0123456789abcdef", defaultBase, customUrl, token)
        assertEquals("https://api.neekhar.dev/pc/api/chat/file/0123456789abcdef", rel.uri)
        assertEquals(mapOf("Authorization" to "Bearer tok-123"), rel.headers)

        val external = ChatLogic.buildChatAttachmentSource("https://cdn.example.com/photo.png", defaultBase, customUrl, token)
        assertEquals("https://cdn.example.com/photo.png", external.uri)
        assertTrue(external.headers.isEmpty())
    }

    @Test
    fun composerHelpers_formatModelEffortChipsAndListAutoFormat() {
        assertEquals("Neon · Med", ChatLogic.formatComposerChipLabel(ChatEngines.GEMINI, "gemini-4-neon", "Gemini 4 Neon", "medium"))
        assertEquals("Opus · High", ChatLogic.formatComposerChipLabel(ChatEngines.CLAUDE, "claude-opus-5-5", "Opus 5.5", "high"))

        val continued = ChatLogic.applyChatListAutoFormat("1. first", "1. first\n", 8, 8)
        assertTrue(continued.changed)
        assertEquals("1. first\n2. ", continued.text)
        assertEquals(12, continued.selectionStart)

        val disengaged = ChatLogic.applyChatListAutoFormat("1. a\n2. ", "1. a\n2. \n", 8, 8)
        assertTrue(disengaged.changed)
        assertEquals("1. a\n", disengaged.text)
        assertEquals(5, disengaged.selectionStart)

        // Swipe typing, spaces, autocorrect replacements, and normal typing must never be altered
        val swipeSpace = ChatLogic.applyChatListAutoFormat("hello", "hello ", 5, 5)
        assertFalse(swipeSpace.changed)
        assertEquals("hello ", swipeSpace.text)

        val swipeWord = ChatLogic.applyChatListAutoFormat("hello ", "hello world", 6, 6)
        assertFalse(swipeWord.changed)
        assertEquals("hello world", swipeWord.text)

        val autocorrect = ChatLogic.applyChatListAutoFormat("1. teh", "1. the", 6, 6)
        assertFalse(autocorrect.changed)
        assertEquals("1. the", autocorrect.text)

        // Fast-path InputTransformation newline guard bails out on typing/swiping/autocorrect/deletions
        assertFalse(ChatLogic.isLikelyNewlineInsertion(changeCount = 1, insertedStart = 5, insertedEnd = 6, buffer = "hello "))
        assertFalse(ChatLogic.isLikelyNewlineInsertion(changeCount = 1, insertedStart = 6, insertedEnd = 11, buffer = "hello world"))
        assertFalse(ChatLogic.isLikelyNewlineInsertion(changeCount = 1, insertedStart = 3, insertedEnd = 6, buffer = "1. the"))
        assertFalse(ChatLogic.isLikelyNewlineInsertion(changeCount = 1, insertedStart = 4, insertedEnd = 4, buffer = "hell"))
        assertFalse(ChatLogic.isLikelyNewlineInsertion(changeCount = 2, insertedStart = 8, insertedEnd = 9, buffer = "1. first\n"))
        assertTrue(ChatLogic.isLikelyNewlineInsertion(changeCount = 1, insertedStart = 8, insertedEnd = 9, buffer = "1. first\n"))

        // Minimal text diff produces minimal buffer replacements for list continuation & disengage
        val contDiff = ChatLogic.computeMinimalTextDiff("1. first\n", "1. first\n2. ")
        assertEquals(MinimalTextDiff(start = 9, end = 9, replacement = "2. "), contDiff)
        assertEquals("1. first\n2. ", "1. first\n".replaceRange(contDiff!!.start, contDiff.end, contDiff.replacement))

        val disDiff = ChatLogic.computeMinimalTextDiff("1. a\n2. \n", "1. a\n")
        assertEquals(MinimalTextDiff(start = 5, end = 9, replacement = ""), disDiff)
        assertEquals("1. a\n", "1. a\n2. \n".replaceRange(disDiff!!.start, disDiff.end, disDiff.replacement))

        val midLine = ChatLogic.applyChatListAutoFormat("1. foo  bar", "1. foo\n  bar", 6, 6)
        assertTrue(midLine.changed)
        assertEquals("1. foo\n2. bar", midLine.text)
        val midDiff = ChatLogic.computeMinimalTextDiff("1. foo\n  bar", midLine.text)
        assertEquals(
            midLine.text,
            "1. foo\n  bar".replaceRange(midDiff!!.start, midDiff.end, midDiff.replacement),
        )
        assertNull(ChatLogic.computeMinimalTextDiff("unchanged", "unchanged"))
    }

    @Test
    fun parseInlineTokens_supportsNestedMarkdownAndMultiBacktickCodeSpans() {
        // Bold containing inline code
        assertEquals(
            listOf(
                InlineToken.Bold(
                    listOf(
                        InlineToken.Text("two "),
                        InlineToken.Code("exact"),
                        InlineToken.Text(" monthly rules"),
                    )
                )
            ),
            ChatLogic.parseInlineTokens("**two `exact` monthly rules**"),
        )

        // Bold wrapping inline code followed by plain text (e.g. heading content)
        assertEquals(
            listOf(
                InlineToken.Bold(listOf(InlineToken.Code("v7.12.0"))),
                InlineToken.Text(" (26 Nov)"),
            ),
            ChatLogic.parseInlineTokens("**`v7.12.0`** (26 Nov)"),
        )

        // CommonMark double-backtick inline code span preserving literal inner backticks
        assertEquals(
            listOf(InlineToken.Code("`code`")),
            ChatLogic.parseInlineTokens("`` `code` ``"),
        )

        // Link containing inline code
        assertEquals(
            listOf(
                InlineToken.Link(
                    children = listOf(InlineToken.Code("link")),
                    url = "https://example.com",
                    external = true,
                )
            ),
            ChatLogic.parseInlineTokens("[`link`](https://example.com)"),
        )

        // Code inside bold with asterisks stays verbatim and does not terminate bold prematurely
        assertEquals(
            listOf(
                InlineToken.Bold(
                    listOf(
                        InlineToken.Text("use "),
                        InlineToken.Code("a ** b"),
                        InlineToken.Text(" here"),
                    )
                )
            ),
            ChatLogic.parseInlineTokens("**use `a ** b` here**"),
        )

        // Nested link inside bold is also discovered by extractPreviewUrl
        assertEquals(
            "https://docs.example.com",
            ChatLogic.extractPreviewUrl("See **[`Docs`](https://docs.example.com)** now."),
        )

        // Strikethrough containing inline code and italic inside bold
        assertEquals(
            listOf(
                InlineToken.Strike(
                    listOf(
                        InlineToken.Text("old "),
                        InlineToken.Code("api"),
                    )
                ),
                InlineToken.Text(" "),
                InlineToken.Bold(
                    listOf(
                        InlineToken.Italic(listOf(InlineToken.Text("new"))),
                    )
                ),
            ),
            ChatLogic.parseInlineTokens("~~old `api`~~ ***new***"),
        )

        // Unpaired math asterisks stay plain text
        assertEquals(
            listOf(InlineToken.Text("2 * 3 * 4 = 24")),
            ChatLogic.parseInlineTokens("2 * 3 * 4 = 24"),
        )
    }

    @Test
    fun parseActivityStepTokens_formatsInlineCodeAndHandlesTruncatedBackticks() {
        assertEquals(
            listOf(
                InlineToken.Text("running "),
                InlineToken.Code("set -e"),
            ),
            ChatLogic.parseActivityStepTokens("running `set -e`"),
        )

        assertEquals(
            listOf(
                InlineToken.Text("running "),
                InlineToken.Code("rm -rf /tmp/light-screens"),
            ),
            ChatLogic.parseActivityStepTokens("running `rm -rf /tmp/light-screens`"),
        )

        // Server-truncated command with unclosed trailing backtick never leaves raw backticks
        assertEquals(
            listOf(
                InlineToken.Text("running "),
                InlineToken.Code("set -e; curl -sS http://localhost:8080…"),
            ),
            ChatLogic.parseActivityStepTokens("running `set -e; curl -sS http://localhost:8080…"),
        )

        // Markdown link inside activity step flattens cleanly to readable text/code
        assertEquals(
            listOf(
                InlineToken.Text("Inspecting "),
                InlineToken.Code("LiveTab.kt"),
            ),
            ChatLogic.parseActivityStepTokens("Inspecting [`LiveTab.kt`](https://example.com/LiveTab.kt)"),
        )
    }

    @Test
    fun parseInlineTokens_acceptsLocalFileLinksAndResolvesCleanPath() {
        val absTokens = ChatLogic.parseInlineTokens(
            "Edited [pcapi.py:5879-5881](/home/ayushlive/code/pc-control/server/pcapi.py#L5879-L5881)."
        )
        assertEquals(
            listOf(
                InlineToken.Text("Edited "),
                InlineToken.Link(
                    url = "/home/ayushlive/code/pc-control/server/pcapi.py#L5879-L5881",
                    children = listOf(InlineToken.Text("pcapi.py:5879-5881")),
                    external = false,
                ),
                InlineToken.Text("."),
            ),
            absTokens,
        )
        assertEquals(
            "/home/ayushlive/code/pc-control/server/pcapi.py#L5879-L5881",
            ChatLogic.resolveLocalFilePath("/home/ayushlive/code/pc-control/server/pcapi.py#L5879-L5881"),
        )
        assertEquals(
            "/tmp/notes.md",
            ChatLogic.resolveLocalFilePath("file:///tmp/notes.md"),
        )
        assertNull(ChatLogic.resolveLocalFilePath("https://example.com/foo"))
    }

    @Test
    fun buildChatListItems_placesTrailingQueuedMessagesBelowThinkingIndicator() {
        val activeUser = ChatMessage(
            id = "u1",
            role = ChatRoles.USER,
            engine = ChatEngines.CLAUDE,
            text = "active turn",
            createdAt = 1.0,
        )
        val queuedUser = ChatMessage(
            id = "u2",
            role = ChatRoles.USER,
            engine = ChatEngines.CLAUDE,
            text = "queued follow-up",
            createdAt = 2.0,
            queued = true,
        )
        val items = ChatLogic.buildChatListItems(
            messages = listOf(activeUser, queuedUser),
            running = true,
            sending = false,
            engine = ChatEngines.CLAUDE,
            queuedIds = setOf("u2"),
        )
        assertEquals(listOf("u1", THINKING_INDICATOR_ID, "u2"), items.map { it.id })
    }

    @Test
    fun deletionClearsRepliesAndSearchAndSurvivesStaleHistory() {
        val user = ChatMessage(id = "u", role = ChatRoles.USER, text = "quoted")
        val assistant = ChatMessage(id = "a", role = ChatRoles.ASSISTANT, replyTo = JsonPrimitive("u"))
        val ref = ChatReplyRef(id = "u", role = ChatRoles.USER, text = "quoted")
        val quote = user.copy(id = "q", text = "reply", replyTo = ref.toJsonObject())
        assertTrue(user.canDelete && assistant.canDelete)
        assertFalse(user.copy(optimistic = true).canDelete)
        assertFalse(assistant.copy(status = ChatStatuses.STREAMING).canDelete)
        val initial = ChatUiState(
            messages = listOf(user, assistant, quote),
            replyTo = ref,
            searchHits = listOf(ChatSearchHit("u", 0.0)),
            activeSearchHitIndex = 0,
        )
        val live = ChatReducer.onSseEvent(initial, ChatSseEvent.MessageDeleted("u", 10L, eventId = 5L))
        val snapshot = ChatLogic.parseChatSseBlocks(
            "event: snapshot\ndata: {\"deleted_ids\":[\"u\"]}\n\n",
        ).events.single()
        assertEquals(live.messages, ChatReducer.onSseEvent(initial, snapshot).messages)
        assertNull(live.replyTo)
        assertTrue(live.searchHits.isEmpty())
        assertEquals(-1, live.activeSearchHitIndex)
        assertTrue(live.messages.all { it.replyTo == null && it.replyDeleted })
        val stale = ChatReducer.onMessagesLoaded(live, ChatMessagesResponse(messages = listOf(user), lastEventId = 4L))
        assertEquals(listOf("a", "q"), stale.messages.map { it.id })
        val delta = ChatMessagesResponse(delta = true, afterFound = true, deletedIds = setOf("a"))
        val synced = ChatReducer.onMessagesLoaded(stale, delta)
        assertEquals(listOf("q"), synced.messages.map { it.id })
        assertEquals(synced.messages, ChatReducer.onOlderMessagesLoaded(synced, initial.messages, false).messages)
        assertEquals(synced, ChatReducer.onPushSeed(synced, assistant, false))
        assertNull(ChatLogic.findPrecedingUserMessage(listOf(quote, live.messages.first()), 1))
    }

    @Test
    fun reactionsParseSyncAndKeepLocalPicksUntilSettled() {
        val heart = ChatLogic.QUICK_REACTIONS[0]
        val fire = ChatLogic.QUICK_REACTIONS[3]
        assertEquals(6, ChatLogic.QUICK_REACTIONS.size)
        assertEquals(listOf(heart), ChatLogic.toggledReactions(emptyList(), heart))
        assertEquals(listOf(fire), ChatLogic.toggledReactions(listOf(heart, fire), heart))

        val user = ChatMessage(id = "u", role = ChatRoles.USER, text = "hi")
        val assistant = ChatMessage(id = "a", role = ChatRoles.ASSISTANT, text = "yo")
        assertTrue(user.canReact && assistant.canReact)
        assertFalse(user.copy(optimistic = true).canReact)
        assertFalse(assistant.copy(status = ChatStatuses.PENDING).canReact)
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString<ChatMessagesResponse>(
            """{"messages":[{"id":"a","role":"assistant","reactions":["$fire"]}],"message_reactions":{"u":["$heart"]}}""",
        )
        assertEquals(listOf(fire), decoded.messages.single().reactions)
        assertEquals(mapOf("u" to listOf(heart)), decoded.messageReactions)

        val parsed = ChatLogic.parseChatSseBlocks(
            "id: 7\nevent: message_reaction\ndata: {\"id\":\"a\",\"reactions\":[\"$heart\"],\"ts\":5}\n\n" +
                "event: snapshot\ndata: {\"message_reactions\":{\"u\":[\"$fire\"],\"bad\":3}}\n\n",
        ).events
        val live = parsed[0] as ChatSseEvent.MessageReaction
        assertEquals(ChatSseEvent.MessageReaction("a", listOf(heart), 5L, 7L), live)
        assertEquals(mapOf("u" to listOf(fire)), (parsed[1] as ChatSseEvent.Snapshot).messageReactions)

        val initial = ChatUiState(messages = listOf(user, assistant))
        val fromEvent = ChatReducer.onSseEvent(initial, live)
        assertEquals(listOf(heart), fromEvent.messages.first { it.id == "a" }.reactions)
        assertEquals(7L, fromEvent.lastSseEventId)

        // A local tap shows at once and survives older server copies until its reply settles it.
        val tapped = ChatReducer.onReactionToggled(fromEvent, "a", listOf(heart, fire))
        assertEquals(listOf(heart, fire), tapped.messages.first { it.id == "a" }.reactions)
        val echoed = ChatReducer.onSseEvent(tapped, live.copy(eventId = 8L))
        assertEquals(listOf(heart, fire), echoed.messages.first { it.id == "a" }.reactions)
        val polled = ChatReducer.onMessagesLoaded(
            echoed,
            ChatMessagesResponse(messages = listOf(user, assistant), messageReactions = mapOf("u" to listOf(fire))),
        )
        assertEquals(listOf(heart, fire), polled.messages.first { it.id == "a" }.reactions)
        assertEquals(listOf(fire), polled.messages.first { it.id == "u" }.reactions)
        val settled = ChatReducer.onReactionSettled(polled, "a", listOf(fire))
        assertTrue(settled.pendingReactions.isEmpty())
        assertEquals(listOf(fire), settled.messages.first { it.id == "a" }.reactions)
        val older = ChatReducer.onOlderMessagesLoaded(settled, emptyList(), false, messageReactions = mapOf("a" to emptyList()))
        assertTrue(older.messages.first { it.id == "a" }.reactions.isEmpty())
    }

    @Test
    fun parseChatSseBlocks_handlesMessageDeletedAndStateEvents() {
        val raw = listOf(
            "event: message_deleted",
            """data: {"id":"u2","ts":123,"deleted_attachment_ids":["0123456789abcdef"]}""",
            "",
            "event: state",
            """data: {"running":true,"engine":"claude","queued_ids":[],"ts":124}""",
            "",
            "",
        ).joinToString("\n")
        val parsed = ChatLogic.parseChatSseBlocks(raw)
        assertEquals(2, parsed.events.size)
        val del = parsed.events[0] as ChatSseEvent.MessageDeleted
        assertEquals("u2", del.id)
        assertEquals(setOf("0123456789abcdef"), del.deletedAttachmentIds)
        val st = parsed.events[1] as ChatSseEvent.State
        assertTrue(st.running)
        assertEquals(emptyList<String>(), st.queuedIds)
    }

    @Test
    fun extractChatSessions_splitsBySystemBoundariesNewestFirstAndExcludesPending() {
        assertEquals(emptyList<ChatSessionSummary>(), ChatLogic.extractChatSessions(emptyList()))

        val timeline = listOf(
            ChatMessage(id = "u1", role = ChatRoles.USER, engine = ChatEngines.CLAUDE, text = "Check disk space", createdAt = 100.0),
            ChatMessage(id = "a1", role = ChatRoles.ASSISTANT, engine = ChatEngines.CLAUDE, text = "42 GB free", createdAt = 105.0),
            ChatMessage(id = "sys1", role = ChatRoles.SYSTEM, engine = ChatEngines.GEMINI, text = "New conversation", createdAt = 200.0),
            ChatMessage(id = "u2", role = ChatRoles.USER, engine = ChatEngines.GEMINI, text = "Restart jellyfin", createdAt = 210.0),
            ChatMessage(id = "a2_pending", role = ChatRoles.ASSISTANT, engine = ChatEngines.GEMINI, text = "", createdAt = 211.0, status = ChatStatuses.PENDING),
        )

        val sessions = ChatLogic.extractChatSessions(timeline)
        assertEquals(2, sessions.size)

        // Newest session first
        assertTrue(sessions[0].isCurrent)
        assertEquals("Restart jellyfin", sessions[0].title)
        assertEquals(1, sessions[0].messageCount)
        assertEquals(2, sessions[0].firstListIndex)
        assertEquals(4, sessions[0].lastListIndex)
        assertEquals(ChatEngines.GEMINI, sessions[0].engine)

        // Older session second
        assertFalse(sessions[1].isCurrent)
        assertEquals("Check disk space", sessions[1].title)
        assertEquals("42 GB free", sessions[1].preview)
        assertEquals(2, sessions[1].messageCount)
        assertEquals(0, sessions[1].firstListIndex)
        assertEquals(1, sessions[1].lastListIndex)
        assertEquals(ChatEngines.CLAUDE, sessions[1].engine)
    }

    // ---------------------------------------------------------------- Steered-message ordering

    @Test
    fun buildChatListItems_keepsRemainingQueuedBelowThinkingWhenLaterQueuedMessageIsSteered() {
        val u1 = ChatMessage(id = "u1", role = ChatRoles.USER, text = "active", createdAt = 10.0, queued = false)
        val u2 = ChatMessage(id = "u2", role = ChatRoles.USER, text = "queued first", createdAt = 11.0, queued = true)
        val u3 = ChatMessage(id = "u3", role = ChatRoles.USER, text = "queued second", createdAt = 12.0, queued = true)

        val beforeSteer = ChatLogic.buildChatListItems(
            messages = listOf(u1, u2, u3),
            running = true,
            sending = false,
            engine = ChatEngines.GEMINI,
            queuedIds = setOf("u2", "u3"),
        )
        assertEquals(listOf("u1", THINKING_INDICATOR_ID, "u2", "u3"), beforeSteer.map { it.id })

        // User steers u3 while u2 remains queued behind the active turn
        val afterOptimistic = ChatLogic.applyOptimisticSteer(listOf(u1, u2, u3), "u3")
        val renderedAfterSteer = ChatLogic.buildChatListItems(
            messages = afterOptimistic,
            running = true,
            sending = false,
            engine = ChatEngines.GEMINI,
            queuedIds = setOf("u2"),
        )
        assertEquals(
            listOf("u1", "u3", THINKING_INDICATOR_ID, "u2"),
            renderedAfterSteer.map { it.id },
        )
    }

    @Test
    fun applyOptimisticSteer_andPreserveOptimisticSteers_placeSteeredMessageAfterUnsolicitedAssistant() {
        val u1 = ChatMessage(id = "u1", role = ChatRoles.USER, text = "start", createdAt = 10.0, queued = false)
        val u2Queued = ChatMessage(id = "u2", role = ChatRoles.USER, text = "steer me", createdAt = 11.0, queued = true)
        val aUnsol = ChatMessage(id = "a0", role = ChatRoles.ASSISTANT, text = "status update", createdAt = 15.0)

        // Before steer: queued u2 stays below thinking, even after unsolicited assistant arrives
        val preItems = ChatLogic.buildChatListItems(
            messages = listOf(u1, u2Queued, aUnsol),
            running = true,
            sending = false,
            engine = ChatEngines.GEMINI,
            queuedIds = setOf("u2"),
        )
        assertEquals(listOf("u1", "a0", THINKING_INDICATOR_ID, "u2"), preItems.map { it.id })

        // Optimistic steer moves u2 after a0 (above thinking), not before a0
        val steered = ChatLogic.applyOptimisticSteer(listOf(u1, u2Queued, aUnsol), "u2")
        assertEquals(listOf("u1", "a0", "u2"), steered.map { it.id })
        assertTrue(steered.last().createdAt > aUnsol.createdAt)
        assertTrue(steered.last().steered)
        assertFalse(steered.last().queued)

        // Stale poll before /steer completes must not flicker u2 back above a0
        val afterStalePoll = ChatLogic.preserveOptimisticSteers(
            ChatLogic.mergeChatMessages(steered, listOf(u1, u2Queued, aUnsol)),
            setOf("u2"),
        )
        assertEquals(listOf("u1", "a0", "u2"), afterStalePoll.map { it.id })
        assertTrue(afterStalePoll.last().steered)
        assertFalse(afterStalePoll.last().queued)
    }

    @Test
    fun reducer_steeredAndQueuedEndToEndOrderingMatchesCausalExecution() {
        val u1 = ChatMessage(id = "u1", role = ChatRoles.USER, text = "U1", createdAt = 10.0, queued = false)
        val u2 = ChatMessage(id = "u2", role = ChatRoles.USER, text = "U2", createdAt = 11.0, queued = true)
        val u3 = ChatMessage(id = "u3", role = ChatRoles.USER, text = "U3", createdAt = 12.0, queued = true)
        val s0 = ChatUiState(
            messages = listOf(u1, u2, u3),
            queuedIds = setOf("u2", "u3"),
            running = true,
            loadingInitial = false,
        )

        // 1. User taps "Send now" on U3; U2 stays queued in QueuedRunsBar (suppressed from timeline)
        val s1 = ChatReducer.onOptimisticSteer(s0, "u3")
        assertEquals(listOf("u1", "u3", THINKING_INDICATOR_ID), s1.listItems.map { it.id })
        assertEquals(listOf("u2"), s1.displayQueuedRuns.map { it.id })

        // 2. Server confirms steer with repositioned timestamp
        val s2 = ChatReducer.onSteerSuccess(
            state = s1,
            response = ChatSteerResponse(
                ok = true,
                status = "steered",
                steered = true,
                userMessage = u3.copy(queued = false, steered = true, createdAt = 13.0),
                running = true,
            ),
        )
        assertEquals(listOf("u1", "u3", THINKING_INDICATOR_ID), s2.listItems.map { it.id })
        assertEquals(listOf("u2"), s2.displayQueuedRuns.map { it.id })

        // 3. A1 arrives for U1+U3 while U2 is still queued
        val a1 = ChatMessage(id = "a1", role = ChatRoles.ASSISTANT, text = "A1", createdAt = 15.0)
        val s3 = ChatReducer.onSseEvent(
            state = s2,
            event = ChatSseEvent.Message(
                message = a1,
                running = true,
                engine = ChatEngines.CLAUDE,
                progress = null,
                hasProgressField = false,
                steered = null,
                removedMessageId = null,
                ts = 15L,
            ),
        )
        assertEquals(listOf("u1", "u3", "a1", THINKING_INDICATOR_ID), s3.listItems.map { it.id })
        assertEquals(listOf("u2"), s3.displayQueuedRuns.map { it.id })

        // 4. Server dequeues U2 with repositioned timestamp after A1 -> appears in timeline, leaves queue bar
        val s4 = ChatReducer.onSseEvent(
            state = s3,
            event = ChatSseEvent.Message(
                message = u2.copy(queued = false, createdAt = 15.01),
                running = true,
                engine = ChatEngines.CLAUDE,
                progress = null,
                hasProgressField = false,
                steered = null,
                removedMessageId = null,
                ts = 16L,
            ),
        )
        assertEquals(listOf("u1", "u3", "a1", "u2", THINKING_INDICATOR_ID), s4.listItems.map { it.id })
        assertTrue(s4.displayQueuedRuns.isEmpty())

        // 5. A2 arrives for U2 and run settles
        val a2 = ChatMessage(id = "a2", role = ChatRoles.ASSISTANT, text = "A2", createdAt = 20.0)
        val s5 = ChatReducer.onSseEvent(
            state = s4,
            event = ChatSseEvent.Message(
                message = a2,
                running = false,
                engine = ChatEngines.CLAUDE,
                progress = null,
                hasProgressField = true,
                steered = null,
                removedMessageId = null,
                ts = 20L,
            ),
        )
        assertEquals(listOf("u1", "u3", "a1", "u2", "a2"), s5.listItems.map { it.id })
    }

    // ---------------------------------------------------------------- In-Chat Full-Text Search

    @Test
    fun searchHelpers_findHighlightRangesMergeServerHitsAndWrapNavigation() {
        val ranges = ChatLogic.findSearchMatchRanges("Jellyfin plays JELLYFIN media", "jellyfin")
        assertEquals(listOf(0 until 8, 15 until 23), ranges)
        assertEquals(emptyList<IntRange>(), ChatLogic.findSearchMatchRanges("hello", "   "))

        val msgs = listOf(
            ChatMessage(id = "sys", role = ChatRoles.SYSTEM, text = "New conversation jellyfin", createdAt = 1.0),
            ChatMessage(id = "m2", role = ChatRoles.USER, text = "check jellyfin status", createdAt = 20.0),
            ChatMessage(id = "m3", role = ChatRoles.ASSISTANT, text = "Jellyfin is up", createdAt = 25.0),
            ChatMessage(id = "p1", role = ChatRoles.ASSISTANT, text = "jellyfin", createdAt = 26.0, status = ChatStatuses.PENDING),
        )
        val localHits = ChatLogic.findLocalSearchHits(msgs, "jellyfin")
        assertEquals(listOf("m2", "m3"), localHits.map { it.messageId })

        val serverMatches = listOf(
            ChatSearchMatchItem(id = "m0", createdAt = 5.0, snippet = "older jellyfin hit", matchCount = 1),
            ChatSearchMatchItem(id = "m2", createdAt = 20.0, snippet = "check jellyfin status", matchCount = 1),
        )
        val merged = ChatLogic.mergeSearchHits(localHits, serverMatches, loadedMessageIds = setOf("m2", "m3"))
        assertEquals(listOf("m0", "m2", "m3"), merged.map { it.messageId })
        assertFalse(merged[0].loadedLocally)
        assertTrue(merged[1].loadedLocally)
        assertTrue(merged[2].loadedLocally)

        assertEquals(2, ChatLogic.stepSearchIndex(0, 3, -1))
        assertEquals(1, ChatLogic.stepSearchIndex(2, 3, -1))
        assertEquals(0, ChatLogic.stepSearchIndex(2, 3, +1))
        assertEquals(-1, ChatLogic.stepSearchIndex(0, 0, +1))
    }

    // ---------------------------------------------------------------- Persisted Collapsible Trace Formatting

    @Test
    fun formatProgressSummary_andStepRelativeTime_handleStructuredThinkingAndToolTraces() {
        val mixed = ChatProgress(
            engine = ChatEngines.GEMINI,
            started = 100.0,
            durationS = 8.0,
            stepCount = 5,
            toolCount = 4,
            reasoningCount = 1,
            steps = listOf(
                ChatProgressStep(101.0, "Inspecting logs.", kind = "reasoning"),
                ChatProgressStep(102.0, "running `journalctl`", kind = "tool"),
            ),
        )
        assertEquals("Thought for 8s · 4 tools", ChatLogic.formatProgressSummary(mixed))

        val singleTool = mixed.copy(durationS = 3.0, toolCount = 1)
        assertEquals("Thought for 3s · 1 tool", ChatLogic.formatProgressSummary(singleTool))

        val reasoningOnly = ChatProgress(
            engine = ChatEngines.CLAUDE,
            started = 200.0,
            durationS = 12.0,
            stepCount = 2,
            toolCount = 0,
            reasoningCount = 2,
            steps = listOf(ChatProgressStep(202.0, "Thinking through options", kind = "reasoning")),
        )
        assertEquals("Thought for 12s", ChatLogic.formatProgressSummary(reasoningOnly))

        assertEquals("+0s", ChatLogic.formatStepRelativeTime(100.0, 100.0))
        assertEquals("+8s", ChatLogic.formatStepRelativeTime(108.0, 100.0))
        assertEquals("+1m 5s", ChatLogic.formatStepRelativeTime(165.0, 100.0))
        assertNull(ChatLogic.formatStepRelativeTime(95.0, 100.0))
        assertNull(ChatLogic.formatStepRelativeTime(105.0, 0.0))
    }

    // ---------------------------------------------------------------- Streaming Deltas, SSE Replay & Delta Sync

    @Test
    fun parseChatSseBlocks_parsesEventIdAndStreamingDelta() {
        val raw = buildString {
            append("id: 42\n")
            append("event: snapshot\n")
            append("""data: {"engine":"gemini","running":true,"queued_ids":[],"last_event_id":42,"replay_gap":false,"ts":100}""")
            append("\n\n")
            append("id: 43\n")
            append("event: delta\n")
            append("""data: {"id":"a1","reply_to":"u1","engine":"gemini","text":"Hello wor","delta":"wor","created_at":101.0,"running":true,"ts":101}""")
            append("\n\n")
        }
        val parsed = ChatLogic.parseChatSseBlocks(raw)
        assertEquals("43", parsed.lastEventId)
        assertEquals(2, parsed.events.size)

        val snap = parsed.events[0] as ChatSseEvent.Snapshot
        assertEquals(42L, snap.lastEventId)
        assertFalse(snap.replayGap)

        val delta = parsed.events[1] as ChatSseEvent.Delta
        assertEquals("a1", delta.id)
        assertEquals("Hello wor", delta.text)
        assertEquals("wor", delta.delta)
        assertTrue(delta.running)
    }

    @Test
    fun reducer_streamingDeltaTransitionsSmoothlyToDoneAndSuppressesDuplicateShimmer() {
        val s0 = ChatUiState(
            messages = listOf(
                ChatMessage(id = "u1", role = ChatRoles.USER, engine = ChatEngines.GEMINI, text = "hi", createdAt = 10.0),
            ),
            engine = ChatEngines.GEMINI,
            running = true,
            loadingInitial = false,
        )
        // Before first token, thinking indicator is appended.
        assertEquals(listOf("u1", THINKING_INDICATOR_ID), s0.listItems.map { it.id })

        // First delta replaces shimmer with live streaming bubble.
        val s1 = ChatReducer.onSseEvent(
            state = s0,
            event = ChatSseEvent.Delta(
                id = "a1",
                replyTo = "u1",
                engine = ChatEngines.GEMINI,
                text = "Hello",
                delta = "Hello",
                createdAt = 11.0,
                running = true,
                ts = 11L,
            ),
        )
        assertEquals(listOf("u1", "a1"), s1.listItems.map { it.id })
        assertTrue(s1.messages.last().isStreaming)
        assertEquals("Hello", s1.messages.last().text)

        // Final done message with same id replaces streaming bubble cleanly in-place.
        val s2 = ChatReducer.onSseEvent(
            state = s1,
            event = ChatSseEvent.Message(
                message = ChatMessage(
                    id = "a1",
                    role = ChatRoles.ASSISTANT,
                    engine = ChatEngines.GEMINI,
                    text = "Hello world!",
                    createdAt = 11.0,
                    status = ChatStatuses.DONE,
                ),
                running = false,
                engine = ChatEngines.GEMINI,
                progress = null,
                hasProgressField = true,
                steered = null,
                removedMessageId = null,
                ts = 12L,
            ),
            isNearBottom = false,
        )
        assertEquals(listOf("u1", "a1"), s2.listItems.map { it.id })
        assertFalse(s2.messages.last().isStreaming)
        assertEquals("Hello world!", s2.messages.last().text)
        assertEquals(1, s2.unreadCount)
    }

    @Test
    fun shouldPollChat_stopsPollingWhileSseConnected_andDeltaSyncMergesIncrementally() {
        val msgs = listOf(
            ChatMessage(id = "m1", role = ChatRoles.USER, text = "first", createdAt = 1.0),
            ChatMessage(id = "m2", role = ChatRoles.ASSISTANT, text = "reply 1", createdAt = 2.0),
        )
        assertFalse(ChatLogic.shouldPollChat(msgs, running = true, isForeground = true, sseConnected = true))
        assertTrue(ChatLogic.shouldPollChat(msgs, running = true, isForeground = true, sseConnected = false))
        assertFalse(ChatLogic.shouldPollChat(msgs, running = true, isForeground = false, sseConnected = false))

        val deltaRes = ChatMessagesResponse(
            messages = listOf(
                ChatMessage(id = "m3", role = ChatRoles.USER, text = "second", createdAt = 3.0),
            ),
            engine = ChatEngines.GEMINI,
            running = false,
            delta = true,
            afterFound = true,
            hasMore = false,
        )
        val updated = ChatReducer.onMessagesLoaded(
            state = ChatUiState(messages = msgs, hasMore = true, loadingInitial = false),
            response = deltaRes,
        )
        assertEquals(listOf("m1", "m2", "m3"), updated.messages.map { it.id })
        assertTrue(updated.hasMore)
    }

    @Test
    fun parseMessageSegments_extractsCollapsibleDetailsBlocks() {
        val md = """
            Before text.
            <details>
            <summary>Build logs</summary>
            Line 1
            Line 2
            </details>
            <details open>
            <summary>Summary</summary>
            Open body
            </details>
            After text.
        """.trimIndent()
        val segs = ChatLogic.parseMessageSegments(md)
        assertEquals(4, segs.size)
        assertTrue(segs[0] is MessageSegment.Text)
        val d1 = segs[1] as MessageSegment.Details
        assertEquals("Build logs", d1.summary)
        assertEquals("Line 1\nLine 2", d1.body)
        assertFalse(d1.initiallyOpen)
        val d2 = segs[2] as MessageSegment.Details
        assertEquals("Summary", d2.summary)
        assertEquals("Open body", d2.body)
        assertTrue(d2.initiallyOpen)
        assertTrue(segs[3] is MessageSegment.Text)
    }

    @Test
    fun extractT3ThreadId_andTurnJumpItems_andDiffStats_andDeltaHtmlRenders() {
        assertEquals(
            "mcp:abc-123",
            ChatLogic.extractT3ThreadId("https://app.t3.codes/threads/env-1/mcp%3Aabc-123"),
        )
        assertEquals(
            "thr-42",
            ChatLogic.extractT3ThreadId("t3-thread://v2/env-1/thr-42"),
        )
        assertEquals(null, ChatLogic.extractT3ThreadId("https://example.com/threads/a/b"))

        val items = listOf(
            ChatMessage(id = "u1", role = ChatRoles.USER, text = "First prompt", createdAt = 1.0),
            ChatMessage(id = "a1", role = ChatRoles.ASSISTANT, text = "First answer", createdAt = 2.0),
            ChatMessage(id = "u2", role = ChatRoles.USER, text = "Second prompt", createdAt = 3.0),
        )
        val turns = ChatLogic.extractTurnJumpItems(items)
        assertEquals(2, turns.size)
        assertEquals(1, turns[0].turnNumber)
        assertEquals(0, turns[0].listIndex)
        assertEquals(2, turns[1].turnNumber)
        assertEquals(2, turns[1].listIndex)

        val diff = """
            --- a/foo.kt
            +++ b/foo.kt
            @@ -1,2 +1,3 @@
            -val x = 1
            +val x = 2
            +val y = 3
        """.trimIndent()
        val stats = CodeSyntaxHighlighter.computeDiffStats(diff)
        assertEquals(2, stats.added)
        assertEquals(1, stats.removed)
        val highlighted = CodeSyntaxHighlighter.highlight(diff, "diff", com.neekhar.pccontrol.core.theme.DarkPcColors)
        assertEquals(diff, highlighted.text)
        assertTrue(highlighted.spanStyles.isNotEmpty())

        val sse = """
            id: 42
            event: delta
            data: {"id":"a-stream","reply_to":"u1","engine":"claude","text":"","running":true,"ts":10,"htmlRenders":[{"id":"h1","title":"Chart","html":"<div>ok</div>","height":320}]}

        """.trimIndent() + "\n"
        val parsed = ChatLogic.parseChatSseBlocks(sse)
        assertEquals(1, parsed.events.size)
        val delta = parsed.events[0] as ChatSseEvent.Delta
        assertEquals(1, delta.htmlRenders.size)
        assertEquals("Chart", delta.htmlRenders[0].title)
        assertEquals(320, delta.htmlRenders[0].height)
    }

    @Test
    fun busySince_parsesSse_resolvesStartedSec_andPersistsInReducer() {
        assertEquals(1700000000.0, ChatLogic.normalizeEpochSeconds(1700000000.0)!!, 0.001)
        assertEquals(1700000000.5, ChatLogic.normalizeEpochSeconds(1700000000500.0)!!, 0.001)
        assertEquals(null, ChatLogic.normalizeEpochSeconds(0.0))
        assertEquals(null, ChatLogic.normalizeEpochSeconds(null))

        assertEquals(
            1700000123.5,
            ChatLogic.resolveActivityStartedSec(progress = null, busySince = 1700000123.5),
            0.001,
        )
        assertEquals(
            1700000500.0,
            ChatLogic.resolveActivityStartedSec(
                progress = ChatProgress(engine = ChatEngines.GEMINI, started = 1700000500.0),
                busySince = 1700000123.5,
            ),
            0.001,
        )

        val sse = """
            id: 50
            event: snapshot
            data: {"engine":"gemini","running":true,"busy_reason":"Waiting on 2 background tasks…","busy_since":1765141217.523,"queued_ids":[],"ts":1765141300}

            id: 51
            event: state
            data: {"engine":"gemini","running":true,"busy_reason":"Waiting on background task…","busy_since":1765141217.523,"queued_ids":[],"ts":1765141350}

            id: 52
            event: state
            data: {"engine":"gemini","running":false,"busy_reason":null,"busy_since":null,"queued_ids":[],"ts":1765141400}

        """.trimIndent() + "\n"
        val parsed = ChatLogic.parseChatSseBlocks(sse)
        assertEquals(3, parsed.events.size)

        val snap = parsed.events[0] as ChatSseEvent.Snapshot
        assertEquals("Waiting on 2 background tasks…", snap.busyReason)
        assertEquals(1765141217.523, snap.busySince!!, 0.001)

        val st1 = parsed.events[1] as ChatSseEvent.State
        assertEquals("Waiting on background task…", st1.busyReason)
        assertEquals(1765141217.523, st1.busySince!!, 0.001)

        val st2 = parsed.events[2] as ChatSseEvent.State
        assertFalse(st2.running)
        assertEquals(null, st2.busySince)

        var state = ChatUiState()
        state = ChatReducer.onMessagesLoaded(
            state = state,
            response = ChatMessagesResponse(
                engine = ChatEngines.GEMINI,
                running = true,
                busyReason = "Waiting on 2 background tasks…",
                busySince = 1765141217.523,
            ),
        )
        assertEquals(1765141217.523, state.busySince!!, 0.001)

        state = ChatReducer.onSseEvent(state, snap)
        assertEquals(1765141217.523, state.busySince!!, 0.001)

        state = ChatReducer.onSseEvent(state, st1)
        assertEquals("Waiting on background task…", state.busyReason)
        assertEquals(1765141217.523, state.busySince!!, 0.001)

        state = ChatReducer.onSseEvent(state, st2)
        assertFalse(state.running)
        assertEquals(null, state.busyReason)
        assertEquals(null, state.busySince)

        // Fallback when older server omits busy_since: anchors once and stays stable while running.
        val legacy1 = ChatReducer.onMessagesLoaded(
            state = ChatUiState(),
            response = ChatMessagesResponse(
                engine = ChatEngines.CLAUDE,
                running = true,
                busyReason = "Waiting on background task…",
                busySince = null,
            ),
        )
        assertTrue((legacy1.busySince ?: 0.0) > 0.0)
        val legacy2 = ChatReducer.onSseEvent(
            state = legacy1,
            event = ChatSseEvent.Snapshot(
                engine = ChatEngines.CLAUDE,
                running = true,
                progress = null,
                queuedIds = emptyList(),
                ts = 100L,
                busyReason = "Waiting on background task…",
                busySince = null,
            ),
        )
        assertEquals(legacy1.busySince, legacy2.busySince)
    }

    @Test
    fun steerQueuedRun_clearsBothT3QueueAndMatchingLocalQueuedMessage() {
        val localMsg = ChatMessage(
            id = "u-local-1",
            role = ChatRoles.USER,
            engine = ChatEngines.GEMINI,
            text = "steer this follow-up",
            createdAt = 200.0,
            status = ChatStatuses.DONE,
            queued = true,
        )
        val t3Item = QueuedRunItem(
            id = "run-q-2",
            text = "steer this follow-up",
            createdAt = 200.0,
            source = QueuedRunSource.T3_QUEUE,
        )
        val initial = ChatUiState(
            messages = listOf(localMsg),
            queuedIds = setOf("u-local-1"),
            t3QueuedRuns = listOf(t3Item),
            queueBusyIds = setOf("run-q-2"),
            running = true,
        )
        assertEquals(1, initial.displayQueuedRuns.size)

        // When promote_to_steer succeeds via queue action, both t3QueuedRuns AND local queued state clear
        // so displayQueuedRuns immediately becomes empty instead of re-showing the local message.
        val afterQueueSteer = ChatReducer.onQueueSteerSuccess(
            state = initial,
            queuedRunId = "run-q-2",
            itemText = "steer this follow-up",
            responseUserMessage = localMsg.copy(queued = false, steered = true, createdAt = 205.0),
            serverRunning = true,
        )
        assertTrue(afterQueueSteer.t3QueuedRuns.isEmpty())
        assertTrue(afterQueueSteer.queuedIds.isEmpty())
        assertTrue(afterQueueSteer.queueBusyIds.isEmpty())
        assertTrue(afterQueueSteer.displayQueuedRuns.isEmpty())
        assertTrue(afterQueueSteer.messages.single().steered)
        assertFalse(afterQueueSteer.messages.single().queued)

        // Fallback when server omits user_message: still clears matching local queued message by text.
        val afterFallback = ChatReducer.onQueueSteerSuccess(
            state = initial,
            queuedRunId = "run-q-2",
            itemText = "steer this follow-up",
            responseUserMessage = null,
            serverRunning = true,
        )
        assertTrue(afterFallback.displayQueuedRuns.isEmpty())
        assertTrue(afterFallback.messages.single().steered)

        // Optimistic local steer also strips matching t3QueuedRuns entry immediately.
        val afterOptSteer = ChatReducer.onOptimisticSteer(initial, "u-local-1")
        assertTrue(afterOptSteer.t3QueuedRuns.isEmpty())
        assertTrue(afterOptSteer.displayQueuedRuns.isEmpty())
    }

    @Test
    fun parseChatSseBlocks_parsesBusyKindAndBackgroundTasksOnSnapshotAndState() {
        val raw = buildString {
            append("event: snapshot\n")
            append(
                """data: {"engine":"gemini","running":true,"busy_kind":"waiting_for_children","busy_reason":"Waiting on Stream live summaries","busy_since":1765141000.0,"background_tasks":[{"task_id":"t-1","title":"Stream live summaries","kind":"subagent","thread_id":"thread:delegated-task:abc","model":"gemini-4-neon"}],"queued_ids":[],"ts":100}"""
            )
            append("\n\n")
            append("event: state\n")
            append(
                """data: {"engine":"gemini","running":true,"busy_kind":"waiting_for_children","busy_reason":"Waiting on Audit tests","busy_since":1765141000.0,"background_tasks":[{"task_id":"t-2","title":"Audit tests","kind":"subagent","thread_id":"thread:delegated-task:def"}],"queued_ids":[],"ts":105}"""
            )
            append("\n\n")
        }

        val parsed = ChatLogic.parseChatSseBlocks(raw)
        assertEquals(2, parsed.events.size)

        val snap = parsed.events[0] as ChatSseEvent.Snapshot
        assertEquals(ChatBusyKinds.WAITING_FOR_CHILDREN, snap.busyKind)
        assertEquals(1, snap.backgroundTasks.size)
        assertEquals("Stream live summaries", snap.backgroundTasks[0].title)
        assertEquals("thread:delegated-task:abc", snap.backgroundTasks[0].threadId)
        assertEquals("gemini-4-neon", snap.backgroundTasks[0].model)

        val stateEv = parsed.events[1] as ChatSseEvent.State
        assertEquals(ChatBusyKinds.WAITING_FOR_CHILDREN, stateEv.busyKind)
        assertEquals(1, stateEv.backgroundTasks.size)
        assertEquals("Audit tests", stateEv.backgroundTasks[0].title)
        assertEquals("thread:delegated-task:def", stateEv.backgroundTasks[0].threadId)
    }

    @Test
    fun canQueueMessages_andOptimisticSend_avoidSteerFlashWhileWaitingForChildren() {
        val bgTask = ChatBackgroundTask(
            taskId = "t-1",
            title = "Build release",
            kind = "subagent",
            threadId = "thread:delegated-task:build-1",
        )
        val waitingState = ChatUiState(
            engine = ChatEngines.GEMINI,
            running = true,
            busyKind = ChatBusyKinds.WAITING_FOR_CHILDREN,
            busyReason = "Waiting on Build release",
            busySince = 1765140000.0,
            backgroundTasks = listOf(bgTask),
        )
        assertFalse(waitingState.canQueueMessages)

        val runningState = waitingState.copy(busyKind = ChatBusyKinds.RUNNING)
        assertTrue(runningState.canQueueMessages)

        val optUser = ChatMessage(
            id = "opt-u-1",
            role = ChatRoles.USER,
            engine = ChatEngines.GEMINI,
            text = "quick question",
            createdAt = 1765140600.0,
            status = ChatStatuses.DONE,
            optimistic = true,
            queued = waitingState.canQueueMessages,
        )
        val afterSend = ChatReducer.onOptimisticSend(
            state = waitingState,
            optUser = optUser,
            clearComposer = true,
        )
        assertTrue(afterSend.queuedIds.isEmpty())
        assertTrue(afterSend.displayQueuedRuns.isEmpty())
        assertEquals(ChatBusyKinds.RUNNING, afterSend.busyKind)
        assertNull(afterSend.busyReason)
        assertTrue(afterSend.backgroundTasks.isEmpty())
        assertEquals(1765140600.0, afterSend.activeProgress?.started)
    }

    @Test
    fun parseMarkdownBlocks_parsesTopLevelIndentedMultiLineLazyAndNestedBlockquotes() {
        val md = listOf(
            "> Top-level **bold** quote",
            "> with a second line and `code`",
            ">",
            "> And a second paragraph",
            "",
            "- Bengaluru shops (1–4):",
            "  > Hi, looking for a **ThinkPad** [listing](https://example.com).",
            "  lazy continuation line",
            "- Next bullet",
            "",
            "> Outer quote",
            ">> Nested quote",
            "> > Spaced nested quote",
            "> Back to outer",
        ).joinToString("\n")

        val blocks = parseMarkdownBlocks(md)
        assertEquals(
            listOf(
                MdBlock.Blockquote(
                    lines = listOf(
                        "Top-level **bold** quote",
                        "with a second line and `code`",
                        "",
                        "And a second paragraph",
                    ),
                    indent = 0,
                    depth = 1,
                ),
                MdBlock.BulletItem(indent = 0, text = "Bengaluru shops (1–4):"),
                MdBlock.Blockquote(
                    lines = listOf(
                        "Hi, looking for a **ThinkPad** [listing](https://example.com).",
                        "lazy continuation line",
                    ),
                    indent = 1,
                    depth = 1,
                ),
                MdBlock.BulletItem(indent = 0, text = "Next bullet"),
                MdBlock.Blockquote(lines = listOf("Outer quote"), indent = 0, depth = 1),
                MdBlock.Blockquote(
                    lines = listOf("Nested quote", "Spaced nested quote"),
                    indent = 0,
                    depth = 2,
                ),
                MdBlock.Blockquote(lines = listOf("Back to outer"), indent = 0, depth = 1),
            ),
            blocks,
        )
    }

    @Test
    fun parseMarkdownBlocks_trimsEmptyQuoteLinesAndStopsLazyContinuationAtBlocks() {
        val md = listOf(
            ">",
            "> First line",
            ">",
            "Regular paragraph after blank quote line",
            "",
            "> Quote before heading",
            "## Heading",
        ).joinToString("\n")

        val blocks = parseMarkdownBlocks(md)
        assertEquals(
            listOf(
                MdBlock.Blockquote(lines = listOf("First line"), indent = 0, depth = 1),
                MdBlock.Paragraph("Regular paragraph after blank quote line"),
                MdBlock.Blockquote(lines = listOf("Quote before heading"), indent = 0, depth = 1),
                MdBlock.Heading(level = 2, text = "Heading"),
            ),
            blocks,
        )
    }

    @Test
    fun chatMarkdownCache_cachesFinalizedAndSkipsStreamingChurn() {
        ChatMarkdownCache.clear()
        val md = "See **bold** and `code` at https://example.com/docs\n\n```kotlin\nval x = 1\n```"
        val segs1 = ChatMarkdownCache.segments(md, cacheable = true)
        val segs2 = ChatMarkdownCache.segments(md, cacheable = true)
        assertTrue(segs1 === segs2)

        val streamSegs = ChatMarkdownCache.segments("Streaming *partial* text", cacheable = false)
        assertEquals(1, streamSegs.size)

        val blocks1 = ChatMarkdownCache.blocks("## Title\n\nParagraph", cacheable = true)
        val blocks2 = ChatMarkdownCache.blocks("## Title\n\nParagraph", cacheable = true)
        assertTrue(blocks1 === blocks2)

        val toks1 = ChatMarkdownCache.inlineTokens("Hello **world** `ok`", cacheable = true)
        val toks2 = ChatMarkdownCache.inlineTokens("Hello **world** `ok`", cacheable = true)
        assertTrue(toks1 === toks2)

        assertEquals("https://example.com/docs", ChatMarkdownCache.previewUrl(md))
        assertNull(ChatMarkdownCache.previewUrl("plain message without links"))
        assertEquals(emptyList<Pair<String, String>>(), ChatMarkdownCache.t3ThreadLinks(md))
        assertNull(ChatMarkdownCache.proposedPlan("short message without plan"))
    }

    @Test
    fun chatReducer_deltaFastPathUpdatesTailAndSkipsIdenticalDelta() {
        val base = ChatUiState(
            messages = listOf(
                ChatMessage(id = "u1", role = ChatRoles.USER, text = "hi", createdAt = 100.0),
            ),
            engine = ChatEngines.GEMINI,
            running = true,
        )
        val d1 = ChatSseEvent.Delta(
            id = "a1",
            replyTo = "u1",
            engine = ChatEngines.GEMINI,
            text = "Hello",
            delta = "Hello",
            createdAt = 101.0,
            running = true,
            ts = 101L,
        )
        val s1 = ChatReducer.onSseEvent(base, d1)
        assertEquals(2, s1.messages.size)
        assertEquals("Hello", s1.messages[1].text)
        assertTrue(s1.messages[1].isStreaming)

        // Identical duplicate delta returns the exact same state instance without copy.
        val s1Dup = ChatReducer.onSseEvent(s1, d1)
        assertTrue(s1 === s1Dup)

        // Subsequent delta replaces tail slot in-place preserving chronological order.
        val d2 = d1.copy(text = "Hello world", delta = " world", ts = 102L)
        val s2 = ChatReducer.onSseEvent(s1, d2)
        assertEquals(2, s2.messages.size)
        assertEquals("Hello world", s2.messages[1].text)
        assertEquals(101.0, s2.messages[1].createdAt, 0.0001)

        // Late delta after completion is ignored.
        val doneState = s2.copy(
            messages = listOf(
                s2.messages[0],
                s2.messages[1].copy(status = ChatStatuses.DONE, text = "Final answer"),
            ),
        )
        val afterLate = ChatReducer.onSseEvent(doneState, d2)
        assertTrue(doneState === afterLate)
    }

    @Test
    fun parseChatSseBlocks_handlesCrlfAndMultilineDataAndPartialTail() {
        val raw = "id: 10\r\nevent: delta\r\ndata: {\"id\":\"s1\",\"text\":\"abc\",\r\ndata: \"created_at\":5.0,\"running\":true,\"ts\":5}\r\n\r\n" +
            "id: 11\r\nevent: state\r\ndata: {\"running\":false"
        val parsed = ChatLogic.parseChatSseBlocks(raw)
        assertEquals("10", parsed.lastEventId)
        assertEquals(1, parsed.events.size)
        val delta = parsed.events[0] as ChatSseEvent.Delta
        assertEquals("s1", delta.id)
        assertEquals("abc", delta.text)
        assertTrue(parsed.rest.contains("\"running\":false"))
    }
}
