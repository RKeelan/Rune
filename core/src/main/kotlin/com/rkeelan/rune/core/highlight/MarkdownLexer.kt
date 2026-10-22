package com.rkeelan.rune.core.highlight

/**
 * Lexes Markdown or MDX one line at a time, from the [LineState] the line before left, and returns the state it leaves for the
 * line after. It reads UTF-8 bytes, never decoded text: every byte that Markdown's syntax uses is ASCII, and no byte of a
 * multi-byte character is, so spans are found without decoding and come out as byte offsets within the line.
 *
 * It is approximate where CommonMark needs more than one line or a tree of containers: list items and quotes are not nested
 * precisely, and a setext heading or a table's header row is known only from the line after it (see [LineHint]).
 *
 * Not thread-safe; it reuses its buffers from line to line.
 */
internal class MarkdownLexer(val dialect: Dialect) {
    private val mdx = dialect == Dialect.MDX
    private val inline = InlineLexer(mdx)
    private val fences = FenceStates()

    /** The kind of block the line last lexed starts, or null if it continues the block above or is blank. */
    var block: BlockKind? = null
        private set

    /** What the line last lexed says about the line before it. */
    var hint = LineHint.NONE
        private set

    /** For a paragraph line, the extent of its text relative to the line's start, which a setext underline makes a heading. */
    var textStart = 0
        private set
    var textEnd = 0
        private set

    /** For a paragraph line, the positions of its pipes relative to the line's start, which a delimiter row makes a header row. */
    var pipes = IntArray(16)
        private set
    var pipeCount = 0
        private set

    private var sink: SpanSink? = null
    private var base = 0
    private var quotes = 0

    /**
     * Lexes the line in bytes from until to, without its line break, from [state]; a trailing CR is ignored. Adds the line's
     * spans to [sink], relative to from, if it is not null. Returns the state at the start of the next line.
     */
    fun lex(bytes: ByteArray, from: Int, to: Int, state: LineState, sink: SpanSink?): LineState {
        sink?.clear(from)
        this.sink = sink
        base = from
        block = null
        hint = LineHint.NONE
        textStart = 0
        textEnd = 0
        pipeCount = 0
        var end = to
        if (end > from && bytes[end - 1].toInt() == '\r'.code) end--
        var p = from
        if (state.atFileStart && end - p >= 3 && bytes[p].toInt() and 0xFF == 0xEF && bytes[p + 1].toInt() and 0xFF == 0xBB &&
            bytes[p + 2].toInt() and 0xFF == 0xBF
        ) {
            p += 3
        }
        return when (state.block) {
            Block.NONE -> flow(bytes, p, end, state)
            Block.FENCE -> fenceLine(bytes, p, end, state)
            Block.FRONT_MATTER -> frontMatterLine(bytes, p, end, state)
            Block.HTML -> htmlLine(bytes, p, end, state)
            Block.JSX_TAG, Block.EXPRESSION -> openLine(bytes, p, end, state)
            Block.ESM -> esmLine(bytes, p, end, state)
        }
    }

    private fun start(kind: BlockKind, report: Boolean) {
        if (report) block = kind
    }

    private fun flow(b: ByteArray, p: Int, end: Int, state: LineState): LineState {
        val container = state.container
        val q = skipSpaces(b, p, end)
        if (q == end) {
            return LineState.of(if (container == Container.LIST || container == Container.LIST_GAP) Container.LIST_GAP else Container.NONE)
        }
        if (state.atFileStart && end - q == 3 && q == p) {
            val c = b[q].toInt()
            if ((c == '-'.code || c == '+'.code) && b[q + 1].toInt() == c && b[q + 2].toInt() == c) {
                sink?.add(q, end, TokenType.FRONT_MATTER_DELIMITER)
                block = BlockKind.FRONT_MATTER
                return LineState.frontMatter(c.toChar())
            }
        }
        if (indent(b, p, q) < 4 && b[q].toInt() == GT) {
            val after = quoteMarkers(b, p, end, Int.MAX_VALUE, sink)
            if (container != Container.QUOTE) block = BlockKind.QUOTE
            val inner = LineState.of(if (container == Container.QUOTE) Container.PARAGRAPH else Container.NONE)
            val s = leaf(b, after, end, inner, quotes, report = false)
            return if (s.block == Block.NONE) LineState.of(Container.QUOTE) else s
        }
        if (container == Container.QUOTE) {
            // A lazy continuation of the quote's paragraph, unless the line starts a block of its own.
            val s = leaf(b, p, end, LineState.of(Container.PARAGRAPH), 0, report = true)
            if (block == null && s.block == Block.NONE && hint == LineHint.NONE) return LineState.of(Container.QUOTE)
            return s
        }
        return leaf(b, p, end, state, 0, report = true)
    }

    /** A line's content after any quote markers, which are [quotes] deep. */
    private fun leaf(b: ByteArray, p: Int, end: Int, state: LineState, quotes: Int, report: Boolean): LineState {
        val container = state.container
        val inList = container == Container.LIST || container == Container.LIST_GAP
        val inParagraph = container == Container.PARAGRAPH || container == Container.PARAGRAPH_WITH_PIPE
        val q = skipSpaces(b, p, end)
        if (q == end) return LineState.NONE
        val indent = indent(b, p, q)
        val c = b[q].toInt()

        if (indent >= 4 && !inList && !inParagraph && container != Container.TABLE) {
            sink?.add(q, end, TokenType.CODE_BLOCK)
            if (container != Container.INDENTED_CODE) start(BlockKind.INDENTED_CODE, report)
            return LineState.of(Container.INDENTED_CODE)
        }

        if (indent < 4 || inList) {
            if (c == BACKTICK || c == '~'.code) {
                val fence = fence(b, q, end, indent, quotes, inList, report)
                if (fence != null) return fence
            }
            if (c == '#'.code) {
                var n = 0
                while (q + n < end && b[q + n].toInt() == '#'.code) n++
                if (n <= 6 && (q + n == end || isSpace(b[q + n].toInt()))) {
                    heading(b, q, n, end)
                    start(BlockKind.HEADING, report)
                    return LineState.NONE
                }
            }
            if (container == Container.PARAGRAPH_WITH_PIPE && isDelimiterRow(b, q, end)) {
                hint = LineHint.TABLE_DELIMITER
                val e = trimEnd(b, q, end)
                sink?.add(q, e, TokenType.TABLE_DELIMITER)
                for (i in q until e) if (b[i].toInt() == PIPE) sink?.add(i, i + 1, TokenType.TABLE_PIPE)
                return LineState.of(Container.TABLE)
            }
            if (inParagraph && indent < 4 && (c == '='.code || c == '-'.code) && isRun(b, q, end, c, allowSpaces = false)) {
                hint = if (c == '='.code) LineHint.SETEXT_1 else LineHint.SETEXT_2
                sink?.add(q, trimEnd(b, q, end), TokenType.HEADING_MARKER)
                return LineState.NONE
            }
            if ((c == STAR || c == '-'.code || c == UNDERSCORE) && isRun(b, q, end, c, allowSpaces = true)) {
                sink?.add(q, trimEnd(b, q, end), TokenType.THEMATIC_BREAK)
                start(BlockKind.THEMATIC_BREAK, report)
                return LineState.NONE
            }
            val marker = listMarkerEnd(b, q, end)
            if (marker > 0) {
                sink?.add(q, marker, TokenType.LIST_MARKER)
                var t = skipSpaces(b, marker, end)
                if (t + 3 <= end && b[t].toInt() == LBRACKET && b[t + 2].toInt() == RBRACKET &&
                    (b[t + 1].toInt() == SPACE || b[t + 1].toInt() == 'x'.code || b[t + 1].toInt() == 'X'.code) &&
                    (t + 3 == end || isSpace(b[t + 3].toInt()))
                ) {
                    sink?.add(t, t + 3, TokenType.LIST_MARKER)
                    t = skipSpaces(b, t + 3, end)
                }
                if (!inList) start(BlockKind.LIST, report)
                return text(b, t, end, Container.LIST)
            }
            if (c == LT && indent < 4 && !inParagraph) {
                if (mdx) {
                    val n = if (q + 1 < end) b[q + 1].toInt() else 0
                    if (isLetter(n) || n == SLASH || n == GT) {
                        start(BlockKind.JSX, report)
                        return text(b, q, end, Container.NONE)
                    }
                } else {
                    val kind = htmlStart(b, q, end)
                    if (kind > 0) {
                        start(BlockKind.HTML, report)
                        return htmlFirstLine(b, q, end, kind)
                    }
                }
            }
            if (!mdx && c == LT && indent < 4 && inParagraph) {
                // HTML blocks of kinds 1 to 6 can interrupt a paragraph; kind 7 cannot.
                val kind = htmlStart(b, q, end)
                if (kind in 1..6) {
                    start(BlockKind.HTML, report)
                    return htmlFirstLine(b, q, end, kind)
                }
            }
            if (mdx && indent == 0 && quotes == 0 && container == Container.NONE && (isWord(b, q, end, "import") || isWord(b, q, end, "export"))) {
                sink?.add(q, end, TokenType.ESM)
                start(BlockKind.ESM, report)
                return LineState.ESM
            }
            if (mdx && c == LBRACE && !inParagraph && indent < 4) {
                start(BlockKind.EXPRESSION, report)
                return text(b, q, end, Container.NONE)
            }
            if (c == LBRACKET && !inParagraph && indent < 4 && definition(b, q, end)) {
                start(BlockKind.PARAGRAPH, report)
                return LineState.NONE
            }
        }

        if (container == Container.TABLE) {
            inlineLex(b, q, end, markPipes = true)
            return afterInline(Container.TABLE)
        }
        val continues = inParagraph || container == Container.LIST || (container == Container.LIST_GAP && indent >= 2)
        if (!continues) start(BlockKind.PARAGRAPH, report)
        val next = when {
            inList && continues -> Container.LIST
            hasPipe(b, q, end) -> Container.PARAGRAPH_WITH_PIPE
            else -> Container.PARAGRAPH
        }
        textStart = q - base
        textEnd = trimEnd(b, q, end) - base
        if (next == Container.PARAGRAPH_WITH_PIPE && sink != null) recordPipes(b, q, end)
        return text(b, q, end, next)
    }

    private fun text(b: ByteArray, from: Int, end: Int, next: Container): LineState {
        inlineLex(b, from, end, markPipes = false)
        return afterInline(next)
    }

    private fun inlineLex(b: ByteArray, from: Int, end: Int, markPipes: Boolean) {
        // Markdown's inline constructs never change the state, so they are skipped when only the state is wanted.
        if (sink != null || mdx) inline.lex(b, from, end, sink, markPipes) else inline.reset()
    }

    private fun afterInline(next: Container): LineState {
        if (mdx && inline.openBlock != Block.NONE) return LineState.open(inline.openBlock, next, inline.openDepth)
        return LineState.of(next)
    }

    private fun fence(b: ByteArray, q: Int, end: Int, indent: Int, quotes: Int, inList: Boolean, report: Boolean): LineState? {
        val c = b[q]
        var n = 0
        while (q + n < end && b[q + n] == c) n++
        if (n < 3) return null
        val infoStart = skipSpaces(b, q + n, end)
        val infoEnd = trimEnd(b, infoStart, end)
        if (c.toInt() == BACKTICK) for (i in infoStart until infoEnd) if (b[i].toInt() == BACKTICK) return null
        var wordEnd = infoStart
        while (wordEnd < infoEnd && !isSpace(b[wordEnd].toInt()) && b[wordEnd].toInt() != LBRACE) wordEnd++
        sink?.add(q, maxOf(q + n, infoEnd), TokenType.FENCE)
        sink?.add(infoStart, wordEnd, TokenType.FENCE_INFO)
        start(BlockKind.FENCE, report)
        val container = when {
            inList -> Container.LIST
            quotes > 0 -> Container.QUOTE
            else -> Container.NONE
        }
        // The language is the first 64 bytes of the info string's first word, at most.
        return fences.get(container, c.toInt().toChar(), n, indent, quotes, b, infoStart, infoStart + minOf(wordEnd - infoStart, 64))
    }

    private fun fenceLine(b: ByteArray, p: Int, end: Int, state: LineState): LineState {
        var q = p
        if (state.quoteDepth > 0) {
            q = quoteMarkers(b, p, end, state.quoteDepth, null)
            if (quotes < state.quoteDepth) {
                // The quote has ended, and the fence with it.
                return flow(b, p, end, LineState.NONE)
            }
            quoteMarkers(b, p, end, state.quoteDepth, sink)
        }
        val k = skipSpaces(b, q, end)
        val c = state.fenceChar.code
        if (indent(b, q, k) < state.fenceIndent + 4 && k < end && b[k].toInt() == c) {
            var n = 0
            while (k + n < end && b[k + n].toInt() == c) n++
            if (n >= state.fenceLength && skipSpaces(b, k + n, end) == end) {
                sink?.add(k, k + n, TokenType.FENCE)
                return LineState.of(if (state.container == Container.LIST) Container.LIST else Container.NONE)
            }
        }
        // The code starts after as much of the fence's own indentation as the line has.
        var codeStart = q
        while (codeStart < end && codeStart - q < state.fenceIndent && b[codeStart].toInt() == SPACE) codeStart++
        sink?.add(codeStart, end, TokenType.CODE_BLOCK)
        return state
    }

    private fun frontMatterLine(b: ByteArray, p: Int, end: Int, state: LineState): LineState {
        val e = trimEnd(b, p, end)
        val c = state.fenceChar.code
        if (e - p == 3 && (isRun3(b, p, c) || (c == '-'.code && isRun3(b, p, '.'.code)))) {
            sink?.add(p, e, TokenType.FRONT_MATTER_DELIMITER)
            return LineState.NONE
        }
        sink?.add(p, end, TokenType.FRONT_MATTER)
        return state
    }

    private fun htmlFirstLine(b: ByteArray, q: Int, end: Int, kind: Int): LineState {
        if (kind == 2) return commentLine(b, q, end, LineState.html(2), q + 4)
        inlineHtml(b, q, end)
        if (kind <= 5 && endsHtml(b, q + 1, end, kind)) return LineState.NONE
        return LineState.html(kind)
    }

    private fun htmlLine(b: ByteArray, p: Int, end: Int, state: LineState): LineState {
        val kind = state.htmlKind
        if (kind >= 6 && skipSpaces(b, p, end) == end) return LineState.NONE
        if (kind == 2) return commentLine(b, p, end, state, p)
        inlineHtml(b, p, end)
        if (kind <= 5 && endsHtml(b, p, end, kind)) return LineState.NONE
        return state
    }

    private fun commentLine(b: ByteArray, from: Int, end: Int, state: LineState, searchFrom: Int): LineState {
        val k = indexOf(b, searchFrom, end, "-->", ignoreCase = false)
        if (k < 0) {
            sink?.add(from, end, TokenType.HTML_COMMENT)
            return state
        }
        sink?.add(from, k + 3, TokenType.HTML_COMMENT)
        inlineHtml(b, k + 3, end)
        return LineState.NONE
    }

    private fun inlineHtml(b: ByteArray, from: Int, end: Int) {
        if (sink != null) inline.lex(b, from, end, sink, htmlOnly = true)
    }

    private fun openLine(b: ByteArray, p: Int, end: Int, state: LineState): LineState {
        val k = inline.continueOpen(b, p, end, sink, state.block, state.depth)
        if (inline.openBlock != Block.NONE) {
            if (inline.openBlock == state.block && inline.openDepth == state.depth) return state
            return LineState.open(inline.openBlock, state.container, inline.openDepth)
        }
        return text(b, k, end, state.container)
    }

    private fun esmLine(b: ByteArray, p: Int, end: Int, state: LineState): LineState {
        if (skipSpaces(b, p, end) == end) return LineState.NONE
        sink?.add(p, end, TokenType.ESM)
        return state
    }

    private fun heading(b: ByteArray, q: Int, n: Int, end: Int) {
        sink?.add(q, q + n, TokenType.HEADING_MARKER)
        val textStart = skipSpaces(b, q + n, end)
        var textEnd = trimEnd(b, textStart, end)
        // An optional closing sequence of '#', after a space.
        var k = textEnd
        while (k > textStart && b[k - 1].toInt() == '#'.code) k--
        if (k < textEnd && (k == textStart || isSpace(b[k - 1].toInt()))) {
            sink?.add(k, textEnd, TokenType.HEADING_MARKER)
            textEnd = trimEnd(b, textStart, k)
        }
        sink?.add(textStart, textEnd, TokenType.HEADING)
        inlineLex(b, textStart, textEnd, markPipes = false)
    }

    /** A link reference definition, `[label]: destination "title"`. */
    private fun definition(b: ByteArray, q: Int, end: Int): Boolean {
        var k = q + 1
        while (k < end && b[k].toInt() != RBRACKET && b[k].toInt() != LBRACKET) k += if (b[k].toInt() == BACKSLASH) 2 else 1
        if (k + 1 >= end || b[k].toInt() != RBRACKET || k == q + 1 || b[k + 1].toInt() != COLON) return false
        val dest = skipSpaces(b, k + 2, end)
        if (dest == end) return false
        sink?.add(q, k + 1, TokenType.LINK_TEXT)
        sink?.add(dest, trimEnd(b, dest, end), TokenType.LINK_URL)
        return true
    }

    /** Consumes up to [max] quote markers from [p], marking them; [quotes] says how many. Returns the position after them. */
    private fun quoteMarkers(b: ByteArray, p: Int, end: Int, max: Int, sink: SpanSink?): Int {
        var i = p
        quotes = 0
        while (quotes < max) {
            var j = i
            while (j < end && j - i < 3 && b[j].toInt() == SPACE) j++
            if (j >= end || b[j].toInt() != GT) break
            sink?.add(j, j + 1, TokenType.QUOTE_MARKER)
            quotes++
            i = j + 1
            if (i < end && isSpace(b[i].toInt())) i++
        }
        return i
    }

    private fun recordPipes(b: ByteArray, from: Int, end: Int) {
        var i = from
        while (i < end) {
            val c = b[i].toInt()
            if (c == BACKSLASH) {
                i += 2
                continue
            }
            if (c == PIPE) {
                if (pipeCount == pipes.size) pipes = pipes.copyOf(pipeCount * 2)
                pipes[pipeCount++] = i - base
            }
            i++
        }
    }

    private fun htmlStart(b: ByteArray, q: Int, end: Int): Int {
        if (q + 1 >= end) return 0
        val n = b[q + 1].toInt()
        if (n == BANG) {
            if (startsWith(b, q, end, "<!--")) return 2
            if (startsWith(b, q, end, "<![CDATA[")) return 5
            return if (q + 2 < end && isLetter(b[q + 2].toInt())) 4 else 0
        }
        if (n == QUESTION) return 3
        var j = q + 1
        val closing = n == SLASH
        if (closing) j++
        val nameStart = j
        while (j < end && (isLetterOrDigit(b[j].toInt()) || b[j].toInt() == '-'.code)) j++
        if (j == nameStart || !isLetter(b[nameStart].toInt())) return 0
        val after = if (j < end) b[j].toInt() else SPACE
        val name = tagKey(b, nameStart, j)
        if (!closing && isTag(name, RAW_TAGS) && (isSpace(after) || after == GT)) return 1
        if (isTag(name, BLOCK_TAGS) && (isSpace(after) || after == GT || (after == SLASH && j + 1 < end && b[j + 1].toInt() == GT))) return 6
        // Kind 7: a complete tag alone on its line.
        val e = trimEnd(b, q, end)
        if (b[e - 1].toInt() == GT && (isSpace(after) || after == GT || after == SLASH)) return 7
        return 0
    }

    private fun endsHtml(b: ByteArray, from: Int, end: Int, kind: Int): Boolean = when (kind) {
        1 -> RAW_CLOSERS.any { indexOf(b, from, end, it, ignoreCase = true) >= 0 }
        3 -> indexOf(b, from, end, "?>", ignoreCase = false) >= 0
        4 -> indexOf(b, from, end, ">", ignoreCase = false) >= 0
        5 -> indexOf(b, from, end, "]]>", ignoreCase = false) >= 0
        else -> false
    }

    private companion object {
        val RAW_NAMES = arrayOf("script", "pre", "style", "textarea")

        // An array rather than a list, so that searching it allocates no iterator.
        val RAW_CLOSERS = Array(RAW_NAMES.size) { "</${RAW_NAMES[it]}>" }

        // Tag names as their keys (see [tagKey]), sorted to be searched.
        val RAW_TAGS = tagKeys(RAW_NAMES.asList())
        val BLOCK_TAGS =
            tagKeys(
                (
                    "address article aside base basefont blockquote body caption center col colgroup dd details dialog dir div dl dt " +
                        "fieldset figcaption figure footer form frame frameset h1 h2 h3 h4 h5 h6 head header hr html iframe legend li " +
                        "link main menu menuitem nav noframes ol optgroup option p param search section summary table tbody td tfoot th " +
                        "thead title tr track ul"
                    ).split(' '),
            )
    }
}

// HTML tag names are matched on the bytes, without making a String of each: a name of up to 10 letters, digits, and hyphens, which
// every tag that starts an HTML block fits, is packed into a Long of 6 bits a character, ignoring case.
private const val MAX_TAG_KEY_LENGTH = 10

/** The key of the tag name in from until to, which holds only ASCII letters, digits, and hyphens, or -1 if it is too long. */
private fun tagKey(b: ByteArray, from: Int, to: Int): Long {
    if (to - from > MAX_TAG_KEY_LENGTH) return -1
    var key = 0L
    for (i in from until to) {
        val c = b[i].toInt()
        val code = when {
            c in 'a'.code..'z'.code -> c - 'a'.code + 1
            c in 'A'.code..'Z'.code -> c - 'A'.code + 1
            c in '0'.code..'9'.code -> c - '0'.code + 27
            else -> 37
        }
        key = (key shl 6) or code.toLong()
    }
    return key
}

private fun tagKeys(names: List<String>): LongArray {
    val keys =
        LongArray(names.size) {
            val bytes = names[it].toByteArray(Charsets.US_ASCII)
            tagKey(bytes, 0, bytes.size)
        }
    check(keys.all { it >= 0 }) { "A tag name is longer than $MAX_TAG_KEY_LENGTH characters" }
    keys.sort()
    return keys
}

private fun isTag(key: Long, keys: LongArray): Boolean = key >= 0 && java.util.Arrays.binarySearch(keys, key) >= 0

private fun skipSpaces(b: ByteArray, from: Int, end: Int): Int {
    var i = from
    while (i < end && isSpace(b[i].toInt())) i++
    return i
}

private fun trimEnd(b: ByteArray, from: Int, end: Int): Int {
    var e = end
    while (e > from && isSpace(b[e - 1].toInt())) e--
    return e
}

/** The indentation in columns of from until to, which holds only spaces and tabs; a tab advances to the next multiple of 4. */
private fun indent(b: ByteArray, from: Int, to: Int): Int {
    var n = 0
    for (i in from until to) n = if (b[i].toInt() == TAB) n + 4 - n % 4 else n + 1
    return n
}

/** Whether from until end is three or more [c], with spaces and tabs between them if [allowSpaces], and trailing spaces. */
private fun isRun(b: ByteArray, from: Int, end: Int, c: Int, allowSpaces: Boolean): Boolean {
    var count = 0
    var i = from
    val e = trimEnd(b, from, end)
    while (i < e) {
        val x = b[i].toInt()
        if (x == c) {
            count++
        } else if (!(allowSpaces && isSpace(x))) {
            return false
        }
        i++
    }
    return if (allowSpaces) count >= 3 else count >= 1
}

private fun isRun3(b: ByteArray, from: Int, c: Int) = b[from].toInt() == c && b[from + 1].toInt() == c && b[from + 2].toInt() == c

/** A GFM table's delimiter row: cells of dashes with optional colons, separated by pipes. */
private fun isDelimiterRow(b: ByteArray, from: Int, end: Int): Boolean {
    var pipes = 0
    var dashes = 0
    for (i in from until trimEnd(b, from, end)) {
        when (b[i].toInt()) {
            PIPE -> pipes++
            '-'.code -> dashes++
            COLON, SPACE, TAB -> {}
            else -> return false
        }
    }
    return pipes > 0 && dashes > 0
}

/** The position after a list item's marker, `-`, `+`, `*`, or a number and `.` or `)`, or -1. */
private fun listMarkerEnd(b: ByteArray, q: Int, end: Int): Int {
    val c = b[q].toInt()
    var j = q
    if (c == '-'.code || c == '+'.code || c == STAR) {
        j++
    } else {
        while (j < end && j - q < 9 && isDigit(b[j].toInt())) j++
        if (j == q || j >= end || (b[j].toInt() != '.'.code && b[j].toInt() != RPAREN)) return -1
        j++
    }
    return if (j == end || isSpace(b[j].toInt())) j else -1
}

private fun hasPipe(b: ByteArray, from: Int, end: Int): Boolean {
    var i = from
    while (i < end) {
        val c = b[i].toInt()
        if (c == BACKSLASH) {
            i += 2
            continue
        }
        if (c == PIPE) return true
        i++
    }
    return false
}

private fun isWord(b: ByteArray, q: Int, end: Int, word: String): Boolean {
    if (!startsWith(b, q, end, word)) return false
    val after = q + word.length
    return after == end || isSpace(b[after].toInt()) || b[after].toInt() == LBRACE || b[after].toInt() == STAR
}

private fun startsWith(b: ByteArray, i: Int, end: Int, s: String): Boolean {
    if (i + s.length > end) return false
    for (k in s.indices) if (b[i + k].toInt() != s[k].code) return false
    return true
}

private fun indexOf(b: ByteArray, from: Int, end: Int, s: String, ignoreCase: Boolean): Int {
    var i = from
    while (i + s.length <= end) {
        var k = 0
        while (k < s.length) {
            var x = b[i + k].toInt()
            if (ignoreCase && x in 'A'.code..'Z'.code) x += 32
            if (x != s[k].code) break
            k++
        }
        if (k == s.length) return i
        i++
    }
    return -1
}
