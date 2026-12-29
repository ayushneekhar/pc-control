package com.neekhar.pccontrol.feature.places

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

private const val POSTER_RATIO = 2f / 3f

// Poster decode bounds: the widest grid column, a canvas ticket stub and poster at 1x, and the dealt card.
internal val PosterGrid = DpSize(320.dp, 480.dp)
private val PosterStub = DpSize(66.dp, 99.dp)
private val PosterCanvas = DpSize(198.dp, 297.dp)
private val PosterDealt = DpSize(168.dp, 252.dp)

/**
 * The poster, over a title card that shows while it loads or when there is none. It is decoded at most [bound],
 * so pass the largest size it is drawn at.
 */
@Composable
internal fun Poster(title: String, path: String?, vm: MoviesViewModel, modifier: Modifier, bound: DpSize = PosterGrid) {
    Box(modifier.background(Kraft), contentAlignment = Alignment.Center) {
        Text(title, Modifier.padding(8.dp), style = Heading, fontSize = 15.sp, lineHeight = 18.sp, color = Sepia,
            textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis)
        if (path != null) CardPicture(vm, path, bound, Modifier.fillMaxSize(), "$title poster")
    }
}

/** A small paper label. */
@Composable
internal fun Tag(text: String, color: Color, modifier: Modifier = Modifier, fill: Color = CardPaper) {
    Text(text, modifier.clip(RoundedCornerShape(3.dp)).background(fill).padding(horizontal = 6.dp, vertical = 2.dp),
        style = Typewriter, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = color, maxLines = 1)
}

@Composable
internal fun MovieTicket(movie: Movie, vm: MoviesViewModel, busy: Boolean, viewport: BoardViewport? = null, lifted: Boolean = false) {
    val ink = inkFor(movie.addedBy)
    val radius = with(LocalDensity.current) { 7.dp.toPx() }
    var bodyHeight by remember { mutableIntStateOf(0) }
    val shape = remember(bodyHeight, radius) { ticketShape(bodyHeight + radius, radius) }
    val admission = remember(movie.kind) { "ADMIT TWO · ${movie.kind.label.uppercase()}" }
    val facts = remember(movie.year, movie.runtime) { movie.facts }
    val admit: @Composable () -> Unit = {
        Text(admission, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = Typewriter, fontWeight = FontWeight.Bold, fontSize = 11.sp)
    }
    val watched: @Composable (Modifier) -> Unit = {
        PaperButton("Watched it!", { vm.toggle(movie) }, it, ink, CardPaper, !busy)
    }
    Print(movie.id, { vm.open(movie.id, movie) }, shape, viewport, lifted) {
        if (viewport != null) {
            Column(Modifier.onSizeChanged { bodyHeight = it.height }) {
                Spacer(Modifier.fillMaxWidth().height(6.dp).background(ink))
                Row(Modifier.height(112.dp).padding(start = 12.dp, end = 12.dp, top = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        admit()
                        Text(movie.title, style = Heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val summary = remember(facts, movie.genres) { facts.ifEmpty { movie.genres.joinToString(", ") } }
                        Text(summary, style = Small, color = Sepia,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("saved by ${movie.addedByName}", style = handStyleFor(movie.addedBy), color = ink, maxLines = 1)
                    }
                    Poster(movie.title, movie.poster, vm, Modifier.size(66.dp, 99.dp).clip(RoundedCornerShape(3.dp)), PosterStub)
                }
            }
            Perforation()
            Row(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                watched(Modifier)
                Box(Modifier.weight(1f)) { if (movie.onJellyfin) Tag("On Jellyfin", Forest, fill = Forest.copy(alpha = .13f)) }
                PinMark(movie.pinned)
            }
        } else {
            Box(Modifier.onSizeChanged { bodyHeight = it.height }) {
                Column {
                    Spacer(Modifier.fillMaxWidth().height(6.dp).background(ink))
                    Poster(movie.title, movie.poster, vm, Modifier.fillMaxWidth().aspectRatio(POSTER_RATIO))
                }
                if (movie.onJellyfin) Tag("On Jellyfin", Forest, Modifier.align(Alignment.BottomStart).padding(8.dp))
            }
            Perforation()
            Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                admit()
                Text(movie.title, style = Heading)
                if (facts.isNotEmpty()) Text(facts, style = Small, color = Sepia)
                if (movie.genres.isNotEmpty()) {
                    val genres = remember(movie.genres) { movie.genres.take(3).joinToString(", ") }
                    Text(genres, style = Small, color = Sepia)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("saved by ${movie.addedByName}", Modifier.weight(1f), style = handStyleFor(movie.addedBy), color = ink)
                    PinMark(movie.pinned)
                }
                watched(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun MoviePrint(movie: Movie, vm: MoviesViewModel, viewport: BoardViewport? = null, lifted: Boolean = false) {
    val stamp = remember(movie.watchedAt, movie.whereLabel) {
        listOfNotNull("WATCHED", stampDate(movie.watchedAt), movie.whereLabel?.uppercase()).joinToString(" · ")
    }
    val kind = remember(movie.kind) { movie.kind.label.uppercase() }
    val facts = remember(movie.year, movie.runtime) { movie.facts }
    Print(movie.id, { vm.open(movie.id, movie) }, RoundedCornerShape(2.dp), viewport, lifted) {
        val canvas = viewport != null
        Box(Modifier.padding(9.dp)) {
            Poster(movie.title, movie.poster, vm, Modifier.fillMaxWidth()
                .then(if (canvas) Modifier.height(280.dp) else Modifier.aspectRatio(POSTER_RATIO)),
                if (canvas) PosterCanvas else PosterGrid)
            Tag(kind, Ink, Modifier.align(Alignment.TopStart).padding(6.dp))
            PinMark(movie.pinned, Modifier.align(Alignment.TopEnd).padding(4.dp))
            movie.ratingAvg?.let { Seal(it, 44.dp, Modifier.align(Alignment.BottomEnd).padding(5.dp)) }
            if (movie.onJellyfin) Tag("On Jellyfin", Forest, Modifier.align(Alignment.BottomStart).padding(6.dp))
        }
        Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val lines = if (canvas) 1 else Int.MAX_VALUE
            DateStamp(stamp)
            Text(movie.title, style = Heading, maxLines = lines, overflow = TextOverflow.Ellipsis)
            if (facts.isNotEmpty()) Text(facts, style = Small, color = Sepia, maxLines = lines)
            Scores(movie.ratingAyush, movie.ratingAmrita, null, "★", vm.amrita)
            remember(movie.moments) { movie.bestMoment }?.let {
                Text("“${it.text}”", style = handStyleFor(it.addedBy), color = inkFor(it.addedBy),
                    maxLines = if (canvas) 1 else 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The "Pick tonight" reveal. */
@Composable
internal fun TonightTicket(movie: Movie, pool: Int, vm: MoviesViewModel) {
    DealtCard(movie.id, "TONIGHT’S FEATURE", pool, vm::pickTonight, { vm.open(movie.id, movie) }, vm::closeTonight) {
        Poster(movie.title, movie.poster, vm, Modifier.width(168.dp).aspectRatio(POSTER_RATIO).clip(RoundedCornerShape(4.dp)),
            PosterDealt)
        Text(movie.title, style = Heading, textAlign = TextAlign.Center)
        if (movie.facts.isNotEmpty()) Text(movie.facts, style = Small, color = Sepia)
        Text("saved by ${movie.addedByName}", style = handStyleFor(movie.addedBy), color = inkFor(movie.addedBy))
        if (movie.onJellyfin) Tag("Ready on Jellyfin", Forest, fill = Forest.copy(alpha = .13f))
    }
}

/** A random pick dealt onto the table, with another shuffle one tap away. A new [id] deals a new card. */
@Composable
internal fun DealtCard(
    id: Long,
    banner: String,
    pool: Int,
    shuffle: () -> Unit,
    choose: () -> Unit,
    dismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduced = rememberReducedMotion()
    Dialog(onDismissRequest = dismiss) {
        val deal = remember(id) { Animatable(if (reduced) 1f else 0f) }
        LaunchedEffect(deal) {
            deal.animateTo(1f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow))
        }
        val shape = RoundedCornerShape(10.dp)
        Column(Modifier.widthIn(max = 340.dp).graphicsLayer {
            rotationZ = (1f - deal.value) * -14f
            scaleX = .75f + .25f * deal.value
            scaleY = scaleX
            alpha = deal.value.coerceIn(0f, 1f)
        }.shadow(14.dp, shape).background(CardPaper).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(banner, Modifier.fillMaxWidth().background(Mustard).padding(10.dp), color = Espresso,
                style = Typewriter, fontSize = 15.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp,
                textAlign = TextAlign.Center)
            Column(Modifier.padding(start = 18.dp, end = 18.dp, top = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally, content = content)
            Perforation()
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PaperButton("Shuffle again", shuffle, Modifier.weight(1f), enabled = pool > 1)
                PaperButton("This one!", choose, Modifier.weight(1f), Tomato, CardPaper)
            }
        }
    }
}
