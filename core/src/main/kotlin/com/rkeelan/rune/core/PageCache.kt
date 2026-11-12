package com.rkeelan.rune.core

import java.io.IOException
import kotlin.concurrent.thread

/**
 * Thrown by a read inside [PageCache.whileDrawing] of a page that has not been read yet. It is control flow, not an error, so it
 * carries no stack trace.
 */
class PageNotReadyException : RuntimeException(null, null, false, false)

/**
 * The pages of one original's [source] that [pool] keeps, which hold [pageSize] bytes each, or fewer for the last. Safe to use
 * from several threads.
 *
 * Outside [whileDrawing], a page not kept is read at once on the calling thread, and kept. Inside it, as when the editor lays out
 * what it draws, a page not kept is asked of the pool's reader, with the pages either side, and the read throws
 * [PageNotReadyException] rather than wait for it. A page drawn for the first time asks for the pages either side of it too, so
 * that scrolling finds them read. [readThrough] reads around the pool, for reads that pass over the whole file.
 *
 * No lock is held while the source is read, so a read stuck in a provider that has stopped answering holds up no other read, no
 * hit, and no replacement of the source. Copying the file on opening and finishing a save replace the source with another holding
 * the same bytes (see [replaceSource]), so pages already kept stay valid.
 *
 * A read of the source that fails, typically because another process truncated the file, stops all further reading of it: pages
 * kept can still be read, and every other read throws [SourceChangedException]. The pool hears of the failure once. Reading
 * starts again only once the source can give the bytes it failed to ([restart]).
 */
class PageCache(source: ByteSource, val pool: PagePool) {
    /** A cache whose pages are kept in a pool of its own, of [maxPages] pages of [pageSize] bytes, read on the calling thread. */
    constructor(source: ByteSource, pageSize: Int = DEFAULT_PAGE_SIZE, maxPages: Int = 64) : this(source, PagePool(pageSize, maxPages))

    val size: Long = source.size

    val pageSize: Int get() = pool.pageSize

    private val pageCount = (size + pageSize - 1) / pageSize

    // The pool's key for this cache's first page; page n's is keys + n.
    private val keys = pool.register()

    @Volatile
    private var current: ByteSource = source

    val source: ByteSource get() = current

    /** Whether reading has stopped, after a read failed or [stop]. */
    @Volatile
    var stopped = false
        private set

    // Whether the pool has heard of the failure that stopped reading, guarded by this.
    private var reported = false

    /** Whether the page with [index] is kept. */
    fun isKept(index: Long): Boolean = pool.get(keys + index) != null

    /** The page with [index], which holds [pageSize] bytes, or fewer if it is the last page. */
    fun page(index: Long): ByteArray {
        val kept = pool.get(keys + index)
        if (kept != null) {
            if (!kept.drawn && drawing.get()) {
                kept.drawn = true
                request(index + 1)
                request(index - 1)
            }
            return kept.bytes
        }
        if (!drawing.get()) return load(index)
        request(index)
        request(index + 1)
        request(index - 1)
        // A pool whose reader runs what it is given at once has read it already.
        pool.get(keys + index)?.let {
            it.drawn = true
            return it.bytes
        }
        throw PageNotReadyException()
    }

    /**
     * The page with [index] if it is kept, and otherwise null, having asked the pool's reader for it, so that the caller never
     * waits on storage, as counting lines on the main thread must not.
     */
    fun keptPage(index: Long): ByteArray? {
        pool.get(keys + index)?.let { return it.bytes }
        request(index)
        // A pool whose reader runs what it is given at once has read it already.
        return pool.get(keys + index)?.bytes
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

    /** Reads the page with [index] on the calling thread, unless it is kept, and keeps it. */
    fun load(index: Long): ByteArray {
        pool.get(keys + index)?.let { return it.bytes }
        require(index in 0 until pageCount) { "Page $index is outside a source of $size bytes" }
        val start = index * pageSize
        val page = ByteArray(minOf(pageSize.toLong(), size - start).toInt())
        readThrough(start, page, 0, page.size)
        return pool.keep(keys + index, page).bytes
    }

    /** Asks the pool's reader for the page with [index], unless it is kept or has been asked for already. */
    private fun request(index: Long) {
        if (index !in 0 until pageCount || stopped) return
        pool.request(keys + index) { load(index) }
    }

    /**
     * Reads exactly [length] bytes from the source, keeping nothing, for scans that would otherwise evict the pages on screen.
     * A read that fails once the source has been replaced is read again from the replacement, which holds the same bytes, so that
     * a read the old source failed, as one does once it is closed, is not taken for the file having changed.
     */
    fun readThrough(position: Long, dst: ByteArray, offset: Int, length: Int) {
        var source = current
        while (true) {
            if (stopped) throw SourceChangedException("Reading stopped because the file changed", source, position, size)
            try {
                readFully(source, position, dst, offset, length)
                return
            } catch (e: IOException) {
                val replacement = current
                if (replacement === source) {
                    fail(e)
                    throw e
                }
                source = replacement
            }
        }
    }

    /** Stops reading the source, as a failed read does, when the file is found to have changed some other way. */
    fun stop() {
        stopped = true
    }

    /**
     * Reads the source again after reading it stopped, once it can give the bytes it failed to, as a download of a file in OneDrive
     * that stopped and has been resumed can. The pool hears of the next failure, if there is one.
     */
    fun restart() {
        synchronized(this) { reported = false }
        stopped = false
    }

    private fun fail(e: IOException) {
        stopped = true
        val first =
            synchronized(this) {
                val first = !reported
                reported = true
                first
            }
        if (first) pool.onFailed(this, e)
    }

    /**
     * Reads from [replacement] from now on, and closes the source it replaces on a thread of its own. It waits neither for reads of
     * the old source in flight, which go on reading it, nor for the close, which for a file whose provider has stopped answering
     * can wait for good. Reading starts again if it had stopped, since the replacement is not the source whose reading stopped.
     *
     * [replacement] must hold, byte for byte, the bytes the source it replaces held, over the same range. Pages already kept stay
     * valid only because it does, and [readThrough] reads again from it what the old source failed to read. A copy of the file
     * ([Document.adoptCopy]) holds the file's bytes, and the source a save leaves an older original ([Document.finishSave]) maps
     * each of its bytes to where the save put it.
     */
    internal fun replaceSource(replacement: ByteSource) {
        require(replacement.size == size) { "A replacement source of ${replacement.size} bytes for one of $size" }
        val old =
            synchronized(this) {
                reported = false
                current.also { current = replacement }
            }
        stopped = false
        thread(name = "close-source", isDaemon = true) {
            try {
                old.close()
            } catch (_: IOException) {
                // Nothing reads it any longer.
            }
        }
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 64 * 1024

        private val drawing = ThreadLocal.withInitial { false }

        /**
         * Runs [block], in which a read of a page not yet kept, of any original, asks for it in the background and throws
         * [PageNotReadyException] rather than wait for storage. The editor lays out what it draws inside it, on the main thread.
         */
        fun <T> whileDrawing(block: () -> T): T {
            val outer = drawing.get()
            drawing.set(true)
            try {
                return block()
            } finally {
                drawing.set(outer)
            }
        }
    }
}

/** Reads exactly [length] bytes, or throws [SourceChangedException] if the source ends first or the read fails. */
fun readFully(source: ByteSource, position: Long, dst: ByteArray, offset: Int, length: Int) {
    var done = 0
    while (done < length) {
        val n =
            try {
                source.read(position + done, dst, offset + done, length - done)
            } catch (e: SourceChangedException) {
                throw e
            } catch (e: IOException) {
                throw SourceChangedException("A read at ${position + done} failed: $e", source, position + done, source.size, e)
            }
        if (n < 0) {
            throw SourceChangedException(
                "The source ended at ${position + done}, before the ${source.size} bytes it had when opened",
                source,
                position + done,
                source.size,
            )
        }
        done += n
    }
}
