package com.rkeelan.rune.editor

import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.SourceChangedException
import com.rkeelan.rune.core.readFully
import java.io.IOException
import java.util.concurrent.Executor

/**
 * Thrown by [PagedSource.read] when the editor, while laying out what it draws, asks for a page that has not been read yet. It is
 * control flow, not an error, so it carries no stack trace.
 */
class PageNotReadyException : RuntimeException(null, null, false, false)

/**
 * A [ByteSource] that reads [base] a page at a time on a background thread, so that the main thread never waits on storage while
 * it draws. It sits beneath the document's [PageCache], and keeps the pages it has read, up to [maxPages], least recently used
 * first out.
 *
 * Inside [whileDrawing], a read of a page not yet read asks [reader] to read it and throws [PageNotReadyException]; the editor
 * draws what it has, and [onArrived] tells it to lay out again once the page is in. Each page read while drawing also asks for
 * the pages either side of it, which is a screen or more of text above and below. Outside [whileDrawing], as when an edit
 * reads, a missing page is read at once on the calling thread. Inside [whileScanning], as when saving or the line index reads the
 * whole file, it is read at once and not kept.
 *
 * A read that fails, typically because another process truncated the file, stops all further reading of [base]: pages already
 * read can still be read, and every other read throws [SourceChangedException]. [onFailed] reports the failure, once.
 */
class PagedSource(
    private val base: ByteSource,
    private val reader: Executor,
    private val onArrived: () -> Unit,
    private val onFailed: (IOException) -> Unit,
    val pageSize: Int = PageCache.DEFAULT_PAGE_SIZE,
    private val maxPages: Int = 64,
) : ByteSource {
    override val size: Long = base.size

    private val pageCount = (size + pageSize - 1) / pageSize

    // Guarded by this.
    private val pages =
        object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>): Boolean = size > maxPages
        }
    private val requested = HashSet<Long>()

    private val drawing = ThreadLocal.withInitial { false }

    /** Whether reading has stopped, after a failed read or a change to the file found another way ([stop]). */
    @Volatile
    var stopped = false
        private set

    /** The number of pages held, for the debug receiver. */
    val residentPages: Int get() = synchronized(this) { pages.size }

    /** Runs [block], in which a read of a page not yet read throws [PageNotReadyException] rather than waiting for it. */
    fun <T> whileDrawing(block: () -> T): T {
        val outer = drawing.get()
        drawing.set(true)
        try {
            return block()
        } finally {
            drawing.set(outer)
        }
    }

    fun isResident(page: Long): Boolean = synchronized(this) { pages.containsKey(page) }

    /** Asks for [page] to be read in the background, unless it has been read or asked for already. */
    fun request(page: Long) {
        if (page !in 0 until pageCount || stopped) return
        synchronized(this) {
            if (pages.containsKey(page) || !requested.add(page)) return
        }
        reader.execute { readInBackground(page) }
    }

    /** Reads the page holding [position] on the calling thread, unless it has been read already. For opening, off the main thread. */
    fun load(position: Long) {
        if (size == 0L) return
        page(position.coerceIn(0, size - 1) / pageSize)
    }

    /**
     * Keeps the pages [other] has read, which must hold the same bytes, as when a copy of the file replaces it, so that the editor
     * reads none of them again.
     */
    fun takePages(other: PagedSource) {
        require(other.size == size && other.pageSize == pageSize) { "Pages of a source of ${other.size} bytes for one of $size" }
        val taken = synchronized(other) { other.pages.toList() }
        synchronized(this) { taken.forEach { (index, page) -> pages.putIfAbsent(index, page) } }
    }

    /** Stops reading [base], as a failed read does, when the file is found to have changed some other way, or is closed. */
    fun stop() {
        stopped = true
    }

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val index = position / pageSize
        val inPage = (position - index * pageSize).toInt()
        val resident = synchronized(this) { pages[index] }
        if (resident == null && scanning.get() == true) return readPast(position, dst, offset, length)
        val page = resident ?: missing(index)
        if (drawing.get() == true) {
            request(index - 1)
            request(index + 1)
        }
        val n = minOf(length, page.size - inPage)
        System.arraycopy(page, inPage, dst, offset, n)
        return n
    }

    private fun missing(index: Long): ByteArray {
        if (drawing.get() == true) {
            request(index)
            throw PageNotReadyException()
        }
        return page(index)
    }

    private fun page(index: Long): ByteArray {
        synchronized(this) { pages[index] }?.let { return it }
        if (stopped) throw SourceChangedException("Reading stopped because the file changed")
        val start = index * pageSize
        val page = ByteArray(minOf(pageSize.toLong(), size - start).toInt())
        try {
            readFully(base, start, page, 0, page.size)
        } catch (e: IOException) {
            fail(e)
            throw e
        }
        synchronized(this) {
            pages[index] = page
            requested.remove(index)
        }
        return page
    }

    /** Reads from [base] straight into [dst], keeping nothing, for [whileScanning]. */
    private fun readPast(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (stopped) throw SourceChangedException("Reading stopped because the file changed")
        try {
            val n = base.read(position, dst, offset, length)
            if (n < 0) throw SourceChangedException("The file ended at $position, before the $size bytes it had when opened", base, position, size)
            return n
        } catch (e: IOException) {
            fail(e)
            throw e
        }
    }

    private fun readInBackground(index: Long) {
        try {
            if (!stopped) page(index)
        } catch (_: IOException) {
            // Reported by fail().
        } finally {
            synchronized(this) { requested.remove(index) }
        }
        if (!stopped) onArrived()
    }

    private fun fail(e: IOException) {
        val first =
            synchronized(this) {
                val wasStopped = stopped
                stopped = true
                !wasStopped
            }
        if (first) onFailed(e)
    }

    override fun close() = base.close()

    companion object {
        private val scanning = ThreadLocal.withInitial { false }

        /**
         * Runs [block], in which a read of a page not yet read goes to the file and keeps nothing, for a scan of a whole file that
         * would otherwise evict the pages around the screen. It covers every source on the calling thread, because saving moves an
         * older original's bytes into the newer one, whose source then serves the scan's reads.
         */
        fun <T> whileScanning(block: () -> T): T {
            val outer = scanning.get()
            scanning.set(true)
            try {
                return block()
            } finally {
                scanning.set(outer)
            }
        }
    }
}
