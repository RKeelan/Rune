package com.rkeelan.rune.core.search

import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.Utf8
import java.util.concurrent.CancellationException

/** The matches [PageSearch] found in a page: their starts and ends, in the version's bytes, and where matching goes on after it. */
internal class PageMatches {
    var starts = LongArray(16)
        private set
    var ends = LongArray(16)
        private set
    var count = 0
        private set

    /**
     * Where matching resumes after the page: the end of the last match that started in it, if that is beyond the page's end, and
     * otherwise the page's end. A match that runs into the next page hides any match starting inside it, so the next page
     * searched in order starts from here.
     */
    var chainEnd = 0L

    fun clear() {
        count = 0
    }

    fun add(start: Long, end: Long) {
        if (count == starts.size) {
            starts = starts.copyOf(count * 2)
            ends = ends.copyOf(count * 2)
        }
        starts[count] = start
        ends[count] = end
        count++
    }
}

/**
 * Searches a page of a version at a time, for [query]. A page's matches are those that start in it. Matching runs on from where
 * the page before it left off, when that is known, and otherwise from [overlap] bytes before the page, which finds what searching
 * from the start of the document finds if a stretch no match covers falls within those bytes; and it reads [overlap] bytes past
 * the page, so that a match that starts in it and ends beyond it is found. A match longer than [overlap] may be found short or
 * not at all, and matches that run on unbroken for longer than [overlap], such as `aa` in a run of `a`, may be found out of step.
 */
internal class PageSearch(private val query: SearchQuery, private val overlap: Int, private val cancelled: () -> Boolean) {
    private var buffer = ByteArray(0)

    /**
     * Finds the matches that start from [pageStart] until [pageEnd] of [version] into [out], with matching starting at [chain] if
     * it is not negative, as where the page before left off, and otherwise [overlap] bytes back.
     */
    fun search(version: PieceTree, pageStart: Long, pageEnd: Long, chain: Long, out: PageMatches) {
        out.clear()
        val chainStart = if (chain >= 0) chain else maxOf(0, pageStart - overlap)
        out.chainEnd = maxOf(pageEnd, chainStart)
        if (chainStart >= pageEnd) return
        val length = version.length
        val readStart = maxOf(0, chainStart - query.before)
        val readEnd = minOf(length, pageEnd + query.after(overlap))
        val n = (readEnd - readStart).toInt()
        if (buffer.size < n) buffer = ByteArray(maxOf(n, buffer.size * 2))
        version.readThrough(readStart, buffer, 0, n)
        when (query) {
            is BytePattern -> searchBytes(query, readStart, n, chainStart, pageStart, pageEnd, length, out)
            is RegexPattern -> searchText(query, readStart, n, chainStart, pageStart, pageEnd, length, out)
        }
    }

    private fun searchBytes(query: BytePattern, base: Long, n: Int, chainStart: Long, pageStart: Long, pageEnd: Long, length: Long, out: PageMatches) {
        val limit = (pageEnd - base).toInt()
        var i = (chainStart - base).toInt()
        while (i < limit) {
            val found = query.find(buffer, i, limit, n)
            if (found < 0) return
            val at = (found ushr 32).toInt()
            val end = at + (found and 0xFFFFFFFFL).toInt()
            val start = base + at
            out.chainEnd = maxOf(out.chainEnd, base + end)
            if (start >= pageStart && (!query.options.wholeWord || wholeWordInBytes(at, end, base, n, length))) out.add(start, base + end)
            i = end
        }
    }

    private fun wholeWordInBytes(at: Int, end: Int, base: Long, n: Int, length: Long): Boolean {
        val startsWord = base + at == 0L || !isWord(codePointBefore(buffer, at)) || !isWord(codePointAt(buffer, at, n))
        val endsWord = base + end == length || end >= n || !isWord(codePointAt(buffer, end, n)) || !isWord(codePointBefore(buffer, end))
        return startsWord && endsWord
    }

    private fun searchText(query: RegexPattern, readStart: Long, n: Int, chainStart: Long, pageStart: Long, pageEnd: Long, length: Long, out: PageMatches) {
        // Decoding starts at a character's first byte.
        var skip = 0
        while (skip < 3 && skip < n && Utf8.isContinuation(buffer[skip])) skip++
        val base = readStart + skip
        val decoded = Utf8.decode(buffer, skip, n)
        val text = CancellableText(decoded.text, cancelled)
        val map = decoded.charToByte
        val matcher = query.compiled.matcher(text)
        var found = matcher.find(firstCharAtOrAfter(map, decoded.text.length, (chainStart - base).toInt()))
        while (found) {
            val from = matcher.start()
            var to = matcher.end()
            // Where matching goes on from, if not from [to] as RE2/J would.
            var resume = -1
            if (to > from && query.crGroups.any { matcher.end(it) == to }) {
                // A `$` took the `\r` before a line feed, which is not part of the match; matching goes on from it, as it would
                // have had `$` matched before it. A `\r` at the end of the text ends no line, and the match does not count.
                to = if (to < decoded.text.length && decoded.text[to] == '\n') to - 1 else from
                if (to > from) resume = to
            }
            val start = base + map[from]
            if (start >= pageEnd) return
            if (to > from) {
                val end = base + map[to]
                out.chainEnd = maxOf(out.chainEnd, end)
                if (start >= pageStart && (!query.options.wholeWord || wholeWordInText(decoded.text, from, to, end, length))) {
                    out.add(start, end)
                }
            } else if (matcher.end() > from) {
                // A match that does not count still took the text up to its end, so the next page goes on from there too.
                out.chainEnd = maxOf(out.chainEnd, base + map[matcher.end()])
            }
            found = if (resume >= 0) matcher.find(resume) else matcher.find()
        }
    }

    private fun wholeWordInText(text: String, from: Int, to: Int, end: Long, length: Long): Boolean {
        val startsWord = from == 0 || !isWord(Character.codePointBefore(text, from)) || !isWord(Character.codePointAt(text, from))
        val endsWord = end == length || to == text.length || !isWord(Character.codePointAt(text, to)) || !isWord(Character.codePointBefore(text, to))
        return startsWord && endsWord
    }

    private fun isWord(codePoint: Int) = SearchQuery.isWordChar(codePoint)

    // The first of [chars] chars whose bytes start at or after [byte], by [map] from each char to its first byte, so that a
    // surrogate pair is entered at its first char.
    private fun firstCharAtOrAfter(map: IntArray, chars: Int, byte: Int): Int {
        var lo = 0
        var hi = chars
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (map[mid] < byte) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private companion object {
        const val REPLACEMENT = 0xFFFD

        /** The code point whose bytes start at [at], or U+FFFD if they are not well formed. */
        fun codePointAt(buffer: ByteArray, at: Int, end: Int): Int {
            val b0 = buffer[at].toInt() and 0xFF
            val need =
                when {
                    b0 < 0x80 -> return b0
                    b0 in 0xC2..0xDF -> 1
                    b0 in 0xE0..0xEF -> 2
                    b0 in 0xF0..0xF4 -> 3
                    else -> return REPLACEMENT
                }
            if (at + need >= end) return REPLACEMENT
            var v = b0 and (0x3F shr need)
            for (k in 1..need) {
                val b = buffer[at + k].toInt() and 0xFF
                if (b and 0xC0 != 0x80) return REPLACEMENT
                v = (v shl 6) or (b and 0x3F)
            }
            val min = if (need == 1) {
                0x80
            } else if (need == 2) {
                0x800
            } else {
                0x10000
            }
            return if (v < min || v > 0x10FFFF || v in 0xD800..0xDFFF) REPLACEMENT else v
        }

        /** The code point whose bytes end just before [at], or U+FFFD if they are not well formed. */
        fun codePointBefore(buffer: ByteArray, at: Int): Int {
            var start = at - 1
            while (start > 0 && at - start < 4 && Utf8.isContinuation(buffer[start])) start--
            val cp = codePointAt(buffer, start, at)
            return if (cp != REPLACEMENT && start + utf8Length(cp) == at) cp else REPLACEMENT
        }

        fun utf8Length(codePoint: Int): Int = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }
    }
}

/**
 * [text] for RE2/J to match, which stops it by throwing [CancellationException] once [cancelled] says so. RE2/J reads the text a
 * character at a time, through [get], so a check every 4,096 reads stops even a scan of a whole page within moments. (Android's
 * `java.util.regex`, which is ICU's, copies the text before matching it, so it could not be stopped this way.)
 */
internal class CancellableText(private val text: String, private val cancelled: () -> Boolean) : CharSequence {
    private var reads = 0

    override val length: Int get() = text.length

    override fun get(index: Int): Char {
        if (++reads and 0xFFF == 0 && cancelled()) throw CancellationException("Search cancelled")
        return text[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)

    override fun toString(): String = text
}
