package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import coil3.size.Scale
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

// Decode bounds for card photos. Grid sizes cover the widest column (an adaptive 156dp column tops out near 320dp,
// a 300dp postcard column near 600dp); canvas sizes match the card at 1x, which is what layout-sized loading gave.
internal val TicketThumbCanvas = DpSize(82.dp, 75.dp)
internal val TicketThumbGrid = DpSize(320.dp, 194.dp)
internal val PolaroidThumbCanvas = DpSize(240.dp, 208.dp)
internal val PolaroidThumbGrid = DpSize(320.dp, 320.dp)
internal val DishThumb = DpSize(320.dp, 246.dp)
internal val ReceiptThumb = DpSize(42.dp, 42.dp)

private val People = listOf("ayush", "amrita")

/**
 * A card photo decoded at most [bound] (scaled to fill it, never up), faded in once loaded. Unlike [Picture] the size
 * is known up front, so the request starts before layout and a small card never holds a full-size bitmap. Coil's
 * default memory and disk caches apply; inexact precision lets a bigger cached copy serve a smaller card.
 */
@Composable
internal fun CardPicture(
    vm: ImageSource,
    path: String,
    bound: DpSize,
    modifier: Modifier,
    description: String? = null,
) {
    val context = LocalContext.current
    val (url, headers) = vm.image(path) ?: return
    val density = LocalDensity.current
    val width = with(density) { bound.width.roundToPx() }.coerceAtLeast(1)
    val height = with(density) { bound.height.roundToPx() }.coerceAtLeast(1)
    val request = remember(context, url, headers, width, height) {
        ImageRequest.Builder(context).data(url)
            .httpHeaders(NetworkHeaders.Builder().apply {
                headers.forEach { (name, value) -> set(name, value) }
            }.build())
            .size(width, height)
            .scale(Scale.FILL)
            .precision(Precision.INEXACT)
            .crossfade(true)
            .build()
    }
    AsyncImage(model = request, contentDescription = description, contentScale = ContentScale.Crop, modifier = modifier)
}

/** "No. 0042". */
internal fun ticketNumber(id: Long) = "No. ${id.toString().padStart(4, '0')}"

@Composable
internal fun Print(
    seed: Long,
    onClick: () -> Unit,
    shape: Shape = RoundedCornerShape(6.dp),
    viewport: BoardViewport? = null,
    lifted: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduced = rememberReducedMotion()
    val angle = remember(seed, reduced) { tilt(seed, reduced) }
    val frame = if (viewport != null) Modifier.fillMaxSize() else Modifier.fillMaxWidth().padding(vertical = 5.dp)
    Column(frame.graphicsLayer { rotationZ = angle }
        .shadow(if (lifted) 16.dp else 4.dp, shape, clip = true)
        .background(CardPaper).clickable(onClick = onClick).dragTarget(viewport, seed), content = content)
}

@Composable
internal fun Perforation() {
    val dash = Sepia.copy(alpha = .48f)
    Canvas(Modifier.fillMaxWidth().height(14.dp)) {
        val y = size.height / 2
        drawLine(dash, Offset(0f, y), Offset(size.width, y), 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
    }
}

// Trace inward semicircles on both edges. The same outline clips paper, content, ripple and shadow.
internal fun ticketShape(y: Float, r: Float) = GenericShape { size, _ ->
    val w = size.width
    val h = size.height
    moveTo(r, 0f)
    arcTo(Rect(w - 2 * r, 0f, w, 2 * r), -90f, 90f, false)
    arcTo(Rect(w - r, y - r, w + r, y + r), -90f, -180f, false)
    arcTo(Rect(w - 2 * r, h - 2 * r, w, h), 0f, 90f, false)
    arcTo(Rect(0f, h - 2 * r, 2 * r, h), 90f, 90f, false)
    arcTo(Rect(-r, y - r, r, y + r), 90f, -180f, false)
    arcTo(Rect(0f, 0f, 2 * r, 2 * r), 180f, 90f, false)
    close()
}

@Composable
internal fun Ticket(place: Place, vm: PlacesViewModel, busy: Boolean, viewport: BoardViewport? = null, lifted: Boolean = false) {
    val ink = inkFor(place.addedBy)
    val picture = place.picture(thumb = true)
    val radius = with(LocalDensity.current) { 7.dp.toPx() }
    var bodyHeight by remember { mutableIntStateOf(0) }
    val shape = remember(bodyHeight, radius) { ticketShape(bodyHeight + radius, radius) }
    val admit = remember(place.kindLabel) { listOfNotNull("ADMIT TWO", place.kindLabel?.uppercase()).joinToString(" · ") }
    val number = remember(place.id) { ticketNumber(place.id) }
    Print(place.id, { vm.open(place.id, place) }, shape, viewport, lifted) {
        val canvas = viewport != null
        Column(Modifier.onSizeChanged { bodyHeight = it.height }) {
            Spacer(Modifier.fillMaxWidth().height(6.dp).background(ink))
            val body = if (canvas) Modifier.height(112.dp) else Modifier
            Row(body.padding(start = 12.dp, end = 12.dp, top = 9.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (canvas) 2.dp else 5.dp)) {
                    val lines = if (canvas) 1 else Int.MAX_VALUE
                    Text(admit, color = ink, maxLines = lines,
                        style = Typewriter, fontWeight = FontWeight.Bold, fontSize = 11.sp, overflow = TextOverflow.Ellipsis)
                    Text(place.name, style = Heading, maxLines = lines, overflow = TextOverflow.Ellipsis)
                    Text(place.area ?: place.city, style = Small, color = Sepia, maxLines = lines, overflow = TextOverflow.Ellipsis)
                    place.notes?.let { Text(it, style = Hand, color = Sepia, maxLines = if (canvas) 1 else 3,
                        overflow = TextOverflow.Ellipsis) }
                    Text("saved by ${place.addedByName}", style = handStyleFor(place.addedBy), color = ink, maxLines = lines)
                }
                if (canvas) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (picture == null) PinMark(place.pinned)
                        if (picture != null) CardPicture(vm, picture, TicketThumbCanvas,
                            Modifier.size(82.dp, 75.dp).clip(RoundedCornerShape(4.dp)))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (picture != null) PinMark(place.pinned)
                            Text(number, style = Typewriter, color = Sepia)
                        }
                    }
                }
            }
        }
        Perforation()
        if (canvas) {
            Row(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                PaperButton("We went!", { vm.toggle(place) }, fill = ink, color = CardPaper, enabled = !busy)
                Box(Modifier.weight(1f)) { PlaceLinks(place) }
            }
        } else {
            Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (picture != null) CardPicture(vm, picture, TicketThumbGrid,
                    Modifier.fillMaxWidth().aspectRatio(1.65f).clip(RoundedCornerShape(4.dp)))
                Row {
                    Text(number, Modifier.weight(1f), style = Typewriter, color = Sepia)
                    PinMark(place.pinned)
                }
                PaperButton("We went!", { vm.toggle(place) }, Modifier.fillMaxWidth(), ink, CardPaper, !busy)
                PlaceLinks(place)
            }
        }
    }
}

@Composable
internal fun PlaceLinks(place: Place) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        PaperButton("Maps ↗", { context.openLink(place.mapsLink()) }, Modifier.weight(1f))
        place.instagramUrl?.let { PaperButton("Reel ↗", { context.openLink(it) }, Modifier.weight(1f)) }
    }
}

/** A pushpin through the corner of a pinned card; nothing on the others. */
@Composable
internal fun PinMark(pinned: Boolean, modifier: Modifier = Modifier) {
    if (pinned) Icon(Icons.Rounded.PushPin, "Pinned", modifier.size(18.dp).graphicsLayer { rotationZ = 24f }, tint = Tomato)
}

/** "VISITED · 29 DEC", stamped slightly askew. */
@Composable
internal fun DateStamp(text: String, modifier: Modifier = Modifier) {
    val angle = if (rememberReducedMotion()) 0f else -2f
    Text(text, modifier.graphicsLayer { rotationZ = angle }
        .border(1.dp, Tomato, RoundedCornerShape(2.dp)).padding(horizontal = 4.dp, vertical = 2.dp),
        style = Typewriter, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Tomato, maxLines = 1,
        overflow = TextOverflow.Ellipsis)
}

/** The mustard wax seal with our shared average. */
@Composable
internal fun Seal(average: Double, size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).shadow(2.dp, CircleShape).background(Mustard)
        .padding(size / 14).border(1.dp, Espresso.copy(alpha = .35f), CircleShape), contentAlignment = Alignment.Center) {
        Text(average.toString(), color = Espresso, style = Heading, fontSize = (size.value * .36f).sp, maxLines = 1)
    }
}

/** Both scores and the seal, read-only so a card can't be rated by accident. Partner's score stays hidden until you rate. */
@Composable
internal fun Scores(
    ayush: Int?,
    amrita: Int?,
    average: Double?,
    mark: String,
    meAmrita: Boolean,
    modifier: Modifier = Modifier,
) {
    val revealed = (if (meAmrita) amrita else ayush) != null
    Row(modifier.fillMaxWidth().heightIn(min = if (average != null && revealed) 34.dp else 20.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (ayush == null && amrita == null) {
            Text("not rated yet", style = Hand, color = Sepia, maxLines = 1)
        } else {
            for (person in People) {
                val score = if (person == "amrita") amrita else ayush
                val isMine = (person == "amrita") == meAmrita
                val label = if (person == "amrita") "Amrita" else "Ayush"
                val shown = when {
                    score == null -> "$label $mark–"
                    !isMine && !revealed -> "$label rated"
                    else -> "$label $mark$score"
                }
                Text(shown, style = Small, fontWeight = FontWeight.Bold, color = inkFor(person), maxLines = 1)
            }
        }
        Spacer(Modifier.weight(1f))
        if (average != null && revealed) Seal(average, 34.dp)
    }
}

private val TapeCorners = listOf(true, false)

/** A visited place: a taped polaroid when there is a photo, otherwise a small keepsake card. */
@Composable
internal fun Memory(place: Place, vm: PlacesViewModel, viewport: BoardViewport? = null, lifted: Boolean = false) {
    val picture = place.picture(thumb = true)
    val reduced = rememberReducedMotion()
    val canvas = viewport != null
    val stamp = remember(place.visitedAt) { listOfNotNull("VISITED", stampDate(place.visitedAt)).joinToString(" · ") }
    val whereabouts = remember(place.area, place.city, place.kindLabel) {
        listOfNotNull(place.area ?: place.city, place.kindLabel).joinToString(" · ")
    }
    Print(place.id, { vm.open(place.id, place) }, RoundedCornerShape(2.dp), viewport, lifted) {
        if (picture != null) Box(Modifier.fillMaxWidth()) {
            CardPicture(vm, picture, if (canvas) PolaroidThumbCanvas else PolaroidThumbGrid, Modifier.padding(9.dp).fillMaxWidth()
                .then(if (canvas) Modifier.height(208.dp) else Modifier.aspectRatio(1f)).background(Paper), place.name)
            for (left in TapeCorners) {
                Spacer(Modifier.align(if (left) Alignment.TopStart else Alignment.BottomEnd)
                    .offset(y = if (left) 9.dp else (-9).dp).size(48.dp, 15.dp)
                    .graphicsLayer { rotationZ = if (reduced) 0f else -33f }
                    .background(Kraft.copy(alpha = .78f)).border(1.dp, CardPaper.copy(alpha = .45f)))
            }
        } else {
            Spacer(Modifier.fillMaxWidth().height(6.dp).background(inkFor(place.addedBy)))
        }
        Column((if (canvas) Modifier.weight(1f) else Modifier).padding(start = 12.dp, end = 12.dp,
            top = if (picture == null) 10.dp else 0.dp, bottom = 9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DateStamp(stamp, Modifier.weight(1f, fill = false))
                Spacer(Modifier.weight(1f))
                PinMark(place.pinned)
            }
            Text(place.name, style = Heading, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(whereabouts, style = Small, color = Sepia,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            place.bestDish?.let { Text("♥ $it", style = Hand, color = Tomato, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (canvas) Spacer(Modifier.weight(1f))
            Scores(place.ratingAyush, place.ratingAmrita, place.ratingAvg, "♥", vm.amrita)
        }
    }
}

/**
 * Both ratings with names, for the detail sheets. Your own row is tappable (again on the same mark clears it),
 * your partner's is only shown.
 */
@Composable
internal fun RatingRows(ayush: Int?, amrita: Int?, average: Double?, meAmrita: Boolean, busy: Boolean, stars: Boolean, rate: (Int) -> Unit) {
    val revealed = (if (meAmrita) amrita else ayush) != null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            for (person in People) {
                val mine = (person == "amrita") == meAmrita
                val score = if (person == "amrita") amrita else ayush
                val name = if (person == "amrita") "Amrita" else "Ayush"
                Row(Modifier.heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.width(62.dp), style = handStyleFor(person), color = inkFor(person), maxLines = 1)
                    if (!mine && score == null) {
                        Text("waiting on $name", style = Hand, color = Sepia, maxLines = 1)
                    } else if (!mine && !revealed) {
                        Text("rated · rate to reveal", style = Hand, color = Sepia, maxLines = 1)
                    } else for (value in 1..5) {
                        val on = value <= (score ?: 0)
                        val label = when {
                            !mine -> if (value == 1) "$name rated $score out of 5" else null
                            value == score -> "Clear your rating of $value"
                            else -> "Rate $value out of 5"
                        }
                        val tap = if (!mine) Modifier else Modifier.clip(CircleShape)
                            .clickable(enabled = !busy, role = Role.Button) { rate(value) }
                        Box(tap.size(38.dp, 42.dp), contentAlignment = Alignment.Center) {
                            Icon(if (stars) Icons.Rounded.Star else if (on) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                label, Modifier.size(if (mine) 24.dp else 18.dp),
                                tint = if (!on) (if (stars) Rule else Sepia) else if (stars) Mustard else Tomato)
                        }
                    }
                }
            }
        }
        if (average != null) Seal(average, 54.dp)
    }
}

@Composable
internal fun DishCard(dish: OrderAgainItem, vm: PlacesViewModel, pick: Boolean) {
    val context = LocalContext.current
    val label = remember(dish.category, dish.categoryLabel) {
        listOfNotNull("♥ LOVED", dish.categoryLabel.takeUnless { dish.category == OTHER_CATEGORY }?.uppercase()).joinToString(" · ")
    }
    val visited = remember(dish.visitedAt) { stampDate(dish.visitedAt) }
    Print(dish.itemId * 7 + dish.placeId, { vm.open(dish.placeId) }) {
        if (pick) Text("TONIGHT?", Modifier.fillMaxWidth().background(Mustard).padding(7.dp), color = Espresso, style = Typewriter)
        (dish.photoThumbUrl ?: dish.photoUrl)?.let {
            CardPicture(vm, it, DishThumb, Modifier.fillMaxWidth().aspectRatio(1.3f), dish.name)
        }
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(label, style = Typewriter, color = Tomato)
            Text(dish.name, style = Heading)
            dish.note?.let { Text("“$it”", style = handStyleFor(dish.item.addedBy), color = Sepia) }
            Text("${dish.placeName} · ${dish.area ?: dish.city}", style = Small, fontWeight = FontWeight.Bold)
            Text("loved by ${dish.lovedByName}", style = handStyleFor(dish.lovedBy), color = inkFor(dish.lovedBy))
            visited?.let { Text(it, style = Typewriter, color = Sepia) }
            PaperButton("Maps ↗", { context.openLink(dish.mapsLink()) })
        }
    }
}
