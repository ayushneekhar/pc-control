package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
private fun Print(seed: Long, onClick: () -> Unit, color: Color = CardPaper, content: @Composable ColumnScope.() -> Unit) {
    val angle = tilt(seed, rememberReducedMotion())
    val shape = RoundedCornerShape(if (color == Color.White) 1.dp else 6.dp)
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp).graphicsLayer { rotationZ = angle }
        .shadow(4.dp, shape).background(color).clickable(onClick = onClick), content = content)
}

@Composable
internal fun Perforation(notches: Boolean = false) {
    Canvas(Modifier.fillMaxWidth().height(14.dp)) {
        val y = size.height / 2
        drawLine(Sepia.copy(alpha = .48f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
        if (notches) {
            drawCircle(Paper, y, Offset(0f, y))
            drawCircle(Paper, y, Offset(size.width, y))
        }
    }
}

@Composable
internal fun Ticket(place: Place, vm: PlacesViewModel, busy: Boolean) {
    val ink = inkFor(place.addedBy)
    Print(place.id, { vm.open(place.id, place) }) {
        Spacer(Modifier.fillMaxWidth().height(6.dp).background(ink))
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("ADMIT TWO · ${place.categoryLabel.uppercase()}", color = ink,
                style = Typewriter, fontWeight = FontWeight.Bold, fontSize = 11.sp)
            if (place.pinned) Text("PINNED", style = Typewriter, color = Tomato)
            Text(place.name, style = Heading)
            Text(place.area ?: place.city, style = Small, color = Sepia)
            place.notes?.let { Text(it, style = Hand, color = Sepia, maxLines = 3, overflow = TextOverflow.Ellipsis) }
            Text("saved by ${place.addedByName}", style = Hand, color = ink, fontSize = 14.sp)
        }
        Perforation(notches = true)
        Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val picture = place.picture(thumb = true)
            if (picture != null) {
                Picture(vm, picture, Modifier.fillMaxWidth().aspectRatio(1.65f).clip(RoundedCornerShape(4.dp)))
            } else {
                Text("No. ${place.id.toString().padStart(4, '0')}", style = Typewriter, color = Sepia)
            }
            PaperButton("We went!", { vm.toggle(place) }, Modifier.fillMaxWidth(), ink, CardPaper, !busy)
            PlaceLinks(place)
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
internal fun Pin(place: Place, vm: PlacesViewModel, busy: Boolean) {
    PaperButton(if (place.pinned) "Unpin" else "Pin", { vm.pin(place) },
        fill = if (place.pinned) Mustard else CardPaper, enabled = !busy)
}

@Composable
internal fun Polaroid(place: Place, vm: PlacesViewModel, busy: Boolean, addPhotos: () -> Unit) {
    val reduced = rememberReducedMotion()
    Print(place.id, { vm.open(place.id, place) }, Color.White) {
        Box(Modifier.fillMaxWidth()) {
            val picture = place.picture(thumb = true)
            val frame = Modifier.padding(9.dp).fillMaxWidth().aspectRatio(1f).background(Paper)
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
            Text(place.name, style = Heading)
            Text(place.area ?: place.city, style = Small, color = Sepia)
            place.bestDish?.let { Text("♥ $it", style = Hand, color = Tomato) }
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
            Text("waiting on $waiting", Modifier.background(Color(0xFFFFEEAD)).padding(5.dp),
                style = Hand, fontSize = 14.sp, color = Sepia)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(44.dp).shadow(2.dp, CircleShape).background(Mustard)
                    .padding(3.dp).border(1.dp, Ink.copy(alpha = .35f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Text(average.toString(), style = Heading, fontSize = 16.sp)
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
        if (pick) Text("TONIGHT?", Modifier.fillMaxWidth().background(Mustard).padding(7.dp), style = Typewriter)
        (dish.photoThumbUrl ?: dish.photoUrl)?.let {
            Picture(vm, it, Modifier.fillMaxWidth().aspectRatio(1.3f), dish.name)
        }
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("♥ LOVED · ${dish.categoryLabel.uppercase()}", style = Typewriter, color = Tomato)
            Text(dish.name, style = Heading)
            dish.note?.let { Text("“$it”", style = Hand, color = Sepia) }
            Text("${dish.placeName} · ${dish.area ?: dish.city}", style = Small, fontWeight = FontWeight.Bold)
            Text("loved by ${dish.lovedByName}", style = Hand, color = inkFor(dish.lovedBy))
            stampDate(dish.visitedAt)?.let { Text(it, style = Typewriter, color = Sepia) }
            PaperButton("Maps", { context.openLink(dish.mapsLink()) })
        }
    }
}
