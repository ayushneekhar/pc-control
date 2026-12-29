@file:OptIn(ExperimentalLayoutApi::class)

package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** What can be done with an entry's photos. */
internal class PhotoActions(
    val add: () -> Unit,
    val patch: (PlacePhoto, JsonObject) -> Unit,
    val delete: (PlacePhoto) -> Unit,
)

/** An entry's photos, or a quiet row to add the first. [dishes] is null where photos can't be tagged with one. */
@Composable
internal fun Filmstrip(
    photos: List<PlacePhoto>,
    images: ImageSource,
    busy: Boolean,
    actions: PhotoActions,
    dishes: List<PlaceItem>? = null,
    fallback: String? = null,
    open: (Long) -> Unit,
) {
    if (photos.isEmpty()) {
        if (fallback != null) Picture(images, fallback, Modifier.fillMaxWidth().height(180.dp))
        Box(Modifier.fillMaxWidth().height(64.dp).dashedFrame()
            .clickable(enabled = !busy, role = Role.Button, onClick = actions.add), contentAlignment = Alignment.Center) {
            Text("+ Add photos", style = Hand, color = Sepia)
        }
        return
    }
    val pager = rememberPagerState(initialPage = photos.indexOfFirst { it.isCover }.coerceAtLeast(0)) { photos.size }
    val strip = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val index = pager.currentPage.coerceIn(photos.indices)
    val photo = photos[index]
    LaunchedEffect(index) { strip.scrollToItem(index) }
    Column(Modifier.background(CardPaper).padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalPager(pager, key = { photos[it].id }, modifier = Modifier.fillMaxWidth().height(244.dp)) { page ->
            val frame = photos[page]
            Picture(images, frame.url, Modifier.fillMaxSize().background(Espresso).clickable { open(frame.id) },
                frame.caption ?: "Open photo ${page + 1}", ContentScale.Fit)
        }
        LazyRow(state = strip, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            itemsIndexed(photos, key = { _, frame -> frame.id }) { position, frame ->
                Picture(images, frame.thumbUrl, Modifier.size(54.dp)
                    .border(2.dp, if (position == index) Tomato else Color.Transparent)
                    .padding(3.dp).clickable { scope.launch { pager.scrollToPage(position) } },
                    "Show photo ${position + 1}")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${index + 1}/${photos.size}", style = Typewriter)
            Text(photo.uploadedByName, Modifier.background(inkFor(photo.uploadedBy).copy(alpha = .12f)).padding(4.dp),
                color = inkFor(photo.uploadedBy), style = handStyleFor(photo.uploadedBy))
            Spacer(Modifier.weight(1f))
            PaperButton("Add photos", actions.add, fill = Ink, color = Paper, enabled = !busy)
        }
    }
    key(photo.id) { PhotoControls(photo, dishes, busy, actions) }
}

@Composable
private fun PhotoControls(photo: PlacePhoto, dishes: List<PlaceItem>?, busy: Boolean, actions: PhotoActions) {
    var caption by rememberSaveable(photo.caption) { mutableStateOf(photo.caption.orEmpty()) }
    var confirm by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        PaperField(caption, { caption = it.take(300) }, Modifier.weight(1f), "Add a caption", !busy,
            style = handStyleFor(photo.uploadedBy))
        if (caption != photo.caption.orEmpty()) {
            PaperButton("Save", { actions.patch(photo, photoCaption(caption)) }, fill = Forest, color = Paper, enabled = !busy)
        }
        IconButton(onClick = { confirm = true }, enabled = !busy) {
            Icon(Icons.Rounded.Delete, "Delete photo", tint = Tomato)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (photo.isCover) {
            Text("★ Cover", color = Espresso, modifier = Modifier.background(Mustard).padding(8.dp), style = Small)
        } else {
            PaperButton("☆ Set cover", { actions.patch(photo, makeCover) }, enabled = !busy)
        }
        if (dishes?.isEmpty() == true) {
            Text("Add a dish below to tag it", Modifier.padding(8.dp), style = Small, color = Sepia)
        } else if (dishes != null) {
            ChoiceMenu("Tag a dish", photo.itemId?.toString(), dishes.map { it.id.toString() to it.name },
                emptyLabel = "No dish", enabled = !busy) { actions.patch(photo, photoTag(it?.toLong())) }
        }
    }
    if (confirm) ConfirmDelete("Delete photo?", "This removes the photo from your shared scrapbook.",
        { confirm = false }, { actions.delete(photo) })
}

@Composable
internal fun Lightbox(photos: List<PlacePhoto>, index: Int, images: ImageSource, dismiss: () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val pager = rememberPagerState(initialPage = index) { photos.size }
        val current = pager.currentPage.coerceIn(photos.indices)
        val photo = photos[current]
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(pager, modifier = Modifier.fillMaxSize()) { page ->
                val frame = photos[page]
                Picture(images, frame.url, Modifier.fillMaxSize(), frame.caption ?: frame.itemName, ContentScale.Fit)
            }
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${current + 1} / ${photos.size}", style = Typewriter, color = Color.White)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, "Close photo", tint = Color.White) }
                }
                Spacer(Modifier.weight(1f))
                Text(listOfNotNull(photo.uploadedByName, photo.itemName, photo.caption).joinToString(" · "),
                    Modifier.background(Color.Black.copy(alpha = .65f)).padding(8.dp), color = Color.White, style = handStyleFor(photo.uploadedBy))
            }
        }
    }
}
