package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What the Places and Movies boards share: which one is open, the view and the paper colour. */
internal class ScrapbookChrome(
    val movies: Boolean,
    val switchBoard: (movies: Boolean) -> Unit,
    val canvas: Boolean,
    val showCanvas: (Boolean) -> Unit,
    val dark: Boolean,
    val toggleDark: () -> Unit,
    val back: () -> Unit,
)

/** One board page: masthead, an error line, then the board itself under a thin progress bar. */
@Composable
internal fun ScrapbookPage(
    loading: Boolean,
    error: String?,
    retry: () -> Unit,
    masthead: @Composable () -> Unit,
    board: @Composable BoxScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize().paperGrain().safeDrawingPadding()) {
        Column(Modifier.fillMaxSize()) {
            masthead()
            if (error != null) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), color = Tomato, maxLines = 2)
                    PaperButton("Retry", retry)
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter, content = board)
        }
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Tomato, trackColor = Kraft)
        }
    }
}

/** Names, title and counts, then the Places | Movies switch. */
@Composable
internal fun MastheadTitle(chrome: ScrapbookChrome, title: String, counts: String?, canRefresh: Boolean, refresh: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = chrome.back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        Column(Modifier.weight(1f)) {
            val ayush = handStyleFor("ayush").toSpanStyle().copy(color = Forest)
            val amrita = handStyleFor("amrita").toSpanStyle().copy(color = Clay)
            Text(buildAnnotatedString {
                withStyle(ayush) { append("Ayush") }
                append(" & ")
                withStyle(amrita) { append("Amrita") }
            }, style = Hand)
            Text(title, style = Heading, fontSize = 27.sp, lineHeight = 31.sp, letterSpacing = (-1).sp, maxLines = 1)
            if (counts != null) Text(counts, style = Typewriter, color = Sepia, maxLines = 1)
        }
        IconButton(onClick = chrome.toggleDark) {
            Icon(if (chrome.dark) Icons.Rounded.WbSunny else Icons.Rounded.DarkMode,
                if (chrome.dark) "Use light paper" else "Use dark paper", tint = if (chrome.dark) Mustard else Ink)
        }
        IconButton(onClick = refresh, enabled = canRefresh) { Icon(Icons.Rounded.Refresh, "Refresh") }
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp)
        .shadow(2.dp, CircleShape).background(CardPaper).padding(3.dp)) {
        Segment("Places", !chrome.movies, Modifier.weight(1f)) { chrome.switchBoard(false) }
        Segment("Movies", chrome.movies, Modifier.weight(1f)) { chrome.switchBoard(true) }
    }
}

/** One underlined tab; [weight] shares the row out by label length. */
internal class InkTab(val label: String, val weight: Float, val active: Boolean, val open: () -> Unit)

@Composable
internal fun InkTabs(tabs: List<InkTab>) {
    Box(Modifier.fillMaxWidth()) {
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Rule)
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            tabs.forEach { tab ->
                Box(Modifier.weight(tab.weight).fillMaxHeight().heightIn(min = 44.dp)
                    .semantics { selected = tab.active }.clickable(role = Role.Tab) { if (!tab.active) tab.open() },
                    contentAlignment = Alignment.Center) {
                    Text(tab.label, Modifier.padding(vertical = 12.dp), style = Small, fontWeight = FontWeight.Bold,
                        color = if (tab.active) Tomato else Ink)
                    if (tab.active) HorizontalDivider(Modifier.align(Alignment.BottomCenter), thickness = 3.dp, color = Tomato)
                }
            }
        }
    }
}

@Composable
internal fun SearchRow(query: String, placeholder: String, canAdd: Boolean, change: (String) -> Unit, add: () -> Unit) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PaperField(query, change, Modifier.weight(1f), placeholder)
        PaperButton("+ Add", add, fill = Ink, color = Paper, enabled = canAdd)
    }
}

@Composable
internal fun FilterRow(content: LazyListScope.() -> Unit) {
    LazyRow(Modifier.fillMaxWidth().padding(bottom = 8.dp), contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

/** Both / Ayush / Amrita, each name in its own handwriting. Tapping the active name clears it. */
internal fun LazyListScope.people(addedBy: String?, change: (String?) -> Unit) {
    listOf(null to "Both", "ayush" to "Ayush", "amrita" to "Amrita").forEach { (id, name) ->
        item {
            val active = addedBy == id
            val ink = if (id == null) Ink else inkFor(id)
            PaperButton(name, { change(if (active) null else id) }, fill = if (active) ink else CardPaper,
                color = if (active) CardPaper else ink, style = handStyleFor(id.orEmpty()))
        }
    }
}

/** An on/off filter pill. */
@Composable
internal fun TogglePill(label: String, active: Boolean, toggle: () -> Unit) {
    PaperButton(label, toggle, fill = if (active) Ink else Kraft, color = if (active) Paper else Ink)
}

@Composable
internal fun EmptyBoard(message: String, clear: () -> Unit) {
    Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(message, style = Hand, color = Sepia)
        PaperButton("Clear filters", clear)
    }
}
