package com.neekhar.pccontrol.feature.chat

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Reply
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.platform.ChatForegroundState
import com.neekhar.pccontrol.core.storage.ChatBusySendMode
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.AdaptiveLayoutMetrics
import com.neekhar.pccontrol.core.ui.PcStatusDot
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcAnimatedVisibility
import com.neekhar.pccontrol.core.ui.PcBannerVisibility
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcConfirmDialog
import com.neekhar.pccontrol.core.ui.PcContextDropdownMenu
import com.neekhar.pccontrol.core.ui.PcContextMenuItem
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.PcStatusBarScrim
import com.neekhar.pccontrol.core.ui.RollingNumberText
import com.neekhar.pccontrol.core.ui.onSecondaryClick
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.jobs.JobsProfileIds
import com.neekhar.pccontrol.feature.jobs.JobsRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/** How long a jump waits for just-loaded history to reach the composed list. */
private const val JUMP_COMPOSE_TIMEOUT_MS = 3_000L

private data class ChatViewportPinSnapshot(
    val viewportHeight: Int,
    val afterContentPadding: Int,
    val canScrollForward: Boolean,
    val isScrollInProgress: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    onOpenExternalUrl: ((String) -> Unit)? = null,
    onOpenAgentSettings: (() -> Unit)? = null,
    onOpenJob: ((ChatJobAttachment) -> Unit)? = null,
    jobsRepository: JobsRepository? = null,
    canSwitchJobProfiles: Boolean = true,
    defaultJobProfile: String = JobsProfileIds.DEFAULT,
    isMember: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val windowInfo = LocalPcWindowInfo.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val keyboard = LocalSoftwareKeyboardController.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotion()
    val latestReducedMotion by rememberUpdatedState(reducedMotion)

    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val handoffPreviews by viewModel.handoffPreviews.collectAsStateWithLifecycle()
    val activeTransport by viewModel.activeTransport.collectAsStateWithLifecycle()
    val resolveAttachmentSource = remember(viewModel, activeTransport) {
        { url: String -> viewModel.resolveAttachmentSource(url) }
    }
    val listItems = state.listItems
    // The list as last composed, which can trail viewModel.uiState by a frame.
    val composedListItems by rememberUpdatedState(listItems)
    val composedHasMore by rememberUpdatedState(state.hasMore)

    val visibleBrowserHandoff = state.visibleBrowserHandoff
    val activeBrowserHandoff = state.activeBrowserHandoff
    DisposableEffect(activeBrowserHandoff?.id, visibleBrowserHandoff?.id) {
        ChatForegroundState.visibleHandoffId = activeBrowserHandoff?.id ?: visibleBrowserHandoff?.id
        onDispose { ChatForegroundState.visibleHandoffId = null }
    }
    LaunchedEffect(visibleBrowserHandoff?.id, activeBrowserHandoff?.id) {
        val cardSession = visibleBrowserHandoff
        if (cardSession != null && activeBrowserHandoff == null) {
            viewModel.ensureHandoffPreviewFrame(cardSession.id)
        }
    }
    val activeBackgroundThreadIds = remember(state.backgroundTasks) {
        ChatLogic.activeBackgroundThreadIds(state.backgroundTasks)
    }
    val entranceTracker = remember { ChatMessageEntranceTracker() }
    remember(listItems, state.loadingInitial) {
        entranceTracker.sync(listItems, loadingInitial = state.loadingInitial)
    }
    val initialBottomIndex = remember {
        val initial = viewModel.uiState.value
        val items = initial.listItems
        if (items.isNotEmpty()) {
            (items.size + (if (initial.hasMore) 1 else 0)).coerceAtLeast(0)
        } else {
            0
        }
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialBottomIndex)
    val useTwoPane = windowInfo.useTwoPane
    val sessions = remember(listItems, useTwoPane) {
        if (useTwoPane) ChatLogic.extractChatSessions(listItems) else emptyList()
    }
    val turnCount = remember(listItems) {
        listItems.count { it.isUser && !it.isSystem && !it.isPending }
    }
    val activeSearchQuery = remember(state.searchActive, state.searchQuery) {
        if (state.searchActive) state.searchQuery.trim() else ""
    }
    val latestCompletedAssistantId = remember(listItems, state.running) {
        if (state.running) null
        else listItems.lastOrNull { !it.isSystem }
            ?.takeIf { it.isAssistant && !it.isPending && !it.isStreaming && !it.isError }
            ?.id
    }
    var selectedSessionId by rememberSaveable { mutableStateOf<String?>(null) }

    var showModelPicker by remember { mutableStateOf(false) }
    var showJobPicker by remember { mutableStateOf(false) }
    var showNewChatDialog by remember { mutableStateOf(false) }
    var showBackgroundThreads by remember { mutableStateOf(false) }
    val threadsPill = if (isMember) null else rememberThreadsPill(state.threads, state.lastSeenRecentTs)
    var showMinimap by remember { mutableStateOf(false) }
    var peekTarget by remember { mutableStateOf<T3ThreadPeekTarget?>(null) }
    var deleteTargetId by remember { mutableStateOf<String?>(null) }
    var actionSheetMsg by remember { mutableStateOf<ChatMessage?>(null) }
    var selectTextMsg by remember { mutableStateOf<ChatMessage?>(null) }
    var contextMenuMsgId by remember { mutableStateOf<String?>(null) }
    var contextMenuAnchor by remember { mutableStateOf(Offset.Zero) }
    var isDragTargetOver by remember { mutableStateOf(false) }
    var previewImage by remember { mutableStateOf<PreviewImageItem?>(null) }
    var annotatingAttachment by remember { mutableStateOf<ChatAttachment?>(null) }
    val fileController = remember(context, viewModel) {
        ChatFileController(
            context = context,
            scope = viewModel.downloadScope,
            download = { url, dest, expectedBytes, onProgress ->
                viewModel.downloadAttachmentToFile(url, dest, expectedBytes, onProgress)
            },
            showMessage = { msg -> viewModel.notifyCopied(msg) },
        )
    }
    var toastText by remember { mutableStateOf<String?>(null) }
    var lastToastText by remember { mutableStateOf("") }
    var toastNonce by remember { mutableIntStateOf(0) }
    var highlightedMessageId by remember { mutableStateOf<String?>(null) }
    var highlightNonce by remember { mutableIntStateOf(0) }
    var jumpScrollJob by remember { mutableStateOf<Job?>(null) }
    var focusTrigger by remember { mutableIntStateOf(0) }
    var hasInitialScrolled by remember { mutableStateOf(false) }

    fun triggerMessageHighlight(messageId: String) {
        highlightedMessageId = messageId
        highlightNonce += 1
    }

    BackHandler(enabled = state.searchActive) {
        keyboard?.hide()
        viewModel.closeSearch()
    }

    fun copyToClipboard(text: String, toastLabel: String = "Copied") {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("PC Control", clean))
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        viewModel.notifyCopied(toastLabel)
    }

    val openUrl: (String) -> Unit = remember(onOpenExternalUrl, context) {
        { url ->
            val localFilePath = ChatLogic.resolveLocalFilePath(url)
            if (localFilePath != null) {
                copyToClipboard(localFilePath, "Copied path")
            } else {
                val resolved = ChatLogic.resolveChatLinkUrl(url)
                if (resolved != null) {
                    if (onOpenExternalUrl != null) {
                        onOpenExternalUrl(resolved)
                    } else {
                        runCatching {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(resolved))
                            context.startActivity(intent)
                        }
                    }
                }
            }
        }
    }

    // Foreground push suppression + live SSE lifecycle management
    DisposableEffect(lifecycleOwner, viewModel) {
        val pushCallback: (ChatPushPayload) -> Unit = { payload ->
            viewModel.onPushReceived(
                pushId = payload.pushId,
                chatMsgId = payload.messageId,
                isPendingInput = payload.isPendingInput,
            )
        }

        fun setVisible(visible: Boolean) {
            ChatForegroundState.setForeground(context, visible)
            ChatForegroundState.onPushPayload = if (visible) pushCallback else null
            viewModel.setForeground(visible)
        }

        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            setVisible(true)
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> setVisible(true)
                Lifecycle.Event.ON_PAUSE -> setVisible(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (ChatForegroundState.onPushPayload === pushCallback) {
                ChatForegroundState.onPushPayload = null
            }
            ChatForegroundState.visible = false
            viewModel.setForeground(false)
        }
    }

    var isManualJumpingToBottom by remember { mutableStateOf(false) }

    suspend fun scrollToAbsoluteBottom(animated: Boolean, manual: Boolean = false) {
        val currentState = viewModel.uiState.value
        if (currentState.listItems.isEmpty()) return
        // LazyColumn items: optional __load_earlier__ + listItems + trailing bottom_anchor
        val count = currentState.listItems.size + (if (currentState.hasMore) 1 else 0) + 1
        val targetIndex = (count - 1).coerceAtLeast(0)
        if (manual) {
            isManualJumpingToBottom = true
        }
        try {
            if (animated && !latestReducedMotion) {
                listState.animateScrollToItem(index = targetIndex)
            } else {
                listState.scrollToItem(index = targetIndex)
            }
        } finally {
            if (manual) {
                isManualJumpingToBottom = false
            }
        }
    }

    // Track whether list is near bottom for sticky auto-scroll and unread pill visibility
    val isNearBottom by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            if (layoutInfo.totalItemsCount <= 0) return@derivedStateOf true
            if (!listState.canScrollForward) return@derivedStateOf true
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            val lastIdx = (layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
            if (lastVisible.index >= lastIdx) return@derivedStateOf true
            lastVisible.index == lastIdx - 1 &&
                (lastVisible.offset + lastVisible.size) <= (layoutInfo.viewportEndOffset + 120)
        }
    }

    val streamingTextLen = remember(state.messages) {
        state.messages.lastOrNull { it.isStreaming }?.text?.length ?: 0
    }
    var hasUnreadStreamActivity by remember { mutableStateOf(false) }
    var lastObservedStreamLen by remember { mutableIntStateOf(streamingTextLen) }
    var lastObservedStepCount by remember { mutableIntStateOf(state.activeProgress?.steps?.size ?: 0) }

    LaunchedEffect(isNearBottom) {
        viewModel.onNearBottomChanged(isNearBottom)
        if (isNearBottom) {
            hasUnreadStreamActivity = false
        }
    }

    // Keep the chat pinned at 0px from bottom whenever the viewport shrinks (IME open, bottom
    // nav bar re-expanding after IME close) or composer bottom padding grows, without jumping
    // when the user is scrolled up reading history.
    LaunchedEffect(listState) {
        var pinnedToBottom = true
        var lastViewportHeight = -1
        var lastAfterPadding = -1
        snapshotFlow {
            val info = listState.layoutInfo
            ChatViewportPinSnapshot(
                viewportHeight = info.viewportSize.height,
                afterContentPadding = info.afterContentPadding,
                canScrollForward = listState.canScrollForward,
                isScrollInProgress = listState.isScrollInProgress,
            )
        }.collect { snap ->
            if (snap.viewportHeight <= 0) return@collect

            if (lastViewportHeight < 0) {
                lastViewportHeight = snap.viewportHeight
                lastAfterPadding = snap.afterContentPadding
                pinnedToBottom = !snap.canScrollForward
                return@collect
            }

            val shrunk = snap.viewportHeight < lastViewportHeight ||
                snap.afterContentPadding > lastAfterPadding
            lastViewportHeight = snap.viewportHeight
            lastAfterPadding = snap.afterContentPadding

            when {
                !snap.canScrollForward -> pinnedToBottom = true
                snap.isScrollInProgress -> pinnedToBottom = false
                shrunk && pinnedToBottom && !isManualJumpingToBottom && !viewModel.uiState.value.searchActive -> {
                    val total = listState.layoutInfo.totalItemsCount
                    if (total > 0) {
                        listState.scrollToItem(index = total - 1)
                    }
                }
            }
        }
    }

    // Initial jump to bottom as soon as cached or loaded messages appear, and keep pinned when
    // new messages arrive (including when a thinking indicator is replaced in-place by a reply).
    val lastListItemId = listItems.lastOrNull()?.id
    LaunchedEffect(listItems.size, lastListItemId, state.hasMore) {
        if (listItems.isNotEmpty() && !hasInitialScrolled) {
            hasInitialScrolled = true
            scrollToAbsoluteBottom(animated = false)
        } else if (listItems.isNotEmpty() && isNearBottom && !isManualJumpingToBottom && !listState.isScrollInProgress && !state.searchActive) {
            scrollToAbsoluteBottom(animated = true)
        }
    }

    // Keep live shimmer/activity steps and live streaming tokens anchored at bottom when near bottom,
    // and illuminate the scroll-to-bottom FAB's breathing indicator when streaming arrives while scrolled up.
    LaunchedEffect(streamingTextLen, state.activeProgress?.steps?.size, state.running) {
        val stepCount = state.activeProgress?.steps?.size ?: 0
        val streamGrew = streamingTextLen > lastObservedStreamLen || stepCount > lastObservedStepCount
        lastObservedStreamLen = streamingTextLen
        lastObservedStepCount = stepCount

        if (!isNearBottom && state.running && streamGrew) {
            hasUnreadStreamActivity = true
        } else if (!state.running && isNearBottom) {
            hasUnreadStreamActivity = false
        }

        if (listItems.isNotEmpty() && isNearBottom && !isManualJumpingToBottom && !listState.isScrollInProgress && !state.searchActive) {
            scrollToAbsoluteBottom(animated = streamingTextLen == 0)
        }
    }

    // One-shot ViewModel UI events
    LaunchedEffect(viewModel) {
        viewModel.events.collect { ev ->
            when (ev) {
                is ChatUiEvent.ScrollToBottom -> {
                    if (!isManualJumpingToBottom) {
                        // Yield one composition frame so newly appended optimistic messages & shimmer are laid out
                        withFrameNanos { }
                        scrollToAbsoluteBottom(animated = ev.animated)
                    }
                }

                is ChatUiEvent.ScrollToMessage -> {
                    jumpScrollJob?.cancel()
                    jumpScrollJob = scope.launch {
                        // Older pages may have been prepended just now. Scrolling before the list has
                        // composed them lands on an old item, and the list then stays anchored to it.
                        val wasShown = lazyIndexOfMessage(composedListItems, ev.messageId, composedHasMore) >= 0
                        withTimeoutOrNull(JUMP_COMPOSE_TIMEOUT_MS) {
                            snapshotFlow { lazyIndexOfMessage(composedListItems, ev.messageId, composedHasMore) }
                                .first { it >= 0 }
                        } ?: return@launch
                        withFrameNanos { }
                        val lazyIdx = lazyIndexOfMessage(composedListItems, ev.messageId, composedHasMore)
                        if (lazyIdx < 0) return@launch
                        if (latestReducedMotion || !wasShown) {
                            listState.scrollToItem(lazyIdx)
                        } else {
                            listState.animateScrollToItem(lazyIdx)
                        }
                        triggerMessageHighlight(ev.messageId)
                    }
                }

                is ChatUiEvent.ShowToast -> {
                    toastText = ev.message
                    lastToastText = ev.message
                    toastNonce += 1
                }

                is ChatUiEvent.FocusComposer -> {
                    focusTrigger += 1
                }
            }
        }
    }

    // Reliable composer focus handoff when arriving from Jobs ("Ask in Chat")
    LaunchedEffect(state.pendingFocusComposer) {
        if (state.pendingFocusComposer) {
            withFrameNanos { }
            focusTrigger += 1
            keyboard?.show()
            viewModel.consumePendingComposerFocus()
        }
    }

    // Auto-clear jump/search highlight target after the flash settles
    LaunchedEffect(highlightNonce) {
        if (highlightNonce > 0 && highlightedMessageId != null) {
            delay(750L)
            highlightedMessageId = null
        }
    }

    // Auto-dismiss feedback toast pill
    LaunchedEffect(toastNonce) {
        if (toastNonce > 0 && toastText != null) {
            delay(1500L)
            toastText = null
        }
    }

    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val topOverlayBarHeight = 44.dp
    val hasFloatingAttachments = state.pendingAttachments.isNotEmpty() || state.uploadingCount > 0
    val density = LocalDensity.current
    var composerHeightDp by remember { mutableStateOf(76.dp) }
    val overlayClearance = (composerHeightDp - 4.dp).coerceAtLeast(0.dp)
    val sidebarWidthDp = remember(windowInfo.contentWidthDp) {
        AdaptiveLayoutMetrics.listPaneWidthDp(
            totalWidthDp = windowInfo.contentWidthDp,
            minDp = 260,
            maxDp = 320,
            fraction = 0.28f,
        ).dp
    }

    // DeX / multi-window Drag-and-Drop target: drop files, images, or text straight into Chat
    val dropTarget = remember(context, viewModel) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) {
                isDragTargetOver = true
            }

            override fun onExited(event: DragAndDropEvent) {
                isDragTargetOver = false
            }

            override fun onEnded(event: DragAndDropEvent) {
                isDragTargetOver = false
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                isDragTargetOver = false
                val androidEvent = event.toAndroidDragEvent()
                val clip = androidEvent.clipData ?: return false
                if (clip.itemCount <= 0) return false

                val uris = mutableListOf<Uri>()
                val droppedTexts = mutableListOf<String>()
                for (i in 0 until clip.itemCount) {
                    val item = clip.getItemAt(i)
                    val uri = item.uri
                    if (uri != null) {
                        uris.add(uri)
                    } else {
                        val txt = item.text?.toString()?.trim()
                        if (!txt.isNullOrEmpty()) droppedTexts.add(txt)
                    }
                }

                if (uris.isNotEmpty()) {
                    val activity = context.findHostActivity()
                    val permission = runCatching { activity?.requestDragAndDropPermissions(androidEvent) }.getOrNull()
                    scope.launch {
                        try {
                            val loaded = mutableListOf<PickedLocalFile>()
                            var firstError: String? = null
                            for (uri in uris) {
                                when (val read = readLocalFileFromUri(context, uri)) {
                                    is LocalFileReadResult.Ok -> loaded.add(read.file)
                                    is LocalFileReadResult.Error -> if (firstError == null) firstError = read.message
                                }
                            }
                            if (loaded.isNotEmpty()) {
                                viewModel.uploadFiles(loaded)
                            } else if (firstError != null) {
                                viewModel.notifyCopied(firstError)
                            }
                        } finally {
                            runCatching { permission?.release() }
                        }
                    }
                    return true
                }

                if (droppedTexts.isNotEmpty()) {
                    val existing = viewModel.draftState.text.toString().trimEnd()
                    val joined = droppedTexts.joinToString("\n")
                    val merged = if (existing.isEmpty()) joined else "$existing\n$joined"
                    viewModel.setDraftText(merged)
                    return true
                }

                return false
            }
        }
    }

    // Stable item-level callbacks so LazyColumn items skip recomposition unless their own data changes
    val onItemLongPress = remember(keyboard, windowInfo.widthClass) {
        { pressed: ChatMessage ->
            keyboard?.hide()
            if (AdaptiveLayoutMetrics.useContextDropdownMenu(windowInfo.widthClass, triggeredByMouse = false)) {
                contextMenuAnchor = Offset(24f, 16f)
                contextMenuMsgId = pressed.id
            } else {
                actionSheetMsg = pressed
            }
        }
    }
    val onItemReply = remember(haptic, viewModel) {
        { target: ChatMessage ->
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            viewModel.startReply(target)
        }
    }
    val onItemCopyCode = remember(context, haptic, viewModel) {
        { code: String -> copyToClipboard(code, "Copied code") }
    }
    val onItemRetry = remember(viewModel) {
        { errMsg: ChatMessage -> viewModel.retryAssistantError(errMsg) }
    }
    val onItemSteer = remember(haptic, viewModel) {
        { queuedMsg: ChatMessage ->
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            viewModel.steerQueuedMessage(queuedMsg)
        }
    }
    val onItemPressReplyQuote = remember(viewModel) {
        { replyId: String -> viewModel.jumpToQuotedMessage(replyId) }
    }
    val onItemPressImage = remember(keyboard) {
        { img: PreviewImageItem ->
            keyboard?.hide()
            previewImage = img
        }
    }
    val onItemToggleActivityExpand = remember(scope, viewModel) {
        { expanded: Boolean ->
            if (expanded && !viewModel.uiState.value.searchActive) {
                scope.launch {
                    delay(80L)
                    scrollToAbsoluteBottom(animated = true)
                }
            }
        }
    }
    val onItemPeekT3Thread = remember(keyboard, viewModel) {
        { target: T3ThreadPeekTarget ->
            keyboard?.hide()
            peekTarget = target
            viewModel.requestT3ThreadPeek(target.threadId, force = false)
        }
    }
    val onItemNotify = remember(viewModel) {
        { message: String -> viewModel.notifyCopied(message) }
    }
    val onItemStreamingRevealGrow = remember(scope, viewModel, listState) {
        {
            val cur = viewModel.uiState.value
            if (cur.listItems.isNotEmpty() && isNearBottom && !isManualJumpingToBottom && !listState.isScrollInProgress && !cur.searchActive) {
                scope.launch {
                    scrollToAbsoluteBottom(animated = false)
                }
            }
        }
    }
    val onComposerSend = remember(viewModel) {
        { modeOverride: ChatBusySendMode? -> viewModel.sendCurrentDraft(modeOverride) }
    }
    val onComposerOpenModelPicker = remember(keyboard, viewModel) {
        {
            keyboard?.hide()
            viewModel.clearApplyModelError()
            showModelPicker = true
            viewModel.refreshAgentSettingsOnPickerOpen()
        }
    }
    val onComposerOpenQuotaDetails = remember(keyboard, viewModel, onOpenAgentSettings) {
        {
            keyboard?.hide()
            if (onOpenAgentSettings != null) {
                onOpenAgentSettings()
            } else {
                showModelPicker = true
                viewModel.refreshAgentSettingsOnPickerOpen()
            }
        }
    }
    val onComposerSelectSlashCommand = remember(viewModel, keyboard, onOpenAgentSettings) {
        { spec: SlashCommandSpec ->
            when (spec.action) {
                SlashCommandAction.NEW_CHAT -> {
                    viewModel.setDraftText("")
                    showNewChatDialog = true
                }

                SlashCommandAction.SEND_LITERAL -> {
                    viewModel.sendSlashCommandLiteral(spec.templateText.ifBlank { spec.command })
                }

                SlashCommandAction.INSERT_TEMPLATE -> {
                    viewModel.setDraftText(spec.templateText)
                    focusTrigger += 1
                }

                SlashCommandAction.OPEN_USAGE -> {
                    viewModel.setDraftText("")
                    keyboard?.hide()
                    viewModel.refreshAgentUsage(force = true)
                    if (onOpenAgentSettings != null) {
                        onOpenAgentSettings()
                    } else {
                        viewModel.sendSlashCommandLiteral("/usage")
                    }
                }

                SlashCommandAction.SWITCH_CLAUDE -> {
                    viewModel.quickSwitchEngine(ChatEngines.CLAUDE)
                }

                SlashCommandAction.SWITCH_GEMINI -> {
                    viewModel.quickSwitchEngine(ChatEngines.GEMINI)
                }

                SlashCommandAction.SWITCH_KIRO -> {
                    viewModel.quickSwitchEngine(ChatEngines.KIRO)
                }

                SlashCommandAction.SWITCH_CODEX -> {
                    viewModel.quickSwitchEngine(ChatEngines.CODEX)
                }

                SlashCommandAction.OPEN_SEARCH -> {
                    viewModel.setDraftText("")
                    viewModel.openSearch()
                }

                SlashCommandAction.STOP_GENERATION -> {
                    viewModel.setDraftText("")
                    viewModel.stopGeneration()
                }

                SlashCommandAction.STASH_DRAFT -> {
                    viewModel.setDraftText("")
                    viewModel.notifyCopied("Type a draft first, then tap Stash")
                }
            }
        }
    }

    // Single top-level Row keeps the conversation pane at a stable composition slot across
    // resize/DeX transitions so LazyColumn scroll position and composer state always survive.
    Row(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)
            .imePadding(),
    ) {
        if (useTwoPane) {
            ChatHistorySidebar(
                sessions = sessions,
                selectedSessionId = selectedSessionId ?: sessions.firstOrNull { it.isCurrent }?.id,
                engine = state.engine,
                hasMore = state.hasMore,
                loadingOlder = state.loadingOlder,
                resetting = state.resetting,
                onSelectSession = { session ->
                    selectedSessionId = session.id
                    scope.launch {
                        if (session.isCurrent) {
                            scrollToAbsoluteBottom(animated = true, manual = true)
                        } else {
                            val offset = if (state.hasMore) 1 else 0
                            val target = (session.firstListIndex + offset).coerceAtLeast(0)
                            listState.animateScrollToItem(target)
                        }
                    }
                },
                onNewChat = { showNewChatDialog = true },
                onLoadOlder = viewModel::loadOlderMessages,
                modifier = Modifier
                    .width(sidebarWidthDp)
                    .fillMaxHeight(),
            )
            VerticalDivider(
                modifier = Modifier.fillMaxHeight(),
                thickness = 0.5.dp,
                color = colors.hairline,
            )
        }

        // Full-bleed conversation pane with DeX drag-and-drop support and centered max reading width
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(colors.bg)
                .dragAndDropTarget(
                    shouldStartDragAndDrop = { event ->
                        val mimes = event.mimeTypes()
                        mimes.isNotEmpty() || event.toAndroidDragEvent().clipDescription != null
                    },
                    target = dropTarget,
                ),
        ) {
            val paneWidthDp = maxWidth.value.toInt()
            val chatSidePad = remember(paneWidthDp, windowInfo.widthClass) {
                val cap = if (windowInfo.isCompact) null else 860
                AdaptiveLayoutMetrics.centeredHorizontalPaddingDp(
                    availableWidthDp = paneWidthDp,
                    maxContentWidthDp = cap,
                    minPaddingDp = 18,
                ).dp
            }
            val composerMaxWidth = if (windowInfo.isCompact) maxWidth else minOf(maxWidth, 860.dp)

            when {
                state.loadingInitial && listItems.isEmpty() -> {
                    ChatSkeletonPlaceholder(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = composerMaxWidth)
                            .padding(
                                top = statusBarTop + topOverlayBarHeight,
                                bottom = composerHeightDp,
                            ),
                    )
                }

                listItems.isEmpty() -> {
                    ChatEmptyState(
                        engine = state.engine,
                        modifier = Modifier.padding(
                            top = statusBarTop + topOverlayBarHeight,
                            bottom = composerHeightDp,
                        ),
                    )
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(
                            start = chatSidePad,
                            end = chatSidePad,
                            top = statusBarTop + 56.dp,
                            bottom = (composerHeightDp - 4.dp).coerceAtLeast(0.dp) + if (hasFloatingAttachments) 76.dp else 0.dp,
                        ),
                        verticalArrangement = Arrangement.Top,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (state.hasMore) {
                            item(key = "__load_earlier__", contentType = "load_earlier") {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 14.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(colors.surfaceRaised)
                                            .pcHoverHighlight(enabled = !state.loadingOlder)
                                            .clickable(enabled = !state.loadingOlder) {
                                                viewModel.loadOlderMessages()
                                            }
                                            .padding(horizontal = 14.dp, vertical = 7.dp),
                                    ) {
                                        if (state.loadingOlder) {
                                            CircularProgressIndicator(
                                                color = colors.accent,
                                                strokeWidth = 2.dp,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                        Text(
                                            text = if (state.loadingOlder) "Loading…" else "Load earlier",
                                            color = colors.text,
                                            style = type.caption.copy(fontWeight = FontWeight.Medium),
                                        )
                                    }
                                }
                            }
                        }

                        itemsIndexed(
                            items = listItems,
                            key = { _, item -> ChatLogic.getChatMessageKey(item) },
                            contentType = { _, item ->
                                when {
                                    item.isSystem -> "system"
                                    item.isPending -> "pending"
                                    item.isUser -> "user"
                                    item.isError -> "assistant_error"
                                    else -> "assistant"
                                }
                            },
                        ) { index, item ->
                            val canRetry = item.isAssistant &&
                                item.isError &&
                                ChatLogic.findPrecedingUserMessage(listItems, index) != null
                            val isQueued = state.running && item.isUser && (item.queued || item.id in state.queuedIds)
                            val canSteer = ChatLogic.canSteerQueuedMessage(
                                if (isQueued && !item.queued) item.copy(queued = true) else item,
                                state.running,
                            )
                            val canOpenActions = item.canOpenActions
                            val itemPreviewUrl = remember(item.role, item.status, item.text) {
                                if (!item.isSystem && !item.isPending && !item.isStreaming && !item.isError) {
                                    ChatMarkdownCache.previewUrl(item.text)
                                } else {
                                    null
                                }
                            }
                            val itemT3Links = remember(item.role, item.status, item.text) {
                                if (!item.isSystem && !item.isPending && !item.isStreaming && !item.isError) {
                                    ChatMarkdownCache.t3ThreadLinks(item.text)
                                } else {
                                    emptyList()
                                }
                            }
                            val itemT3Peeks = if (itemT3Links.isEmpty()) {
                                emptyMap()
                            } else {
                                remember(itemT3Links, state.t3ThreadPeeks) {
                                    buildMap {
                                        for ((_, url) in itemT3Links) {
                                            val tid = ChatLogic.extractT3ThreadId(url)
                                            if (tid != null && state.t3ThreadPeeks.containsKey(tid)) {
                                                put(tid, state.t3ThreadPeeks[tid])
                                            }
                                        }
                                    }
                                }
                            }
                            val itemLinkPreview = if (itemPreviewUrl != null) state.linkPreviews[itemPreviewUrl] else null

                            val showNewDividerAfter = state.newDividerAfterMessageId != null &&
                                state.newDividerAfterMessageId == item.id &&
                                index < listItems.lastIndex
                            val itemKey = ChatLogic.getChatMessageKey(item)
                            val animateEntrance = remember(itemKey) {
                                item.isUser && !reducedMotion && entranceTracker.claimEntrance(itemKey)
                            }
                            val itemHighlightTrigger = if (highlightedMessageId == item.id) highlightNonce else 0
                            val groupInfo = ChatMessageGrouping.groupInfoAt(
                                messages = listItems,
                                index = index,
                                newDividerAfterMessageId = state.newDividerAfterMessageId,
                            )

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = groupInfo.topSpacingDp.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .onSecondaryClick(enabled = canOpenActions) { offset ->
                                            keyboard?.hide()
                                            contextMenuAnchor = offset
                                            contextMenuMsgId = item.id
                                        },
                                ) {
                                    CompositionLocalProvider(LocalChatFileController provides fileController) {
                                    ChatMessageItem(
                                        msg = item,
                                        canRetry = canRetry,
                                        isQueued = isQueued,
                                        canSteer = canSteer,
                                        linkPreview = itemLinkPreview,
                                        resolveAttachmentSource = resolveAttachmentSource,
                                        onRequestLinkPreview = viewModel::requestLinkPreview,
                                        onOpenUrl = openUrl,
                                        onLongPress = onItemLongPress,
                                        onReply = onItemReply,
                                        onCopyCode = onItemCopyCode,
                                        onRetry = onItemRetry,
                                        onSteer = onItemSteer,
                                        onPressReplyQuote = onItemPressReplyQuote,
                                        onPressImage = onItemPressImage,
                                        onOpenJob = onOpenJob,
                                        onToggleActivityExpand = onItemToggleActivityExpand,
                                        onStreamingRevealGrow = if (item.isAssistant && !item.isPending && !item.isError) {
                                            onItemStreamingRevealGrow
                                        } else {
                                            null
                                        },
                                        t3ThreadPeeks = itemT3Peeks,
                                        onRequestT3ThreadPeek = viewModel::requestT3ThreadPeek,
                                        onPeekT3Thread = onItemPeekT3Thread.takeUnless { isMember },
                                        onNotify = onItemNotify,
                                        isLatestAssistant = item.id == latestCompletedAssistantId,
                                        onApprovePlan = viewModel::approveProposedPlan,
                                        onPlanFeedback = viewModel::givePlanFeedback,
                                        searchQuery = activeSearchQuery,
                                        isActiveSearchMatch = state.searchActive && state.activeSearchMessageId == item.id,
                                        showStreamingCursor = ChatLogic.showStreamingCursor(item, state.busyKind),
                                        activityPhase = state.activityPhase,
                                        busyKind = if (item.isPending) state.busyKind else null,
                                        busyReason = if (item.isPending) state.busyReason else null,
                                        busySince = if (item.isPending) state.busySince else null,
                                        backgroundTasks = if (item.isPending) state.backgroundTasks else emptyList(),
                                        precomputedPreviewUrl = itemPreviewUrl,
                                        hasPrecomputedPreviewUrl = true,
                                        precomputedT3Links = itemT3Links,
                                        activeBackgroundThreadIds = activeBackgroundThreadIds,
                                        animateEntrance = animateEntrance,
                                        highlightTrigger = itemHighlightTrigger,
                                        groupedWithPrevious = groupInfo.groupedWithPrevious,
                                        groupedWithNext = groupInfo.groupedWithNext,
                                    )
                                    }

                                if (contextMenuMsgId == item.id) {
                                    val copyText = remember(item) { (item.text.ifBlank { item.error.orEmpty() }).trim() }
                                    val metaLabel = remember(item) {
                                        when {
                                            item.isUser -> "You"
                                            item.isError -> "${ChatLogic.formatEngineLabel(item.engine)} · Error"
                                            else -> ChatLogic.formatEngineLabel(item.engine)
                                        }
                                    }
                                    val timeStr = remember(item.createdAt) { ChatLogic.formatChatTime(item.createdAt) }
                                    PcContextDropdownMenu(
                                        expanded = true,
                                        onDismissRequest = { contextMenuMsgId = null },
                                        anchorOffset = contextMenuAnchor,
                                        headerTitle = if (timeStr.isNotEmpty()) "$metaLabel · $timeStr" else metaLabel,
                                        headerSubtitle = ChatLogic.formatMessagePreview(item).takeIf { it.isNotBlank() },
                                    ) {
                                        if (item.canReact) {
                                            ChatReactionBar(
                                                active = item.reactions,
                                                onPick = { emoji ->
                                                    contextMenuMsgId = null
                                                    viewModel.toggleReaction(item, emoji)
                                                },
                                                trackColor = colors.surface,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            )
                                        }
                                        PcContextMenuItem(
                                            label = "Reply",
                                            icon = Icons.Rounded.Reply,
                                            iconTint = colors.accent,
                                            onClick = {
                                                contextMenuMsgId = null
                                                viewModel.startReply(item)
                                            },
                                        )
                                        if (item.isUser) {
                                            PcContextMenuItem(
                                                label = "Edit & resend",
                                                icon = Icons.Rounded.Edit,
                                                iconTint = colors.accent,
                                                onClick = {
                                                    contextMenuMsgId = null
                                                    viewModel.startEditMessage(item)
                                                },
                                            )
                                            PcContextMenuItem(
                                                label = "Resend",
                                                icon = Icons.Rounded.Refresh,
                                                enabled = !state.sending,
                                                onClick = {
                                                    contextMenuMsgId = null
                                                    viewModel.resendMessage(item)
                                                },
                                            )
                                        }
                                        if (canRetry) {
                                            PcContextMenuItem(
                                                label = "Retry",
                                                icon = Icons.Rounded.Refresh,
                                                iconTint = colors.accent,
                                                enabled = !state.sending,
                                                onClick = {
                                                    contextMenuMsgId = null
                                                    viewModel.retryAssistantError(item)
                                                },
                                            )
                                        }
                                        if (copyText.isNotEmpty()) {
                                            PcContextMenuItem(
                                                label = "Select text",
                                                icon = Icons.Rounded.SelectAll,
                                                iconTint = colors.accent,
                                                onClick = {
                                                    contextMenuMsgId = null
                                                    selectTextMsg = item
                                                },
                                            )
                                            PcContextMenuItem(
                                                label = "Copy",
                                                icon = Icons.Rounded.ContentCopy,
                                                onClick = {
                                                    contextMenuMsgId = null
                                                    copyToClipboard(copyText)
                                                },
                                            )
                                        }
                                        if (item.canDelete) {
                                            PcContextMenuItem(
                                                label = "Delete",
                                                icon = Icons.Rounded.DeleteOutline,
                                                danger = true,
                                                onClick = {
                                                    contextMenuMsgId = null
                                                    deleteTargetId = item.id
                                                },
                                            )
                                        }
                                    }
                                }
                                }
                                if (showNewDividerAfter) {
                                    NewMessagesDivider(modifier = Modifier.padding(top = 10.dp))
                                }
                            }
                        }

                        item(key = "bottom_anchor", contentType = "bottom_anchor") {
                            Spacer(modifier = Modifier.height(14.dp))
                        }
                    }
                }
            }

            // Solid status-bar band fading cleanly over 28dp below it so messages dissolve smoothly
            PcStatusBarScrim(
                color = colors.bg,
                fadeHeight = 28.dp,
                modifier = Modifier.align(Alignment.TopCenter),
            )

            // Top floating overlay below the status bar: search bar OR status pill + Search / New chat buttons
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .height(if (state.searchActive) 50.dp else topOverlayBarHeight)
                    .padding(horizontal = 14.dp),
            ) {
                if (state.searchActive) {
                    ChatSearchBar(
                        query = state.searchQuery,
                        matchIndex = state.activeSearchHitIndex,
                        totalMatches = state.searchHits.size,
                        busy = state.searchingServer || state.jumpingToSearchHit,
                        onQueryChange = viewModel::onSearchQueryChanged,
                        onPrevious = { viewModel.navigateSearchMatch(-1) },
                        onNext = { viewModel.navigateSearchMatch(1) },
                        onClose = {
                            keyboard?.hide()
                            viewModel.closeSearch()
                        },
                        modifier = Modifier
                            .align(Alignment.Center)
                            .widthIn(max = composerMaxWidth)
                            .fillMaxWidth(),
                    )
                } else {
                    val headerEnd = 96.dp + (if (turnCount >= 2) 60.dp else 0.dp) +
                        (if (threadsPill != null) 54.dp else 0.dp)
                    val errMsg = state.error?.takeIf { it.isNotBlank() }
                    val rawOffline = errMsg == null && !state.sseConnected && !state.loadingInitial
                    var showOfflinePill by remember { mutableStateOf(false) }
                    LaunchedEffect(rawOffline) {
                        if (rawOffline) {
                            delay(1_200L)
                            showOfflinePill = true
                        } else {
                            showOfflinePill = false
                        }
                    }

                    PcAnimatedVisibility(
                        visible = errMsg != null || showOfflinePill,
                        enter = fadeIn(tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut)),
                        exit = fadeOut(tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn)),
                        label = "chatTopStatusPill",
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(start = 12.dp, end = headerEnd),
                    ) {
                        if (errMsg != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.badSoft)
                                    .border(0.5.dp, colors.bad.copy(alpha = 0.4f), RoundedCornerShape(999.dp))
                                    .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = colors.bad,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = errMsg,
                                    color = colors.bad,
                                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .pcHoverHighlight()
                                        .clickable { viewModel.dismissError() },
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Dismiss error",
                                        tint = colors.bad,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        } else if (showOfflinePill) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.surfaceRaised.copy(alpha = 0.92f))
                                    .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                                    .pcHoverHighlight()
                                    .clickable(onClickLabel = "Reconnect now") {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        viewModel.reconnectNow()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                PcStatusDot(color = colors.warn, size = 6.dp)
                                Text(
                                    text = "Reconnecting…",
                                    color = colors.textDim,
                                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                                )
                            }
                        }
                    }

                    if (errMsg == null && !showOfflinePill && state.captainStatus != null) {
                        Text(
                            text = state.captainStatus.orEmpty(),
                            color = colors.textDim,
                            style = type.caption,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .padding(end = headerEnd)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.surface)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }

                    // Floating Turn-Jump Minimap + Search + New chat buttons cleanly seated inside the top-right scrim
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.align(Alignment.CenterEnd),
                    ) {
                        if (threadsPill != null) {
                            BackgroundThreadsPill(threadsPill) {
                                keyboard?.hide()
                                showBackgroundThreads = true
                            }
                        }
                        if (turnCount >= 2) {
                            TimelineMinimapPill(
                                turnCount = turnCount,
                                onClick = {
                                    keyboard?.hide()
                                    showMinimap = true
                                },
                                modifier = Modifier.padding(end = 2.dp),
                            )
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .pcHoverHighlight()
                                .clickable { viewModel.openSearch() },
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(colors.surfaceRaised.copy(alpha = 0.92f))
                                    .border(0.5.dp, colors.hairline, CircleShape),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = "Search messages",
                                    tint = colors.textDim,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(44.dp)
                                .alpha(if (state.resetting) 0.5f else 1f)
                                .clip(CircleShape)
                                .pcHoverHighlight(enabled = !state.resetting)
                                .clickable(enabled = !state.resetting) { showNewChatDialog = true },
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(colors.surfaceRaised.copy(alpha = 0.92f))
                                    .border(0.5.dp, colors.hairline, CircleShape),
                            ) {
                                if (state.resetting) {
                                    CircularProgressIndicator(
                                        color = colors.text,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(14.dp),
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.EditNote,
                                        contentDescription = "New conversation",
                                        tint = colors.textDim,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Floating transparent attachment preview strip sliding smoothly up from behind the composer
            var lastPendingAttachments by remember { mutableStateOf(state.pendingAttachments) }
            var lastUploadingCount by remember { mutableIntStateOf(state.uploadingCount) }
            if (hasFloatingAttachments) {
                lastPendingAttachments = state.pendingAttachments
                lastUploadingCount = state.uploadingCount
            }
            PcAnimatedVisibility(
                visible = hasFloatingAttachments,
                enter = slideInVertically(
                    animationSpec = PcMotion.springGentle(),
                    initialOffsetY = { (it * 0.70f).roundToInt() },
                ) + fadeIn(
                    animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
                ),
                exit = slideOutVertically(
                    animationSpec = PcMotion.springGentle(),
                    targetOffsetY = { (it * 0.70f).roundToInt() },
                ) + fadeOut(
                    animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
                ),
                label = "chatPendingAttachmentsOverlay",
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = composerMaxWidth)
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, bottom = overlayClearance),
            ) {
                PendingAttachmentsOverlay(
                    pendingAttachments = lastPendingAttachments,
                    uploadingCount = lastUploadingCount,
                    resolveAttachmentSource = resolveAttachmentSource,
                    onPressImage = { img ->
                        keyboard?.hide()
                        previewImage = img
                    },
                    onRemoveAttachment = viewModel::removeAttachment,
                    onAnnotateImage = { att ->
                        keyboard?.hide()
                        annotatingAttachment = att
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Floating jump-to-bottom FAB with spring-in/out & static unread/streaming dot
            val showJumpPill = !isNearBottom && listItems.isNotEmpty()
            val hasUnreadBadge = state.unreadCount > 0
            val showUnreadBreathing = hasUnreadBadge || hasUnreadStreamActivity
            val jumpPillInteraction = remember { MutableInteractionSource() }
            val jumpPillBg by animateColorAsState(
                targetValue = if (hasUnreadBadge) colors.accent else colors.surfaceRaised,
                animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                label = "chatJumpPillBg",
            )
            val jumpPillBorder by animateColorAsState(
                targetValue = when {
                    hasUnreadBadge -> colors.accent
                    hasUnreadStreamActivity -> colors.accent.copy(alpha = 0.55f)
                    else -> colors.hairline
                },
                animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                label = "chatJumpPillBorder",
            )
            val jumpPillIconTint by animateColorAsState(
                targetValue = if (hasUnreadBadge) colors.onAccent else colors.text,
                animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                label = "chatJumpPillTint",
            )
            PcAnimatedVisibility(
                visible = showJumpPill,
                enter = fadeIn(
                    animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut),
                ) + scaleIn(
                    initialScale = 0.82f,
                    animationSpec = PcMotion.SpringSnappy,
                ) + slideInVertically(
                    animationSpec = PcMotion.springSnappy(),
                    initialOffsetY = { (it * 0.35f).roundToInt() },
                ),
                exit = fadeOut(
                    animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
                ) + scaleOut(
                    targetScale = 0.84f,
                    animationSpec = PcMotion.SpringSnappy,
                ) + slideOutVertically(
                    animationSpec = PcMotion.springSnappy(),
                    targetOffsetY = { (it * 0.35f).roundToInt() },
                ),
                label = "chatJumpToBottomFab",
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(
                        end = if (windowInfo.isCompact) 16.dp else chatSidePad,
                        bottom = overlayClearance + if (hasFloatingAttachments) 72.dp else 4.dp,
                    ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .pcPressScale(interactionSource = jumpPillInteraction, pressedScale = 0.94f)
                        .animateContentSize(animationSpec = PcMotion.snappySpec(reducedMotion))
                        .clip(RoundedCornerShape(999.dp))
                        .background(jumpPillBg)
                        .border(
                            width = if (showUnreadBreathing) 0.75.dp else 0.5.dp,
                            color = jumpPillBorder,
                            shape = RoundedCornerShape(999.dp),
                        )
                        .pcHoverHighlight()
                        .clickable(
                            interactionSource = jumpPillInteraction,
                            indication = ripple(),
                        ) {
                            if (!isManualJumpingToBottom) {
                                hasUnreadStreamActivity = false
                                viewModel.onNearBottomChanged(true)
                                scope.launch {
                                    scrollToAbsoluteBottom(animated = true, manual = true)
                                }
                            }
                        }
                        .padding(
                            horizontal = if (showUnreadBreathing) 12.dp else 9.dp,
                            vertical = 9.dp,
                        ),
                ) {
                    // The count badge already signals unread; only show a small static dot for
                    // unseen streaming activity with no count.
                    if (showUnreadBreathing && !hasUnreadBadge) {
                        PcStatusDot(color = colors.accent, size = 6.dp)
                    }
                    if (hasUnreadBadge) {
                        RollingNumberText(
                            text = "${state.unreadCount}",
                            color = colors.onAccent,
                            style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                            label = "chatUnreadBadgeCount",
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "Jump to latest message",
                        tint = jumpPillIconTint,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Transient Copy / Save toast pill
            PcBannerVisibility(
                visible = toastText != null,
                floatingBottom = true,
                label = "chatToastPill",
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = overlayClearance + if (hasFloatingAttachments) 72.dp else 4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = toastText ?: lastToastText,
                        color = colors.text,
                        style = type.caption.copy(fontWeight = FontWeight.Medium),
                    )
                }
            }

            // Translucent floating Composer pill overlaid at the bottom with soft gradient fade
            ChatComposer(
                draftState = viewModel.draftState,
                engine = state.engine,
                modelChipLabel = state.modelChipLabel,
                running = state.running,
                canSteerOrQueue = state.canQueueMessages,
                busySendMode = state.busySendMode,
                sending = state.sending,
                pendingAttachmentsCount = state.pendingAttachments.size,
                pendingJobAttachments = state.pendingJobAttachments,
                uploadingCount = state.uploadingCount,
                replyTo = state.replyTo,
                quotedCitations = state.quotedCitations,
                editingState = state.editingState,
                editingQueued = state.editingQueuedMessageId != null,
                focusTrigger = focusTrigger,
                onSend = onComposerSend,
                onStopGeneration = viewModel::stopGeneration,
                onOpenModelPicker = onComposerOpenModelPicker,
                onPrewarm = viewModel::triggerPrewarm,
                onPickFiles = viewModel::uploadFiles,
                onRemoveJobAttachment = viewModel::removeJobAttachment,
                onOpenJobAttachment = onOpenJob,
                onOpenJobPicker = if (jobsRepository != null) {
                    {
                        keyboard?.hide()
                        showJobPicker = true
                    }
                } else {
                    null
                },
                onCancelReply = viewModel::cancelReply,
                onRemoveCitation = viewModel::removeQuotedCitation,
                onCancelEdit = viewModel::cancelEdit,
                onError = onItemNotify,
                activeQuota = if (isMember) null else state.activeQuota,
                showQuotaBanner = !isMember && state.showQuotaSwitchBanner,
                stashedDrafts = state.stashedDrafts,
                pendingQuestion = state.visiblePendingQuestion,
                pendingSecret = state.visibleSecretRequest,
                dismissedQuestion = state.dismissedPendingQuestion,
                pendingInputCount = state.visiblePendingInputs.size,
                submittingRequestIds = state.submittingRequestIds,
                queuedRuns = state.displayQueuedRuns,
                queueBusyIds = state.queueBusyIds,
                onOpenQuotaDetails = onComposerOpenQuotaDetails,
                onSwitchSuggestedQuota = viewModel::applySuggestedInstanceSwitch,
                onDismissQuotaBanner = viewModel::dismissQuotaBanner,
                onStashDraft = viewModel::stashCurrentDraft,
                onRestoreStash = viewModel::restoreStashedDraft,
                onDeleteStash = viewModel::deleteStashedDraft,
                onSelectSlashCommand = onComposerSelectSlashCommand,
                onSubmitPendingQuestion = viewModel::respondToPendingRequest,
                onSubmitSecretRequest = viewModel::submitSecretRequest,
                onDismissPendingRequest = viewModel::dismissPendingRequest,
                onReopenPendingRequest = viewModel::reopenPendingRequest,
                onEditQueuedRun = viewModel::editQueuedRun,
                onCancelQueuedRun = viewModel::cancelQueuedRun,
                onSteerQueuedRun = viewModel::steerQueuedRun,
                browserHandoff = visibleBrowserHandoff,
                browserHandoffCount = state.browserHandoffs.size,
                browserHandoffBusy = visibleBrowserHandoff?.id?.let { it in state.handoffActionBusyIds } == true,
                browserHandoffPreview = visibleBrowserHandoff?.id?.let { handoffPreviews[it] },
                onTakeBrowserHandoffControl = { ho ->
                    keyboard?.hide()
                    viewModel.openBrowserHandoff(ho.id)
                },
                onCancelBrowserHandoff = { ho ->
                    viewModel.completeBrowserHandoff(ho.id, "cancelled")
                },
                isMember = isMember,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = composerMaxWidth)
                    .onSizeChanged { size ->
                        composerHeightDp = with(density) { size.height.toDp() }
                    },
            )

            // Drag-and-drop overlay indicator (DeX / multi-window file & image drop)
            PcAnimatedVisibility(
                visible = isDragTargetOver,
                enter = fadeIn(tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut)),
                exit = fadeOut(tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn)),
                label = "chatDragTargetOverlay",
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(20.dp))
                        .background(colors.surface.copy(alpha = 0.94f))
                        .border(1.5.dp, colors.accent, RoundedCornerShape(20.dp)),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(52.dp)
                                .clip(CircleShape)
                                .background(colors.accentSoft),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FileUpload,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Text(
                            text = "Drop files or images to attach",
                            color = colors.text,
                            style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                        )
                        Text(
                            text = "Up to $MAX_ATTACHMENTS attachments per message",
                            color = colors.textDim,
                            style = type.caption,
                        )
                    }
                }
            }
        }
    }

    // Unified Model & Effort Picker Sheet
    if (showModelPicker && !isMember) {
        AgentModelPickerSheet(
            engine = state.engine,
            settings = state.agentSettings,
            loading = state.settingsLoading,
            loadError = state.settingsError,
            applying = state.applyingModel,
            applyError = state.applyModelError,
            onRetryLoad = { viewModel.refreshAgentSettings(force = true) },
            onApply = viewModel::applyModelSelection,
            onOpenAgentSettings = onOpenAgentSettings,
            onDismiss = { showModelPicker = false },
        )
    }

    // New conversation confirmation dialog
    if (showNewChatDialog) {
        PcConfirmDialog(
            title = "New conversation",
            message = if (isMember) {
                "Start a fresh chat?"
            } else {
                "Start a fresh ${ChatLogic.formatEngineLabel(state.engine)} session?"
            },
            confirmLabel = "New",
            dismissLabel = "Cancel",
            onConfirm = {
                showNewChatDialog = false
                viewModel.startNewChat()
            },
            onDismiss = { showNewChatDialog = false },
        )
    }

    deleteTargetId?.let { id ->
        state.messages.firstOrNull { it.id == id && it.canDelete }?.let { target ->
            PcConfirmDialog(
                title = "Delete message?",
                message = "This removes the message from chat history and deletes files used only here.",
                confirmLabel = "Delete",
                confirmVariant = PcButtonVariant.Danger,
                onConfirm = {
                    deleteTargetId = null
                    viewModel.deleteMessage(target)
                },
                onDismiss = { deleteTargetId = null },
            )
        }
    }

    // Message Long-Press Actions Sheet
    actionSheetMsg?.takeUnless { it.id in state.deletedIds }?.let { target ->
        val preview = remember(target) { ChatLogic.formatMessagePreview(target) }
        val timeStr = remember(target.createdAt) { ChatLogic.formatChatTime(target.createdAt) }
        val metaLabel = remember(target) {
            when {
                target.isUser -> "You"
                target.isError -> "${ChatLogic.formatEngineLabel(target.engine)} · Error"
                else -> ChatLogic.formatEngineLabel(target.engine)
            }
        }
        val copyText = remember(target) { (target.text.ifBlank { target.error.orEmpty() }).trim() }
        val canRetryTarget = remember(target, state.messages) {
            if (!target.isAssistant || !target.isError) false
            else {
                val idx = state.messages.indexOfFirst { it.id == target.id }
                idx >= 0 && ChatLogic.findPrecedingUserMessage(state.messages, idx) != null
            }
        }

        PcBottomSheet(
            onDismissRequest = { actionSheetMsg = null },
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 18.dp),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                // Message preview header (Markdown stripped for clean plain-text preview)
                Column(
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.surfaceRaised)
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                ) {
                    Text(
                        text = if (timeStr.isNotEmpty()) "$metaLabel · $timeStr" else metaLabel,
                        style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                        color = if (target.isError) colors.bad else colors.textDim,
                    )
                    if (preview.isNotBlank()) {
                        Text(
                            text = preview,
                            color = colors.text,
                            style = type.body,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                val liveTarget = state.messages.firstOrNull { it.id == target.id } ?: target
                if (liveTarget.canReact) {
                    ChatReactionBar(
                        active = liveTarget.reactions,
                        onPick = { emoji ->
                            actionSheetMsg = null
                            viewModel.toggleReaction(liveTarget, emoji)
                        },
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }

                Spacer(Modifier.height(4.dp))

                MessageActionRow(
                    icon = Icons.Rounded.Reply,
                    iconTint = colors.accent,
                    title = "Reply",
                    subtitle = "Quote this message in your reply",
                    onClick = {
                        actionSheetMsg = null
                        viewModel.startReply(target)
                    },
                )

                if (target.isUser) {
                    val isTargetQueued = !target.optimistic && (target.queued || target.id in state.queuedIds)
                    MessageActionRow(
                        icon = Icons.Rounded.Edit,
                        iconTint = colors.accent,
                        title = "Edit & resend",
                        subtitle = if (isTargetQueued) {
                            "Replace this queued message in composer"
                        } else {
                            "Modify in composer before sending"
                        },
                        onClick = {
                            actionSheetMsg = null
                            viewModel.startEditMessage(target)
                        },
                    )
                    MessageActionRow(
                        icon = Icons.Rounded.Refresh,
                        iconTint = colors.textDim,
                        title = "Resend",
                        subtitle = "Send again immediately",
                        enabled = !state.sending,
                        onClick = {
                            actionSheetMsg = null
                            viewModel.resendMessage(target)
                        },
                    )
                }

                if (canRetryTarget) {
                    MessageActionRow(
                        icon = Icons.Rounded.Refresh,
                        iconTint = colors.accent,
                        title = "Retry",
                        subtitle = "Resend your previous message",
                        enabled = !state.sending,
                        onClick = {
                            actionSheetMsg = null
                            viewModel.retryAssistantError(target)
                        },
                    )
                }

                if (copyText.isNotEmpty()) {
                    MessageActionRow(
                        icon = Icons.Rounded.SelectAll,
                        iconTint = colors.accent,
                        title = "Select text",
                        subtitle = "Highlight and copy part of this message",
                        onClick = {
                            actionSheetMsg = null
                            selectTextMsg = target
                        },
                    )
                    MessageActionRow(
                        icon = Icons.Rounded.ContentCopy,
                        iconTint = colors.textDim,
                        title = "Copy",
                        subtitle = if (target.isError) "Copy error details" else "Copy message text",
                        onClick = {
                            actionSheetMsg = null
                            copyToClipboard(copyText)
                        },
                    )
                }
                if (target.canDelete) {
                    MessageActionRow(
                        icon = Icons.Rounded.DeleteOutline,
                        iconTint = colors.bad,
                        title = "Delete",
                        subtitle = "Remove from chat history",
                        onClick = {
                            actionSheetMsg = null
                            deleteTargetId = target.id
                        },
                    )
                }
            }
        }
    }

    // Partial text selection dialog (with Select-to-Quote citation chips)
    selectTextMsg?.takeUnless { it.id in state.deletedIds }?.let { target ->
        MessageSelectTextDialog(
            msg = target,
            onCopyAll = { txt -> copyToClipboard(txt) },
            onQuoteInReply = { quotedMsg, excerpt ->
                viewModel.addQuotedCitation(quotedMsg, excerpt)
                viewModel.notifyCopied("Quoted in reply")
            },
            onDismiss = { selectTextMsg = null },
        )
    }

    // Turn-Jump Minimap bottom sheet (lazy extraction only while sheet is open)
    if (showMinimap && turnCount > 0) {
        val turnJumpItems = remember(listItems) { ChatLogic.extractTurnJumpItems(listItems) }
        if (turnJumpItems.isNotEmpty()) {
            val visibleListIndex = (listState.firstVisibleItemIndex - if (state.hasMore) 1 else 0).coerceAtLeast(0)
            TimelineMinimapSheet(
                turns = turnJumpItems,
                currentVisibleListIndex = visibleListIndex,
                onJumpToTurn = { turn ->
                    jumpScrollJob?.cancel()
                    jumpScrollJob = scope.launch {
                        val cur = viewModel.uiState.value
                        val targetId = cur.listItems.getOrNull(turn.listIndex)?.id
                        val lazyIdx = turn.listIndex + if (cur.hasMore) 1 else 0
                        if (reducedMotion) {
                            listState.scrollToItem(lazyIdx)
                        } else {
                            listState.animateScrollToItem(lazyIdx)
                        }
                        if (targetId != null) {
                            triggerMessageHighlight(targetId)
                        }
                    }
                },
                onDismiss = { showMinimap = false },
            )
        }
    }

    if (showBackgroundThreads && !isMember) {
        BackgroundThreadsSheet(
            state = state,
            viewModel = viewModel,
            onDismiss = { showBackgroundThreads = false },
            onInput = {
                showBackgroundThreads = false
                // Pending cards live in the fixed composer, just below the last chat item.
                scope.launch { scrollToAbsoluteBottom(animated = true, manual = true) }
            },
            onFullPeek = {
                showBackgroundThreads = false
                onItemPeekT3Thread(it)
            },
            onOpen = openUrl,
        )
    }

    // Live T3 Coding Thread Peek bottom sheet
    peekTarget?.let { target ->
        val peekData = state.t3ThreadPeeks[target.threadId]
        val isLoadingPeek = target.threadId in state.t3ThreadPeekLoading
        LiveThreadPeekSheet(
            target = target,
            peek = peekData,
            loading = isLoadingPeek,
            onRefresh = { viewModel.requestT3ThreadPeek(target.threadId, force = true) },
            onOpenInT3 = { openUrl(target.url) },
            onDismiss = { peekTarget = null },
        )
    }

    // Fullscreen Media3 chat video player
    fileController.playingVideo?.let { video ->
        key(video.id) {
            val src = remember(video.url, activeTransport) { viewModel.resolveAttachmentSource(video.url) }
            ChatVideoPlayerDialog(
                video = video,
                source = src,
                resolveSource = viewModel::resolveAttachmentSource,
                resolveCloudflareFallback = viewModel::resolveCloudflareAttachmentSource,
                onReportTailscaleFailure = viewModel::reportTailscaleStreamingFailure,
                controller = fileController,
                onDismiss = { fileController.closeVideo() },
            )
        }
    }

    previewImage?.let { img ->
        val src = remember(img.url) { viewModel.resolveAttachmentSource(img.url) }
        ImageViewerDialog(
            image = img,
            source = src,
            onDismiss = { previewImage = null },
            onOpenExternalUrl = openUrl,
            onMessage = { msg -> viewModel.notifyCopied(msg) },
        )
    }

    // Full-screen Compose Canvas ImageAnnotatorDialog for pending screenshot attachments
    annotatingAttachment?.let { att ->
        ImageAnnotatorDialog(
            attachment = att,
            loadBytes = { viewModel.downloadAttachmentBytes(att.url) },
            onSaveAnnotated = { annotatedFile ->
                annotatingAttachment = null
                viewModel.replacePendingAttachment(att.id, annotatedFile)
            },
            onDismiss = { annotatingAttachment = null },
        )
    }

    // Full-screen interactive Remote Browser Handoff sheet
    activeBrowserHandoff?.let { ho ->
        val streamFlow = remember(ho.id) { viewModel.streamBrowserHandoff(ho.id) }
        if (streamFlow != null) {
            BrowserHandoffSheet(
                session = ho,
                streamFlow = streamFlow,
                initialFrame = handoffPreviews[ho.id],
                submittingComplete = ho.id in state.handoffActionBusyIds,
                onSendInput = { events -> viewModel.sendBrowserHandoffInput(ho.id, events) },
                onComplete = { status -> viewModel.completeBrowserHandoff(ho.id, status) },
                onMinimize = viewModel::minimizeBrowserHandoff,
                onFrameCaptured = { bmp -> viewModel.updateHandoffPreview(ho.id, bmp) },
            )
        }
    }

    // Searchable "Attach Job" picker bottom sheet
    if (showJobPicker && jobsRepository != null) {
        val attachedKeys = remember(state.pendingJobAttachments) {
            state.pendingJobAttachments.mapTo(HashSet()) { it.key }
        }
        ChatJobPickerSheet(
            jobsRepository = jobsRepository,
            defaultProfile = defaultJobProfile,
            canSwitchProfiles = canSwitchJobProfiles,
            attachedJobKeys = attachedKeys,
            onAttachJob = { job ->
                viewModel.attachJob(job)
                viewModel.notifyCopied("Attached ${job.displayCompany}")
            },
            onRemoveJob = viewModel::removeJobAttachment,
            onDismiss = { showJobPicker = false },
        )
    }
}

@Composable
private fun ChatEmptyState(
    engine: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(colors.surface),
        ) {
            Icon(
                imageVector = Icons.Rounded.ChatBubbleOutline,
                contentDescription = null,
                tint = colors.textFaint,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Start a conversation",
            color = colors.text,
            style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (engine == ChatEngines.ASSISTANT) {
                "Ask anything or paste a screenshot"
            } else {
                "Ask ${ChatLogic.formatEngineLabel(engine)} anything or paste a screenshot"
            },
            color = colors.textFaint,
            style = type.caption,
        )
    }
}

@Composable
private fun ChatSkeletonPlaceholder(
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    Column(
        verticalArrangement = Arrangement.spacedBy(18.dp),
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp, vertical = 20.dp),
    ) {
        // Right user bubble placeholder
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth(0.68f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceRaised)
                    .padding(14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.85f)
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(colors.hairline),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.55f)
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(colors.hairline),
                )
            }
        }

        // Left bubbleless assistant placeholder
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(colors.surface),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.78f)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(colors.surface),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.58f)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(colors.surface),
            )
        }
    }
}

@Composable
private fun MessageActionRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 10.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surfaceRaised),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(19.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp), modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = colors.text,
                style = type.cardTitle,
            )
            Text(
                text = subtitle,
                color = colors.textFaint,
                style = type.caption,
            )
        }
    }
}

@Composable
private fun ChatHistorySidebar(
    sessions: List<ChatSessionSummary>,
    selectedSessionId: String?,
    engine: String,
    hasMore: Boolean,
    loadingOlder: Boolean,
    resetting: Boolean,
    onSelectSession: (ChatSessionSummary) -> Unit,
    onNewChat: () -> Unit,
    onLoadOlder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    Column(
        modifier = modifier
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = "History",
                    color = colors.text,
                    style = type.collapsedTitle,
                )
                Text(
                    text = ChatLogic.formatEngineLabel(engine),
                    color = colors.textFaint,
                    style = type.micro,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceRaised)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                    .pcHoverHighlight(enabled = !resetting)
                    .clickable(enabled = !resetting, onClick = onNewChat)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.EditNote,
                    contentDescription = "New conversation",
                    tint = colors.accent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "New",
                    color = colors.text,
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                )
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

        if (sessions.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "No conversations yet",
                    color = colors.textFaint,
                    style = type.caption,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(
                    items = sessions,
                    key = { it.id },
                ) { session ->
                    val isSelected = session.id == selectedSessionId
                    val timeStr = remember(session.lastTimestamp) {
                        ChatLogic.formatChatTime(session.lastTimestamp)
                    }
                    Column(
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) colors.surface else Color.Transparent)
                            .pcHoverHighlight()
                            .clickable { onSelectSession(session) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (session.isCurrent) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(colors.accent),
                                )
                            }
                            Text(
                                text = session.title,
                                color = if (isSelected) colors.text else colors.textDim,
                                style = type.body.copy(
                                    fontWeight = if (isSelected || session.isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (session.preview.isNotBlank()) {
                            Text(
                                text = session.preview,
                                color = colors.textFaint,
                                style = type.caption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val countLabel = if (session.messageCount == 1) "1 msg" else "${session.messageCount} msgs"
                            Text(
                                text = if (timeStr.isNotEmpty()) "$countLabel · $timeStr" else countLabel,
                                color = colors.textFaint,
                                style = type.micro.tabular(),
                                maxLines = 1,
                            )
                        }
                    }
                }

                if (hasMore) {
                    item(key = "sidebar_load_more") {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.surfaceRaised)
                                    .pcHoverHighlight(enabled = !loadingOlder)
                                    .clickable(enabled = !loadingOlder, onClick = onLoadOlder)
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                if (loadingOlder) {
                                    CircularProgressIndicator(
                                        color = colors.accent,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                                Text(
                                    text = if (loadingOlder) "Loading…" else "Load earlier",
                                    color = colors.textDim,
                                    style = type.micro.copy(fontWeight = FontWeight.Medium),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatSearchBar(
    query: String,
    matchIndex: Int,
    totalMatches: Int,
    busy: Boolean,
    onQueryChange: (String) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
            .height(40.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
            .padding(start = 12.dp, end = 4.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            tint = colors.textFaint,
            modifier = Modifier.size(16.dp),
        )
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp),
        ) {
            if (query.isEmpty()) {
                Text(
                    text = "Search messages…",
                    color = colors.textFaint,
                    style = type.body,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = type.body.copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        if (totalMatches > 0) onPrevious()
                    },
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
        }

        if (busy) {
            CircularProgressIndicator(
                color = colors.accent,
                strokeWidth = 1.75.dp,
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .size(13.dp),
            )
        } else if (query.isNotBlank()) {
            val counterText = if (totalMatches > 0 && matchIndex in 0 until totalMatches) {
                "${matchIndex + 1} / $totalMatches"
            } else {
                "0 / 0"
            }
            Text(
                text = counterText,
                color = if (totalMatches > 0) colors.textDim else colors.textFaint,
                style = type.caption.tabular().copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        val canStep = totalMatches > 0
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(30.dp)
                .alpha(if (canStep) 1f else 0.35f)
                .clip(CircleShape)
                .pcHoverHighlight(enabled = canStep)
                .clickable(enabled = canStep, onClick = onPrevious),
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowUp,
                contentDescription = "Previous match",
                tint = colors.text,
                modifier = Modifier.size(18.dp),
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(30.dp)
                .alpha(if (canStep) 1f else 0.35f)
                .clip(CircleShape)
                .pcHoverHighlight(enabled = canStep)
                .clickable(enabled = canStep, onClick = onNext),
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = "Next match",
                tint = colors.text,
                modifier = Modifier.size(18.dp),
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .pcHoverHighlight()
                .clickable(onClick = onClose),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close search",
                tint = colors.textDim,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}
