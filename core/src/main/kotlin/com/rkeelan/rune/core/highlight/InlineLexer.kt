package com.rkeelan.rune.core.highlight

/**
 * Marks the inline constructs of one line's text: code spans, emphasis, links and images, autolinks, HTML tags, and MDX's JSX
 * tags and expressions. It follows CommonMark's precedence loosely and in one pass, so it is linear in the line's length: each
 * scan for a closing delimiter either consumes what it scanned or, when it fails, records that later scans for the same
 * delimiter would fail too. A link's tail is the exception: a later scan may cover again a bounded part of what a failed one
 * covered.
 *
 * Only MDX's constructs can run past the end of a line, so in Markdown the inline pass never changes the lexer's state, and the
 * block lexer skips it when it needs only the state. In MDX it runs either way, and the state it leaves must not depend on
 * whether spans are wanted.
 */
internal class InlineLexer(private val mdx: Boolean) {
    /** The MDX construct left open at the end of the line: [Block.NONE], [Block.JSX_TAG], or [Block.EXPRESSION]. */
    var openBlock = Block.NONE
        private set

    /** The depth of unclosed braces in [openBlock]. */
    var openDepth = 0
        private set

    private var b = ByteArray(0)
    private var end = 0
    private var sink: SpanSink? = null

    // Delimiter runs of '*' and '_', for emphasis: start and count remaining, original count, character, flags, and the previous
    // run still in play, which skips the runs that a match encloses.
    private var dStart = IntArray(32)
    private var dLen = IntArray(32)
    private var dOrig = IntArray(32)
    private var dChar = ByteArray(32)
    private var dFlags = ByteArray(32)
    private var dPrev = IntArray(32)
    private var dCount = 0

    private var brackets = IntArray(16)
    private var bracketCount = 0

    // Positions from which a search for each delimiter is known to fail, so that no stretch of the line is searched twice.
    private var noCodeCloser = 0L
    private var noLinkTailFrom = Int.MAX_VALUE
    private val noFindFrom = IntArray(FIND_KINDS)

    // How far the failed scans for a link's tail have reached.
    private var linkTailReach = 0

    /**
     * Lexes bytes start until end, adding spans to [sink] if it is not null. [markPipes] marks `|` as a table's pipes, and
     * [htmlOnly] marks only HTML, for the inside of an HTML block.
     */
    fun lex(bytes: ByteArray, start: Int, end: Int, sink: SpanSink?, markPipes: Boolean = false, htmlOnly: Boolean = false) {
        b = bytes
        this.end = end
        this.sink = sink
        openBlock = Block.NONE
        openDepth = 0
        dCount = 0
        bracketCount = 0
        noCodeCloser = 0L
        noLinkTailFrom = Int.MAX_VALUE
        linkTailReach = 0
        noFindFrom.fill(Int.MAX_VALUE)
        var i = start
        while (i < end) {
            if (htmlOnly && b[i].toInt() != LT) {
                i++
                continue
            }
            when (b[i].toInt()) {
                BACKSLASH -> {
                    i += if (i + 1 < end && isPunctuation(b[i + 1].toInt())) 2 else 1
                    continue
                }

                BACKTICK -> {
                    i = codeSpan(i)
                    continue
                }

                LT -> {
                    i = angle(i)
                    continue
                }

                LBRACE -> if (mdx) {
                    i = expression(i, i, 0)
                    continue
                }

                BANG -> if (i + 1 < end && b[i + 1].toInt() == LBRACKET) {
                    pushBracket(i)
                    i += 2
                    continue
                }

                LBRACKET -> pushBracket(i)

                RBRACKET -> {
                    i = closeBracket(i)
                    continue
                }

                STAR, UNDERSCORE -> {
                    i = delimiterRun(i, start)
                    continue
                }

                PIPE -> if (markPipes) sink?.add(i, i + 1, TokenType.TABLE_PIPE)
            }
            i++
        }
        if (sink != null) processEmphasis()
    }

    /** Forgets the last line, for a line whose inline constructs are not lexed. */
    fun reset() {
        openBlock = Block.NONE
        openDepth = 0
    }

    /**
     * Continues an MDX construct left open by the line before, from [start], with [depth] unclosed braces. Returns the position
     * after it closes, or [end] if it stays open, in which case [openBlock] says so.
     */
    fun continueOpen(bytes: ByteArray, start: Int, end: Int, sink: SpanSink?, block: Block, depth: Int): Int {
        b = bytes
        this.end = end
        this.sink = sink
        openBlock = Block.NONE
        openDepth = 0
        noFindFrom.fill(Int.MAX_VALUE)
        return if (block == Block.JSX_TAG) jsxTag(start, start, depth, continuation = true) else expression(start, start, depth)
    }

    private fun codeSpan(i: Int): Int {
        var j = i
        while (j < end && b[j].toInt() == BACKTICK) j++
        val n = j - i
        if (n >= 64 || noCodeCloser and (1L shl n) != 0L) return j
        var k = j
        while (k < end) {
            if (b[k].toInt() != BACKTICK) {
                k++
                continue
            }
            val runStart = k
            while (k < end && b[k].toInt() == BACKTICK) k++
            if (k - runStart == n) {
                sink?.add(i, k, TokenType.CODE_SPAN)
                return k
            }
        }
        noCodeCloser = noCodeCloser or (1L shl n)
        return j
    }

    private fun angle(i: Int): Int {
        if (i + 1 >= end) return i + 1
        val n = b[i + 1].toInt()
        if (mdx) {
            // In MDX, '<' before a name, a '/', or a '>' always starts JSX.
            if (isLetter(n) || n == SLASH || n == GT || n == UNDERSCORE || n == DOLLAR) return jsxTag(i, i, 0, continuation = false)
            return i + 1
        }
        if (isLetter(n)) {
            val a = autolink(i)
            if (a > 0) return a
        }
        val h = htmlTag(i)
        return if (h > 0) h else i + 1
    }

    private fun autolink(i: Int): Int {
        // A URI: a scheme of 2 to 32 characters, a colon, and no spaces or angle brackets.
        var j = i + 1
        while (j < end && j - i - 1 < 33 && isSchemeChar(b[j].toInt())) j++
        val schemeLength = j - i - 1
        if (j < end && b[j].toInt() == COLON && schemeLength in 2..32) {
            j++
            while (j < end) {
                val c = b[j].toInt() and 0xFF
                if (c == GT) {
                    sink?.add(i, j + 1, TokenType.AUTOLINK)
                    return j + 1
                }
                if (c <= SPACE || c == LT) return -1
                j++
            }
            return -1
        }
        // An email address.
        j = i + 1
        while (j < end && isEmailLocal(b[j].toInt())) j++
        if (j == i + 1 || j >= end || b[j].toInt() != AT) return -1
        j++
        val domain = j
        while (j < end && (isLetterOrDigit(b[j].toInt()) || b[j].toInt() == '-'.code || b[j].toInt() == '.'.code)) j++
        if (j == domain || j >= end || b[j].toInt() != GT) return -1
        sink?.add(i, j + 1, TokenType.AUTOLINK)
        return j + 1
    }

    private fun htmlTag(i: Int): Int {
        val n = b[i + 1].toInt()
        when {
            startsWith(i, "<!--") -> {
                val k = find(i + 4, "-->", FIND_COMMENT)
                if (k < 0) return -1
                sink?.add(i, k + 3, TokenType.HTML_COMMENT)
                return k + 3
            }

            startsWith(i, "<![CDATA[") -> {
                val k = find(i + 9, "]]>", FIND_CDATA)
                if (k < 0) return -1
                sink?.add(i, k + 3, TokenType.HTML_TAG)
                return k + 3
            }

            n == BANG || n == QUESTION -> {
                if (n == BANG && (i + 2 >= end || !isLetter(b[i + 2].toInt()))) return -1
                val k = if (n == QUESTION) find(i + 2, "?>", FIND_PI) else find(i + 2, ">", FIND_GT)
                if (k < 0) return -1
                val close = if (n == QUESTION) k + 2 else k + 1
                sink?.add(i, close, TokenType.HTML_TAG)
                return close
            }
        }
        var j = i + 1
        if (n == SLASH) j++
        if (j >= end || !isLetter(b[j].toInt())) return -1
        while (j < end && (isLetterOrDigit(b[j].toInt()) || b[j].toInt() == '-'.code)) j++
        if (j < end && b[j].toInt() != GT && b[j].toInt() != SLASH && !isSpace(b[j].toInt())) return -1
        // Attributes: anything up to the '>', with quoted values skipped whole.
        while (j < end) {
            when (b[j].toInt()) {
                GT -> {
                    sink?.add(i, j + 1, TokenType.HTML_TAG)
                    return j + 1
                }

                LT -> return -1

                QUOTE, APOSTROPHE -> {
                    val k = find(j + 1, if (b[j].toInt() == QUOTE) "\"" else "'", if (b[j].toInt() == QUOTE) FIND_QUOTE else FIND_APOSTROPHE)
                    if (k < 0) return -1
                    j = k
                }
            }
            j++
        }
        return -1
    }

    /**
     * An MDX JSX tag from [tagStart], scanning from [from] with [depth] unclosed braces of an attribute expression. A tag still
     * open at the end of the line marks the rest of the line and leaves [openBlock] set.
     */
    private fun jsxTag(tagStart: Int, from: Int, depth0: Int, continuation: Boolean): Int {
        var j = if (continuation) from else from + 1
        var depth = depth0
        var exprStart = if (depth > 0) from else -1
        while (j < end) {
            val c = b[j].toInt()
            if (depth > 0) {
                when (c) {
                    QUOTE, APOSTROPHE, BACKTICK -> {
                        j = skipString(j)
                        continue
                    }

                    SLASH -> if (j + 1 < end && b[j + 1].toInt() == STAR) {
                        j = skipComment(j)
                        continue
                    } else if (j + 1 < end && b[j + 1].toInt() == SLASH) {
                        j = end
                        continue
                    }

                    LBRACE -> depth++

                    RBRACE -> if (--depth == 0) sink?.add(exprStart, j + 1, TokenType.EXPRESSION)
                }
            } else {
                when (c) {
                    GT -> {
                        sink?.add(tagStart, j + 1, TokenType.JSX_TAG)
                        return j + 1
                    }

                    LBRACE -> {
                        depth = 1
                        exprStart = j
                    }

                    QUOTE, APOSTROPHE -> {
                        j = skipString(j)
                        continue
                    }
                }
            }
            j++
        }
        sink?.add(tagStart, end, TokenType.JSX_TAG)
        if (depth > 0) sink?.add(exprStart, end, TokenType.EXPRESSION)
        openBlock = Block.JSX_TAG
        openDepth = depth
        return end
    }

    /** An MDX expression from [exprStart], scanning from [from] with [depth0] unclosed braces. */
    private fun expression(exprStart: Int, from: Int, depth0: Int): Int {
        var j = from
        var depth = depth0
        while (j < end) {
            when (b[j].toInt()) {
                QUOTE, APOSTROPHE, BACKTICK -> {
                    j = skipString(j)
                    continue
                }

                SLASH -> if (j + 1 < end && b[j + 1].toInt() == STAR) {
                    j = skipComment(j)
                    continue
                } else if (j + 1 < end && b[j + 1].toInt() == SLASH) {
                    j = end
                    continue
                }

                LBRACE -> depth++

                RBRACE -> if (--depth == 0) {
                    sink?.add(exprStart, j + 1, TokenType.EXPRESSION)
                    return j + 1
                }
            }
            j++
        }
        sink?.add(exprStart, end, TokenType.EXPRESSION)
        openBlock = Block.EXPRESSION
        openDepth = maxOf(depth, 1)
        return end
    }

    /** The position after the JavaScript string that opens at [i], or the end of the line; a string never spans lines here. */
    private fun skipString(i: Int): Int {
        val quote = b[i].toInt()
        var j = i + 1
        while (j < end) {
            val c = b[j].toInt()
            if (c == BACKSLASH) {
                j += 2
                continue
            }
            if (c == quote) return j + 1
            j++
        }
        return end
    }

    private fun skipComment(i: Int): Int {
        val k = find(i + 2, "*/", FIND_COMMENT_END)
        return if (k < 0) end else k + 2
    }

    private fun pushBracket(i: Int) {
        if (bracketCount == brackets.size) brackets = brackets.copyOf(bracketCount * 2)
        brackets[bracketCount++] = i
    }

    private fun closeBracket(i: Int): Int {
        if (bracketCount == 0) return i + 1
        val open = brackets[--bracketCount]
        val image = b[open].toInt() == BANG
        val textType = if (image) TokenType.IMAGE_TEXT else TokenType.LINK_TEXT
        if (i + 1 < end && b[i + 1].toInt() == LPAREN) {
            val tail = linkTail(i + 1)
            if (tail > 0) {
                sink?.add(open, i + 1, textType)
                sink?.add(i + 1, tail, TokenType.LINK_URL)
                // Links do not nest, so the brackets that enclose this one cannot start a link.
                if (!image) bracketCount = 0
                return tail
            }
        } else if (i + 1 < end && b[i + 1].toInt() == LBRACKET) {
            var k = i + 2
            val limit = minOf(end, k + 1000)
            while (k < limit && b[k].toInt() != RBRACKET && b[k].toInt() != LBRACKET) k += if (b[k].toInt() == BACKSLASH) 2 else 1
            if (k < limit && b[k].toInt() == RBRACKET) {
                sink?.add(open, i + 1, textType)
                sink?.add(i + 1, k + 1, TokenType.LINK_URL)
                if (!image) bracketCount = 0
                return k + 1
            }
        }
        return i + 1
    }

    /**
     * The position after a link's `(destination "title")` that opens at [p], or -1. CommonMark sets no limit on the length of a
     * destination or a title, so the scan goes as far as the tail does, except that it goes no more than [LINK_TAIL_RESCAN]
     * bytes into what an earlier, failed scan covered. Without that bound, a line of many `](`, each failing at the same distant
     * byte would be scanned once for each.
     */
    private fun linkTail(p: Int): Int {
        if (p >= noLinkTailFrom) return -1
        val limit = if (p < linkTailReach - LINK_TAIL_RESCAN) minOf(end, p + LINK_TAIL_RESCAN) else end
        var j = skipSpaces(p + 1, limit)
        if (j < limit && b[j].toInt() == LT) {
            j++
            while (j < limit && b[j].toInt() != GT && b[j].toInt() != LT) j += if (b[j].toInt() == BACKSLASH) 2 else 1
            if (j >= limit || b[j].toInt() != GT) return failLinkTail(p, j)
            j++
        } else {
            var depth = 0
            while (j < limit) {
                val c = b[j].toInt() and 0xFF
                if (c == BACKSLASH) {
                    j += 2
                    continue
                }
                if (c == LPAREN) {
                    depth++
                } else if (c == RPAREN) {
                    if (depth == 0) break
                    depth--
                } else if (c <= SPACE) {
                    break
                }
                j++
            }
        }
        j = skipSpaces(j, limit)
        if (j < limit && (b[j].toInt() == QUOTE || b[j].toInt() == APOSTROPHE || b[j].toInt() == LPAREN)) {
            val close = if (b[j].toInt() == LPAREN) RPAREN else b[j].toInt()
            j++
            while (j < limit && b[j].toInt() != close) j += if (b[j].toInt() == BACKSLASH) 2 else 1
            if (j >= limit) return failLinkTail(p, j)
            j = skipSpaces(j + 1, limit)
        }
        if (j < limit && b[j].toInt() == RPAREN) return j + 1
        return failLinkTail(p, j)
    }

    private fun failLinkTail(p: Int, reached: Int): Int {
        if (reached >= end) noLinkTailFrom = minOf(noLinkTailFrom, p)
        linkTailReach = maxOf(linkTailReach, reached)
        return -1
    }

    private fun skipSpaces(from: Int, limit: Int): Int {
        var j = from
        while (j < limit && (b[j].toInt() == SPACE || b[j].toInt() == TAB)) j++
        return j
    }

    private fun delimiterRun(i: Int, lineStart: Int): Int {
        val c = b[i]
        var j = i
        while (j < end && b[j] == c) j++
        val before = if (i > lineStart) b[i - 1].toInt() and 0xFF else SPACE
        val after = if (j < end) b[j].toInt() and 0xFF else SPACE
        val spaceBefore = isWhitespace(before)
        val spaceAfter = isWhitespace(after)
        val punctBefore = isPunctuation(before)
        val punctAfter = isPunctuation(after)
        val left = !spaceAfter && (!punctAfter || spaceBefore || punctBefore)
        val right = !spaceBefore && (!punctBefore || spaceAfter || punctAfter)
        val canOpen: Boolean
        val canClose: Boolean
        if (c.toInt() == STAR) {
            canOpen = left
            canClose = right
        } else {
            canOpen = left && (!right || punctBefore)
            canClose = right && (!left || punctAfter)
        }
        if ((canOpen || canClose) && sink != null) {
            if (dCount == dStart.size) growDelimiters()
            dStart[dCount] = i
            dLen[dCount] = j - i
            dOrig[dCount] = j - i
            dChar[dCount] = c
            dFlags[dCount] = ((if (canOpen) OPENS else 0) or (if (canClose) CLOSES else 0)).toByte()
            dPrev[dCount] = dCount - 1
            dCount++
        }
        return j
    }

    private fun growDelimiters() {
        val n = dStart.size * 2
        dStart = dStart.copyOf(n)
        dLen = dLen.copyOf(n)
        dOrig = dOrig.copyOf(n)
        dChar = dChar.copyOf(n)
        dFlags = dFlags.copyOf(n)
        dPrev = dPrev.copyOf(n)
    }

    /** CommonMark's process emphasis, with a bottom per delimiter character and length modulo 3 so that it stays linear. */
    private fun processEmphasis() {
        val bottom = IntArray(6) { -1 }
        for (closer in 0 until dCount) {
            if (dFlags[closer].toInt() and CLOSES == 0) continue
            while (dLen[closer] > 0) {
                val key = (if (dChar[closer].toInt() == STAR) 0 else 3) + dOrig[closer] % 3
                var opener = dPrev[closer]
                var found = -1
                while (opener > bottom[key]) {
                    if (dChar[opener] == dChar[closer] && dLen[opener] > 0 && dFlags[opener].toInt() and OPENS != 0) {
                        val bothWays = dFlags[opener].toInt() and CLOSES != 0 || dFlags[closer].toInt() and OPENS != 0
                        val sum = dOrig[opener] + dOrig[closer]
                        if (!bothWays || sum % 3 != 0 || (dOrig[opener] % 3 == 0 && dOrig[closer] % 3 == 0)) {
                            found = opener
                            break
                        }
                    }
                    opener = dPrev[opener]
                }
                if (found < 0) {
                    bottom[key] = dPrev[closer]
                    break
                }
                val use = if (dLen[found] >= 2 && dLen[closer] >= 2) 2 else 1
                val from = dStart[found] + dLen[found] - use
                sink?.add(from, dStart[closer] + use, if (use == 2) TokenType.STRONG else TokenType.EMPHASIS)
                dLen[found] -= use
                dLen[closer] -= use
                dStart[closer] += use
                // The runs between the two are enclosed and can no longer match.
                dPrev[closer] = if (dLen[found] > 0) found else dPrev[found]
            }
        }
    }

    private fun startsWith(i: Int, s: String): Boolean {
        if (i + s.length > end) return false
        for (k in s.indices) if (b[i + k].toInt() != s[k].code) return false
        return true
    }

    /** The position of [s] at or after [from], or -1; a failure is remembered for later searches of the same [kind]. */
    private fun find(from: Int, s: String, kind: Int): Int {
        if (from >= noFindFrom[kind]) return -1
        val first = s[0].code
        var j = from
        while (j + s.length <= end) {
            if (b[j].toInt() == first && startsWith(j, s)) return j
            j++
        }
        noFindFrom[kind] = from
        return -1
    }

    private companion object {
        const val OPENS = 1
        const val CLOSES = 2

        const val FIND_COMMENT = 0
        const val FIND_CDATA = 1
        const val FIND_PI = 2
        const val FIND_GT = 3
        const val FIND_QUOTE = 4
        const val FIND_APOSTROPHE = 5
        const val FIND_COMMENT_END = 6
        const val FIND_KINDS = 7

        /** How far a scan for a link's tail may go into bytes that an earlier, failed scan has covered. */
        const val LINK_TAIL_RESCAN = 1000
    }
}

internal const val TAB = '\t'.code
internal const val SPACE = ' '.code
internal const val BANG = '!'.code
internal const val QUOTE = '"'.code
internal const val DOLLAR = '$'.code
internal const val APOSTROPHE = '\''.code
internal const val LPAREN = '('.code
internal const val RPAREN = ')'.code
internal const val STAR = '*'.code
internal const val SLASH = '/'.code
internal const val COLON = ':'.code
internal const val LT = '<'.code
internal const val GT = '>'.code
internal const val QUESTION = '?'.code
internal const val AT = '@'.code
internal const val LBRACKET = '['.code
internal const val BACKSLASH = '\\'.code
internal const val RBRACKET = ']'.code
internal const val UNDERSCORE = '_'.code
internal const val BACKTICK = '`'.code
internal const val LBRACE = '{'.code
internal const val PIPE = '|'.code
internal const val RBRACE = '}'.code

internal fun isLetter(c: Int) = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code

internal fun isDigit(c: Int) = c in '0'.code..'9'.code

internal fun isLetterOrDigit(c: Int) = isLetter(c) || isDigit(c)

internal fun isSpace(c: Int) = c == SPACE || c == TAB

/** ASCII whitespace. Bytes of multi-byte UTF-8 characters count as letters, which is close enough for flanking rules. */
internal fun isWhitespace(c: Int) = c == SPACE || c == TAB || c == '\n'.code || c == '\r'.code || c == 0x0B || c == 0x0C

internal fun isPunctuation(c: Int) = c in 0x21..0x2F || c in 0x3A..0x40 || c in 0x5B..0x60 || c in 0x7B..0x7E

private fun isSchemeChar(c: Int) = isLetterOrDigit(c) || c == '+'.code || c == '.'.code || c == '-'.code

private fun isEmailLocal(c: Int) = isLetterOrDigit(c) || (c in 0x21..0x7E && "!#$%&'*+/=?^_`{|}~.-".indexOf(c.toChar()) >= 0)
