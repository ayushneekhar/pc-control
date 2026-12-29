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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** View choices every board shares. */
internal class ScrapbookChrome(val canvas: Boolean, val showCanvas: (Boolean) -> Unit, val searching: Boolean)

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
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter, content = board)
        }
        if (firstLoad) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Tomato, trackColor = Kraft)
        }
    }
}

/** The page's title and whose it is, or the search field in their place. */
@Composable
internal fun PageTitle(chrome: ScrapbookChrome, title: String, query: String, placeholder: String, search: (String) -> Unit) {
    if (chrome.searching) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(focus) { focus.requestFocus() }
        PaperField(query, search, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).focusRequester(focus),
            placeholder, style = Hand.copy(fontSize = 21.sp, lineHeight = 24.sp))
        return
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = Heading, fontSize = 25.sp, lineHeight = 29.sp, letterSpacing = (-.8).sp, maxLines = 1)
        val ayush = handStyleFor("ayush").toSpanStyle().copy(color = Forest)
        val amrita = handStyleFor("amrita").toSpanStyle().copy(color = Clay)
        Text(buildAnnotatedString {
            withStyle(ayush) { append("Ayush") }
            append(" & ")
            withStyle(amrita) { append("Amrita") }
        }, style = Hand, maxLines = 1)
    }
}

/** One underlined tab with its [count] once known; [weight] shares the row out by label length. */
internal class InkTab(val label: String, val count: Int?, val weight: Float, val active: Boolean, val open: () -> Unit)

@Composable
internal fun InkTabs(tabs: List<InkTab>) {
    Box(Modifier.fillMaxWidth()) {
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Rule)
        Row(Modifier.fillMaxWidth().height(44.dp)) {
            tabs.forEach { tab ->
                Box(Modifier.weight(tab.weight).fillMaxHeight()
                    .semantics { selected = tab.active }.clickable(role = Role.Tab) { if (!tab.active) tab.open() },
                    contentAlignment = Alignment.Center) {
                    val number = Typewriter.toSpanStyle().merge(SpanStyle(color = if (tab.active) Tomato else Sepia))
                    Text(buildAnnotatedString {
                        append(tab.label)
                        if (tab.count != null) withStyle(number) { append(" ${tab.count}") }
                    }, style = Small, fontWeight = FontWeight.Bold, color = if (tab.active) Tomato else Ink, maxLines = 1)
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
