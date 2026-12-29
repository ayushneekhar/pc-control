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
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val MAX_COMMENT = 1000
private val shortDate = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
private val longDate = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/** "now", "12m", "5h", "yesterday", "3d", then a short date. Times are epoch seconds. */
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
        else -> then.format(if (then.year == today.year) shortDate else longDate)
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
    var draft by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf<Comment?>(null) }
    val now = remember(comments) { Instant.now().epochSecond }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("NOTES & COMMENTS", style = Typewriter, fontSize = 14.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            HorizontalDivider(Modifier.weight(1f), color = Rule)
        }
        comments.forEach { comment ->
            key(comment.id) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(comment.body, style = handStyleFor(comment.addedBy), color = inkFor(comment.addedBy))
                        Text("${comment.addedByName} · ${commentAge(comment.createdAt, now)}", style = Small, color = Sepia)
                    }
                    // The server lets Ayush (admin) tidy up any comment and Amrita her own.
                    if (!amrita || comment.addedBy == "amrita") {
                        IconButton(onClick = { deleting = comment }, enabled = !busy, modifier = Modifier.size(38.dp)) {
                            Icon(Icons.Rounded.DeleteOutline, "Delete comment", Modifier.size(18.dp), tint = Sepia)
                        }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PaperField(draft, { draft = it.take(MAX_COMMENT) }, Modifier.weight(1f), "Add a comment", !busy)
            PaperButton("Post", { post(draft) { draft = "" } }, fill = inkFor(if (amrita) "amrita" else "ayush"),
                color = CardPaper, enabled = draft.isNotBlank() && !busy)
        }
    }
    deleting?.let { comment ->
        ConfirmDelete("Delete this comment?", "“${comment.body.take(120)}”", { deleting = null }, { delete(comment) })
    }
}
