package com.neekhar.pccontrol.feature.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingTextFadeTest {

    private val duration240Ns = 240_000_000L
    private val duration220Ns = 220_000_000L

    @Test
    fun easeOutCubic_andFadeAlpha_progressSmoothlyAndRespectReducedMotion() {
        assertEquals(0f, easeOutCubic(-0.2f), 1e-4f)
        assertEquals(0f, easeOutCubic(0f), 1e-4f)
        assertEquals(0.875f, easeOutCubic(0.5f), 1e-4f)
        assertEquals(1f, easeOutCubic(1f), 1e-4f)
        assertEquals(1f, easeOutCubic(1.5f), 1e-4f)

        assertEquals(0L, scaleStreamingFadeDurationNs(240L, 0f))
        assertEquals(0L, scaleStreamingFadeDurationNs(240L, 0.005f))
        assertEquals(120_000_000L, scaleStreamingFadeDurationNs(240L, 0.5f))
        assertEquals(240_000_000L, scaleStreamingFadeDurationNs(240L, 1.0f))
        assertEquals(480_000_000L, scaleStreamingFadeDurationNs(240L, 3.0f)) // clamped at 2x

        // Reduced motion (durationNs == 0) immediately returns full opacity.
        assertEquals(1f, computeStreamingFadeAlpha(startNs = 100L, nowNs = 100L, durationNs = 0L), 1e-4f)

        // Normal progression from 0 -> ease-out -> 1.
        assertEquals(0f, computeStreamingFadeAlpha(startNs = 1_000L, nowNs = 1_000L, durationNs = duration240Ns), 1e-4f)
        val halfAlpha = computeStreamingFadeAlpha(
            startNs = 1_000L,
            nowNs = 1_000L + duration240Ns / 2,
            durationNs = duration240Ns,
        )
        assertEquals(0.875f, halfAlpha, 1e-4f)
        assertEquals(
            1f,
            computeStreamingFadeAlpha(startNs = 1_000L, nowNs = 1_000L + duration240Ns, durationNs = duration240Ns),
            1e-4f,
        )
    }

    @Test
    fun textFadeBuffer_appendsCoalescesPrunesAndNeverReFadesSettledText() {
        val buf = TextFadeBuffer()
        val t0 = 1_000_000_000L

        assertTrue(buf.update("Hello ", nowNs = t0, durationNs = duration240Ns))
        assertEquals(listOf(FadeSpanChunk(0, 6, t0)), buf.activeChunksSnapshot())

        // Append within coalesce window (<= 12ms) merges into existing tail chunk.
        assertTrue(buf.update("Hello world", nowNs = t0 + 8_000_000L, durationNs = duration240Ns))
        assertEquals(listOf(FadeSpanChunk(0, 11, t0)), buf.activeChunksSnapshot())

        // Append after coalesce window creates a distinct newer chunk without touching [0, 11).
        val t1 = t0 + 50_000_000L
        assertTrue(buf.update("Hello world!", nowNs = t1, durationNs = duration240Ns))
        assertEquals(
            listOf(FadeSpanChunk(0, 11, t0), FadeSpanChunk(11, 12, t1)),
            buf.activeChunksSnapshot(),
        )

        // Identical text update does not add chunks or alter timestamps.
        assertFalse(buf.update("Hello world!", nowNs = t1 + 20_000_000L, durationNs = duration240Ns))
        assertEquals(2, buf.activeChunksSnapshot().size)

        // After t0 expires, only the newer chunk remains; already-settled text is pruned cleanly.
        val t2 = t0 + duration240Ns + 1_000_000L
        assertTrue(buf.hasActiveChunks(nowNs = t2, durationNs = duration240Ns))
        assertEquals(listOf(FadeSpanChunk(11, 12, t1)), buf.activeChunksSnapshot())

        // Once all chunks expire, buffer reports idle.
        assertFalse(buf.hasActiveChunks(nowNs = t1 + duration240Ns, durationNs = duration240Ns))
        assertTrue(buf.activeChunksSnapshot().isEmpty())
    }

    @Test
    fun textFadeBuffer_handlesMarkdownDelimiterClosuresWithoutReFadingVisibleWords() {
        val t0 = 1_000_000_000L

        // Case 1: Bold closes after long phrase already settled -> only newly revealed suffix fades.
        val boldBuf = TextFadeBuffer()
        boldBuf.settle("Hi **this is a long bold phra")
        assertTrue(
            boldBuf.update(
                newText = "Hi this is a long bold phrase",
                nowNs = t0,
                durationNs = duration240Ns,
            )
        )
        assertEquals(
            listOf(FadeSpanChunk(27, 29, t0)),
            boldBuf.activeChunksSnapshot(),
        )

        // Case 2: Bold closes while phrase is still mid-fade -> shifts existing chunk seamlessly.
        val midBoldBuf = TextFadeBuffer()
        midBoldBuf.update("Hi **hel", nowNs = t0, durationNs = duration240Ns)
        val t1 = t0 + 40_000_000L
        assertTrue(midBoldBuf.update("Hi hello", nowNs = t1, durationNs = duration240Ns))
        assertEquals(
            listOf(FadeSpanChunk(0, 6, t0), FadeSpanChunk(6, 8, t1)),
            midBoldBuf.activeChunksSnapshot(),
        )

        // Case 3: Markdown link closes (`[OpenAI](https://open` -> `OpenAI`) -> zero re-fade!
        val linkBuf = TextFadeBuffer()
        linkBuf.settle("See [OpenAI](https://open")
        assertFalse(linkBuf.update("See OpenAI", nowNs = t0, durationNs = duration240Ns))
        assertTrue(linkBuf.activeChunksSnapshot().isEmpty())

        // Case 4: Inline code closes with thin-space padding (`Run `ls` -> `Run \u2009ls\u2009`) -> `ls` stays settled.
        val codeBuf = TextFadeBuffer()
        codeBuf.settle("Run `ls")
        codeBuf.update("Run \u2009ls\u2009", nowNs = t0, durationNs = duration240Ns)
        val codeChunks = codeBuf.activeChunksSnapshot()
        assertEquals(1, codeChunks.size)
        assertEquals(7, codeChunks[0].start) // only trailing thin-space is new, `ls` stays at full opacity
        assertEquals(8, codeChunks[0].end)

        // Case 5: Prefix shrink (e.g. partial code fence stripped from text block) never re-fades.
        val shrinkBuf = TextFadeBuffer()
        shrinkBuf.settle("Done\n```")
        assertFalse(shrinkBuf.update("Done", nowNs = t0, durationNs = duration240Ns))
        assertTrue(shrinkBuf.activeChunksSnapshot().isEmpty())
    }

    @Test
    fun applyStreamingFade_scalesTextInlineCodeLinksAndSyntaxWithoutChangingLayoutText() {
        val textColor = Color(0xFFEEEEEE)
        val accentColor = Color(0xFF38BDF8)
        val codeBg = Color(0xFF1E293B)

        val source = buildAnnotatedString {
            withStyle(SpanStyle(color = textColor)) {
                append("Hello ")
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontStyle = FontStyle.Italic)) {
                    append("bold ")
                }
                withStyle(SpanStyle(background = codeBg)) {
                    append("code")
                }
                append(" ")
                withLink(
                    LinkAnnotation.Clickable(
                        tag = "https://example.com",
                        styles = TextLinkStyles(
                            style = SpanStyle(color = accentColor, textDecoration = TextDecoration.Underline),
                        ),
                        linkInteractionListener = {},
                    )
                ) {
                    append("docs")
                }
            }
        }
        // "Hello bold code docs" -> len 20:
        // [0..6) "Hello ", [6..11) "bold ", [11..15) "code", [15..16) " ", [16..20) "docs"
        assertEquals("Hello bold code docs", source.text)

        val t0 = 1_000_000_000L
        val halfTime = t0 + duration240Ns / 2 // alpha = 0.875f
        val chunk = FadeSpanChunk(start = 11, end = 20, startNs = t0)

        val faded = applyStreamingFade(
            source = source,
            defaultTextColor = textColor,
            chunks = listOf(chunk),
            nowNs = halfTime,
            durationNs = duration240Ns,
        )

        // Exact text preserved (zero layout shift).
        assertEquals(source.text, faded.text)

        // Settled prefix [0, 11) keeps original alpha = 1.0f.
        val settledOuterSpan = faded.spanStyles.first { it.start == 0 && it.end == 11 && it.item.color == textColor }
        assertEquals(1.0f, settledOuterSpan.item.color.alpha, 1e-3f)

        // Fading outer text span [11, 20) scaled to 0.875f.
        val fadingOuterSpan = faded.spanStyles.first {
            it.start == 11 && it.end == 20 && it.item.color != Color.Unspecified && it.item.background == Color.Unspecified
        }
        assertEquals(0.875f, fadingOuterSpan.item.color.alpha, 1e-3f)

        // Inline code background [11, 15) scaled to 0.875f.
        val fadingCodeBgSpan = faded.spanStyles.first { it.start == 11 && it.end == 15 && it.item.background != Color.Unspecified }
        assertEquals(0.875f, fadingCodeBgSpan.item.background.alpha, 1e-3f)

        // Link annotation [16, 20) preserved with scaled accent color alpha = 0.875f.
        val links = faded.getLinkAnnotations(0, faded.text.length)
        assertEquals(1, links.size)
        val clickable = links[0].item as LinkAnnotation.Clickable
        assertEquals("https://example.com", clickable.tag)
        assertEquals(0.875f, clickable.styles!!.style!!.color.alpha, 1e-3f)
        assertEquals(TextDecoration.Underline, clickable.styles!!.style!!.textDecoration)

        // Once settled, returns exact original reference (zero allocation).
        val settled = applyStreamingFade(
            source = source,
            defaultTextColor = textColor,
            chunks = listOf(chunk),
            nowNs = t0 + duration240Ns,
            durationNs = duration240Ns,
        )
        assertSame(source, settled)
    }

    @Test
    fun applyStreamingFade_fadesUnstyledCodeTokensViaDefaultTextColorAndPreservesSyntaxColors() {
        val defaultColor = Color(0xFFE5E7EB)
        val keywordColor = Color(0xFFC084FC)
        val source = buildAnnotatedString {
            withStyle(SpanStyle(color = keywordColor)) { append("val") }
            append(" count = 42")
        }
        val t0 = 5_000_000_000L
        val chunk = FadeSpanChunk(start = 0, end = source.text.length, startNs = t0)

        val faded = applyStreamingFade(
            source = source,
            defaultTextColor = defaultColor,
            chunks = listOf(chunk),
            nowNs = t0, // elapsed = 0 -> alpha = 0f
            durationNs = duration240Ns,
        )

        // Base span covers full range at alpha 0f so plain " count = 42" fades from 0f.
        val baseSpan = faded.spanStyles.first { it.start == 0 && it.end == source.text.length }
        assertEquals(0f, baseSpan.item.color.alpha, 1e-4f)
        // Keyword span preserves purple RGB while fading alpha to 0f.
        val kwSpan = faded.spanStyles.first { it.start == 0 && it.end == 3 }
        assertEquals(keywordColor.red, kwSpan.item.color.red, 1e-4f)
        assertEquals(keywordColor.blue, kwSpan.item.color.blue, 1e-4f)
        assertEquals(0f, kwSpan.item.color.alpha, 1e-4f)
    }

    @Test
    fun streamingFadeSession_baselineCapturePreventsReFadeAndRebasesPendingClockCleanly() {
        // Pre-settled streaming session (e.g. reopened long streaming message > 400 chars).
        val baselineSession = StreamingFadeSession(
            textFadeDurationNs = duration240Ns,
            blockFadeDurationNs = duration220Ns,
            captureInitialBaseline = true,
        )
        baselineSession.syncText("p0", "Existing paragraph text")
        assertFalse(baselineSession.registerContainer("code0"))
        baselineSession.finishBaselineCapture()

        assertFalse(baselineSession.hasActiveTextFade("p0"))
        assertFalse(baselineSession.hasActiveContainerFade("code0"))
        assertFalse(baselineSession.hasAnyActiveFades(1_000_000_000L))

        // New text and new container arriving after baseline capture fade in smoothly.
        baselineSession.syncText("p0", "Existing paragraph text + new")
        assertTrue(baselineSession.registerContainer("code1"))
        assertTrue(baselineSession.hasActiveTextFade("p0"))
        assertTrue(baselineSession.hasActiveContainerFade("code1"))

        // First frame rebases pending 0L timestamps cleanly to the monotonic frame clock.
        val frame0 = 20_000_000_000L
        baselineSession.onFrame(frame0)
        assertEquals(0f, baselineSession.containerAlpha("code1", frame0), 1e-4f)

        val midFrame = frame0 + duration220Ns / 2
        baselineSession.onFrame(midFrame)
        assertEquals(0.875f, baselineSession.containerAlpha("code1", midFrame), 1e-3f)
        assertTrue(baselineSession.hasAnyActiveFades(midFrame))

        val endFrame = frame0 + duration240Ns
        baselineSession.onFrame(endFrame)
        assertEquals(1f, baselineSession.containerAlpha("code1", endFrame), 1e-4f)
        assertFalse(baselineSession.hasActiveContainerFade("code1"))
        assertFalse(baselineSession.hasActiveTextFade("p0"))
        assertFalse(baselineSession.hasAnyActiveFades(endFrame))
    }

    @Test
    fun streamingRevealPacing_snapsWordBoundariesHandlesSurrogatesAndSpeedsUpOnFinish() {
        assertEquals(0f, computeStreamingRevealCharsPerSec(0), 1e-4f)
        assertEquals(120f, computeStreamingRevealCharsPerSec(20, finishing = false), 1e-4f)
        assertTrue(
            computeStreamingRevealCharsPerSec(20, finishing = true) >
                computeStreamingRevealCharsPerSec(20, finishing = false),
        )

        // Word-boundary lookahead within 5 chars snaps cleanly to trailing space.
        assertEquals(6, nextStreamingRevealLength("Hello world", currentLength = 0, stepChars = 3))

        // High surrogate pair is never split mid-emoji.
        val emoji = "Hi \uD83D\uDE80 go"
        val next = nextStreamingRevealLength(emoji, currentLength = 3, stepChars = 1)
        assertEquals(5, next) // consumes both halves of the surrogate pair
    }
}
