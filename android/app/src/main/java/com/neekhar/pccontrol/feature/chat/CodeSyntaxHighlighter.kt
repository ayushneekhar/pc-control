package com.neekhar.pccontrol.feature.chat

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.neekhar.pccontrol.core.theme.PcColors
import java.util.Locale

@Immutable
data class DiffStats(
    val added: Int,
    val removed: Int,
) {
    val hasChanges: Boolean get() = added > 0 || removed > 0
}

/**
 * Fast, zero-dependency syntax highlighter for Chat code blocks.
 *
 * Strictly follows `docs/DESIGN.md` ("A · Native"): neutral grays, mint accent (#3DDC97),
 * warm amber (#F2B544), and coral red (#F2685A). Zero blue, purple, or indigo.
 */
object CodeSyntaxHighlighter {

    private data class Palette(
        val plain: Color,
        val keyword: Color,
        val string: Color,
        val comment: Color,
        val number: Color,
        val typeOrTag: Color,
        val punctuation: Color,
        val diffAddFg: Color,
        val diffAddBg: Color,
        val diffDelFg: Color,
        val diffDelBg: Color,
        val diffHunkFg: Color,
        val diffHunkBg: Color,
    )

    private fun paletteFor(colors: PcColors): Palette = if (colors.isDark) {
        Palette(
            plain = colors.text,
            keyword = colors.accent, // #3DDC97 mint
            string = Color(0xFFE6C07B), // warm sand/amber
            comment = colors.textFaint, // #707070
            number = colors.warn, // #F2B544
            typeOrTag = Color(0xFFDCDCDC), // bright crisp neutral
            punctuation = colors.textDim, // #A8A8A8
            diffAddFg = colors.ok,
            diffAddBg = colors.okSoft,
            diffDelFg = colors.bad,
            diffDelBg = colors.badSoft,
            diffHunkFg = colors.textDim,
            diffHunkBg = colors.surfaceRaised,
        )
    } else {
        Palette(
            plain = colors.text,
            keyword = colors.accent, // #159A63
            string = Color(0xFF9E6200),
            comment = colors.textFaint,
            number = colors.warn,
            typeOrTag = Color(0xFF2B2B2B),
            punctuation = colors.textDim,
            diffAddFg = colors.ok,
            diffAddBg = colors.okSoft,
            diffDelFg = colors.bad,
            diffDelBg = colors.badSoft,
            diffHunkFg = colors.textDim,
            diffHunkBg = colors.surfaceRaised,
        )
    }

    private val kotlinKeywords = setOf(
        "package", "import", "class", "interface", "object", "fun", "val", "var", "if", "else",
        "when", "for", "while", "do", "return", "break", "continue", "try", "catch", "finally",
        "throw", "in", "is", "as", "by", "companion", "data", "sealed", "enum", "override",
        "open", "abstract", "private", "protected", "public", "internal", "suspend", "inline",
        "reified", "const", "lateinit", "null", "true", "false", "this", "super", "typealias",
        "vararg", "noinline", "crossinline", "init", "constructor", "operator", "infix", "tailrec",
    )

    private val pythonKeywords = setOf(
        "def", "class", "return", "if", "elif", "else", "for", "while", "break", "continue",
        "pass", "try", "except", "finally", "raise", "with", "as", "import", "from", "in", "is",
        "not", "and", "or", "lambda", "yield", "async", "await", "None", "True", "False",
        "global", "nonlocal", "del", "assert", "match", "case", "self", "cls",
    )

    private val jsTsKeywords = setOf(
        "function", "const", "let", "var", "if", "else", "for", "while", "do", "switch", "case",
        "default", "break", "continue", "return", "try", "catch", "finally", "throw", "new",
        "class", "extends", "implements", "interface", "type", "enum", "import", "export", "from",
        "async", "await", "typeof", "instanceof", "in", "of", "void", "delete", "this", "super",
        "null", "undefined", "true", "false", "readonly", "public", "private", "protected", "as",
    )

    private val bashKeywords = setOf(
        "if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while", "until", "case",
        "esac", "function", "return", "exit", "export", "local", "readonly", "set", "unset",
        "shift", "trap", "exec", "eval", "source", "echo", "printf", "cd", "pwd", "sudo", "true", "false",
    )

    private val sqlKeywords = setOf(
        "select", "from", "where", "join", "left", "right", "inner", "outer", "full", "on", "as",
        "group", "by", "order", "having", "limit", "offset", "insert", "into", "values", "update",
        "set", "delete", "create", "table", "index", "view", "drop", "alter", "add", "column",
        "primary", "key", "foreign", "references", "and", "or", "not", "null", "is", "in", "like",
        "distinct", "count", "sum", "avg", "min", "max", "case", "when", "then", "else", "end",
        "union", "all", "exists", "between", "asc", "desc", "with", "returning",
    )

    private val jsonKeywords = setOf("true", "false", "null")

    fun isDiffLanguage(lang: String): Boolean {
        val norm = lang.trim().lowercase(Locale.US)
        return norm == "diff" || norm == "patch" || norm == "udiff"
    }

    fun computeDiffStats(code: String): DiffStats {
        if (code.isEmpty()) return DiffStats(0, 0)
        var added = 0
        var removed = 0
        for (line in code.split('\n')) {
            when {
                line.startsWith("+++") || line.startsWith("---") -> Unit
                line.startsWith("+") -> added += 1
                line.startsWith("-") -> removed += 1
            }
        }
        return DiffStats(added = added, removed = removed)
    }

    fun highlight(code: String, lang: String, colors: PcColors): AnnotatedString {
        if (code.isEmpty()) return AnnotatedString("")
        val norm = lang.trim().lowercase(Locale.US)
        val p = paletteFor(colors)
        return when (norm) {
            "diff", "patch", "udiff" -> highlightDiff(code, p)
            "json", "jsonc" -> highlightJson(code, p)
            "yaml", "yml" -> highlightYaml(code, p)
            "xml", "html", "htm", "svg" -> highlightXml(code, p)
            "kt", "kotlin", "kts" -> highlightCLike(code, kotlinKeywords, p, allowHashComment = false)
            "py", "python" -> highlightCLike(code, pythonKeywords, p, allowHashComment = true, allowSlashComment = false)
            "ts", "tsx", "typescript", "js", "jsx", "javascript", "mjs", "cjs" ->
                highlightCLike(code, jsTsKeywords, p, allowHashComment = false, allowBacktickString = true)
            "sh", "bash", "zsh", "shell", "console" ->
                highlightBash(code, p)
            "sql", "sqlite", "postgres", "postgresql", "mysql" ->
                highlightSql(code, p)
            else -> AnnotatedString(code)
        }
    }

    private fun highlightDiff(code: String, p: Palette): AnnotatedString = buildAnnotatedString {
        val lines = code.split('\n')
        lines.forEachIndexed { idx, line ->
            val style = when {
                line.startsWith("@@") -> SpanStyle(
                    color = p.diffHunkFg,
                    background = p.diffHunkBg,
                    fontWeight = FontWeight.Medium,
                )
                line.startsWith("+++") || line.startsWith("---") || line.startsWith("diff ") || line.startsWith("index ") ->
                    SpanStyle(color = p.punctuation, fontWeight = FontWeight.Medium)
                line.startsWith("+") -> SpanStyle(color = p.diffAddFg, background = p.diffAddBg)
                line.startsWith("-") -> SpanStyle(color = p.diffDelFg, background = p.diffDelBg)
                else -> SpanStyle(color = p.plain)
            }
            pushStyle(style)
            append(line)
            pop()
            if (idx < lines.lastIndex) append('\n')
        }
    }

    private fun highlightJson(code: String, p: Palette): AnnotatedString = buildAnnotatedString {
        append(code)
        var i = 0
        val n = code.length
        while (i < n) {
            val ch = code[i]
            if (ch == '"') {
                val start = i
                i += 1
                while (i < n) {
                    if (code[i] == '\\' && i + 1 < n) {
                        i += 2
                        continue
                    }
                    if (code[i] == '"') {
                        i += 1
                        break
                    }
                    i += 1
                }
                var look = i
                while (look < n && (code[look] == ' ' || code[look] == '\t')) look += 1
                val isKey = look < n && code[look] == ':'
                addStyle(
                    SpanStyle(
                        color = if (isKey) p.typeOrTag else p.string,
                        fontWeight = if (isKey) FontWeight.Medium else FontWeight.Normal,
                    ),
                    start,
                    i,
                )
                continue
            }
            if (ch == '/' && i + 1 < n && code[i + 1] == '/') {
                val start = i
                val nl = code.indexOf('\n', i)
                i = if (nl < 0) n else nl
                addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), start, i)
                continue
            }
            if (ch.isDigit() || (ch == '-' && i + 1 < n && code[i + 1].isDigit())) {
                val start = i
                i += 1
                while (i < n && (code[i].isDigit() || code[i] in ".eE+-")) i += 1
                addStyle(SpanStyle(color = p.number), start, i)
                continue
            }
            if (ch.isLetter()) {
                val start = i
                while (i < n && code[i].isLetter()) i += 1
                val word = code.substring(start, i)
                if (word in jsonKeywords) {
                    addStyle(SpanStyle(color = p.keyword, fontWeight = FontWeight.Medium), start, i)
                }
                continue
            }
            i += 1
        }
    }

    private fun highlightYaml(code: String, p: Palette): AnnotatedString = buildAnnotatedString {
        append(code)
        var lineStart = 0
        val n = code.length
        while (lineStart < n) {
            val nl = code.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) n else nl
            var pIdx = lineStart
            while (pIdx < lineEnd && (code[pIdx] == ' ' || code[pIdx] == '\t')) pIdx += 1
            if (pIdx < lineEnd && code[pIdx] == '#') {
                addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), pIdx, lineEnd)
            } else {
                var keyStart = pIdx
                if (keyStart + 1 < lineEnd && code[keyStart] == '-' && code[keyStart + 1] == ' ') {
                    addStyle(SpanStyle(color = p.punctuation), keyStart, keyStart + 1)
                    keyStart += 2
                    while (keyStart < lineEnd && code[keyStart] == ' ') keyStart += 1
                }
                val colonIdx = code.indexOf(':', keyStart)
                if (colonIdx in (keyStart + 1) until lineEnd &&
                    (colonIdx + 1 == lineEnd || code[colonIdx + 1] == ' ' || code[colonIdx + 1] == '\t')
                ) {
                    addStyle(SpanStyle(color = p.keyword, fontWeight = FontWeight.Medium), keyStart, colonIdx)
                    val valStart = colonIdx + 1
                    highlightYamlValue(code, valStart, lineEnd, p)
                } else {
                    highlightYamlValue(code, keyStart, lineEnd, p)
                }
            }
            lineStart = if (nl < 0) n else nl + 1
        }
    }

    private fun AnnotatedString.Builder.highlightYamlValue(code: String, start: Int, end: Int, p: Palette) {
        var i = start
        while (i < end && (code[i] == ' ' || code[i] == '\t')) i += 1
        if (i >= end) return
        val first = code[i]
        if (first == '"' || first == '\'') {
            addStyle(SpanStyle(color = p.string), i, end)
            return
        }
        val hashComment = code.indexOf(" #", i)
        val valEnd = if (hashComment in i until end) {
            addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), hashComment + 1, end)
            hashComment
        } else {
            end
        }
        val token = code.substring(i, valEnd).trim()
        when {
            token.equals("true", ignoreCase = true) ||
                token.equals("false", ignoreCase = true) ||
                token.equals("null", ignoreCase = true) ||
                token == "~" ->
                addStyle(SpanStyle(color = p.keyword), i, valEnd)
            token.isNotEmpty() && (token[0].isDigit() || (token[0] == '-' && token.length > 1 && token[1].isDigit())) ->
                addStyle(SpanStyle(color = p.number), i, valEnd)
        }
    }

    private fun highlightXml(code: String, p: Palette): AnnotatedString = buildAnnotatedString {
        append(code)
        var i = 0
        val n = code.length
        while (i < n) {
            if (code.startsWith("<!--", i)) {
                val end = code.indexOf("-->", i + 4).let { if (it < 0) n else it + 3 }
                addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), i, end)
                i = end
                continue
            }
            if (code[i] == '<') {
                val close = code.indexOf('>', i + 1)
                val tagEnd = if (close < 0) n else close + 1
                var j = i + 1
                if (j < tagEnd && (code[j] == '/' || code[j] == '?' || code[j] == '!')) j += 1
                val nameStart = j
                while (j < tagEnd && (code[j].isLetterOrDigit() || code[j] in "-_:")) j += 1
                if (j > nameStart) {
                    addStyle(SpanStyle(color = p.keyword, fontWeight = FontWeight.Medium), nameStart, j)
                }
                while (j < tagEnd) {
                    val ch = code[j]
                    if (ch == '"' || ch == '\'') {
                        val sStart = j
                        j += 1
                        while (j < tagEnd && code[j] != ch) j += 1
                        if (j < tagEnd) j += 1
                        addStyle(SpanStyle(color = p.string), sStart, j)
                        continue
                    }
                    if (ch.isLetter() || ch == '_') {
                        val aStart = j
                        while (j < tagEnd && (code[j].isLetterOrDigit() || code[j] in "-_:")) j += 1
                        if (j < tagEnd && code[j] == '=') {
                            addStyle(SpanStyle(color = p.typeOrTag), aStart, j)
                        }
                        continue
                    }
                    j += 1
                }
                i = tagEnd
                continue
            }
            i += 1
        }
    }

    private fun highlightBash(code: String, p: Palette): AnnotatedString = buildAnnotatedString {
        append(code)
        var i = 0
        val n = code.length
        while (i < n) {
            val ch = code[i]
            if (ch == '#' && (i == 0 || code[i - 1].isWhitespace())) {
                val nl = code.indexOf('\n', i)
                val end = if (nl < 0) n else nl
                addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), i, end)
                i = end
                continue
            }
            if (ch == '"' || ch == '\'') {
                val start = i
                i += 1
                while (i < n) {
                    if (ch == '"' && code[i] == '\\' && i + 1 < n) {
                        i += 2
                        continue
                    }
                    if (code[i] == ch) {
                        i += 1
                        break
                    }
                    i += 1
                }
                addStyle(SpanStyle(color = p.string), start, i)
                continue
            }
            if (ch == '$') {
                val start = i
                i += 1
                if (i < n && code[i] == '{') {
                    val close = code.indexOf('}', i + 1)
                    i = if (close < 0) n else close + 1
                } else {
                    while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i += 1
                }
                if (i > start + 1) {
                    addStyle(SpanStyle(color = p.number), start, i)
                }
                continue
            }
            if (ch == '-' && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '-') &&
                (i == 0 || code[i - 1].isWhitespace())
            ) {
                val start = i
                while (i < n && !code[i].isWhitespace() && code[i] != '=') i += 1
                addStyle(SpanStyle(color = p.punctuation), start, i)
                continue
            }
            if (ch.isLetter() || ch == '_') {
                val start = i
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_' || code[i] == '-')) i += 1
                val word = code.substring(start, i)
                if (word in bashKeywords) {
                    addStyle(SpanStyle(color = p.keyword, fontWeight = FontWeight.Medium), start, i)
                }
                continue
            }
            i += 1
        }
    }

    private fun highlightSql(code: String, p: Palette): AnnotatedString = buildAnnotatedString {
        append(code)
        var i = 0
        val n = code.length
        while (i < n) {
            val ch = code[i]
            if (ch == '-' && i + 1 < n && code[i + 1] == '-') {
                val nl = code.indexOf('\n', i)
                val end = if (nl < 0) n else nl
                addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), i, end)
                i = end
                continue
            }
            if (ch == '\'' || ch == '"') {
                val start = i
                i += 1
                while (i < n) {
                    if (code[i] == ch) {
                        i += 1
                        if (i < n && code[i] == ch) {
                            i += 1
                            continue
                        }
                        break
                    }
                    i += 1
                }
                addStyle(SpanStyle(color = p.string), start, i)
                continue
            }
            if (ch.isDigit()) {
                val start = i
                while (i < n && (code[i].isDigit() || code[i] == '.')) i += 1
                addStyle(SpanStyle(color = p.number), start, i)
                continue
            }
            if (ch.isLetter() || ch == '_') {
                val start = i
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i += 1
                val word = code.substring(start, i).lowercase(Locale.US)
                if (word in sqlKeywords) {
                    addStyle(SpanStyle(color = p.keyword, fontWeight = FontWeight.Medium), start, i)
                }
                continue
            }
            i += 1
        }
    }

    private fun highlightCLike(
        code: String,
        keywords: Set<String>,
        p: Palette,
        allowHashComment: Boolean = false,
        allowSlashComment: Boolean = true,
        allowBacktickString: Boolean = false,
    ): AnnotatedString = buildAnnotatedString {
        append(code)
        var i = 0
        val n = code.length
        while (i < n) {
            val ch = code[i]
            // Line comments
            if (allowSlashComment && ch == '/' && i + 1 < n && code[i + 1] == '/') {
                val nl = code.indexOf('\n', i)
                val end = if (nl < 0) n else nl
                addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), i, end)
                i = end
                continue
            }
            if (allowHashComment && ch == '#') {
                val nl = code.indexOf('\n', i)
                val end = if (nl < 0) n else nl
                addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), i, end)
                i = end
                continue
            }
            // Block comments /* ... */
            if (allowSlashComment && ch == '/' && i + 1 < n && code[i + 1] == '*') {
                val close = code.indexOf("*/", i + 2)
                val end = if (close < 0) n else close + 2
                addStyle(SpanStyle(color = p.comment, fontStyle = FontStyle.Italic), i, end)
                i = end
                continue
            }
            // Strings (including triple quotes)
            if (ch == '"' || ch == '\'' || (allowBacktickString && ch == '`')) {
                val start = i
                val isTriple = (ch == '"' || ch == '\'') && i + 2 < n && code[i + 1] == ch && code[i + 2] == ch
                if (isTriple) {
                    val delim = "$ch$ch$ch"
                    val close = code.indexOf(delim, i + 3)
                    i = if (close < 0) n else close + 3
                } else {
                    i += 1
                    while (i < n) {
                        if (code[i] == '\\' && i + 1 < n) {
                            i += 2
                            continue
                        }
                        if (code[i] == ch) {
                            i += 1
                            break
                        }
                        if (code[i] == '\n' && ch != '`') break
                        i += 1
                    }
                }
                addStyle(SpanStyle(color = p.string), start, i)
                continue
            }
            // Annotations / decorators (@Composable, @dataclass)
            if (ch == '@' && i + 1 < n && code[i + 1].isLetter()) {
                val start = i
                i += 1
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_' || code[i] == '.')) i += 1
                addStyle(SpanStyle(color = p.number), start, i)
                continue
            }
            // Numbers
            if (ch.isDigit() && (i == 0 || !code[i - 1].isLetterOrDigit() && code[i - 1] != '_')) {
                val start = i
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '.' || code[i] == '_')) i += 1
                addStyle(SpanStyle(color = p.number), start, i)
                continue
            }
            // Identifiers & keywords
            if (ch.isLetter() || ch == '_') {
                val start = i
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i += 1
                val word = code.substring(start, i)
                when {
                    word in keywords ->
                        addStyle(SpanStyle(color = p.keyword, fontWeight = FontWeight.Medium), start, i)
                    word[0].isUpperCase() && word.any { it.isLowerCase() } ->
                        addStyle(SpanStyle(color = p.typeOrTag, fontWeight = FontWeight.Medium), start, i)
                }
                continue
            }
            i += 1
        }
    }
}
