@file:OptIn(ExperimentalLayoutApi::class)

package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun MovieDetailSheet(movie: Movie, state: MoviesState, vm: MoviesViewModel) {
    var confirm by remember { mutableStateOf(false) }
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    val busy = state.busy
    val watched = movie.status == MovieStatus.Watched
    ScrapbookSheet(movie.title, state.error, vm::dismiss, delete = { confirm = true }, canDelete = !busy) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Poster(movie.title, movie.poster, vm, Modifier.width(124.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(4.dp)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(listOf(movie.kind.label, movie.facts).filter { it.isNotEmpty() }.joinToString(" · "), style = Small,
                    fontWeight = FontWeight.Bold)
                if (movie.genres.isNotEmpty()) Text(movie.genres.joinToString(", "), style = Small, color = Sepia)
                movie.director?.let {
                    Text(if (movie.kind == MovieKind.Film) "Directed by $it" else "Created by $it", style = Small, color = Sepia)
                }
                Text("saved by ${movie.addedByName}", style = handStyleFor(movie.addedBy), color = inkFor(movie.addedBy))
                PinButton(movie.pinned, busy) { vm.pin(movie) }
            }
        }
        Availability(movie, vm, busy)
        Text(listOfNotNull(movie.status.label, stampDate(movie.watchedAt), movie.whereLabel).joinToString(" · ").uppercase(),
            style = Typewriter, color = Tomato)
        if (watched) {
            Text("Where we watched", style = Small, color = Sepia)
            WhereChips(state.meta.where, movie.where, !busy) { vm.patch(movie, MovieRequest(where = it)) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PaperButton(if (watched) "Want to watch" else "Watched it!", { vm.toggle(movie) },
                fill = Forest, color = CardPaper, enabled = !busy)
            if (watched) PaperButton("Change date", { showCalendar = true }, enabled = !busy)
            if (movie.boardX != null && movie.boardY != null) {
                PaperButton("Reset board position", { vm.move(movie.id, PlacePatch(null, null)) }, enabled = !busy)
            }
            PaperButton("Edit details & links", { vm.edit(movie) }, enabled = !busy)
        }
        StarRating(movie, vm, busy)
        movie.notes?.let { Text(it, style = Hand) }
        MovieLinks(movie)
        MomentsStub(movie, vm, busy)
        Comments(movie.comments, vm.amrita, busy, { body, done -> vm.comment(movie, body, done) }) {
            vm.deleteComment(movie, it)
        }
    }
    if (showCalendar) DateDialog(movie.watchedAt, { showCalendar = false }) { vm.patch(movie, MovieRequest(watchedAt = it)) }
    if (confirm) ConfirmDelete("Delete ${movie.title}?",
        "Both ratings, all best moments and comments will be removed from your shared scrapbook.",
        { confirm = false }, { vm.delete(movie) })
}

/** Whether it can be played tonight, or a one-tap Seerr request when it can't. */
@Composable
private fun Availability(movie: Movie, vm: MoviesViewModel, busy: Boolean) {
    val partial = movie.seerrStatus == "partial"
    val label = when {
        partial -> "Some seasons on Jellyfin"
        movie.onJellyfin -> "Ready on Jellyfin"
        movie.seerrStatus == "grabbing" -> "Downloading for Jellyfin"
        movie.seerrStatus == "requested" -> "Requested on Seerr"
        else -> null
    }
    val request = movie.status == MovieStatus.Wanted && movie.tmdbId != null && (label == null || partial)
    if (label == null && !request) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (label != null) {
            val ink = if (movie.onJellyfin) Forest else Sepia
            Tag(if (movie.onJellyfin) "✓ $label" else label, ink, fill = ink.copy(alpha = .13f))
        }
        if (request) PaperButton(if (partial) "Request the rest" else "Request on Seerr", { vm.request(movie) },
            fill = Mustard, color = Espresso, enabled = !busy)
    }
}

/** One venue, or none: tapping the active chip clears it. */
@Composable
private fun WhereChips(options: List<PlaceCategory>, value: String?, enabled: Boolean, change: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { option ->
            val active = option.id == value
            PaperButton(option.label, { change(if (active) "" else option.id) },
                fill = if (active) Ink else Kraft, color = if (active) Paper else Ink, enabled = enabled)
        }
    }
}

@Composable
private fun StarRating(movie: Movie, vm: MoviesViewModel, busy: Boolean) {
    val mine = movie.rating(vm.amrita)
    Column {
        Row(Modifier.fillMaxWidth()) {
            for (stars in 1..5) {
                Box(Modifier.weight(1f).height(44.dp).clickable(enabled = !busy, role = Role.Button) { vm.rate(movie, stars) },
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Star, if (mine == stars) "Clear your rating of $stars" else "Rate $stars out of 5",
                        Modifier.size(28.dp), tint = if (stars <= (mine ?: 0)) Mustard else Rule)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            DualStars(movie, Modifier.weight(1f))
            movie.ratingAvg?.let { Text("Together ★$it", style = Small, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun MovieLinks(movie: Movie) {
    val context = LocalContext.current
    val trailer = if (movie.trailerUrl?.contains("instagram.com/") == true) "Reel" else "Trailer"
    val links = listOf(trailer to movie.trailerUrl, "IMDb" to movie.imdbUrl, "Letterboxd" to movie.letterboxdUrl)
        .filter { !it.second.isNullOrBlank() }
    if (links.isEmpty()) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        links.forEach { (label, url) -> PaperButton(label, { context.openLink(url.orEmpty()) }, Modifier.weight(1f)) }
    }
}

@Composable
private fun MomentsStub(movie: Movie, vm: MoviesViewModel, busy: Boolean) {
    var kind by rememberSaveable { mutableStateOf(MomentKind.Quote) }
    var text by rememberSaveable { mutableStateOf("") }
    var time by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf<MovieMoment?>(null) }
    Column(Modifier.fillMaxWidth().shadow(3.dp, TornEdge).background(CardPaper)
        .padding(horizontal = 12.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("BEST MOMENTS", Modifier.align(Alignment.CenterHorizontally), style = Typewriter,
            fontSize = 16.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Text("SCREEN 02  /  #${movie.id.toString().padStart(4, '0')}  /  ${movie.watchedAt ?: "COMING SOON"}",
            Modifier.align(Alignment.CenterHorizontally), color = Sepia, style = Typewriter)
        Perforation()
        movie.moments.forEach { moment ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(listOfNotNull(moment.kind.label.uppercase(), moment.timestamp).joinToString(" · "),
                        style = Typewriter, fontWeight = FontWeight.Bold, color = Tomato)
                    Text(if (moment.kind == MomentKind.Quote) "“${moment.text}”" else moment.text,
                        style = handStyleFor(moment.addedBy), color = inkFor(moment.addedBy))
                    Text(moment.addedByName, style = Small, color = Sepia)
                }
                IconButton(onClick = { deleting = moment }, enabled = !busy, modifier = Modifier.size(38.dp)) {
                    Icon(Icons.Rounded.Delete, "Delete ${moment.kind.label.lowercase()}", Modifier.size(18.dp), tint = Sepia)
                }
            }
        }
        if (movie.moments.isNotEmpty()) Perforation()
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MomentKind.entries.forEach {
                PaperButton(it.label, { kind = it }, fill = if (it == kind) Ink else Kraft,
                    color = if (it == kind) Paper else Ink, enabled = !busy)
            }
        }
        PaperField(text, { text = it.take(1000) }, Modifier.fillMaxWidth(), kind.hint, !busy, lines = 2)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (kind == MomentKind.Memory) Spacer(Modifier.weight(1f))
            else PaperField(time, { time = it.take(40) }, Modifier.weight(1f), "Time, like 01:12:40 (optional)", !busy)
            PaperButton("Add", {
                val at = time.trim().takeIf { it.isNotEmpty() && kind != MomentKind.Memory }
                vm.addMoment(movie, MomentRequest(kind, text.trim(), at)) {
                    text = ""
                    time = ""
                }
            }, fill = Ink, color = Paper, enabled = text.isNotBlank() && !busy)
        }
    }
    deleting?.let { moment ->
        ConfirmDelete("Delete this ${moment.kind.label.lowercase()}?", "“${moment.text.take(120)}”",
            { deleting = null }, { vm.deleteMoment(movie, moment) })
    }
}

@Composable
internal fun MovieEditorSheet(editor: MovieEditor, state: MoviesState, vm: MoviesViewModel) {
    val f = editor.fields
    val editing = editor.original != null
    val enabled = !state.busy
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    fun change(fields: MovieRequest) = vm.change(editor.copy(fields = fields))
    ScrapbookSheet(if (editing) "Edit details" else "Add a movie or show", state.error, vm::dismiss, footer = { close ->
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PaperButton("Cancel", close, enabled = enabled)
            PaperButton(if (editing) "Save changes" else "Save to scrapbook", vm::save, Modifier.weight(1f),
                Forest, CardPaper, enabled && !editor.resolving && !f.title.isNullOrBlank())
        }
    }) {
        if (!editing) {
            PaperField(editor.input, { vm.input(it) }, Modifier.fillMaxWidth(),
                "Type a title, or paste an IMDb, Letterboxd, trailer or Reel link", enabled)
            if (editor.searching && editor.results.isEmpty()) Text("Flipping through the listings…", style = Hand, color = Sepia)
            if (editor.results.isNotEmpty()) Suggestions(editor.results, vm, enabled)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MovieStatus.entries.forEach { status ->
                val active = status == f.status
                PaperButton(status.label, { change(f.copy(status = status)) }, Modifier.weight(1f),
                    if (active) Ink else Kraft, if (active) Paper else Ink, enabled)
            }
        }
        if (f.status == MovieStatus.Watched) {
            WhereChips(state.meta.where, f.where, enabled) { change(f.copy(where = it)) }
            PaperButton("Watched · ${f.watchedAt ?: "Today"}", { showCalendar = true }, enabled = enabled)
        }
        if (editor.resolving) {
            Text("Looking up this title…", style = Hand)
        } else {
            if (editor.matched) Preview(editor, vm)
            else editor.hint?.let { Text(it, style = Small, maxLines = 3, overflow = TextOverflow.Ellipsis, color = Sepia) }
            if (editing || editor.hasLink || editor.matched) {
                Field("Title", f.title, enabled) { change(f.copy(title = it)) }
            }
            if (f.tmdbId == null && !editing) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MovieKind.entries.forEach { kind ->
                    PaperButton(kind.label, { change(f.copy(kind = kind)) }, fill = if (kind == f.kind) Ink else Kraft,
                        color = if (kind == f.kind) Paper else Ink, enabled = enabled)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { NumberField("Year", f.year, 4, enabled) { change(f.copy(year = it)) } }
                Box(Modifier.weight(1f)) { NumberField("Runtime (minutes)", f.runtime, 4, enabled) { change(f.copy(runtime = it)) } }
            }
            Field("Genres, separated by commas", editor.genres, enabled) { vm.change(editor.copy(genres = it)) }
            Field(if (f.kind == MovieKind.Show) "Creator" else "Director", f.director, enabled) { change(f.copy(director = it)) }
            Field("Trailer or Reel link", f.trailerUrl, enabled) { change(f.copy(trailerUrl = it)) }
            Field("IMDb link", f.imdbUrl, enabled) { change(f.copy(imdbUrl = it)) }
            Field("Letterboxd link", f.letterboxdUrl, enabled) { change(f.copy(letterboxdUrl = it)) }
            Field("Notes", f.notes, enabled, lines = 3) { change(f.copy(notes = it)) }
        }
    }
    if (showCalendar) DateDialog(f.watchedAt, { showCalendar = false }) { change(f.copy(watchedAt = it)) }
}

@Composable
private fun NumberField(label: String, value: Int?, digits: Int, enabled: Boolean, change: (Int?) -> Unit) {
    Field(label, value?.toString(), enabled) { text -> change(text.filter { it in '0'..'9' }.take(digits).toIntOrNull()) }
}

@Composable
private fun Preview(editor: MovieEditor, vm: MoviesViewModel) {
    val f = editor.fields
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Poster(f.title.orEmpty(), editor.poster, vm, Modifier.width(82.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(4.dp)))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(f.title.orEmpty(), style = Heading, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(f.kind?.label, f.year?.toString(), runtimeText(f.runtime)).joinToString(" · "),
                style = Small, color = Sepia)
            if (editor.onJellyfin) Tag("On Jellyfin", Forest, fill = Forest.copy(alpha = .13f))
            editor.hint?.let { Text(it, style = Small, maxLines = 3, overflow = TextOverflow.Ellipsis, color = Sepia) }
        }
    }
}

@Composable
private fun Suggestions(results: List<MovieHit>, vm: MoviesViewModel, enabled: Boolean) {
    val shape = RoundedCornerShape(8.dp)
    Column(Modifier.fillMaxWidth().shadow(3.dp, shape).background(CardPaper).border(1.dp, Rule, shape)) {
        results.take(6).forEachIndexed { index, hit ->
            if (index > 0) HorizontalDivider(color = Rule)
            Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button) { vm.pick(hit) }
                .padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(34.dp, 51.dp).clip(RoundedCornerShape(3.dp)).background(Kraft)) {
                    hit.poster?.let { Picture(vm, it, Modifier.fillMaxSize()) }
                }
                Column(Modifier.weight(1f)) {
                    Text(hit.title, style = Small, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(hit.kind.label, hit.year?.toString()).joinToString(" · "), style = Small, color = Sepia)
                }
                if (hit.movieId != null) Tag("Saved", Tomato, fill = Tomato.copy(alpha = .13f))
                else if (hit.onJellyfin) Tag("On Jellyfin", Forest, fill = Forest.copy(alpha = .13f))
            }
        }
    }
}
