package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.material3.Typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import kotlin.random.Random

internal val Paper = Color(0xFFF5EEDC)
internal val Kraft = Color(0xFFE8DAC3)
internal val CardPaper = Color(0xFFFFFDF7)
internal val Ink = Color(0xFF2A2420)
internal val Sepia = Color(0xFF6E5E52)
internal val Tomato = Color(0xFFD84B35)
internal val Forest = Color(0xFF3F6A4A)
internal val Clay = Color(0xFFC45B3E)
internal val Mustard = Color(0xFFD99B26)
internal val Rule = Ink.copy(alpha = .2f)
internal fun inkFor(person: String) = if (person == "amrita") Clay else Forest

internal val Heading = TextStyle(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 25.sp)
internal val Hand = TextStyle(fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic, fontSize = 16.sp, lineHeight = 20.sp)
internal val Typewriter = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp)
internal val Small = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, lineHeight = 17.sp)

private val PaperColors = lightColorScheme(
    primary = Forest, onPrimary = CardPaper, secondary = Clay, error = Tomato,
    background = Paper, onBackground = Ink, surface = CardPaper, onSurface = Ink,
    surfaceContainer = Paper, surfaceContainerHigh = CardPaper, surfaceVariant = Kraft,
    onSurfaceVariant = Sepia, outline = Sepia, outlineVariant = Rule,
)

@Composable
internal fun PaperTheme(content: @Composable () -> Unit) {
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val oldStatus = bars?.isAppearanceLightStatusBars
        val oldNav = bars?.isAppearanceLightNavigationBars
        bars?.isAppearanceLightStatusBars = true
        bars?.isAppearanceLightNavigationBars = true
        onDispose {
            if (oldStatus != null) bars?.isAppearanceLightStatusBars = oldStatus
            if (oldNav != null) bars?.isAppearanceLightNavigationBars = oldNav
        }
    }
    MaterialTheme(colorScheme = PaperColors, typography = Typography()) {
        CompositionLocalProvider(LocalContentColor provides Ink, content = content)
    }
}

internal fun Modifier.paperGrain() = background(Paper).drawWithCache {
    val random = Random(42)
    val specks = List((size.width * size.height / 450).toInt()) {
        Offset(random.nextFloat() * size.width, random.nextFloat() * size.height)
    }
    onDrawBehind {
        drawPoints(specks, androidx.compose.ui.graphics.PointMode.Points, Sepia.copy(alpha = .12f), .55.dp.toPx())
    }
}

internal fun Modifier.dashedFrame() = drawWithCache {
    val stroke = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())))
    onDrawBehind { drawRect(Sepia.copy(alpha = .55f), style = stroke) }
}

@Composable
internal fun PaperButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color = Kraft,
    color: Color = Ink,
    enabled: Boolean = true,
    style: TextStyle = Small.copy(fontWeight = FontWeight.SemiBold),
) {
    Box(
        modifier.clip(RoundedCornerShape(18.dp)).background(if (enabled) fill else Kraft)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 36.dp).padding(horizontal = 11.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = style, color = if (enabled) color else Sepia, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun PaperField(
    value: String,
    change: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    enabled: Boolean = true,
    lines: Int = 1,
) {
    val shape = RoundedCornerShape(8.dp)
    BasicTextField(
        value, change, modifier.background(CardPaper, shape).border(1.dp, Rule, shape)
            .heightIn(min = 44.dp).padding(11.dp).semantics { contentDescription = placeholder },
        textStyle = Small.copy(color = Ink, fontSize = 15.sp, lineHeight = 20.sp),
        enabled = enabled, cursorBrush = SolidColor(Forest), singleLine = lines == 1, minLines = lines,
        decorationBox = { input ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(placeholder, style = Small, color = Sepia)
                input()
            }
        },
    )
}

@Composable
internal fun Picture(
    vm: PlacesViewModel,
    path: String,
    modifier: Modifier,
    description: String? = null,
    scale: ContentScale = ContentScale.Crop,
) {
    val context = LocalContext.current
    val (url, headers) = vm.image(path) ?: return
    val request = remember(context, url, headers) {
        ImageRequest.Builder(context).data(url)
            .httpHeaders(NetworkHeaders.Builder().apply {
                headers.forEach { (name, value) -> set(name, value) }
            }.build()).build()
    }
    AsyncImage(model = request, contentDescription = description, contentScale = scale, modifier = modifier)
}

internal fun Context.openLink(url: String) {
    val uri = Uri.parse(url)
    if (uri.scheme?.lowercase() !in setOf("https", "http")) return
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }.onFailure {
        Toast.makeText(this, "Couldn’t open link", Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun ChoiceMenu(
    label: String,
    value: String?,
    choices: List<Pair<String, String>>,
    allowAll: Boolean = true,
    emptyLabel: String = "All",
    enabled: Boolean = true,
    change: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = choices.firstOrNull { it.first == value }?.second ?: value
    Box {
        PaperButton("${selected ?: label} ▾", { expanded = true }, Modifier.widthIn(max = 210.dp),
            fill = if (value != null && allowAll) Ink else Kraft,
            color = if (value != null && allowAll) Paper else Ink, enabled = enabled)
        DropdownMenu(expanded, { expanded = false }, containerColor = CardPaper) {
            if (allowAll) {
                DropdownMenuItem(text = { Text(emptyLabel) }, onClick = {
                    expanded = false
                    change(null)
                })
            }
            choices.forEach { (id, title) ->
                DropdownMenuItem(text = { Text(title) }, onClick = {
                    expanded = false
                    change(id)
                })
            }
        }
    }
}
