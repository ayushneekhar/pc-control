package com.neekhar.pccontrol.feature.places

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

/** The chapters of the scrapbook, in page order. [id] is used in routes, deep links and the saved preference. */
enum class ScrapbookBoard(val id: String, val label: String) {
    PLACES("places", "Places"),
    MOVIES("movies", "Movies"),
    ACTIVITIES("activities", "Activities");

    companion object {
        fun of(id: String?): ScrapbookBoard? = entries.find { it.id.equals(id?.trim(), ignoreCase = true) }

        /** The chapter open last time. Before v2.39 there were two, saved as a `movies` flag. */
        internal fun saved(id: String?, movies: Boolean) = of(id) ?: if (movies) MOVIES else PLACES
    }
}

private const val TURN_MS = 420

/**
 * Leafs between chapters. The earlier chapter is always the sheet on top, hinged on the left: it lifts away to
 * reveal a later one and folds back down over it.
 */
@Composable
internal fun PageTurn(board: ScrapbookBoard, modifier: Modifier, page: @Composable (ScrapbookBoard) -> Unit) {
    val reduced = rememberReducedMotion()
    val turn = remember { Turn(board) }
    turn.to(board)
    AnimatedContent(
        targetState = board,
        modifier = modifier.clipToBounds(),
        transitionSpec = {
            val forward = targetState > initialState
            ContentTransform(
                targetContentEnter = if (reduced || forward) EnterTransition.None else fadeIn(tween(TURN_MS / 2)),
                initialContentExit = when {
                    reduced -> ExitTransition.None
                    forward -> fadeOut(tween(TURN_MS / 2, delayMillis = TURN_MS / 2))
                    else -> fadeOut(tween(TURN_MS), targetAlpha = .7f)
                },
                targetContentZIndex = -targetState.ordinal.toFloat(),
                sizeTransform = null,
            )
        },
        label = "Page turn",
    ) { shown ->
        val away = remember { turn.awayFor(shown) }
        // 0 lies flat, towards -1 the sheet is turned over to the left, towards 1 it waits underneath.
        val fold by transition.animateFloat(
            transitionSpec = { if (reduced) snap() else tween(TURN_MS, easing = FastOutSlowInEasing) },
            label = "Fold",
        ) { if (it == EnterExitState.Visible) 0f else if (it == EnterExitState.PreEnter) away else turn.awayFor(shown) }
        val shade = Espresso
        Box(Modifier.fillMaxSize().graphicsLayer {
            if (fold < 0f) {
                transformOrigin = TransformOrigin(0f, .5f)
                cameraDistance = 22f
                rotationY = 52f * fold
                translationX = size.width * .3f * fold
                shadowElevation = 18.dp.toPx() * -fold
            } else {
                translationX = size.width * .06f * fold
            }
        }.drawWithContent {
            drawContent()
            if (fold != 0f) drawRect(shade, alpha = if (fold < 0f) .1f * -fold else .22f * fold)
        }.paperGrain()) { page(shown) }
    }
}

/** Remembers which two chapters the current turn is between. */
private class Turn(private var current: ScrapbookBoard) {
    private var previous = current

    fun to(board: ScrapbookBoard) {
        if (board == current) return
        previous = current
        current = board
    }

    fun awayFor(board: ScrapbookBoard) =
        if (board < (if (board == current) previous else current)) -1f else 1f
}

/** Back, the three chapter bookmarks, search and the overflow menu. It stays put while the pages turn. */
@Composable
internal fun ScrapbookBar(
    board: ScrapbookBoard,
    open: (ScrapbookBoard) -> Unit,
    back: () -> Unit,
    searching: Boolean,
    search: (Boolean) -> Unit,
    refresh: () -> Unit,
    dark: Boolean,
    toggleDark: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Rule)
        Row(Modifier.fillMaxWidth().height(46.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back, modifier = Modifier.width(44.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
            }
            Row(Modifier.weight(1f).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                ScrapbookBoard.entries.forEach { Bookmark(it, it == board) { open(it) } }
            }
            IconButton(onClick = { search(!searching) }, modifier = Modifier.width(44.dp)) {
                Icon(if (searching) Icons.Rounded.Close else Icons.Rounded.Search, if (searching) "Close search" else "Search")
            }
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.width(40.dp)) {
                    Icon(Icons.Rounded.MoreVert, "More")
                }
                DropdownMenu(menu, { menu = false }, containerColor = CardPaper) {
                    DropdownMenuItem(text = { Text("Refresh", style = Typewriter, fontSize = 14.sp) },
                        leadingIcon = { Icon(Icons.Rounded.Refresh, null) }, onClick = {
                            menu = false
                            refresh()
                        })
                    DropdownMenuItem(text = { Text(if (dark) "Light paper" else "Dark paper", style = Typewriter, fontSize = 14.sp) },
                        leadingIcon = { Icon(if (dark) Icons.Rounded.WbSunny else Icons.Rounded.DarkMode, null) }, onClick = {
                            menu = false
                            toggleDark()
                        })
                }
            }
        }
    }
}

/** A paper index tab. The open chapter's stands a little taller, in ink. The whole bar height is tappable. */
@Composable
private fun RowScope.Bookmark(board: ScrapbookBoard, active: Boolean, open: () -> Unit) {
    val height by animateDpAsState(if (active) 34.dp else 28.dp, if (rememberReducedMotion()) snap() else tween(180), label = "Bookmark")
    Box(Modifier.weight(board.label.length.toFloat()).fillMaxHeight().semantics { selected = active }
        .clickable(interactionSource = null, indication = null, role = Role.Tab) { if (!active) open() },
        contentAlignment = Alignment.BottomCenter) {
        Box(Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(topStart = 9.dp, topEnd = 9.dp))
            .background(if (active) Ink else Kraft), contentAlignment = Alignment.Center) {
            Text(board.label, style = Heading, fontSize = 14.sp, lineHeight = 18.sp, maxLines = 1,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, color = if (active) Paper else Sepia)
        }
    }
}
