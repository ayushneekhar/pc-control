package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** View choices every board shares. */
internal class ScrapbookChrome(val canvas: Boolean, val showCanvas: (Boolean) -> Unit)

/** One board page: masthead, an error line, then the board. The progress bar is only for a board's first load. */
@Composable
internal fun ScrapbookPage(
    firstLoad: Boolean,
    error: String?,
    retry: () -> Unit,
    masthead: @Composable ColumnScope.() -> Unit,
    board: @Composable BoxScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            masthead()
            if (error != null) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), style = Typewriter, color = Tomato, maxLines = 2)
                    PaperButton("Retry", retry)
                }
            }
            // Clipped, so the dotted paper (which slides up to one dot under the camera) never draws over the filters.
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), contentAlignment = Alignment.TopCenter, content = board)
        }
        if (firstLoad) {
            // Its own layer, so its endless animation doesn't redraw the page.
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp).graphicsLayer(), color = Tomato, trackColor = Kraft)
        }
    }
}

/** One underlined tab with its [count] once known; [weight] shares the row out by label length. */
internal class InkTab(val label: String, val count: Int?, val weight: Float, val active: Boolean, val open: () -> Unit)

private val CountStyle = Typewriter.toSpanStyle()

@Composable
internal fun InkTabs(tabs: List<InkTab>) {
    Box(Modifier.fillMaxWidth()) {
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Rule)
        Row(Modifier.fillMaxWidth().height(44.dp)) {
            tabs.forEach { tab ->
                Box(Modifier.weight(tab.weight).fillMaxHeight()
                    .semantics { selected = tab.active }.clickable(role = Role.Tab) { if (!tab.active) tab.open() },
                    contentAlignment = Alignment.Center) {
                    val number = if (tab.active) Tomato else Sepia
                    val label = remember(tab.label, tab.count, number) {
                        buildAnnotatedString {
                            append(tab.label)
                            if (tab.count != null) withStyle(CountStyle.merge(SpanStyle(color = number))) { append(" ${tab.count}") }
                        }
                    }
                    Text(label, style = Small, fontWeight = FontWeight.Bold, color = if (tab.active) Tomato else Ink, maxLines = 1)
                    if (tab.active) HorizontalDivider(Modifier.align(Alignment.BottomCenter), thickness = 3.dp, color = Tomato)
                }
            }
        }
    }
}

@Composable
internal fun FilterRow(content: LazyListScope.() -> Unit) {
    LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}

/** Ayush / Amrita, each in their own handwriting. Tapping the active name shows both again. */
internal fun LazyListScope.people(addedBy: String?, change: (String?) -> Unit) {
    listOf("ayush" to "Ayush", "amrita" to "Amrita").forEach { (id, name) ->
        item {
            val active = addedBy == id
            val ink = inkFor(id)
            PaperButton(name, { change(if (active) null else id) }, fill = if (active) ink else CardPaper,
                color = if (active) CardPaper else ink, style = handStyleFor(id), compact = true)
        }
    }
}

/** An on/off filter pill. */
@Composable
internal fun TogglePill(label: String, active: Boolean, toggle: () -> Unit) {
    PaperButton(label, toggle, fill = if (active) Ink else Kraft, color = if (active) Paper else Ink, compact = true)
}

/** Shown when nothing is on the board. [clear] is null unless filters or a search are what hides everything. */
@Composable
internal fun EmptyBoard(message: String, clear: (() -> Unit)?) {
    Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (clear != null) "Nothing here matches that." else message, style = Hand, color = Sepia)
        if (clear != null) PaperButton("Clear filters", clear)
    }
}

/** The one control strip at the bottom of a board: add, fit (canvas only) and the view switch. */
@Composable
internal fun BoardDock(
    chrome: ScrapbookChrome,
    canAdd: Boolean,
    add: () -> Unit,
    modifier: Modifier = Modifier,
    fit: (() -> Unit)? = null,
    views: Boolean = true,
) {
    Row(modifier.shadow(6.dp, CircleShape).background(CardPaper).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        DockButton("+ Add", Tomato, CardPaper, canAdd, add)
        if (fit != null) {
            Row(Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = fit).height(38.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Fullscreen, null, Modifier.size(18.dp))
                Text(" Fit", style = Small, fontWeight = FontWeight.Bold)
            }
        }
        if (views) {
            Spacer(Modifier.padding(horizontal = 4.dp).size(1.dp, 20.dp).background(Rule))
            for (canvas in listOf(true, false)) {
                val active = canvas == chrome.canvas
                Box(Modifier.semantics { selected = active }) {
                    DockButton(if (canvas) "Canvas" else "Grid", if (active) Ink else CardPaper, if (active) Paper else Sepia,
                        true) { if (!active) chrome.showCanvas(canvas) }
                }
            }
        }
    }
}

@Composable
private fun DockButton(label: String, fill: Color, color: Color,
    enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.clip(CircleShape).background(if (enabled) fill else Kraft)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).height(38.dp).padding(horizontal = 13.dp),
        contentAlignment = Alignment.Center) {
        Text(label, style = Small, fontWeight = FontWeight.Bold, color = if (enabled) color else Sepia, maxLines = 1)
    }
}
