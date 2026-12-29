package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId

private const val MAX_COMMENT = 1000

/** "now", "12m", "5h", "yesterday", "3d", then a stamped date. Times are epoch seconds. */
internal fun commentAge(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val seconds = (now - at).coerceAtLeast(0)
    val then = Instant.ofEpochSecond(at).atZone(zone).toLocalDate()
    val today = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
    val days = today.toEpochDay() - then.toEpochDay()
    return when {
        seconds < 60 -> "now"
        seconds < 3600 -> "${seconds / 60}m"
        days <= 0L || seconds < 6 * 3600 -> "${seconds / 3600}h"
        days == 1L -> "yesterday"
        days < 7L -> "${days}d"
        else -> stampDate(then.toString(), year = then.year != today.year).orEmpty()
    }
}

/** Each comment in its author's ink and handwriting, with a box to add one underneath. */
@Composable
internal fun Comments(
    comments: List<Comment>,
    amrita: Boolean,
    busy: Boolean,
    post: (body: String, done: () -> Unit) -> Unit,
    delete: (Comment) -> Unit,
) {
    var deleting by remember { mutableStateOf<Comment?>(null) }
    val now = remember(comments) { Instant.now().epochSecond }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("NOTES & COMMENTS", style = Typewriter, fontSize = 14.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            HorizontalDivider(Modifier.weight(1f), color = Rule)
        }
        comments.forEach { comment ->
            key(comment.id) {
                // The server lets Ayush (admin) tidy up any comment and Amrita her own.
                CommentRow(comment, now, !amrita || comment.addedBy == "amrita", busy) { deleting = it }
            }
        }
        CommentComposer(amrita, busy, post)
    }
    deleting?.let { comment ->
        ConfirmDelete("Delete this comment?", "“${comment.body.take(120)}”", { deleting = null }, { delete(comment) })
    }
}

/** One comment. Skippable, so posting, deleting or typing elsewhere leaves the other rows alone. */
@Composable
private fun CommentRow(comment: Comment, now: Long, deletable: Boolean, busy: Boolean, delete: (Comment) -> Unit) {
    val byline = remember(comment.addedByName, comment.createdAt, now) {
        "${comment.addedByName} · ${commentAge(comment.createdAt, now)}"
    }
    Row(verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(comment.body, style = handStyleFor(comment.addedBy), color = inkFor(comment.addedBy))
            Text(byline, style = Small, color = Sepia)
        }
        if (deletable) {
            IconButton(onClick = { delete(comment) }, enabled = !busy, modifier = Modifier.size(38.dp)) {
                Icon(Icons.Rounded.DeleteOutline, "Delete comment", Modifier.size(18.dp), tint = Sepia)
            }
        }
    }
}

/** The new-comment box. Its draft lives here, so each keystroke recomposes this row rather than the whole sheet. */
@Composable
private fun CommentComposer(amrita: Boolean, busy: Boolean, post: (body: String, done: () -> Unit) -> Unit) {
    var draft by rememberSaveable { mutableStateOf("") }
    val me = if (amrita) "amrita" else "ayush"
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PaperField(draft, { draft = it.take(MAX_COMMENT) }, Modifier.weight(1f), "Add a comment", !busy,
            style = handStyleFor(me))
        PaperButton("Post", { post(draft) { draft = "" } }, fill = inkFor(me), color = CardPaper,
            enabled = draft.isNotBlank() && !busy)
    }
}
