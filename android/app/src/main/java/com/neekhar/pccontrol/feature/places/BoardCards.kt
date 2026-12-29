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
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

@Composable
internal fun Print(
    seed: Long,
    onClick: () -> Unit,
    shape: Shape = RoundedCornerShape(6.dp),
    viewport: BoardViewport? = null,
    lifted: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val angle = tilt(seed, rememberReducedMotion())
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
    Print(place.id, { vm.open(place.id, place) }, shape, viewport, lifted) {
        val canvas = viewport != null
        Column(Modifier.onSizeChanged { bodyHeight = it.height }) {
            Spacer(Modifier.fillMaxWidth().height(6.dp).background(ink))
            val body = if (canvas) Modifier.height(112.dp) else Modifier
            Row(body.padding(start = 12.dp, end = 12.dp, top = 9.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (canvas) 2.dp else 5.dp)) {
                    val lines = if (canvas) 1 else Int.MAX_VALUE
                    Text("ADMIT TWO · ${place.categoryLabel.uppercase()}", color = ink, maxLines = lines,
                        style = Typewriter, fontWeight = FontWeight.Bold, fontSize = 11.sp, overflow = TextOverflow.Ellipsis)
                    Text(place.name, style = Heading, maxLines = lines, overflow = TextOverflow.Ellipsis)
                    Text(place.area ?: place.city, style = Small, color = Sepia, maxLines = lines, overflow = TextOverflow.Ellipsis)
                    place.notes?.let { Text(it, style = Hand, color = Sepia, maxLines = if (canvas) 1 else 3,
                        overflow = TextOverflow.Ellipsis) }
                    Text("saved by ${place.addedByName}", style = handStyleFor(place.addedBy), color = ink, maxLines = lines)
                }
                if (canvas) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (picture != null) Picture(vm, picture, Modifier.size(82.dp, 75.dp).clip(RoundedCornerShape(4.dp)))
                        Text("No. ${place.id.toString().padStart(4, '0')}", style = Typewriter, color = Sepia)
                    }
                }
            }
        }
        Perforation()
        if (canvas) {
            Row(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                PaperButton("We went!", { vm.toggle(place) }, fill = ink, color = CardPaper, enabled = !busy)
                Box(Modifier.weight(1f)) { PlaceLinks(place) }
                Pin(place, vm, busy)
            }
        } else {
            Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (picture != null) Picture(vm, picture, Modifier.fillMaxWidth().aspectRatio(1.65f).clip(RoundedCornerShape(4.dp)))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("No. ${place.id.toString().padStart(4, '0')}", Modifier.weight(1f), style = Typewriter, color = Sepia)
                    Pin(place, vm, busy)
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
        PaperButton("Maps", { context.openLink(place.mapsLink()) }, Modifier.weight(1f))
        place.instagramUrl?.let { PaperButton("Reel", { context.openLink(it) }, Modifier.weight(1f)) }
    }
}

@Composable
internal fun Pin(place: Place, vm: PlacesViewModel, busy: Boolean) = PinButton(place.pinned, busy) { vm.pin(place) }

@Composable
internal fun PinButton(pinned: Boolean, busy: Boolean, toggle: () -> Unit) {
    PaperButton(if (pinned) "Unpin" else "Pin", toggle,
        fill = if (pinned) Mustard else Kraft, color = if (pinned) Espresso else Ink, enabled = !busy)
}

@Composable
internal fun Polaroid(place: Place, vm: PlacesViewModel, busy: Boolean, viewport: BoardViewport? = null,
    lifted: Boolean = false, addPhotos: () -> Unit) {
    val reduced = rememberReducedMotion()
    Print(place.id, { vm.open(place.id, place) }, RoundedCornerShape(2.dp), viewport, lifted) {
        val canvas = viewport != null
        Box(Modifier.fillMaxWidth()) {
            val picture = place.picture(thumb = true)
            val frame = Modifier.padding(9.dp).fillMaxWidth()
                .then(if (canvas) Modifier.height(192.dp) else Modifier.aspectRatio(1f)).background(Paper)
            if (picture != null) {
                Picture(vm, picture, frame, place.name)
            } else {
                Box(frame.dashedFrame().clickable(enabled = !busy, onClick = addPhotos), contentAlignment = Alignment.Center) {
                    Text("+ Add photos", style = Hand, color = Sepia)
                }
            }
            Box(Modifier.align(Alignment.TopEnd).padding(13.dp)) { Pin(place, vm, busy) }
            for (left in listOf(true, false)) {
                Spacer(Modifier.align(if (left) Alignment.TopStart else Alignment.BottomEnd)
                    .offset(y = if (left) 9.dp else (-9).dp).size(48.dp, 15.dp)
                    .graphicsLayer { rotationZ = if (reduced) 0f else -33f }
                    .background(Kraft.copy(alpha = .78f)).border(1.dp, CardPaper.copy(alpha = .45f)))
            }
        }
        Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(listOfNotNull("VISITED", stampDate(place.visitedAt)).joinToString(" · "),
                Modifier.graphicsLayer { rotationZ = if (reduced) 0f else -2f }
                    .border(1.dp, Tomato, RoundedCornerShape(2.dp)).padding(horizontal = 4.dp, vertical = 2.dp),
                style = Typewriter, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Tomato)
            val lines = if (canvas) 1 else Int.MAX_VALUE
            Text(place.name, style = Heading, maxLines = lines, overflow = TextOverflow.Ellipsis)
            Text(place.area ?: place.city, style = Small, color = Sepia, maxLines = lines, overflow = TextOverflow.Ellipsis)
            place.bestDish?.let { Text("♥ $it", style = Hand, color = Tomato, maxLines = lines, overflow = TextOverflow.Ellipsis) }
            Ratings(place, vm, busy)
        }
    }
}

@Composable
internal fun Ratings(place: Place, vm: PlacesViewModel, busy: Boolean) {
    val mine = place.rating(vm.amrita)
    val partner = if (vm.amrita) "Ayush" else "Amrita"
    val me = if (vm.amrita) "Amrita" else "Ayush"
    Column {
        Row(Modifier.fillMaxWidth()) {
            for (rating in 1..5) {
                Box(Modifier.weight(1f).height(40.dp).clickable(enabled = !busy, role = Role.Button) {
                    vm.rate(place, rating)
                }, contentAlignment = Alignment.Center) {
                    Icon(if (rating <= (mine ?: 0)) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        if (mine == rating) "Clear your rating of $rating" else "Rate $rating out of 5",
                        Modifier.size(21.dp), tint = if (rating <= (mine ?: 0)) Tomato else Sepia)
                }
            }
        }
        val average = place.ratingAvg
        if (average == null) {
            val waiting = if (place.rating(!vm.amrita) == null) partner else me
            Text("waiting on $waiting", Modifier.background(Mustard.copy(alpha = .23f)).padding(5.dp),
                style = Hand, color = Sepia)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(44.dp).shadow(2.dp, CircleShape).background(Mustard)
                    .padding(3.dp).border(1.dp, Espresso.copy(alpha = .35f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Text(average.toString(), color = Espresso, style = Heading, fontSize = 16.sp)
                }
                Column {
                    Text("Ayush  ${place.ratingAyush}", style = Small, color = Forest)
                    Text("Amrita  ${place.ratingAmrita}", style = Small, color = Clay)
                }
            }
        }
    }
}

@Composable
internal fun DishCard(dish: OrderAgainItem, vm: PlacesViewModel, pick: Boolean) {
    val context = LocalContext.current
    Print(dish.itemId * 7 + dish.placeId, { vm.open(dish.placeId) }) {
        if (pick) Text("TONIGHT?", Modifier.fillMaxWidth().background(Mustard).padding(7.dp), color = Espresso, style = Typewriter)
        (dish.photoThumbUrl ?: dish.photoUrl)?.let {
            Picture(vm, it, Modifier.fillMaxWidth().aspectRatio(1.3f), dish.name)
        }
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("♥ LOVED · ${dish.categoryLabel.uppercase()}", style = Typewriter, color = Tomato)
            Text(dish.name, style = Heading)
            dish.note?.let { Text("“$it”", style = handStyleFor(dish.item.addedBy), color = Sepia) }
            Text("${dish.placeName} · ${dish.area ?: dish.city}", style = Small, fontWeight = FontWeight.Bold)
            Text("loved by ${dish.lovedByName}", style = handStyleFor(dish.lovedBy), color = inkFor(dish.lovedBy))
            stampDate(dish.visitedAt)?.let { Text(it, style = Typewriter, color = Sepia) }
            PaperButton("Maps", { context.openLink(dish.mapsLink()) })
        }
    }
}
