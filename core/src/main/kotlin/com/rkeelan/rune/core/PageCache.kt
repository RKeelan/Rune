package com.rkeelan.rune.core

/**
 * A least-recently-used cache of fixed-size pages of a [ByteSource]. Only the pages in the cache are in memory, so a document's
 * memory use does not grow with the size of its file. Safe to use from several threads.
 */
class PageCache(val source: ByteSource, val pageSize: Int = DEFAULT_PAGE_SIZE, private val maxPages: Int = 64) {
    val size: Long = source.size

    var hits = 0L
        private set
    var misses = 0L
        private set

    private val pages =
        object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>): Boolean = size > maxPages
        }

    /** The page with [index], which holds [pageSize] bytes, or fewer if it is the last page. */
    @Synchronized
    fun page(index: Long): ByteArray {
        pages[index]?.let {
            hits++
            return it
        }
        misses++
        val start = index * pageSize
        require(start in 0 until size) { "Page $index is outside a source of $size bytes" }
        val length = minOf(pageSize.toLong(), size - start).toInt()
        val page = ByteArray(length)
        readFully(source, start, page, 0, length)
        pages[index] = page
        return page
    }

    fun byteAt(position: Long): Byte = page(position / pageSize)[(position % pageSize).toInt()]

    fun read(position: Long, dst: ByteArray, offset: Int, length: Int) {
        require(position >= 0 && position + length <= size) { "Read of $length at $position is outside a source of $size bytes" }
        var done = 0
        while (done < length) {
            val pos = position + done
            val page = page(pos / pageSize)
            val inPage = (pos % pageSize).toInt()
            val n = minOf(length - done, page.size - inPage)
            System.arraycopy(page, inPage, dst, offset + done, n)
            done += n
        }
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 64 * 1024
    }
}

/** Reads exactly [length] bytes, or throws [SourceChangedException] if the source ends first. */
fun readFully(source: ByteSource, position: Long, dst: ByteArray, offset: Int, length: Int) {
    var done = 0
    while (done < length) {
        val n = source.read(position + done, dst, offset + done, length - done)
        if (n < 0) throw SourceChangedException("The source ended at ${position + done}, before the ${source.size} bytes it had when opened")
        done += n
    }
}
