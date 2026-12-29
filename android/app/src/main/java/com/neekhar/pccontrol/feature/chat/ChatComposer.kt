package com.neekhar.pccontrol.feature.chat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.neekhar.pccontrol.core.platform.MarkdownStripper
import com.neekhar.pccontrol.core.storage.ChatBusySendMode
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.ProviderBrandIcon
import com.neekhar.pccontrol.core.ui.onSecondaryClick
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.pcTextCursor
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream

private enum class ComposerActionMode {
    STOP,
    SENDING,
    STEER,
    SEND,
}

/**
 * Synchronous [InputTransformation] for smart bullet/numbered list continuation and double-Enter
 * disengage. Runs inside the IME's own edit transaction and bails out in O(1) on every edit that
 * does not insert a newline, so normal typing, swipe/glide typing, and autocorrect composing spans
 * are never interrupted or overwritten.
 */
@OptIn(ExperimentalFoundationApi::class)
private val ChatListAutoFormatTransformation = InputTransformation {
    if (changes.changeCount != 1) return@InputTransformation
    val insertedRange = changes.getRange(0)
    val buf = asCharSequence()
    if (!ChatLogic.isLikelyNewlineInsertion(
            changeCount = changes.changeCount,
            insertedStart = insertedRange.start,
            insertedEnd = insertedRange.end,
            buffer = buf,
        )
    ) {
        return@InputTransformation
    }

    val prevText = originalText.toString()
    val nextText = buf.toString()
    val autoFormatted = ChatLogic.applyChatListAutoFormat(
        prevText = prevText,
        nextText = nextText,
        prevSelectionStart = originalSelection.start,
        prevSelectionEnd = originalSelection.end,
    )
    if (autoFormatted.changed) {
        ChatLogic.computeMinimalTextDiff(nextText, autoFormatted.text)?.let { diff ->
            replace(diff.start, diff.end, diff.replacement)
        }
        selection = TextRange(autoFormatted.selectionStart, autoFormatted.selectionEnd)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatComposer(
    draftState: TextFieldState,
    engine: String,
    modelChipLabel: String,
    running: Boolean,
    canSteerOrQueue: Boolean = running,
    busySendMode: ChatBusySendMode = ChatBusySendMode.QUEUE,
    sending: Boolean,
    pendingAttachmentsCount: Int,
    pendingJobAttachments: List<ChatJobAttachment> = emptyList(),
    uploadingCount: Int,
    replyTo: ChatReplyRef?,
    quotedCitations: List<QuotedCitation> = emptyList(),
    editingState: EditingMessageState?,
    editingQueued: Boolean = false,
    focusTrigger: Int,
    onSend: (ChatBusySendMode?) -> Unit,
    onStopGeneration: () -> Unit,
    onOpenModelPicker: () -> Unit,
    onPrewarm: () -> Unit,
    onPickFiles: (List<PickedLocalFile>) -> Unit,
    onRemoveJobAttachment: (profile: String, jobId: Long) -> Unit = { _, _ -> },
    onOpenJobAttachment: ((ChatJobAttachment) -> Unit)? = null,
    onOpenJobPicker: (() -> Unit)? = null,
    onCancelReply: () -> Unit,
    onRemoveCitation: (String) -> Unit = {},
    onCancelEdit: () -> Unit,
    onError: (String) -> Unit,
    // Wave 2 composer extensions
    activeQuota: ActiveQuotaStatus? = null,
    showQuotaBanner: Boolean = false,
    stashedDrafts: List<StashedDraft> = emptyList(),
    pendingQuestion: PendingUserRequest? = null,
    pendingSecret: PendingUserRequest? = null,
    dismissedQuestion: PendingUserRequest? = null,
    pendingInputCount: Int = 0,
    submittingRequestIds: Set<String> = emptySet(),
    queuedRuns: List<QueuedRunItem> = emptyList(),
    queueBusyIds: Set<String> = emptySet(),
    onOpenQuotaDetails: () -> Unit = onOpenModelPicker,
    onSwitchSuggestedQuota: (SuggestedInstanceSwitch) -> Unit = {},
    onDismissQuotaBanner: () -> Unit = {},
    onStashDraft: () -> Unit = {},
    onRestoreStash: (StashedDraft) -> Unit = {},
    onDeleteStash: (String) -> Unit = {},
    onSelectSlashCommand: (SlashCommandSpec) -> Unit = {},
    onSubmitPendingQuestion: (PendingUserRequest, JsonObject) -> Unit = { _, _ -> },
    onSubmitSecretRequest: (PendingUserRequest, Map<String, String>?) -> Unit = { _, _ -> },
    onDismissPendingRequest: (String) -> Unit = {},
    onReopenPendingRequest: (String) -> Unit = {},
    onEditQueuedRun: (QueuedRunItem, String?) -> Unit = { _, _ -> },
    onCancelQueuedRun: (QueuedRunItem) -> Unit = {},
    onSteerQueuedRun: (QueuedRunItem) -> Unit = {},
    // Remote Browser Handoff inline card
    browserHandoff: BrowserHandoffSession? = null,
    browserHandoffCount: Int = 0,
    browserHandoffBusy: Boolean = false,
    browserHandoffPreview: ImageBitmap? = null,
    onTakeBrowserHandoffControl: (BrowserHandoffSession) -> Unit = {},
    onCancelBrowserHandoff: (BrowserHandoffSession) -> Unit = {},
    /** Members get a plain composer: no model button and no model names. */
    isMember: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val reducedMotion = rememberReducedMotion()

    // Derive coarse boolean / slash-query signals so normal keystrokes & swipe commits never
    // recompose the surrounding composer chrome or trigger any echo back into draftState.
    val hasDraftText by remember(draftState) {
        derivedStateOf { draftState.text.isNotBlank() }
    }
    val slashDraftQuery by remember(draftState) {
        derivedStateOf {
            val current = draftState.text
            if (current.isNotEmpty() && current[0] == '/' && !current.contains(' ') && !current.contains('\n')) {
                current.toString()
            } else {
                ""
            }
        }
    }

    LaunchedEffect(hasDraftText) {
        if (hasDraftText) {
            onPrewarm()
        }
    }

    LaunchedEffect(focusTrigger) {
        if (focusTrigger > 0) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    fun ingestUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            val loaded = mutableListOf<PickedLocalFile>()
            var firstError: String? = null
            for (uri in uris) {
                when (val read = readLocalFileFromUri(context, uri)) {
                    is LocalFileReadResult.Ok -> loaded.add(read.file)
                    is LocalFileReadResult.Error -> if (firstError == null) firstError = read.message
                }
            }
            if (loaded.isNotEmpty()) {
                onPickFiles(loaded)
            } else if (firstError != null) {
                onError(firstError)
            }
        }
    }

    // Native Android Photo Picker (PickVisualMedia)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACHMENTS),
    ) { uris ->
        ingestUris(uris)
    }

    // Native Android File Picker (GetContent)
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) ingestUris(listOf(uri))
    }

    // Gboard / Android Rich Content clipboard image paste via Compose contentReceiver
    val receiveContentListener = remember {
        ReceiveContentListener { transferableContent ->
            if (!transferableContent.hasMediaType(MediaType.Image)) {
                return@ReceiveContentListener transferableContent
            }
            val uris = mutableListOf<Uri>()
            val remaining = transferableContent.consume { item ->
                val uri = item.uri
                if (uri != null) {
                    uris.add(uri)
                    true
                } else {
                    false
                }
            }
            if (uris.isNotEmpty()) {
                ingestUris(uris)
            }
            remaining
        }
    }

    var lastPendingQuestion by remember { mutableStateOf(pendingQuestion) }
    if (pendingQuestion != null) lastPendingQuestion = pendingQuestion

    // Question mode: an active T3 question is fused onto the composer and the composer text is
    // its custom ("Other") answer. Secrets keep their own card and take priority.
    val questionMode = pendingQuestion != null && pendingSecret == null
    val questionState = remember(lastPendingQuestion?.key) { QuestionComposerState() }
    val activeQuestion = if (questionMode) {
        pendingQuestion?.questions?.getOrNull(questionState.index)
    } else {
        null
    }
    val questionSubmitting = questionMode && pendingQuestion?.key?.let { it in submittingRequestIds } == true
    val canAnswerQuestion = questionMode && !questionSubmitting &&
        QuestionComposerLogic.canSend(activeQuestion, questionState.selections, hasDraftText)

    fun navigateQuestion(target: Int) {
        val req = pendingQuestion ?: return
        val current = req.questions.getOrNull(questionState.index)
        val next = req.questions.getOrNull(target) ?: return
        if (current != null) {
            val typed = draftState.text.toString().trim()
            if (typed.isEmpty()) questionState.customText.remove(current.key) else questionState.customText[current.key] = typed
        }
        questionState.index = target
        val restored = questionState.customText[next.key].orEmpty()
        if (restored.isEmpty()) draftState.clearText() else draftState.setTextAndPlaceCursorAtEnd(restored)
    }

    fun sendQuestionAnswer() {
        val req = pendingQuestion ?: return
        if (questionSubmitting) return
        when (
            val result = QuestionComposerLogic.onSend(
                questions = req.questions,
                index = questionState.index,
                selections = questionState.selections,
                customText = questionState.customText,
                typed = draftState.text.toString(),
            )
        ) {
            QuestionComposerLogic.SendResult.None -> Unit
            is QuestionComposerLogic.SendResult.Advance -> {
                questionState.customText.clear()
                questionState.customText.putAll(result.customText)
                questionState.index = result.index
                val restored = req.questions.getOrNull(result.index)?.let { result.customText[it.key] }.orEmpty()
                if (restored.isEmpty()) draftState.clearText() else draftState.setTextAndPlaceCursorAtEnd(restored)
            }
            is QuestionComposerLogic.SendResult.Submit -> {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                draftState.clearText()
                onSubmitPendingQuestion(req, result.answers)
            }
        }
    }

    val hasJobAttachments = pendingJobAttachments.isNotEmpty()
    val canSend = if (questionMode) {
        canAnswerQuestion
    } else {
        (hasDraftText || pendingAttachmentsCount > 0 || hasJobAttachments || quotedCitations.isNotEmpty()) && uploadingCount == 0
    }
    val canAddAttachment = (pendingAttachmentsCount + uploadingCount) < MAX_ATTACHMENTS
    val canOpenAttachMenu = canAddAttachment || onOpenJobPicker != null
    var showAttachSheet by remember { mutableStateOf(false) }
    val showStopAction = if (questionMode) {
        running && !canAnswerQuestion && !questionSubmitting
    } else {
        running && !hasDraftText && pendingAttachmentsCount == 0 && !hasJobAttachments && quotedCitations.isEmpty()
    }
    val glassSurface = colors.surface.copy(alpha = if (colors.isDark) 0.80f else 0.88f)
    val glassBorder = if (colors.isDark) Color.White.copy(alpha = 0.12f) else colors.hairline
    val innerButtonBg = colors.surfaceRaised.copy(alpha = if (colors.isDark) 0.82f else 0.90f)
    val pillTapInteraction = remember { MutableInteractionSource() }

    val voiceController = rememberVoiceInputController(
        currentDraft = { draftState.text.toString() },
        onTranscriptUpdate = { merged ->
            if (merged.isEmpty()) {
                draftState.clearText()
            } else {
                draftState.setTextAndPlaceCursorAtEnd(merged)
            }
        },
        onError = onError,
    )
    val matchedSlashCommands = remember(slashDraftQuery, running, isMember) {
        if (slashDraftQuery.isEmpty()) emptyList() else SlashCommands.match(slashDraftQuery, running, isMember)
    }

    // Preserve last non-empty tray payloads so slide-down exit animations render complete content.
    var lastSlashCommands by remember { mutableStateOf(matchedSlashCommands) }
    if (matchedSlashCommands.isNotEmpty()) lastSlashCommands = matchedSlashCommands

    var lastPendingSecret by remember { mutableStateOf(pendingSecret) }
    if (pendingSecret != null) lastPendingSecret = pendingSecret

    var lastBrowserHandoff by remember { mutableStateOf(browserHandoff) }
    if (browserHandoff != null) lastBrowserHandoff = browserHandoff

    var lastDismissedQuestion by remember { mutableStateOf(dismissedQuestion) }
    if (dismissedQuestion != null) lastDismissedQuestion = dismissedQuestion

    var lastQueuedRuns by remember { mutableStateOf(queuedRuns) }
    if (queuedRuns.isNotEmpty()) lastQueuedRuns = queuedRuns

    var lastQuota by remember { mutableStateOf(activeQuota) }
    if (activeQuota != null) lastQuota = activeQuota

    var lastStashedDrafts by remember { mutableStateOf(stashedDrafts) }
    if (stashedDrafts.isNotEmpty()) lastStashedDrafts = stashedDrafts

    var lastQuotedCitations by remember { mutableStateOf(quotedCitations) }
    if (quotedCitations.isNotEmpty()) lastQuotedCitations = quotedCitations

    var lastPendingJobAttachments by remember { mutableStateOf(pendingJobAttachments) }
    if (pendingJobAttachments.isNotEmpty()) lastPendingJobAttachments = pendingJobAttachments

    var lastReplyTo by remember { mutableStateOf(replyTo) }
    if (replyTo != null) lastReplyTo = replyTo

    var lastEditingState by remember { mutableStateOf(editingState) }
    var lastEditingQueued by remember { mutableStateOf(editingQueued) }
    if (editingState != null) {
        lastEditingState = editingState
        lastEditingQueued = editingQueued
    }

    val composerBorderColor by animateColorAsState(
        targetValue = if (editingState != null) colors.accent else glassBorder,
        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
        label = "composerBorderColor",
    )

    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0.00f to Color.Transparent,
                    0.48f to colors.bg.copy(alpha = 0.72f),
                    1.00f to colors.bg,
                ),
            )
            .padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 8.dp),
    ) {
        // Wave 2: Slash command picker when draft starts with '/'
        ComposerTrayVisibility(
            visible = matchedSlashCommands.isNotEmpty(),
            label = "composerSlashMenu",
        ) {
            SlashCommandMenu(
                commands = lastSlashCommands,
                onSelect = { if (matchedSlashCommands.isNotEmpty()) onSelectSlashCommand(it) },
            )
        }

        // Remote Browser Handoff card (CAPTCHA / 2FA / login wall takeover)
        ComposerTrayVisibility(
            visible = browserHandoff != null,
            label = "composerBrowserHandoffCard",
        ) {
            lastBrowserHandoff?.let { ho ->
                BrowserHandoffCard(
                    session = ho,
                    busy = browserHandoffBusy,
                    previewBitmap = browserHandoffPreview,
                    activeCount = browserHandoffCount.coerceAtLeast(1),
                    onTakeControl = onTakeBrowserHandoffControl,
                    onCancel = onCancelBrowserHandoff,
                )
            }
        }

        // Wave 2: Private secret input card (highest priority interactive card)
        ComposerTrayVisibility(
            visible = pendingSecret != null,
            label = "composerSecretCard",
        ) {
            lastPendingSecret?.let { secReq ->
                SecretRequestCard(
                    request = secReq,
                    pendingCount = pendingInputCount,
                    submitting = secReq.key in submittingRequestIds,
                    onSubmitSecret = onSubmitSecretRequest,
                    onDismiss = onDismissPendingRequest,
                )
            }
        }

        // Pending question hidden via Later / ×: tiny pill to bring it back into the composer
        ComposerTrayVisibility(
            visible = !questionMode && pendingSecret == null && dismissedQuestion != null,
            label = "composerQuestionReopen",
        ) {
            lastDismissedQuestion?.let { dq ->
                PendingQuestionReopenPill(request = dq, onReopen = onReopenPendingRequest)
            }
        }

        // Wave 2: Stacked queued follow-up controls
        ComposerTrayVisibility(
            visible = queuedRuns.isNotEmpty(),
            label = "composerQueuedRuns",
        ) {
            QueuedRunsBar(
                items = lastQueuedRuns,
                busyIds = queueBusyIds,
                onEditRun = onEditQueuedRun,
                onCancelRun = onCancelQueuedRun,
                onSteerRun = onSteerQueuedRun,
            )
        }

        // Wave 2: Near/at limit instance-switch banner
        ComposerTrayVisibility(
            visible = showQuotaBanner && activeQuota != null,
            label = "composerQuotaBanner",
        ) {
            lastQuota?.let { quota ->
                QuotaSwitchBanner(
                    quota = quota,
                    onSwitchSuggested = onSwitchSuggestedQuota,
                    onOpenPicker = onOpenModelPicker,
                    onDismiss = onDismissQuotaBanner,
                )
            }
        }

        // Wave 2: Live voice dictation pill with animated audio-level bars
        ComposerTrayVisibility(
            visible = voiceController.listening,
            label = "composerVoicePill",
        ) {
            VoiceInputPill(controller = voiceController)
        }

        // Wave 2: Stashed drafts restore/delete bar
        ComposerTrayVisibility(
            visible = stashedDrafts.isNotEmpty(),
            label = "composerStashBar",
        ) {
            ComposerStashBar(
                stashedDrafts = lastStashedDrafts,
                onRestore = { if (stashedDrafts.isNotEmpty()) onRestoreStash(it) },
                onDelete = onDeleteStash,
            )
        }
        // Pending Job Context Cards attached from Jobs board or Chat picker
        ComposerTrayVisibility(
            visible = pendingJobAttachments.isNotEmpty(),
            label = "composerPendingJobs",
        ) {
            PendingJobAttachmentsTray(
                jobs = lastPendingJobAttachments,
                onRemoveJob = onRemoveJobAttachment,
                onOpenJob = onOpenJobAttachment,
            )
        }

        // Select-to-Quote removable citation chips
        ComposerTrayVisibility(
            visible = quotedCitations.isNotEmpty(),
            label = "composerQuotedCitations",
        ) {
            val citScroll = rememberScrollState()
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .pcHorizontalWheelScroll(citScroll)
                    .horizontalScroll(citScroll),
            ) {
                for (citation in lastQuotedCitations) {
                    val cleanExcerpt = remember(citation.excerpt) {
                        MarkdownStripper.stripToSingleLine(citation.excerpt)
                            .ifBlank { citation.excerpt.replace('\n', ' ').trim() }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .widthIn(max = 260.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(glassSurface)
                            .border(0.75.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .padding(start = 8.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FormatQuote,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(14.dp),
                        )
                        Column(
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                            modifier = Modifier.weight(1f, fill = false),
                        ) {
                            Text(
                                text = citation.senderLabel,
                                color = colors.accent,
                                style = type.micro.copy(fontWeight = FontWeight.SemiBold),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = cleanExcerpt,
                                color = colors.textDim,
                                style = type.caption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .pcHoverHighlight()
                                .clickable { onRemoveCitation(citation.id) },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Remove citation",
                                tint = colors.textDim,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            }
        }

        // Reply-to quote bar
        ComposerTrayVisibility(
            visible = replyTo != null,
            label = "composerReplyBar",
        ) {
            lastReplyTo?.let { activeReply ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(glassSurface)
                        .border(0.75.dp, glassBorder, RoundedCornerShape(14.dp)),
                ) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .height(44.dp)
                            .background(colors.accent),
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = "Replying to ${ChatLogic.replySenderLabel(activeReply)}",
                            color = colors.accent,
                            style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val cleanReplyText = remember(activeReply.text) {
                            MarkdownStripper.stripToSingleLine(activeReply.text).ifBlank { activeReply.text.trim() }
                        }
                        if (cleanReplyText.isNotBlank()) {
                            Text(
                                text = cleanReplyText,
                                color = colors.textDim,
                                style = type.caption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .pcHoverHighlight()
                            .clickable(onClick = onCancelReply),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Cancel reply",
                            tint = colors.textDim,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        // Editing message bar
        ComposerTrayVisibility(
            visible = editingState != null,
            label = "composerEditBar",
        ) {
            lastEditingState?.let { activeEdit ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(glassSurface)
                        .border(0.75.dp, colors.accent.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                        .padding(start = 12.dp, end = 2.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = if (lastEditingQueued) "Editing queued message" else "Editing",
                        color = colors.accent,
                        style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                    )
                    if (activeEdit.previewText.isNotBlank()) {
                        Text(
                            text = "· ${activeEdit.previewText}",
                            color = colors.textFaint,
                            style = type.caption,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .pcHoverHighlight()
                            .clickable(onClick = onCancelEdit),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Cancel edit",
                            tint = colors.textDim,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        // Compact inline quota pill with 1-tap draft Stash pill when draft is non-empty
        if (activeQuota != null || hasDraftText) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (activeQuota != null) {
                        ComposerQuotaPill(
                            quota = activeQuota,
                            onClickQuota = onOpenQuotaDetails,
                        )
                    }
                }
                if (hasDraftText && !voiceController.listening) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(colors.surface.copy(alpha = 0.90f))
                            .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                            .pcHoverHighlight()
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onStashDraft()
                            }
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BookmarkAdd,
                            contentDescription = "Stash draft",
                            tint = colors.textDim,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = "Stash",
                            color = colors.textDim,
                            style = type.micro,
                        )
                    }
                }
            }
        }

        // Question mode fuses the question panel and the input row into one solid surface card.
        val fusedShape = RoundedCornerShape(22.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (questionMode) {
                        Modifier
                            .clip(fusedShape)
                            .background(colors.surface)
                            .border(0.5.dp, colors.hairline, fusedShape)
                    } else {
                        Modifier
                    },
                ),
        ) {
            ComposerTrayVisibility(
                visible = questionMode,
                label = "composerQuestionPanel",
            ) {
                lastPendingQuestion?.let { qReq ->
                    Column {
                        PendingQuestionPanel(
                            request = qReq,
                            state = questionState,
                            submitting = qReq.key in submittingRequestIds,
                            canSubmit = canAnswerQuestion,
                            onSubmit = { sendQuestionAnswer() },
                            onNavigate = { navigateQuestion(it) },
                            onDismiss = onDismissPendingRequest,
                            pendingCount = pendingInputCount,
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                    }
                }
            }

            // Translucent floating glass composer pill: + on left | expanding multiline input | mic | provider icon | Send/Stop
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (questionMode) {
                            Modifier
                        } else {
                            Modifier
                                .clip(RoundedCornerShape(26.dp))
                                .background(glassSurface)
                                .border(
                                    width = if (editingState != null) 1.dp else 0.75.dp,
                                    color = composerBorderColor,
                                    shape = RoundedCornerShape(26.dp),
                                )
                        },
                    )
                    .clickable(
                        interactionSource = pillTapInteraction,
                        indication = null,
                    ) {
                        runCatching { focusRequester.requestFocus() }
                    }
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                // Attach button: tap opens compact Photos / File / Job sheet (when job picker enabled) or Photo Picker;
                // long-press / right-click goes straight to File Picker (44dp touch target).
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .alpha(if (canOpenAttachMenu) 1f else 0.4f)
                        .clip(CircleShape)
                        .pcHoverHighlight(enabled = canOpenAttachMenu)
                        .onSecondaryClick(enabled = canAddAttachment) {
                            filePickerLauncher.launch("*/*")
                        }
                        .combinedClickable(
                            enabled = canOpenAttachMenu,
                            onClickLabel = if (onOpenJobPicker != null) "Attach photo, file, or job" else "Attach photo",
                            onLongClickLabel = "Attach file",
                            onClick = {
                                if (onOpenJobPicker != null) {
                                    showAttachSheet = true
                                } else {
                                    photoPickerLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                    )
                                }
                            },
                            onLongClick = {
                                if (canAddAttachment) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    filePickerLauncher.launch("*/*")
                                }
                            },
                        ),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(innerButtonBg),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = if (onOpenJobPicker != null) "Attach photo, file, or job" else "Attach photo (hold for file)",
                            tint = colors.text,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }

                // Auto-expanding multiline input with Gboard image paste (contentReceiver)
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                ) {
                    BasicTextField(
                        state = draftState,
                        enabled = true,
                        inputTransformation = ChatListAutoFormatTransformation,
                        textStyle = type.body.copy(color = colors.text),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            autoCorrectEnabled = true,
                            keyboardType = KeyboardType.Text,
                            imeAction = ImeAction.Default,
                        ),
                        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 6),
                        cursorBrush = SolidColor(colors.accent),
                        decorator = { innerTextField ->
                            Box(modifier = Modifier.fillMaxWidth()) {
                                if (draftState.text.isEmpty()) {
                                    val basePlaceholder = QuestionComposerLogic.placeholder(
                                        activeQuestion = activeQuestion,
                                        engineLabel = if (isMember) null else ChatLogic.formatEngineLabel(engine),
                                        canSteerOrQueue = canSteerOrQueue,
                                        busySendMode = busySendMode,
                                    )
                                    val placeholder = if (activeQuestion == null && hasJobAttachments && !canSteerOrQueue) {
                                        if (pendingJobAttachments.size == 1) "Ask about this role…" else "Ask about these roles…"
                                    } else {
                                        basePlaceholder
                                    }
                                    Text(
                                        text = placeholder,
                                        color = colors.textFaint,
                                        style = type.body,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                innerTextField()
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .pcTextCursor(enabled = true)
                            .focusRequester(focusRequester)
                            .onFocusChanged { focusState ->
                                if (focusState.isFocused) {
                                    onPrewarm()
                                }
                            }
                            .contentReceiver(receiveContentListener),
                    )
                }

                // Native SpeechRecognizer voice input button (40dp touch target)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .alpha(if (voiceController.isAvailable) 1f else 0.45f)
                        .clip(CircleShape)
                        .pcHoverHighlight()
                        .clickable {
                            if (voiceController.listening) {
                                voiceController.finish()
                            } else {
                                voiceController.start()
                            }
                        },
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (voiceController.listening) colors.accentSoft else innerButtonBg),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Mic,
                            contentDescription = if (voiceController.listening) "Stop voice input" else "Voice input",
                            tint = if (voiceController.listening) colors.accent else colors.textDim,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }

                // Icon-only official provider button directly left of Send/Stop (40dp touch target)
                if (!isMember) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .pcHoverHighlight()
                            .clickable(onClick = onOpenModelPicker),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(innerButtonBg),
                        ) {
                            ProviderBrandIcon(
                                provider = engine,
                                contentDescription = if (modelChipLabel.isNotBlank()) {
                                    "Switch model ($modelChipLabel)"
                                } else {
                                    "Switch model and effort"
                                },
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                }

                // Send / Queue / Stop button (44dp touch target) with smooth scale + crossfade morph & tactile press
                val isBusySteerDefault = !questionMode && canSteerOrQueue && busySendMode == ChatBusySendMode.STEER
                val actionMode = when {
                    questionSubmitting -> ComposerActionMode.SENDING
                    showStopAction -> ComposerActionMode.STOP
                    sending && !canSend && !questionMode -> ComposerActionMode.SENDING
                    isBusySteerDefault -> ComposerActionMode.STEER
                    else -> ComposerActionMode.SEND
                }
                val actionEnabled = showStopAction || canSend
                val actionInteraction = remember { MutableInteractionSource() }
                val actionBg by animateColorAsState(
                    targetValue = when {
                        showStopAction -> colors.badSoft
                        canSend -> colors.accent
                        else -> innerButtonBg
                    },
                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                    label = "composerActionBg",
                )
                val sendIconTint by animateColorAsState(
                    targetValue = if (canSend) colors.onAccent else colors.textFaint,
                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                    label = "composerSendTint",
                )
                val actionClickLabel = when {
                    showStopAction -> "Stop generation"
                    questionMode -> "Send answer"
                    !canSteerOrQueue -> "Send message"
                    isBusySteerDefault -> "Steer active turn"
                    else -> "Queue message"
                }
                val actionLongClickLabel = when {
                    showStopAction || questionMode -> null
                    !canSteerOrQueue -> "Stash draft"
                    isBusySteerDefault -> "Queue message"
                    else -> "Steer active turn"
                }
                val sendContentDescription = when {
                    questionMode -> "Send answer"
                    !canSteerOrQueue -> "Send message"
                    isBusySteerDefault -> "Steer active turn (hold to queue)"
                    else -> "Queue message (hold to steer)"
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .pcPressScale(
                            interactionSource = actionInteraction,
                            pressedScale = 0.94f,
                            enabled = actionEnabled,
                        )
                        .clip(CircleShape)
                        .pcHoverHighlight(enabled = actionEnabled)
                        .onSecondaryClick(enabled = !questionMode && !showStopAction && canSend && canSteerOrQueue) {
                            if (voiceController.listening) voiceController.finish()
                            onSend(busySendMode.opposite)
                        }
                        .combinedClickable(
                            interactionSource = actionInteraction,
                            indication = ripple(),
                            enabled = actionEnabled,
                            onClickLabel = actionClickLabel,
                            onLongClickLabel = actionLongClickLabel,
                            onClick = {
                                if (showStopAction) {
                                    onStopGeneration()
                                } else if (questionMode) {
                                    if (voiceController.listening) voiceController.finish()
                                    sendQuestionAnswer()
                                } else {
                                    if (voiceController.listening) voiceController.finish()
                                    onSend(if (canSteerOrQueue) busySendMode else null)
                                }
                            },
                            onLongClick = if (showStopAction || questionMode) {
                                null
                            } else {
                                {
                                    if (canSteerOrQueue) {
                                        if (voiceController.listening) voiceController.finish()
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onSend(busySendMode.opposite)
                                    } else if (hasDraftText) {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onStashDraft()
                                    }
                                }
                            },
                        ),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(actionBg),
                    ) {
                        AnimatedContent(
                            targetState = actionMode,
                            transitionSpec = {
                                if (reducedMotion) {
                                    ContentTransform(
                                        targetContentEnter = EnterTransition.None,
                                        initialContentExit = ExitTransition.None,
                                        sizeTransform = SizeTransform(clip = false),
                                    )
                                } else {
                                    ContentTransform(
                                        targetContentEnter = scaleIn(
                                            initialScale = 0.72f,
                                            animationSpec = PcMotion.SpringSnappy,
                                        ) + fadeIn(
                                            animationSpec = tween(
                                                durationMillis = PcMotion.FadeFast,
                                                easing = PcMotion.EaseOut,
                                            ),
                                        ),
                                        initialContentExit = scaleOut(
                                            targetScale = 0.72f,
                                            animationSpec = PcMotion.SpringSnappy,
                                        ) + fadeOut(
                                            animationSpec = tween(
                                                durationMillis = PcMotion.FadeFast,
                                                easing = PcMotion.EaseIn,
                                            ),
                                        ),
                                        sizeTransform = SizeTransform(clip = false),
                                    )
                                }
                            },
                            contentAlignment = Alignment.Center,
                            label = "composerActionMorph",
                        ) { mode ->
                            when (mode) {
                                ComposerActionMode.STOP -> Icon(
                                    imageVector = Icons.Rounded.Stop,
                                    contentDescription = "Stop generation",
                                    tint = colors.bad,
                                    modifier = Modifier.size(18.dp),
                                )

                                ComposerActionMode.SENDING -> CircularProgressIndicator(
                                    color = colors.accent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(16.dp),
                                )

                                ComposerActionMode.STEER -> Icon(
                                    imageVector = Icons.Rounded.Bolt,
                                    contentDescription = sendContentDescription,
                                    tint = sendIconTint,
                                    modifier = Modifier.size(19.dp),
                                )

                                ComposerActionMode.SEND -> Icon(
                                    imageVector = Icons.Rounded.ArrowUpward,
                                    contentDescription = sendContentDescription,
                                    tint = sendIconTint,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                }
        }
        }
    }

    if (showAttachSheet && onOpenJobPicker != null) {
        ChatAttachPickerSheet(
            canAddFileAttachment = canAddAttachment,
            showJobOption = true,
            attachedJobCount = pendingJobAttachments.size,
            onPickPhotos = {
                photoPickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            },
            onPickFile = {
                filePickerLauncher.launch("*/*")
            },
            onPickJob = onOpenJobPicker,
            onDismiss = { showAttachSheet = false },
        )
    }
}

/**
 * Floating transparent attachment preview strip rendered above the composer over the chat list,
 * keeping chat messages visible behind the empty space beside rounded thumbnail cards.
 */
@Composable
fun PendingAttachmentsOverlay(
    pendingAttachments: List<ChatAttachment>,
    uploadingCount: Int,
    resolveAttachmentSource: (String) -> ChatAttachmentSource,
    onPressImage: (PreviewImageItem) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onAnnotateImage: ((ChatAttachment) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (pendingAttachments.isEmpty() && uploadingCount <= 0) return
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val scrollState = rememberScrollState()
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .background(Color.Transparent)
            .pcHorizontalWheelScroll(scrollState)
            .horizontalScroll(scrollState),
    ) {
        for (att in pendingAttachments) {
            if (att.isImage) {
                val src = remember(att.url) { resolveAttachmentSource(att.url) }
                PendingImageChip(
                    attachment = att,
                    source = src,
                    onPress = {
                        onPressImage(
                            PreviewImageItem(
                                url = att.url,
                                name = att.name,
                                mimeType = att.mimeType,
                            )
                        )
                    },
                    onAnnotate = if (onAnnotateImage != null) {
                        { onAnnotateImage(att) }
                    } else {
                        null
                    },
                    onRemove = { onRemoveAttachment(att.id) },
                )
            } else {
                PendingFileChip(
                    attachment = att,
                    onRemove = { onRemoveAttachment(att.id) },
                )
            }
        }

        if (uploadingCount > 0) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .height(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp),
            ) {
                CircularProgressIndicator(
                    color = colors.accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = if (uploadingCount > 1) "Uploading $uploadingCount…" else "Uploading…",
                    color = colors.textDim,
                    style = type.caption,
                )
            }
        }
    }
}

@Composable
private fun PendingImageChip(
    attachment: ChatAttachment,
    source: ChatAttachmentSource,
    onPress: () -> Unit,
    onAnnotate: (() -> Unit)? = null,
    onRemove: () -> Unit,
) {
    val colors = LocalPcColors.current
    val context = LocalContext.current
    val request = remember(source) {
        ImageRequest.Builder(context)
            .data(source.uri)
            .apply {
                if (source.headers.isNotEmpty()) {
                    val h = NetworkHeaders.Builder().apply {
                        source.headers.forEach { (k, v) -> set(k, v) }
                    }.build()
                    httpHeaders(h)
                }
            }
            .crossfade(true)
            .build()
    }

    Box(modifier = Modifier.size(64.dp)) {
        AsyncImage(
            model = request,
            contentDescription = attachment.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 4.dp, end = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.surfaceRaised)
                .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                .pcPointerHand()
                .clickable(onClick = onPress),
        )
        if (onAnnotate != null) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 2.dp, bottom = 2.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(colors.bg.copy(alpha = 0.92f))
                    .border(0.5.dp, colors.accent.copy(alpha = 0.65f), CircleShape)
                    .pcHoverHighlight()
                    .clickable(onClick = onAnnotate),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Brush,
                    contentDescription = "Annotate ${attachment.name}",
                    tint = colors.accent,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(20.dp)
                .clip(CircleShape)
                .background(colors.bg)
                .border(0.5.dp, colors.hairline, CircleShape)
                .pcHoverHighlight()
                .clickable(onClick = onRemove),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Remove ${attachment.name}",
                tint = colors.text,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
private fun PendingFileChip(
    attachment: ChatAttachment,
    onRemove: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .height(48.dp)
            .widthIn(max = 220.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
            .padding(start = 10.dp, end = 6.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Description,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(18.dp),
        )
        Column(modifier = Modifier.weight(1f, fill = false)) {
            Text(
                text = attachment.name,
                color = colors.text,
                style = type.caption.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = ChatLogic.formatAttachmentSize(attachment.sizeBytes),
                style = type.micro.tabular(),
                color = colors.textFaint,
                maxLines = 1,
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .pcHoverHighlight()
                .clickable(onClick = onRemove),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Remove ${attachment.name}",
                tint = colors.textDim,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

internal sealed interface LocalFileReadResult {
    data class Ok(val file: PickedLocalFile) : LocalFileReadResult
    data class Error(val message: String) : LocalFileReadResult
}

internal suspend fun readLocalFileFromUri(context: Context, uri: Uri): LocalFileReadResult =
    withContext(Dispatchers.IO) {
        try {
            val resolver = context.contentResolver
            var displayName: String? = null
            var reportedSize = -1L

            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) reportedSize = cursor.getLong(sizeIdx)
                    }
                }

            if (reportedSize > MAX_ATTACHMENT_BYTES) {
                return@withContext LocalFileReadResult.Error("Attachment exceeds 15 MB limit.")
            }

            val mime = resolver.getType(uri)?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
            val fallbackExt = when {
                mime.startsWith("image/png") -> ".png"
                mime.startsWith("image/webp") -> ".webp"
                mime.startsWith("image/gif") -> ".gif"
                mime.startsWith("image/") -> ".jpg"
                else -> ""
            }
            val safeName = displayName?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "attachment$fallbackExt"

            val bytes = resolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_ATTACHMENT_BYTES) {
                        return@withContext LocalFileReadResult.Error("Attachment exceeds 15 MB limit.")
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            } ?: return@withContext LocalFileReadResult.Error("Could not read selected file.")

            if (bytes.isEmpty()) {
                return@withContext LocalFileReadResult.Error("Selected file is empty.")
            }

            LocalFileReadResult.Ok(PickedLocalFile(name = safeName, mimeType = mime, bytes = bytes))
        } catch (e: Exception) {
            LocalFileReadResult.Error(e.message ?: "Could not read attachment")
        }
    }
