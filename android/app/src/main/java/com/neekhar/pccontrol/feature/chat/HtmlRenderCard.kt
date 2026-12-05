package com.neekhar.pccontrol.feature.chat

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

private const val INLINE_HTML_MIN_HEIGHT_DP = 84
private const val INLINE_HTML_MAX_HEIGHT_DP = 520

/**
 * Sandboxed inline HTML renderer for T3 `html_render` visuals (charts, SVGs, dashboards).
 * Injects PC Control's `:root` design tokens, auto-fits height via a `ResizeObserver` JS bridge,
 * and supports fullscreen zoom (50%-200%) + PNG export/share.
 */
@Composable
fun HtmlRenderCard(
    render: HtmlRenderPayload,
    onNotify: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (render.html.isBlank()) return
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showFullscreen by remember(render.id) { mutableStateOf(false) }
    var measuredHeightDp by remember(render.id, render.height) {
        mutableIntStateOf(render.height.coerceIn(INLINE_HTML_MIN_HEIGHT_DP, INLINE_HTML_MAX_HEIGHT_DP))
    }
    var webViewRef by remember(render.id) { mutableStateOf<WebView?>(null) }

    val themedHtml = remember(render.html, colors.isDark) {
        buildThemedHtmlDocument(render.html, isDark = colors.isDark, zoomPercent = 100)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp)),
    ) {
        // Subtle header bar with title + Share PNG + Fullscreen/Zoom
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Text(
                text = render.title.ifBlank { "Visual" },
                color = colors.textDim,
                style = type.caption.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceRaised)
                    .pcHoverHighlight()
                    .clickable {
                        val wv = webViewRef
                        if (wv != null) {
                            val bgArgb = colors.surface.toArgb()
                            val bmp = captureWebViewToBitmap(wv, bgArgb)
                            if (bmp != null) {
                                scope.launch {
                                    val ok = shareBitmapAsPng(context, bmp, render.title.ifBlank { "visual" })
                                    if (!ok) onNotify("Could not share PNG")
                                }
                            } else {
                                onNotify("Visual still loading")
                            }
                        }
                    },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = "Share as PNG",
                    tint = colors.textDim,
                    modifier = Modifier.size(14.dp),
                )
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceRaised)
                    .pcHoverHighlight()
                    .clickable { showFullscreen = true },
            ) {
                Icon(
                    imageVector = Icons.Rounded.OpenInFull,
                    contentDescription = "Fullscreen and zoom",
                    tint = colors.textDim,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)

        SandboxedHtmlWebView(
            html = themedHtml,
            allowZoom = false,
            onMeasuredHeight = { h ->
                val clamped = h.coerceIn(INLINE_HTML_MIN_HEIGHT_DP, INLINE_HTML_MAX_HEIGHT_DP)
                if (clamped != measuredHeightDp) {
                    measuredHeightDp = clamped
                }
            },
            onWebViewReady = { webViewRef = it },
            modifier = Modifier
                .fillMaxWidth()
                .height(measuredHeightDp.dp),
        )
    }

    if (showFullscreen) {
        HtmlRenderDialog(
            title = render.title.ifBlank { "Visual" },
            rawHtml = render.html,
            onNotify = onNotify,
            onDismiss = { showFullscreen = false },
        )
    }
}

/**
 * Fullscreen modal viewer for HTML renders and Mermaid diagrams with 50%-200% zoom,
 * pinch-to-zoom, Save to Pictures, and Share as PNG.
 */
@Composable
fun HtmlRenderDialog(
    title: String,
    rawHtml: String,
    onNotify: (String) -> Unit,
    onDismiss: () -> Unit,
    preWrappedHtml: Boolean = false,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var zoomPercent by remember { mutableIntStateOf(100) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var saved by remember { mutableStateOf(false) }

    val documentHtml = remember(rawHtml, colors.isDark, preWrappedHtml) {
        if (preWrappedHtml) rawHtml else buildThemedHtmlDocument(rawHtml, isDark = colors.isDark, zoomPercent = 100)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.bg)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Top bar: title + zoom controls (50%-200%) + Save + Share + Close
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = title,
                    color = colors.text,
                    style = type.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                // Zoom pill (- 100% +)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surfaceRaised)
                        .border(0.5.dp, colors.hairline, RoundedCornerShape(999.dp))
                        .padding(horizontal = 3.dp, vertical = 2.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(enabled = zoomPercent > 50) {
                                zoomPercent = (zoomPercent - 25).coerceIn(50, 200)
                                webViewRef?.evaluateJavascript(
                                    "document.documentElement.style.zoom='${zoomPercent}%';",
                                    null,
                                )
                            },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Remove,
                            contentDescription = "Zoom out",
                            tint = if (zoomPercent > 50) colors.text else colors.textFaint,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    Text(
                        text = "$zoomPercent%",
                        color = colors.textDim,
                        style = type.micro.tabular().copy(fontWeight = FontWeight.Medium),
                        modifier = Modifier
                            .clickable {
                                zoomPercent = 100
                                webViewRef?.evaluateJavascript("document.documentElement.style.zoom='100%';", null)
                            }
                            .padding(horizontal = 4.dp),
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(enabled = zoomPercent < 200) {
                                zoomPercent = (zoomPercent + 25).coerceIn(50, 200)
                                webViewRef?.evaluateJavascript(
                                    "document.documentElement.style.zoom='${zoomPercent}%';",
                                    null,
                                )
                            },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = "Zoom in",
                            tint = if (zoomPercent < 200) colors.text else colors.textFaint,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }

                // Save to Pictures
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised)
                        .border(0.5.dp, colors.hairline, CircleShape)
                        .pcHoverHighlight()
                        .clickable {
                            val wv = webViewRef ?: return@clickable
                            val bmp = captureWebViewToBitmap(wv, colors.bg.toArgb()) ?: return@clickable
                            scope.launch {
                                val ok = saveBitmapToPictures(context, bmp, title)
                                if (ok) {
                                    saved = true
                                    onNotify("Saved PNG to Pictures")
                                } else {
                                    onNotify("Could not save PNG")
                                }
                            }
                        },
                ) {
                    Icon(
                        imageVector = if (saved) Icons.Rounded.Check else Icons.Rounded.Download,
                        contentDescription = "Save PNG",
                        tint = if (saved) colors.accent else colors.text,
                        modifier = Modifier.size(16.dp),
                    )
                }

                // Share PNG
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised)
                        .border(0.5.dp, colors.hairline, CircleShape)
                        .pcHoverHighlight()
                        .clickable {
                            val wv = webViewRef ?: return@clickable
                            val bmp = captureWebViewToBitmap(wv, colors.bg.toArgb()) ?: return@clickable
                            scope.launch {
                                val ok = shareBitmapAsPng(context, bmp, title)
                                if (!ok) onNotify("Could not share PNG")
                            }
                        },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = "Share PNG",
                        tint = colors.text,
                        modifier = Modifier.size(16.dp),
                    )
                }

                // Close
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised)
                        .border(0.5.dp, colors.hairline, CircleShape)
                        .pcHoverHighlight()
                        .clickable(onClick = onDismiss),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close",
                        tint = colors.text,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }

            HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)

            SandboxedHtmlWebView(
                html = documentHtml,
                allowZoom = true,
                onMeasuredHeight = {},
                onWebViewReady = { webViewRef = it },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            )
        }
    }
}

private class HtmlRenderJsBridge(
    private val mainHandler: Handler,
    private val onHeightCallback: (Int) -> Unit,
    private val onErrorCallback: ((String) -> Unit)? = null,
) {
    @JavascriptInterface
    fun onHeight(heightCssPx: Double) {
        if (!heightCssPx.isFinite() || heightCssPx <= 0.0) return
        val h = heightCssPx.toInt().coerceIn(48, 2400)
        mainHandler.post { onHeightCallback(h) }
    }

    @JavascriptInterface
    fun onRenderError(message: String) {
        if (onErrorCallback != null) {
            mainHandler.post { onErrorCallback.invoke(message) }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun SandboxedHtmlWebView(
    html: String,
    allowZoom: Boolean,
    onMeasuredHeight: (Int) -> Unit,
    onWebViewReady: (WebView) -> Unit,
    modifier: Modifier = Modifier,
    onRenderError: ((String) -> Unit)? = null,
) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var lastLoadedHtml by remember { mutableStateOf<String?>(null) }
    var createdWebView by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            createdWebView?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.removeJavascriptInterface("PcRenderBridge")
                    wv.destroy()
                }
            }
            createdWebView = null
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isVerticalScrollBarEnabled = true
                isHorizontalScrollBarEnabled = true
                settings.apply {
                    javaScriptEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    domStorageEnabled = false
                    databaseEnabled = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                    useWideViewPort = allowZoom
                    loadWithOverviewMode = false
                    setSupportZoom(allowZoom)
                    builtInZoomControls = allowZoom
                    displayZoomControls = false
                }
                addJavascriptInterface(
                    HtmlRenderJsBridge(mainHandler, onMeasuredHeight, onRenderError),
                    "PcRenderBridge",
                )
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val url = request?.url?.toString().orEmpty()
                        return !url.startsWith("about:") && !url.startsWith("data:")
                    }
                }
                createdWebView = this
                onWebViewReady(this)
                lastLoadedHtml = html
                loadDataWithBaseURL("https://pccontrol.local/", html, "text/html", "UTF-8", null)
            }
        },
        update = { wv ->
            if (lastLoadedHtml != html) {
                lastLoadedHtml = html
                wv.loadDataWithBaseURL("https://pccontrol.local/", html, "text/html", "UTF-8", null)
            }
        },
    )
}

internal fun buildThemeCssVars(isDark: Boolean): String = if (isDark) {
    """
    :root {
      color-scheme: dark;
      --background: #000000;
      --foreground: #F5F5F5;
      --card: #141414;
      --card-foreground: #F5F5F5;
      --popover: #141414;
      --popover-foreground: #F5F5F5;
      --secondary: #1C1C1C;
      --secondary-foreground: #F5F5F5;
      --muted: #1E1E1E;
      --muted-foreground: #9A9A9A;
      --border: #262626;
      --ring: #3DDC97;
      --accent: #3DDC97;
      --accent-foreground: #000000;
      --accent-surface: rgba(61, 220, 151, 0.16);
      --primary: #3DDC97;
      --primary-foreground: #000000;
      --destructive: #EF4444;
      --destructive-foreground: #FFFFFF;
      --destructive-surface: rgba(239, 68, 68, 0.15);
      --warning: #F59E0B;
      --warning-foreground: #000000;
      --warning-surface: rgba(245, 158, 11, 0.15);
      --success: #3DDC97;
      --success-foreground: #000000;
      --info: #3DDC97;
      --info-foreground: #000000;
      --code-background: #0D0D0D;
      --chart-1: #3DDC97;
      --chart-2: #F59E0B;
      --chart-3: #E5E5E5;
      --chart-4: #EF4444;
      --chart-5: #26A672;
      --chart-6: #9A9A9A;
      --radius: 12px;
      --font-sans: Roboto, system-ui, -apple-system, sans-serif;
      --font-mono: ui-monospace, SFMono-Regular, Menlo, monospace;
    }
    """.trimIndent()
} else {
    """
    :root {
      color-scheme: light;
      --background: #F4F4F4;
      --foreground: #111111;
      --card: #FFFFFF;
      --card-foreground: #111111;
      --popover: #FFFFFF;
      --popover-foreground: #111111;
      --secondary: #EBEBEB;
      --secondary-foreground: #111111;
      --muted: #EFEFEF;
      --muted-foreground: #555555;
      --border: #E2E2E2;
      --ring: #159A63;
      --accent: #159A63;
      --accent-foreground: #000000;
      --accent-surface: rgba(21, 154, 99, 0.12);
      --primary: #159A63;
      --primary-foreground: #000000;
      --destructive: #D2392B;
      --destructive-foreground: #FFFFFF;
      --destructive-surface: rgba(210, 57, 43, 0.12);
      --warning: #B87800;
      --warning-foreground: #FFFFFF;
      --warning-surface: rgba(184, 120, 0, 0.14);
      --success: #159A63;
      --success-foreground: #000000;
      --info: #159A63;
      --info-foreground: #000000;
      --code-background: #F0F0F0;
      --chart-1: #159A63;
      --chart-2: #B87800;
      --chart-3: #333333;
      --chart-4: #D2392B;
      --chart-5: #2E7D5B;
      --chart-6: #707070;
      --radius: 12px;
      --font-sans: Roboto, system-ui, -apple-system, sans-serif;
      --font-mono: ui-monospace, SFMono-Regular, Menlo, monospace;
    }
    """.trimIndent()
}

internal fun buildThemedHtmlDocument(
    rawHtml: String,
    isDark: Boolean,
    zoomPercent: Int = 100,
): String {
    val themeStyle = """
        <meta name="viewport" content="width=device-width, initial-scale=1.0">
        <style>
        ${buildThemeCssVars(isDark)}
        *, *::before, *::after { box-sizing: border-box; }
        html, body {
          margin: 0 !important;
          padding: 0 !important;
          background: transparent !important;
          color: var(--foreground);
          font-family: var(--font-sans);
          font-variant-numeric: tabular-nums;
          height: auto !important;
          min-height: 0 !important;
          zoom: ${zoomPercent}%;
        }
        body { padding: 10px !important; }
        svg, img, canvas { max-width: 100%; }
        </style>
    """.trimIndent()

    val resizeScript = """
        <script>
        (function() {
          function report() {
            try {
              var body = document.body;
              var el = document.documentElement;
              var h = Math.max(
                body ? body.scrollHeight : 0,
                body ? Math.ceil(body.getBoundingClientRect().height) : 0,
                el ? el.scrollHeight : 0
              );
              if (window.PcRenderBridge && h > 0) {
                window.PcRenderBridge.onHeight(h);
              }
            } catch (e) {}
          }
          if (typeof ResizeObserver !== 'undefined' && document.body) {
            try { new ResizeObserver(report).observe(document.body); } catch (e) {}
          }
          window.addEventListener('load', function() { report(); setTimeout(report, 180); });
          document.addEventListener('DOMContentLoaded', report);
          setTimeout(report, 60);
          setTimeout(report, 350);
        })();
        </script>
    """.trimIndent()

    val trimmed = rawHtml.trim()
    val hasHtmlTag = trimmed.contains("<html", ignoreCase = true)
    return if (hasHtmlTag) {
        var doc = trimmed
        val headCloseIdx = doc.indexOf("</head>", ignoreCase = true)
        doc = if (headCloseIdx >= 0) {
            doc.substring(0, headCloseIdx) + themeStyle + doc.substring(headCloseIdx)
        } else {
            val htmlOpenEnd = doc.indexOf('>', doc.indexOf("<html", ignoreCase = true))
            if (htmlOpenEnd >= 0) {
                doc.substring(0, htmlOpenEnd + 1) + "<head>" + themeStyle + "</head>" + doc.substring(htmlOpenEnd + 1)
            } else {
                themeStyle + doc
            }
        }
        val bodyCloseIdx = doc.lastIndexOf("</body>", ignoreCase = true)
        if (bodyCloseIdx >= 0) {
            doc.substring(0, bodyCloseIdx) + resizeScript + doc.substring(bodyCloseIdx)
        } else {
            doc + resizeScript
        }
    } else {
        "<!DOCTYPE html><html><head>$themeStyle</head><body>$trimmed$resizeScript</body></html>"
    }
}

internal fun captureWebViewToBitmap(webView: WebView, backgroundColorArgb: Int): Bitmap? {
    val w = webView.width
    val h = webView.height
    if (w <= 0 || h <= 0) return null
    return runCatching {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(backgroundColorArgb)
        webView.draw(canvas)
        bitmap
    }.getOrNull()
}

internal suspend fun shareBitmapAsPng(
    context: Context,
    bitmap: Bitmap,
    title: String,
): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        val safeTitle = title.replace(Regex("""[^A-Za-z0-9._-]"""), "_").take(40).ifBlank { "visual" }
        val file = File(context.cacheDir, "pc_render_${safeTitle}_${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.flush()
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        withContext(Dispatchers.Main) {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share PNG"))
        }
        true
    }.getOrDefault(false)
}

internal suspend fun saveBitmapToPictures(
    context: Context,
    bitmap: Bitmap,
    title: String,
): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        val safeTitle = title.replace(Regex("""[^A-Za-z0-9._-]"""), "_").take(40).ifBlank { "visual" }
        val fileName = "${safeTitle}_${System.currentTimeMillis()}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/PC Control")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@runCatching false
        resolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.flush()
        } ?: return@runCatching false
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        true
    }.getOrDefault(false)
}
