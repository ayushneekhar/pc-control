package com.neekhar.pccontrol.feature.places

import android.content.Context
import android.content.Intent
import android.graphics.Paint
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.neekhar.pccontrol.R
import kotlin.random.Random

@Immutable
internal data class PaperPalette(
    val paper: Color, val card: Color, val kraft: Color, val ink: Color, val sepia: Color,
    val forest: Color, val clay: Color, val tomato: Color, val mustard: Color, val dot: Color,
    /** What the pages lie on, behind the folder tabs. */
    val desk: Color,
) {
    val rule get() = ink.copy(alpha = .18f)
    fun inkFor(person: String) = if (person == "amrita") clay else forest
}

private val lightPaper = PaperPalette(
    Color(0xFFF5EEDC), Color(0xFFFFFDF7), Color(0xFFE8DAC3), Color(0xFF2A2420), Color(0xFF6E5E52),
    Color(0xFF3F6A4A), Color(0xFFC45B3E), Color(0xFFD84B35), Color(0xFFD99B26), Color(0x576E5E52), Color(0xFFE9DCC5),
)
private val darkPaper = PaperPalette(
    Color(0xFF1A1715), Color(0xFF25201D), Color(0xFF322B26), Color(0xFFF2EAE0), Color(0xFFA89B8F),
    Color(0xFF6FA67B), Color(0xFFE07B5F), Color(0xFFE2634F), Color(0xFFE2AD3B), Color(0x33D6BEA0), Color(0xFF0E0C0B),
)

internal fun paperPalette(dark: Boolean) = if (dark) darkPaper else lightPaper
private val LocalPaper = staticCompositionLocalOf { lightPaper }
internal val Paper @Composable get() = LocalPaper.current.paper
internal val Kraft @Composable get() = LocalPaper.current.kraft
internal val CardPaper @Composable get() = LocalPaper.current.card
internal val Ink @Composable get() = LocalPaper.current.ink
internal val Sepia @Composable get() = LocalPaper.current.sepia
internal val Tomato @Composable get() = LocalPaper.current.tomato
internal val Forest @Composable get() = LocalPaper.current.forest
internal val Clay @Composable get() = LocalPaper.current.clay
internal val Mustard @Composable get() = LocalPaper.current.mustard
internal val Rule @Composable get() = LocalPaper.current.rule
internal val Dot @Composable get() = LocalPaper.current.dot
internal val Desk @Composable get() = LocalPaper.current.desk
internal val Espresso get() = lightPaper.ink
@Composable
internal fun inkFor(person: String) = LocalPaper.current.inkFor(person)

// The web board's typefaces (web/src/components/places/ink.tsx). Only this scrapbook uses them.
private val Fraunces = FontFamily(
    Font(R.font.fraunces_regular, FontWeight.Normal), Font(R.font.fraunces_bold, FontWeight.Bold),
)
private val CourierPrime = FontFamily(
    Font(R.font.courier_prime_regular, FontWeight.Normal), Font(R.font.courier_prime_bold, FontWeight.Bold),
)
private val Caveat = FontFamily(
    Font(R.font.caveat_medium, FontWeight.Medium), Font(R.font.caveat_bold, FontWeight.Bold),
)
private val GochiHand = FontFamily(Font(R.font.gochi_hand_regular, FontWeight.Normal))

internal val Heading = TextStyle(fontFamily = Fraunces, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 25.sp)
// Caveat is drawn much smaller than Gochi Hand, so equal-looking handwriting needs different sizes.
internal val Hand = TextStyle(fontFamily = Caveat, fontWeight = FontWeight.Medium, fontSize = 19.sp, lineHeight = 20.sp)
private val AmritaHand = TextStyle(fontFamily = GochiHand, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 20.sp)
internal val Typewriter = TextStyle(fontFamily = CourierPrime, fontSize = 12.sp, lineHeight = 16.sp)
internal val Small = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, lineHeight = 17.sp)
/** Plain reading text for long notes (itineraries, PNR and seat details): handwriting is for short accents only. */
internal val Body = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 15.sp, lineHeight = 22.sp)

private val ButtonText = Small.copy(fontWeight = FontWeight.SemiBold)
private val FieldText = Typewriter.copy(fontSize = 15.sp, lineHeight = 20.sp)
private val ButtonShape = RoundedCornerShape(18.dp)
private val FieldShape = RoundedCornerShape(8.dp)
private val MaterialType = Typography()

/** Handwriting for one person: Caveat for Ayush, Gochi Hand for Amrita. */
internal fun handStyleFor(person: String) = if (person == "amrita") AmritaHand else Hand

@Composable
internal fun PaperTheme(dark: Boolean, content: @Composable () -> Unit) {
    val palette = paperPalette(dark)
    val colors = remember(dark) {
        val base = if (dark) darkColorScheme() else lightColorScheme()
        with(palette) {
            base.copy(
                primary = forest, onPrimary = card, secondary = clay, error = tomato,
                background = paper, onBackground = ink, surface = card, onSurface = ink,
                surfaceContainer = paper, surfaceContainerHigh = card, surfaceVariant = kraft,
                onSurfaceVariant = sepia, outline = sepia, outlineVariant = rule,
            )
        }
    }
    val window = LocalActivity.current?.window
    DisposableEffect(window, dark) {
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val oldStatus = bars?.isAppearanceLightStatusBars
        val oldNav = bars?.isAppearanceLightNavigationBars
        bars?.isAppearanceLightStatusBars = !dark
        bars?.isAppearanceLightNavigationBars = !dark
        onDispose {
            if (oldStatus != null) bars?.isAppearanceLightStatusBars = oldStatus
            if (oldNav != null) bars?.isAppearanceLightNavigationBars = oldNav
        }
    }
    MaterialTheme(colorScheme = colors, typography = MaterialType) {
        CompositionLocalProvider(LocalPaper provides palette, LocalContentColor provides palette.ink, content = content)
    }
}

@Composable
internal fun Modifier.paperGrain() = grain(Paper, Sepia)

private fun Modifier.grain(paper: Color, sepia: Color) = background(paper).drawWithCache {
    val random = Random(42)
    // x, y, x, y... for a single native call. Compose's own drawPoints makes one call per speck.
    val specks = FloatArray((size.width * size.height / 450).toInt() * 2) {
        random.nextFloat() * if (it % 2 == 0) size.width else size.height
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = sepia.copy(alpha = .12f).toArgb()
        strokeWidth = .55.dp.toPx()
    }
    onDrawBehind { drawContext.canvas.nativeCanvas.drawPoints(specks, paint) }
}

@Composable
internal fun Modifier.dashedFrame(color: Color = Sepia) = drawWithCache {
    val stroke = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())))
    val faded = color.copy(alpha = .55f)
    onDrawBehind { drawRect(faded, style = stroke) }
}

@Composable
internal fun PaperButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color = Kraft,
    color: Color = Ink,
    enabled: Boolean = true,
    style: TextStyle = ButtonText,
    compact: Boolean = false,
) {
    Box(
        modifier.clip(ButtonShape).background(if (enabled) fill else Kraft)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = if (compact) 30.dp else 36.dp)
            .padding(horizontal = if (compact) 10.dp else 11.dp, vertical = if (compact) 4.dp else 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = style, color = if (enabled) color else Sepia, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A paper text box, typewritten unless [style] says whose hand it is. */
@Composable
internal fun PaperField(
    value: String,
    change: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    enabled: Boolean = true,
    lines: Int = 1,
    style: TextStyle = FieldText,
) {
    val ink = Ink
    val forest = Forest
    val written = remember(style, ink) { style.copy(color = ink) }
    val cursor = remember(forest) { SolidColor(forest) }
    BasicTextField(
        value, change, modifier.background(CardPaper, FieldShape).border(1.dp, Rule, FieldShape)
            .heightIn(min = 44.dp).padding(11.dp).semantics { contentDescription = placeholder },
        textStyle = written,
        enabled = enabled, cursorBrush = cursor, singleLine = lines == 1, minLines = lines,
        decorationBox = { input ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(placeholder, style = style, color = Sepia, maxLines = lines,
                    overflow = TextOverflow.Ellipsis)
                input()
            }
        },
    )
}

/** Turns an API or remote image path into a URL plus the headers it needs. */
interface ImageSource {
    fun image(path: String): Pair<String, Map<String, String>>?
}

@Composable
internal fun Picture(
    vm: ImageSource,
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
    compact: Boolean = false,
    change: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = choices.firstOrNull { it.first == value }?.second ?: value
    Box {
        PaperButton("${selected ?: label} ▾", { expanded = true }, Modifier.widthIn(max = 210.dp),
            fill = if (value != null && allowAll) Ink else Kraft,
            color = if (value != null && allowAll) Paper else Ink, enabled = enabled, compact = compact)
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
