package com.neekhar.pccontrol.feature.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.MonoTextStyle
import com.neekhar.pccontrol.core.theme.PcMonoFontFamily
import com.neekhar.pccontrol.core.ui.pcHorizontalWheelScroll
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import kotlinx.coroutines.delay

/**
 * Renders ```mermaid fenced code blocks as dark-themed PC Control diagrams inside a sandboxed
 * WebView with graceful fallback to raw Mermaid code, a "Show code" / "Diagram" toggle, Copy,
 * and tap-to-zoom fullscreen dialog.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MermaidDiagramCard(
    code: String,
    isUser: Boolean,
    onCopyCode: (String) -> Unit,
    onLongPress: (() -> Unit)?,
    onNotify: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPcColors.current
    val type = LocalPcType.current

    var showCode by remember(code) { mutableStateOf(false) }
    var renderFailed by remember(code) { mutableStateOf(false) }
    var showFullscreen by remember(code) { mutableStateOf(false) }
    var justCopied by remember(code) { mutableStateOf(false) }
    var measuredHeightDp by remember(code) { mutableIntStateOf(220) }

    LaunchedEffect(justCopied) {
        if (justCopied) {
            delay(1500L)
            justCopied = false
        }
    }

    val mermaidHtml = remember(code, colors.isDark) {
        buildMermaidHtmlDocument(code, isDark = colors.isDark)
    }

    val surfaceBg = if (isUser) colors.bg else colors.surface

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(surfaceBg)
            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.AccountTree,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = "mermaid",
                color = colors.textFaint,
                fontFamily = PcMonoFontFamily,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f),
            )

            // Toggle Diagram / Code
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceRaised)
                    .pcHoverHighlight()
                    .clickable {
                        showCode = !showCode
                        if (!showCode && renderFailed) {
                            renderFailed = false
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Icon(
                    imageVector = if (showCode || renderFailed) Icons.Rounded.AccountTree else Icons.Rounded.Code,
                    contentDescription = null,
                    tint = colors.textDim,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = if (showCode || renderFailed) "Diagram" else "Show code",
                    color = colors.textDim,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            // Copy button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceRaised)
                    .pcHoverHighlight()
                    .clickable {
                        onCopyCode(code)
                        justCopied = true
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Icon(
                    imageVector = if (justCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = if (justCopied) "Copied" else "Copy Mermaid",
                    tint = if (justCopied) colors.accent else colors.textDim,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = if (justCopied) "Copied" else "Copy",
                    color = if (justCopied) colors.accent else colors.textDim,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            // Fullscreen zoom button
            if (!showCode && !renderFailed) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceRaised)
                        .pcHoverHighlight()
                        .clickable { showFullscreen = true },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInFull,
                        contentDescription = "Zoom diagram",
                        tint = colors.textDim,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }

        HorizontalDivider(color = colors.hairline, thickness = 0.5.dp)

        if (showCode || renderFailed) {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (renderFailed && !showCode) {
                    Text(
                        text = "Diagram preview unavailable — showing raw source",
                        color = colors.textFaint,
                        style = type.micro,
                        modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 7.dp),
                    )
                }
                val codeScroll = rememberScrollState()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pcHorizontalWheelScroll(codeScroll)
                        .horizontalScroll(codeScroll)
                        .combinedClickable(
                            onClick = {
                                onCopyCode(code)
                                justCopied = true
                            },
                            onLongClick = onLongPress,
                        )
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                ) {
                    Text(
                        text = code,
                        color = colors.text,
                        style = MonoTextStyle.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(measuredHeightDp.dp)
                    .clickable { showFullscreen = true },
            ) {
                SandboxedHtmlWebView(
                    html = mermaidHtml,
                    allowZoom = false,
                    onMeasuredHeight = { h ->
                        val clamped = h.coerceIn(110, 460)
                        if (clamped != measuredHeightDp) {
                            measuredHeightDp = clamped
                        }
                    },
                    onWebViewReady = {},
                    onRenderError = { renderFailed = true },
                    modifier = Modifier.fillMaxWidth().height(measuredHeightDp.dp),
                )
            }
        }
    }

    if (showFullscreen) {
        HtmlRenderDialog(
            title = "Mermaid Diagram",
            rawHtml = mermaidHtml,
            onNotify = onNotify,
            onDismiss = { showFullscreen = false },
            preWrappedHtml = true,
        )
    }
}

private fun escapeHtmlForMermaid(raw: String): String =
    raw.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

private fun buildMermaidHtmlDocument(code: String, isDark: Boolean): String {
    val bg = if (isDark) "#141414" else "#FFFFFF"
    val nodeBg = if (isDark) "#1F1F1F" else "#F4F4F4"
    val border = if (isDark) "#3DDC97" else "#159A63"
    val line = if (isDark) "#707070" else "#8A8A8A"
    val text = if (isDark) "#F5F5F5" else "#111111"
    val clusterBg = if (isDark) "#0D0D0D" else "#FAFAFA"
    val clusterBorder = if (isDark) "#262626" else "#E2E2E2"
    val escaped = escapeHtmlForMermaid(code)

    return """
<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<style>
${buildThemeCssVars(isDark)}
* { box-sizing: border-box; }
html, body {
  margin: 0;
  padding: 0;
  background: transparent;
  color: $text;
  font-family: Roboto, system-ui, sans-serif;
}
#wrap {
  padding: 12px;
  display: flex;
  justify-content: center;
  align-items: center;
  width: 100%;
  overflow-x: auto;
}
#wrap svg {
  max-width: 100%;
  height: auto !important;
}
</style>
</head>
<body>
<div id="wrap"><div class="mermaid" id="mmd">$escaped</div></div>
<script src="https://cdn.jsdelivr.net/npm/mermaid@11/dist/mermaid.min.js" onerror="window.__mmdErr && window.__mmdErr('offline')"></script>
<script>
(function() {
  var reported = false;
  function fail(msg) {
    if (reported) return;
    reported = true;
    try { if (window.PcRenderBridge) window.PcRenderBridge.onRenderError(String(msg || 'error')); } catch (e) {}
  }
  window.__mmdErr = fail;
  function reportHeight() {
    try {
      var wrap = document.getElementById('wrap');
      var h = wrap ? Math.ceil(wrap.getBoundingClientRect().height) : document.body.scrollHeight;
      if (window.PcRenderBridge && h > 0) window.PcRenderBridge.onHeight(h + 8);
    } catch (e) {}
  }
  function run() {
    if (typeof mermaid === 'undefined') {
      fail('mermaid_unavailable');
      return;
    }
    try {
      mermaid.initialize({
        startOnLoad: false,
        securityLevel: 'strict',
        theme: 'base',
        themeVariables: {
          darkMode: ${if (isDark) "true" else "false"},
          background: '$bg',
          primaryColor: '$nodeBg',
          primaryTextColor: '$text',
          primaryBorderColor: '$border',
          secondaryColor: '$clusterBg',
          secondaryTextColor: '$text',
          secondaryBorderColor: '$clusterBorder',
          tertiaryColor: '$nodeBg',
          tertiaryTextColor: '$text',
          tertiaryBorderColor: '$clusterBorder',
          lineColor: '$line',
          textColor: '$text',
          mainBkg: '$nodeBg',
          nodeBorder: '$border',
          clusterBkg: '$clusterBg',
          clusterBorder: '$clusterBorder',
          edgeLabelBackground: '$bg',
          fontFamily: 'Roboto, system-ui, sans-serif',
          fontSize: '13px'
        }
      });
      var el = document.getElementById('mmd');
      mermaid.run({ nodes: [el] }).then(function() {
        reportHeight();
        setTimeout(reportHeight, 150);
      }).catch(function(err) {
        fail(err && err.message ? err.message : 'parse_error');
      });
    } catch (e) {
      fail(e && e.message ? e.message : 'init_error');
    }
  }
  if (document.readyState === 'complete') run();
  else window.addEventListener('load', run);
  setTimeout(function() {
    var svg = document.querySelector('#wrap svg');
    if (!svg) fail('timeout');
  }, 6000);
})();
</script>
</body>
</html>
    """.trimIndent()
}
