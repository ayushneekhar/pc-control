package com.neekhar.pccontrol.feature.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.core.ui.PcAnimatedVisibility
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlin.math.roundToInt

/**
 * Shared timing and motion constants for Wave 3 Chat micro-animations.
 */
internal object ChatMotionDefaults {
    const val MESSAGE_ENTRANCE_SLIDE_DP = 10f
    const val MESSAGE_ENTRANCE_WINDOW_MS = 2_000L
    const val MAX_BULK_ENTRANCE_ITEMS = 4
    const val JUMP_HIGHLIGHT_DURATION_MS = 600
    const val JUMP_HIGHLIGHT_REDUCED_HOLD_MS = 450L
    const val CODE_COPY_RESET_MS = 1_500L
}

/**
 * Pure-Kotlin tracker that identifies genuinely newly sent or newly arriving user bubbles so
 * they play a subtle one-shot slide-up + fade entrance, while guaranteeing:
 * - Already-loaded history (cache or initial network load) NEVER animates.
 * - Older paginated history prepended at the top NEVER animates.
 * - Scrolling offscreen and back onscreen in `LazyColumn` NEVER replays an entrance.
 * - Optimistic-to-confirmed key stability (`u:<clientId>`) NEVER replays an entrance.
 */
internal class ChatMessageEntranceTracker(
    private val entranceWindowMs: Long = ChatMotionDefaults.MESSAGE_ENTRANCE_WINDOW_MS,
) {
    private var seeded: Boolean = false
    private val knownKeys = HashSet<String>()
    private val pendingEntranceMs = HashMap<String, Long>()

    fun sync(
        items: List<ChatMessage>,
        loadingInitial: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        pruneExpired(nowMs)

        if (!seeded) {
            if (items.isNotEmpty()) {
                for (item in items) {
                    knownKeys.add(ChatLogic.getChatMessageKey(item))
                }
                seeded = true
            } else if (!loadingInitial) {
                seeded = true
            }
            return
        }

        val lastKnownIndex = items.indexOfLast { ChatLogic.getChatMessageKey(it) in knownKeys }
        val unseen = ArrayList<Triple<Int, ChatMessage, String>>()
        for (idx in items.indices) {
            val item = items[idx]
            val key = ChatLogic.getChatMessageKey(item)
            if (key !in knownKeys) {
                unseen.add(Triple(idx, item, key))
            }
        }
        if (unseen.isEmpty()) return

        val isBulkHistorySync = unseen.size > ChatMotionDefaults.MAX_BULK_ENTRANCE_ITEMS
        for ((idx, item, key) in unseen) {
            knownKeys.add(key)
            if (item.isUser && !item.isSystem) {
                val isTailArrival = !isBulkHistorySync && idx > lastKnownIndex
                if (item.optimistic || isTailArrival) {
                    pendingEntranceMs[key] = nowMs
                }
            }
        }
    }

    /**
     * Claims a one-shot entrance animation for [key]. Returns `true` at most once and only
     * while the arrival is still fresh within [entranceWindowMs].
     */
    fun claimEntrance(
        key: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val addedAt = pendingEntranceMs.remove(key) ?: return false
        return (nowMs - addedAt) in 0L..entranceWindowMs
    }

    fun hasPendingEntrance(key: String): Boolean = pendingEntranceMs.containsKey(key)

    private fun pruneExpired(nowMs: Long) {
        if (pendingEntranceMs.isEmpty()) return
        val iter = pendingEntranceMs.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if ((nowMs - entry.value) > entranceWindowMs || nowMs < entry.value) {
                iter.remove()
            }
        }
    }
}

/**
 * Smooth slide-up + fade entrance/exit from behind the composer for reply quote bars,
 * stash bars, edit bars, citations, and composer trays. Respects system reduced motion.
 */
@Composable
internal fun ComposerTrayVisibility(
    visible: Boolean,
    label: String,
    modifier: Modifier = Modifier,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    PcAnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandVertically(
            expandFrom = Alignment.Bottom,
            animationSpec = PcMotion.springGentle(),
        ) + slideInVertically(
            animationSpec = PcMotion.springGentle(),
            initialOffsetY = { (it * 0.65f).roundToInt() },
        ) + fadeIn(
            animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
        ),
        exit = shrinkVertically(
            shrinkTowards = Alignment.Bottom,
            animationSpec = PcMotion.springGentle(),
        ) + slideOutVertically(
            animationSpec = PcMotion.springGentle(),
            targetOffsetY = { (it * 0.65f).roundToInt() },
        ) + fadeOut(
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
        ),
        label = label,
        content = content,
    )
}

/**
 * Smooth vertical height + alpha reveal for expanding/collapsing work-log tool traces
 * and collapsible markdown details. Respects system reduced motion.
 */
@Composable
internal fun WorkLogExpandVisibility(
    visible: Boolean,
    label: String,
    modifier: Modifier = Modifier,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    PcAnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandVertically(
            expandFrom = Alignment.Top,
            animationSpec = PcMotion.springGentle(),
        ) + fadeIn(
            animationSpec = tween(durationMillis = PcMotion.FadeStandard, easing = PcMotion.EaseOut),
        ),
        exit = shrinkVertically(
            shrinkTowards = Alignment.Top,
            animationSpec = PcMotion.springGentle(),
        ) + fadeOut(
            animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
        ),
        label = label,
        content = content,
    )
}

/**
 * Copy icon that morphs into a mint checkmark with a crisp spring pop, then smoothly morphs
 * back to the copy icon when [copied] returns to `false`. Respects system reduced motion.
 */
@Composable
internal fun CopyCheckmarkIcon(
    copied: Boolean,
    copyTint: Color,
    copiedTint: Color,
    iconSize: Dp = 12.dp,
    copyContentDescription: String = "Copy code",
    copiedContentDescription: String = "Copied",
    label: String = "copyCheckmarkMorph",
) {
    val reducedMotion = rememberReducedMotion()
    AnimatedContent(
        targetState = copied,
        transitionSpec = {
            if (reducedMotion) {
                ContentTransform(
                    targetContentEnter = EnterTransition.None,
                    initialContentExit = ExitTransition.None,
                    sizeTransform = SizeTransform(clip = false),
                )
            } else if (targetState) {
                // Crisp spring pop into mint checkmark
                ContentTransform(
                    targetContentEnter = scaleIn(
                        initialScale = 0.55f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessHigh,
                        ),
                    ) + fadeIn(
                        animationSpec = tween(durationMillis = 120, easing = PcMotion.EaseOut),
                    ),
                    initialContentExit = scaleOut(
                        targetScale = 0.72f,
                        animationSpec = tween(durationMillis = 100, easing = PcMotion.EaseIn),
                    ) + fadeOut(
                        animationSpec = tween(durationMillis = 100, easing = PcMotion.EaseIn),
                    ),
                    sizeTransform = SizeTransform(clip = false),
                )
            } else {
                // Smooth damped morph back to copy icon
                ContentTransform(
                    targetContentEnter = scaleIn(
                        initialScale = 0.80f,
                        animationSpec = PcMotion.SpringSnappy,
                    ) + fadeIn(
                        animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseOut),
                    ),
                    initialContentExit = scaleOut(
                        targetScale = 0.80f,
                        animationSpec = PcMotion.SpringSnappy,
                    ) + fadeOut(
                        animationSpec = tween(durationMillis = PcMotion.FadeFast, easing = PcMotion.EaseIn),
                    ),
                    sizeTransform = SizeTransform(clip = false),
                )
            }
        },
        contentAlignment = Alignment.Center,
        label = label,
    ) { isCopied ->
        Icon(
            imageVector = if (isCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            contentDescription = if (isCopied) copiedContentDescription else copyContentDescription,
            tint = if (isCopied) copiedTint else copyTint,
            modifier = Modifier.size(iconSize),
        )
    }
}
