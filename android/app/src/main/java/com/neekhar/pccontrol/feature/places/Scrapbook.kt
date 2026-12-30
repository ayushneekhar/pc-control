package com.neekhar.pccontrol.feature.places

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

/** The chapters of the scrapbook, in page order. [id] is used in routes, deep links and the saved preference. */
enum class ScrapbookBoard(val id: String, val label: String) {
    PLACES("places", "Places"),
    MOVIES("movies", "Movies"),
    ACTIVITIES("activities", "Activities"),
    TRIPS("trips", "Trips");

    companion object {
        fun of(id: String?): ScrapbookBoard? = entries.find { it.id.equals(id?.trim(), ignoreCase = true) }

        /** The chapter open last time. Before v2.39 there were two, saved as a `movies` flag. */
        internal fun saved(id: String?, movies: Boolean) = of(id) ?: if (movies) MOVIES else PLACES
    }
}

private const val TURN_MS = 260
private const val FADE_MS = 90
private val EdgeShadow = 14.dp
private val EdgeBrush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .2f)))
private val SearchHand = Hand.copy(fontSize = 21.sp, lineHeight = 22.sp)

/**
 * Leafs between chapters like loose sheets in a stack. A later chapter always lies on top of an earlier one: going
 * forward it slides in from the right, going back it slides off again, while the sheet below sinks or rises a little.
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
            ContentTransform(
                targetContentEnter = if (reduced) fadeIn(tween(FADE_MS)) else EnterTransition.None,
                initialContentExit = if (reduced) fadeOut(tween(FADE_MS)) else ExitTransition.KeepUntilTransitionsFinished,
                // Page order is stacking order, so the sheet that moves is on top in both directions.
                targetContentZIndex = targetState.ordinal.toFloat(),
                sizeTransform = null,
            )
        },
        label = "Page turn",
    ) { shown ->
        val away = remember { turn.awayFor(shown) }
        // 0 lies flat, 1 is off to the right, -1 is sunk underneath the sheet on top.
        val place = transition.animateFloat(
            transitionSpec = { if (reduced) snap() else tween(TURN_MS, easing = FastOutSlowInEasing) },
            label = "Sheet",
        ) {
            when {
                reduced || it == EnterExitState.Visible -> 0f
                it == EnterExitState.PreEnter -> away
                else -> turn.awayFor(shown)
            }
        }
        // The position is only read while placing layers, so a turn never recomposes or redraws the boards.
        Box(Modifier.fillMaxSize().graphicsLayer {
            val off = place.value
            val sunk = (-off).coerceAtLeast(0f)
            // Pinned at the top, where the page joins its tab.
            transformOrigin = TransformOrigin(.5f, 0f)
            scaleX = 1f - .04f * sunk
            scaleY = scaleX
            translationX = size.width * if (off > 0f) off else .18f * off
        }) {
            Box(Modifier.fillMaxSize().paperGrain()) { page(shown) }
            Box(Modifier.matchParentSize().graphicsLayer {
                alpha = .1f * (-place.value).coerceIn(0f, 1f)
                // A single flat rect needs no full-screen buffer to fade it.
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }.background(Color.Black))
            // The shadow this sheet casts to its left. It is outside the page, so it only shows mid-turn.
            Box(Modifier.fillMaxHeight().width(EdgeShadow).offset(x = -EdgeShadow)
                .background(EdgeBrush))
        }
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

/** What the bar's title row shows for the open chapter: its name, or its search field. */
internal class ChapterHeading(val title: String, val query: String, val placeholder: String, val search: (String) -> Unit)

/**
 * The desk the scrapbook lies on: back, the chapter's title (or search), the overflow menu, and the folder tabs
 * along its bottom edge. It stays put while the pages turn.
 */
@Composable
internal fun ScrapbookBar(
    board: ScrapbookBoard,
    open: (ScrapbookBoard) -> Unit,
    heading: ChapterHeading,
    back: () -> Unit,
    searching: Boolean,
    search: (Boolean) -> Unit,
    refresh: () -> Unit,
    dark: Boolean,
    toggleDark: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(Desk)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back, modifier = Modifier.width(44.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
            }
            if (searching) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(focus) { focus.requestFocus() }
                PaperField(heading.query, heading.search, Modifier.weight(1f).focusRequester(focus),
                    heading.placeholder, style = SearchHand)
            } else {
                Text(heading.title, Modifier.weight(1f).padding(start = 4.dp), style = Heading, fontSize = 23.sp,
                    lineHeight = 27.sp, letterSpacing = (-.6).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
        FolderTabs(board, open)
    }
}

private val TabGap = 4.dp
private val TabInset = 14.dp
private val MinTab = 76.dp

/**
 * The folder tabs, standing on the hairline where the desk meets the page. They share the width while they fit and
 * scroll sideways once they don't, so no label is ever squeezed; the open one is kept in view.
 */
@Composable
private fun FolderTabs(board: ScrapbookBoard, open: (ScrapbookBoard) -> Unit) {
    val rule = Rule
    val scroll = rememberScrollState()
    // Left edge and width of each tab in the scrolling row, in px.
    val spans = remember { mutableMapOf<ScrapbookBoard, Pair<Int, Int>>() }
    val inset = with(LocalDensity.current) { TabInset.roundToPx() }
    // Its own layer, so the tabs can animate without redrawing the desk and the paper behind the page.
    BoxWithConstraints(Modifier.fillMaxWidth().height(40.dp).graphicsLayer().drawBehind {
        val line = 1.dp.toPx()
        drawRect(rule, Offset(0f, size.height - line), Size(size.width, line))
    }) {
        val count = ScrapbookBoard.entries.size
        val share = maxOf(MinTab, (maxWidth - TabInset * 2 - TabGap * (count - 1)) / count)
        Row(Modifier.fillMaxHeight().horizontalScroll(scroll).padding(horizontal = TabInset),
            horizontalArrangement = Arrangement.spacedBy(TabGap)) {
            ScrapbookBoard.entries.forEach { tab ->
                FolderTab(tab, tab == board, share, Modifier.onGloballyPositioned {
                    spans[tab] = it.positionInParent().x.toInt() to it.size.width
                }) { open(tab) }
            }
        }
    }
    LaunchedEffect(board) {
        val (left, width) = spans[board] ?: return@LaunchedEffect
        val view = scroll.viewportSize
        val target = when {
            left - inset < scroll.value -> left - inset
            // The row's padding may or may not be part of [left]; leave room for it either way.
            left + width + 2 * inset > scroll.value + view -> left + width + 2 * inset - view
            else -> return@LaunchedEffect
        }
        scroll.animateScrollTo(target.coerceIn(0, scroll.maxValue))
    }
}

/**
 * One folder tab. The open chapter's is cut from the page itself: same paper, an edge that flares into the hairline
 * and no line at its foot. The others sit a little lower, behind that line.
 */
@Composable
private fun FolderTab(board: ScrapbookBoard, active: Boolean, minWidth: Dp, modifier: Modifier, open: () -> Unit) {
    val lift by animateFloatAsState(if (active) 1f else 0f, if (rememberReducedMotion()) snap() else tween(TURN_MS),
        label = "Folder tab")
    val paper = Paper
    val rule = Rule
    // On top of its neighbours, so that both flared corners show.
    Box(modifier.widthIn(min = minWidth).fillMaxHeight().zIndex(if (active) 1f else 0f).semantics { selected = active }
        .clickable(interactionSource = null, indication = null, role = Role.Tab) { if (!active) open() }
        .drawWithCache {
            val line = 1.dp.toPx()
            val round = 12.dp.toPx()
            val stroke = Stroke(line)
            val faded = paper.copy(alpha = .4f)
            val edge = Path()
            val fill = Path()
            onDrawBehind {
                // Only this block reads the lift, so a turn reuses both paths.
                val flare = 7.dp.toPx() * lift
                val top = 3.dp.toPx() * (1f - lift) + line / 2
                val base = size.height - line * (1f - lift / 2)
                val foot = size.height - line * (1f - lift)
                edge.rewind()
                edge.tabEdge(size, top, base, round, flare)
                fill.rewind()
                fill.tabEdge(size, top, base, round, flare)
                fill.lineTo(size.width + flare, foot)
                fill.lineTo(-flare, foot)
                fill.close()
                drawPath(fill, lerp(faded, paper, lift))
                drawPath(edge, rule, alpha = lift, style = stroke)
            }
        }, contentAlignment = Alignment.Center) {
        Text(board.label, Modifier.padding(horizontal = 14.dp).graphicsLayer { translationY = 2.dp.toPx() * (1f - lift) }, style = Heading,
            fontSize = 15.sp, lineHeight = 19.sp, maxLines = 1,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, color = if (active) Ink else Sepia)
    }
}

/** Up one side of a folder tab, over the top and down the other, flaring out by [flare] at the foot. */
private fun Path.tabEdge(size: Size, top: Float, base: Float, round: Float, flare: Float) {
    moveTo(-flare, base)
    quadraticTo(0f, base, 0f, base - flare)
    lineTo(0f, top + round)
    quadraticTo(0f, top, round, top)
    lineTo(size.width - round, top)
    quadraticTo(size.width, top, size.width, top + round)
    lineTo(size.width, base - flare)
    quadraticTo(size.width, base, size.width + flare, base)
}
