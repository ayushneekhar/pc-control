package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.ui.rememberReducedMotion

// Photo postcard decode bounds: a 300dp adaptive column tops out near 600dp; a canvas snapshot is 300dp less the mat.
private val SnapshotGrid = DpSize(600.dp, 228.dp)
private val SnapshotCanvas = DpSize(282.dp, 228.dp)

/** The red and green slanted edge of an airmail envelope, around the paper in the middle. */
@Composable
private fun Modifier.airmailEdge(): Modifier {
    val red = Tomato
    val green = Forest
    val paper = CardPaper
    return clipToBounds().drawWithCache {
        val edge = 6.dp.toPx()
        val stripe = 11.dp.toPx()
        onDrawBehind {
            var x = -size.height
            var index = 0
            while (x < size.width) {
                if (index % 2 == 0) drawLine(if (index % 4 == 0) red else green,
                    Offset(x, size.height), Offset(x + size.height, 0f), stripe * .7f)
                x += stripe
                index++
            }
            drawRect(paper, Offset(edge, edge), Size(size.width - 2 * edge, size.height - 2 * edge))
        }
    }.padding(6.dp)
}

/** Where the stamp goes: a dashed box that only hints at the kind until the postcard has been sent. */
@Composable
private fun StampBox(kind: AdventureKind, stamped: Boolean, modifier: Modifier = Modifier) {
    val angle = if (stamped && !rememberReducedMotion()) 4f else 0f
    val frame = if (stamped) Modifier.background(Forest).padding(3.dp).border(1.dp, CardPaper.copy(alpha = .7f))
        else Modifier.dashedFrame()
    Box(modifier.size(56.dp, 60.dp).graphicsLayer { rotationZ = angle }.then(frame), contentAlignment = Alignment.Center) {
        Text(kind.label.uppercase(), Modifier.padding(3.dp), style = Typewriter, fontSize = 11.sp, lineHeight = 13.sp,
            fontWeight = FontWeight.Bold, color = if (stamped) CardPaper else Sepia.copy(alpha = .7f), textAlign = TextAlign.Center)
    }
}

/** The round Courier cancellation mark with the day we did it. */
@Composable
private fun Postmark(card: Adventure, modifier: Modifier = Modifier) {
    val angle = if (rememberReducedMotion()) 0f else -9f
    val ink = Tomato
    val day = remember(card.doneAt) { stampDate(card.doneAt) ?: "✓" }
    val year = remember(card.doneAt) { card.doneAt?.take(4) }
    Box(modifier.size(76.dp).graphicsLayer { rotationZ = angle }.background(CardPaper.copy(alpha = .86f), CircleShape)
        .border(1.5.dp, ink, CircleShape).padding(4.dp).border(1.dp, ink.copy(alpha = .6f), CircleShape),
        contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("DID IT", style = Typewriter, fontSize = 10.sp, lineHeight = 12.sp, color = ink)
            Text(day, style = Typewriter, fontSize = 13.sp, lineHeight = 15.sp,
                fontWeight = FontWeight.Bold, color = ink, maxLines = 1)
            year?.let { Text(it, style = Typewriter, fontSize = 10.sp, lineHeight = 12.sp, color = ink) }
        }
    }
}

/** One dot for easy, three for a big one. */
@Composable
internal fun EffortDots(effort: Effort, modifier: Modifier = Modifier) {
    Row(modifier.semantics { contentDescription = "Effort: ${effort.label}" }, horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        for (step in Effort.entries) {
            val fill = if (step <= effort) Modifier.background(Tomato, CircleShape) else Modifier.border(1.dp, Sepia, CircleShape)
            Spacer(Modifier.size(8.dp).then(fill))
        }
    }
}

@Composable
internal fun IdeaPostcard(card: Adventure, vm: ActivitiesViewModel, busy: Boolean, viewport: BoardViewport? = null, lifted: Boolean = false) {
    Print(card.id, { vm.open(card.id, card) }, RoundedCornerShape(3.dp), viewport, lifted) {
        Column((if (viewport != null) Modifier.fillMaxSize() else Modifier.height(card.lattice.height.dp)).airmailEdge()
            .padding(start = 12.dp, end = 10.dp, top = 9.dp, bottom = 8.dp)) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PostcardText(card, Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StampBox(card.kind, stamped = false)
                    PinMark(card.pinned)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                PaperButton("We did it!", { vm.toggle(card) }, fill = inkFor(card.addedBy), color = CardPaper, enabled = !busy)
                EffortDots(card.effort)
                Text("from ${card.addedByName}", Modifier.weight(1f), style = handStyleFor(card.addedBy), color = inkFor(card.addedBy),
                    textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** "Venue, Area · Half day · Outdoor", recomputed only when one of its parts changes. */
@Composable
private fun rememberPostcardFacts(card: Adventure): String =
    remember(card.venue, card.area, card.duration, card.setting, card.budget) {
        listOf(card.whereabouts, card.facts).filter { it.isNotEmpty() }.joinToString(" · ")
    }

/** Title, whereabouts, facts and the handwritten note of an idea. */
@Composable
private fun PostcardText(card: Adventure, modifier: Modifier) {
    val facts = rememberPostcardFacts(card)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(card.title, style = Heading, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (facts.isNotEmpty()) Text(facts, style = Small, color = Sepia, maxLines = 1, overflow = TextOverflow.Ellipsis)
        card.notes?.let {
            Text(it, style = handStyleFor(card.addedBy), color = inkFor(card.addedBy), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A done activity: the photo postcard, or a stamped blank one while there is no photo. */
@Composable
internal fun StampedPostcard(card: Adventure, vm: ActivitiesViewModel, viewport: BoardViewport? = null, lifted: Boolean = false) {
    val cover = card.cover
    val canvas = viewport != null
    Print(card.id, { vm.open(card.id, card) }, RoundedCornerShape(3.dp), viewport, lifted) {
        if (cover != null) {
            Box(Modifier.padding(9.dp)) {
                CardPicture(vm, cover.thumbUrl, if (canvas) SnapshotCanvas else SnapshotGrid,
                    Modifier.fillMaxWidth().height(228.dp).background(Paper), card.title)
                StampBox(card.kind, stamped = true, Modifier.align(Alignment.TopEnd).padding(8.dp))
                Postmark(card, Modifier.align(Alignment.TopEnd).padding(top = 34.dp, end = 42.dp))
                PinMark(card.pinned, Modifier.align(Alignment.TopStart).padding(5.dp))
            }
            Column((if (canvas) Modifier.weight(1f) else Modifier).padding(start = 12.dp, end = 12.dp, bottom = 9.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(card.title, style = Heading, maxLines = 2, overflow = TextOverflow.Ellipsis)
                LatestWords(card)
                if (canvas) Spacer(Modifier.weight(1f))
                Scores(card.ratingAyush, card.ratingAmrita, card.ratingAvg, "♥", vm.amrita)
            }
        } else {
            Column((if (canvas) Modifier.fillMaxSize() else Modifier.height(card.lattice.height.dp)).airmailEdge()
                .padding(start = 12.dp, end = 10.dp, top = 9.dp, bottom = 6.dp)) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(card.title, style = Heading, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val whereabouts = remember(card.venue, card.area) { card.whereabouts }
                        if (whereabouts.isNotEmpty()) Text(whereabouts, style = Small, color = Sepia, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        LatestWords(card)
                        PinMark(card.pinned)
                    }
                    Box(Modifier.size(112.dp, 104.dp)) {
                        StampBox(card.kind, stamped = true, Modifier.align(Alignment.TopEnd))
                        Postmark(card, Modifier.align(Alignment.BottomStart))
                    }
                }
                Scores(card.ratingAyush, card.ratingAmrita, card.ratingAvg, "♥", vm.amrita)
            }
        }
    }
}

/** The newest comment in its writer's hand, or our note. */
@Composable
private fun LatestWords(card: Adventure) {
    val comment = remember(card.comments) { card.comments.maxByOrNull { it.createdAt } }
    val text = comment?.body ?: card.notes ?: return
    val person = comment?.addedBy ?: card.addedBy
    Text(text, style = handStyleFor(person), color = inkFor(person), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** The reveal behind both shuffles. */
@Composable
internal fun DealtPostcard(dealt: Dealt, state: ActivitiesState, vm: ActivitiesViewModel) {
    val card = dealt.idea
    val pool = remember(state.activities, dealt.shuffle, state.filters) { state.activities.pool(dealt.shuffle, state.filters).size }
    val facts = rememberPostcardFacts(card)
    DealtCard(card.id, dealt.shuffle.banner, pool,
        { vm.deal(dealt.shuffle) }, { vm.open(card.id, card) }, vm::closeDeal) {
        StampBox(card.kind, stamped = false)
        Text(card.title, style = Heading, textAlign = TextAlign.Center)
        if (facts.isNotEmpty()) Text(facts, style = Small, color = Sepia, textAlign = TextAlign.Center)
        card.notes?.let {
            Text(it, style = handStyleFor(card.addedBy), color = inkFor(card.addedBy), textAlign = TextAlign.Center, maxLines = 4,
                overflow = TextOverflow.Ellipsis)
        }
        EffortDots(card.effort)
        Text("from ${card.addedByName}", style = handStyleFor(card.addedBy), color = inkFor(card.addedBy))
    }
}
