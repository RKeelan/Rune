package com.rkeelan.rune.core

import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * The pages one document keeps in memory, for all its originals: at most [maxPages] of [pageSize] bytes each, the least recently
 * used evicted when another is kept. Each original's [PageCache] keeps its pages here, so a document's memory grows neither with
 * the size of its file nor with the originals its saves have made. Only reads near the screen keep pages: drawing, editing, and
 * highlighting what is shown. Reads that pass over the whole file read around the pool (see [PageCache.readThrough]).
 *
 * Pages that drawing asks for are read by [reader], and [onArrived] is called after each arrives, so that the editor lays out
 * again. A read of an original's source that fails stops that original's cache ([PageCache.stop]), and [onFailed] hears of it
 * once. No lock is held while a source is read.
 */
class PagePool(
    val pageSize: Int = PageCache.DEFAULT_PAGE_SIZE,
    private val maxPages: Int = 64,
    private val reader: Executor = Executor { it.run() },
    private val onArrived: () -> Unit = {},
    internal val onFailed: (PageCache, IOException) -> Unit = { _, _ -> },
) {
    /** A page kept, and whether drawing has read it, and so asked for the pages either side of it. */
    internal class Page(val bytes: ByteArray) {
        @Volatile
        var drawn = false
    }

    // Each cache's pages are keyed by its number in the high bits and the page's index in the low bits. Guarded by this.
    private val pages =
        object : LinkedHashMap<Long, Page>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Page>): Boolean = size > maxPages
        }
    private val requested = HashSet<Long>()
    private var caches = 0L

    @Volatile
    private var closed = false

    /** The number of pages kept, for the debug receiver. */
    val residentPages: Int get() = synchronized(this) { pages.size }

    /** The key of the first page of a new cache's pages. */
    internal fun register(): Long = synchronized(this) { caches++ shl PAGE_BITS }

    internal fun get(key: Long): Page? = synchronized(this) { pages[key] }

    internal fun keep(key: Long, bytes: ByteArray): Page = synchronized(this) {
        requested.remove(key)
        pages[key] ?: Page(bytes).also { pages[key] = it }
    }

    /** Asks [reader] to run [read], which keeps the page with [key], unless the page is kept or has been asked for already. */
    internal fun request(key: Long, read: () -> Unit) {
        synchronized(this) {
            if (closed || pages.containsKey(key) || !requested.add(key)) return
        }
        try {
            reader.execute {
                val arrived =
                    try {
                        if (!closed) read()
                        !closed
                    } catch (_: IOException) {
                        // The cache has stopped, and reported the failure.
                        false
                    } finally {
                        synchronized(this) { requested.remove(key) }
                    }
                if (arrived) onArrived()
            }
        } catch (_: RejectedExecutionException) {
            synchronized(this) { requested.remove(key) }
        }
    }

    /** Stops reading pages asked for, as when the document is closed. */
    fun close() {
        closed = true
    }

    internal companion object {
        // Enough for a page index into a source of 2^56 bytes at 64 KB a page.
        const val PAGE_BITS = 40
    }
}
