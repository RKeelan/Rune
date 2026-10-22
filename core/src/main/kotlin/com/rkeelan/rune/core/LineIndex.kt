package com.rkeelan.rune.core

/**
 * The number of newlines before each page of a source of [size] bytes. It is sparse: finding a line or counting the newlines in a
 * range reads at most two pages. Keying it by page rather than by line bounds both its size (8 bytes per 64 KB page, so 256 KB
 * for 2 GB) and the scan behind each lookup, however long the file's lines are.
 *
 * A scan publishes the count of each page as it goes, so the newlines in the part of the source scanned so far are known before
 * the scan finishes. One thread scans; any number may read while it does.
 */
class LineIndex internal constructor(val pageSize: Int, val size: Long) {
    private val pages = ((size + pageSize - 1) / pageSize).toInt()

    // before[p] is the number of newlines in pages 0 until p; before[pages] is the total. Entries up to [counted] are published.
    private val before = LongArray(pages + 1)

    // Written only after the entries it publishes, so that a reader who sees it sees them too.
    @Volatile
    private var counted = 0

    /** Whether every page has been counted. */
    val isComplete: Boolean get() = counted == pages

    /** The number of bytes from the start of the source whose newlines are known. */
    val indexedBytes: Long get() = minOf(counted.toLong() * pageSize, size)

    /** The number of newlines in the part of the source counted so far. */
    val knownNewlines: Long get() = before[counted]

    /** The number of newlines in the whole source. Needs [isComplete]. */
    val newlineCount: Long get() {
        check(isComplete) { "The line index is not complete" }
        return before[pages]
    }

    /**
     * The number of newlines in the source before [position], or [UNKNOWN] if the scan has not reached it, or if counting them
     * needs a page that [cache] does not hold. That page is then asked for in the background, so that counting never waits on
     * storage, and the count can be had once it arrives.
     */
    fun newlinesBefore(position: Long, cache: PageCache): Long {
        val p = (position / pageSize).toInt()
        val inPage = (position % pageSize).toInt()
        val counted = counted
        if (inPage == 0) return if (p <= counted) before[p] else UNKNOWN
        if (p >= counted) return UNKNOWN
        // The end of the source needs no page, since everything before it is every newline there is.
        if (position == size) return before[pages]
        val page = cache.keptPage(p.toLong()) ?: return UNKNOWN
        return before[p] + countNewlines(page, 0, inPage)
    }

    /**
     * The position of the newline with zero-based ordinal [n] in the whole source, or -1 if finding it needs a page that [cache]
     * does not hold, which is then asked for in the background. Needs n < [knownNewlines].
     */
    fun nthNewline(n: Long, cache: PageCache): Long {
        val counted = counted
        require(n in 0 until before[counted]) { "Newline $n is outside the ${before[counted]} counted so far" }
        // The last page p with before[p] <= n holds the newline.
        var lo = 0
        var hi = counted - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (before[mid] <= n) lo = mid else hi = mid - 1
        }
        val page = cache.keptPage(lo.toLong()) ?: return -1
        val i = nthNewlineIn(page, 0, page.size, n - before[lo])
        check(i >= 0) { "The index and page $lo disagree" }
        return lo.toLong() * pageSize + i
    }

    /** Counts the pages that remain, reading with [read]. Returns false if [cancelled] becomes true first. */
    internal fun scan(read: (Long, ByteArray, Int, Int) -> Unit, progress: (Long) -> Unit, cancelled: () -> Boolean): Boolean {
        // A whole number of pages, so that pages never straddle two reads.
        val chunk = ByteArray(pageSize * 16)
        var position = indexedBytes
        while (position < size) {
            if (cancelled()) return false
            val n = minOf(chunk.size.toLong(), size - position).toInt()
            read(position, chunk, 0, n)
            var i = 0
            while (i < n) {
                val end = minOf(i + pageSize, n)
                publish(countNewlines(chunk, i, end))
                i = end
            }
            position += n
            progress(position)
        }
        return true
    }

    /** Publishes the count of the next page. */
    internal fun publish(newlines: Long) {
        val p = counted
        before[p + 1] = before[p] + newlines
        counted = p + 1
    }

    /** Counts newlines in bytes appended in order from the start of the source, publishing each page as it fills. */
    internal inner class Counter {
        private var inPage = 0
        private var newlines = 0L

        fun accept(bytes: ByteArray, from: Int, to: Int) {
            var i = from
            while (i < to) {
                val n = minOf(to - i, pageSize - inPage)
                newlines += countNewlines(bytes, i, i + n)
                inPage += n
                i += n
                if (inPage == pageSize) {
                    publish(newlines)
                    inPage = 0
                    newlines = 0
                }
            }
        }

        /** Publishes the last, partial page. */
        fun finish() {
            if (inPage > 0) publish(newlines)
            check(isComplete) { "The counter saw fewer than the $size bytes of the source" }
        }
    }

    companion object {
        /**
         * Reads the whole of [source] in large sequential reads, bypassing any page cache so as not to evict the pages on screen.
         * Returns null if [cancelled] becomes true first. To publish counts as the scan proceeds, use [OriginalBuffer.buildIndex].
         */
        fun build(
            source: ByteSource,
            pageSize: Int = PageCache.DEFAULT_PAGE_SIZE,
            progress: (Long) -> Unit = {},
            cancelled: () -> Boolean = { false },
        ): LineIndex? {
            val index = LineIndex(pageSize, source.size)
            val read = { position: Long, dst: ByteArray, offset: Int, length: Int -> readFully(source, position, dst, offset, length) }
            return if (index.scan(read, progress, cancelled)) index else null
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
