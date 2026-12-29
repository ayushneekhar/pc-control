package com.neekhar.pccontrol.feature.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcListCard

/**
 * The "Us" card: the last thing we did together, then what is still waiting on each scrapbook page.
 * [open] takes a board and, for the memory, the entry on it. [image] resolves a thumbnail to a URL and its headers.
 */
@Composable
internal fun ScrapbookCard(
    summary: ScrapbookSummary?,
    image: (String) -> Pair<String, Map<String, String>>,
    open: (board: String, item: Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    PcListCard(modifier) {
        summary?.latest?.let { latest ->
            LatestMemory(latest, image) { open(latest.board, latest.id) }
            HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
        }
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            WaitingCount("Places", summary?.places, "to try", Modifier.weight(1f)) { open("places", null) }
            VerticalDivider(Modifier.fillMaxHeight().padding(vertical = 14.dp), thickness = 0.5.dp, color = colors.hairline)
            WaitingCount("Movies", summary?.movies, "to watch", Modifier.weight(1f)) { open("movies", null) }
            VerticalDivider(Modifier.fillMaxHeight().padding(vertical = 14.dp), thickness = 0.5.dp, color = colors.hairline)
            WaitingCount("Activities", summary?.activities, "ideas", Modifier.weight(1f)) { open("activities", null) }
        }
    }
}

@Composable
private fun LatestMemory(latest: ScrapbookLatest, image: (String) -> Pair<String, Map<String, String>>, onClick: () -> Unit) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        latest.thumbUrl?.takeIf { it.isNotBlank() }?.let { path ->
            val context = LocalContext.current
            val (url, headers) = image(path)
            val request = remember(context, url, headers) {
                ImageRequest.Builder(context).data(url)
                    .httpHeaders(NetworkHeaders.Builder().apply { headers.forEach { (name, value) -> set(name, value) } }.build())
                    .build()
            }
            AsyncImage(
                model = request, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(colors.surfaceRaised),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(latest.title, color = colors.text, style = type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(latest.caption(), color = colors.textDim, style = type.caption.tabular(), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            latest.comment?.let {
                Text("${it.byName}: ${it.body}", color = colors.textFaint, style = type.caption, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun WaitingCount(label: String, count: ScrapbookCount?, unit: String, modifier: Modifier, onClick: () -> Unit) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    Column(
        modifier.clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, color = colors.textFaint, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(count?.wanted?.toString() ?: "–", color = colors.text, style = type.metricValue.tabular(), maxLines = 1)
            Text(unit, Modifier.padding(bottom = PcDimens.Space1 / 2), color = colors.textDim, style = type.metricUnit,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
