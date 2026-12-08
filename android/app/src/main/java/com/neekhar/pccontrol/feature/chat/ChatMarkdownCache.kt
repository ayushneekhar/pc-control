package com.neekhar.pccontrol.feature.chat

import androidx.compose.ui.text.AnnotatedString
import com.neekhar.pccontrol.core.theme.PcColors

/**
 * Bounded, thread-safe LRU caches for finalized Markdown parsing and syntax highlighting.
 *
 * `LazyColumn` disposes item-scoped `remember(...)` slots as messages scroll off-screen.
 * Caching parsed ASTs, syntax-highlighted [AnnotatedString]s, link-preview URLs, T3 thread
 * links, and proposed-plan detections here turns returning-to-viewport scroll passes into O(1)
 * lookups instead of re-running regex/tokenizers on the main thread.
 *
 * Streaming messages pass `cacheable = false` so partial growing text never churns finalized
 * entries out of the cache.
 */
internal object ChatMarkdownCache {

    private const val MAX_SEGMENTS_ENTRIES = 160
    private const val MAX_BLOCKS_ENTRIES = 256
    private const val MAX_INLINE_ENTRIES = 512
    private const val MAX_HIGHLIGHT_ENTRIES = 128
    private const val MAX_PLAN_ENTRIES = 128
    private const val MAX_LINK_ENTRIES = 160

    private const val MAX_TEXT_CACHE_CHARS = 65_536
    private const val MAX_INLINE_CACHE_CHARS = 16_384
    private const val MAX_CODE_CACHE_CHARS = 32_768

    private val NULL_SENTINEL = Any()

    private data class HighlightKey(
        val colors: PcColors,
        val lang: String,
        val code: String,
    )

    private class BoundedLru<K : Any, V : Any>(private val maxEntries: Int) {
        private val lock = Any()
        private val map = object : LinkedHashMap<K, V>(maxEntries.coerceAtMost(64), 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
                size > maxEntries
        }

        fun get(key: K): V? = synchronized(lock) { map[key] }

        fun put(key: K, value: V) {
            synchronized(lock) {
                map[key] = value
            }
        }

        inline fun getOrPut(key: K, compute: () -> V): V {
            get(key)?.let { return it }
            val computed = compute()
            put(key, computed)
            return computed
        }

        fun clear() {
            synchronized(lock) { map.clear() }
        }
    }

    private val segmentsCache = BoundedLru<String, List<MessageSegment>>(MAX_SEGMENTS_ENTRIES)
    private val blocksCache = BoundedLru<String, List<MdBlock>>(MAX_BLOCKS_ENTRIES)
    private val inlineCache = BoundedLru<String, List<InlineToken>>(MAX_INLINE_ENTRIES)
    private val highlightCache = BoundedLru<HighlightKey, AnnotatedString>(MAX_HIGHLIGHT_ENTRIES)
    private val planCache = BoundedLru<String, Any>(MAX_PLAN_ENTRIES)
    private val previewUrlCache = BoundedLru<String, Any>(MAX_LINK_ENTRIES)
    private val t3LinksCache = BoundedLru<String, List<Pair<String, String>>>(MAX_LINK_ENTRIES)

    fun segments(text: String, cacheable: Boolean = true): List<MessageSegment> {
        if (!cacheable || text.isEmpty() || text.length > MAX_TEXT_CACHE_CHARS) {
            return ChatLogic.parseMessageSegments(text)
        }
        return segmentsCache.getOrPut(text) { ChatLogic.parseMessageSegments(text) }
    }

    fun blocks(text: String, cacheable: Boolean = true): List<MdBlock> {
        if (!cacheable || text.isEmpty() || text.length > MAX_TEXT_CACHE_CHARS) {
            return parseMarkdownBlocks(text)
        }
        return blocksCache.getOrPut(text) { parseMarkdownBlocks(text) }
    }

    fun inlineTokens(raw: String, cacheable: Boolean = true): List<InlineToken> {
        if (!cacheable || raw.isEmpty() || raw.length > MAX_INLINE_CACHE_CHARS) {
            return ChatLogic.parseInlineTokens(raw)
        }
        return inlineCache.getOrPut(raw) { ChatLogic.parseInlineTokens(raw) }
    }

    fun syntaxHighlight(
        code: String,
        lang: String,
        colors: PcColors,
        cacheable: Boolean = true,
    ): AnnotatedString {
        if (!cacheable || code.isEmpty() || code.length > MAX_CODE_CACHE_CHARS) {
            return CodeSyntaxHighlighter.highlight(code, lang, colors)
        }
        val key = HighlightKey(colors = colors, lang = lang, code = code)
        return highlightCache.getOrPut(key) { CodeSyntaxHighlighter.highlight(code, lang, colors) }
    }

    fun proposedPlan(text: String): ParsedProposedPlan? {
        if (text.length < 30 || !text.contains("plan", ignoreCase = true)) {
            return null
        }
        if (text.length > MAX_TEXT_CACHE_CHARS) {
            return ProposedPlanParser.detect(text)
        }
        val cached = planCache.getOrPut(text) { ProposedPlanParser.detect(text) ?: NULL_SENTINEL }
        return if (cached === NULL_SENTINEL) null else cached as ParsedProposedPlan
    }

    fun previewUrl(text: String): String? {
        if (text.isBlank() ||
            (!text.contains("http://", ignoreCase = true) && !text.contains("https://", ignoreCase = true))
        ) {
            return null
        }
        if (text.length > MAX_TEXT_CACHE_CHARS) {
            return ChatLogic.extractPreviewUrl(text)
        }
        val cached = previewUrlCache.getOrPut(text) { ChatLogic.extractPreviewUrl(text) ?: NULL_SENTINEL }
        return if (cached === NULL_SENTINEL) null else cached as String
    }

    fun t3ThreadLinks(text: String): List<Pair<String, String>> {
        if (text.isBlank() ||
            (!text.contains("t3-thread://", ignoreCase = true) &&
                !text.contains("app.t3.codes/threads/", ignoreCase = true))
        ) {
            return emptyList()
        }
        if (text.length > MAX_TEXT_CACHE_CHARS) {
            return ChatLogic.extractT3ThreadLinks(text)
        }
        return t3LinksCache.getOrPut(text) { ChatLogic.extractT3ThreadLinks(text) }
    }

    fun clear() {
        segmentsCache.clear()
        blocksCache.clear()
        inlineCache.clear()
        highlightCache.clear()
        planCache.clear()
        previewUrlCache.clear()
        t3LinksCache.clear()
    }
}
