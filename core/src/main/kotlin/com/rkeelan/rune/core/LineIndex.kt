package com.rkeelan.rune.core

/**
 * The number of newlines before each page of a source. It is sparse: finding a line or counting the newlines in a range reads at
 * most two pages. Keying it by page rather than by line bounds both its size (8 bytes per 64 KB page, so 256 KB for 2 GB) and
 * the scan behind each lookup, however long the file's lines are.
 */
class LineIndex private constructor(
    val pageSize: Int,
    // before[p] is the number of newlines in pages 0 until p; the last entry is the total.
    private val before: LongArray,
) {
    val newlineCount: Long get() = before.last()

    /** The number of newlines in the source before [position]. */
    fun newlinesBefore(position: Long, cache: PageCache): Long {
        val p = (position / pageSize).toInt()
        val inPage = (position % pageSize).toInt()
        if (inPage == 0) return before[p]
        return before[p] + countNewlines(cache.page(p.toLong()), 0, inPage)
    }

    /** The position of the newline with zero-based ordinal [n] in the whole source. */
    fun nthNewline(n: Long, cache: PageCache): Long {
        require(n in 0 until newlineCount) { "Newline $n is outside a source with $newlineCount" }
        // The last page p with before[p] <= n holds the newline.
        var lo = 0
        var hi = before.size - 2
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (before[mid] <= n) lo = mid else hi = mid - 1
        }
        val page = cache.page(lo.toLong())
        val i = nthNewlineIn(page, 0, page.size, n - before[lo])
        check(i >= 0) { "The index and page $lo disagree" }
        return lo.toLong() * pageSize + i
    }

    companion object {
        /**
         * Reads the whole of [source] in large sequential reads, bypassing any page cache so as not to evict the pages on screen.
         * Returns null if [cancelled] becomes true first.
         */
        fun build(
            source: ByteSource,
            pageSize: Int = PageCache.DEFAULT_PAGE_SIZE,
            progress: (Long) -> Unit = {},
            cancelled: () -> Boolean = { false },
        ): LineIndex? {
            val size = source.size
            val pages = ((size + pageSize - 1) / pageSize).toInt()
            val before = LongArray(pages + 1)
            // A whole number of pages, so that pages never straddle two reads.
            val chunk = ByteArray(pageSize * 16)
            var position = 0L
            var total = 0L
            var page = 0
            while (position < size) {
                if (cancelled()) return null
                val n = minOf(chunk.size.toLong(), size - position).toInt()
                readFully(source, position, chunk, 0, n)
                var i = 0
                while (i < n) {
                    val end = minOf(i + pageSize, n)
                    before[page++] = total
                    total += countNewlines(chunk, i, end)
                    i = end
                }
                position += n
                progress(position)
            }
            before[pages] = total
            return LineIndex(pageSize, before)
        }
    }
}

private const val NEWLINE = '\n'.code.toByte()

fun countNewlines(bytes: ByteArray, from: Int, to: Int): Long {
    var count = 0L
    for (i in from until to) {
        if (bytes[i] == NEWLINE) count++
    }
    return count
}

/** The index in [bytes] of the newline with zero-based ordinal [n] in from until to, or -1 if there are not that many. */
fun nthNewlineIn(bytes: ByteArray, from: Int, to: Int, n: Long): Int {
    var remaining = n
    for (i in from until to) {
        if (bytes[i] == NEWLINE) {
            if (remaining == 0L) return i
            remaining--
        }
    }
    return -1
}
