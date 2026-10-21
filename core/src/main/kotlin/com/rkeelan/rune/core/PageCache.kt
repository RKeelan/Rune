package com.rkeelan.rune.core

import java.io.IOException
import kotlin.concurrent.thread

/**
 * A least-recently-used cache of fixed-size pages of a [ByteSource]. Only the pages in the cache are in memory, so a document's
 * memory use does not grow with the size of its file. Safe to use from several threads.
 *
 * No lock is held while the source is read, so a read stuck in a provider that has stopped answering holds up no other read, no
 * hit, and no replacement of the source. Copying the file on opening and finishing a save replace the source with another holding
 * the same bytes (see [replaceSource]), so pages already cached stay valid.
 */
class PageCache(source: ByteSource, val pageSize: Int = DEFAULT_PAGE_SIZE, private val maxPages: Int = 64) {
    val size: Long = source.size

    @Volatile
    private var current: ByteSource = source

    val source: ByteSource get() = current

    var hits = 0L
        private set
    var misses = 0L
        private set

    private val pages =
        object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>): Boolean = size > maxPages
        }

    /** The page with [index], which holds [pageSize] bytes, or fewer if it is the last page. */
    fun page(index: Long): ByteArray {
        synchronized(this) {
            pages[index]?.let {
                hits++
                return it
            }
            misses++
        }
        val start = index * pageSize
        require(start in 0 until size) { "Page $index is outside a source of $size bytes" }
        val length = minOf(pageSize.toLong(), size - start).toInt()
        val page = ByteArray(length)
        // Read outside the lock, so that a thread waiting on storage, such as the highlighter's, holds up no other thread's hits.
        readThrough(start, page, 0, length)
        synchronized(this) { pages[index] = page }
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

    /**
     * Reads exactly [length] bytes from the source, bypassing the cache, for scans that would otherwise evict the pages on screen.
     * A read that fails once the source has been replaced is read again from the replacement, which holds the same bytes, so that
     * a read the old source failed, as one does once it is closed, is not taken for the file having changed.
     */
    fun readThrough(position: Long, dst: ByteArray, offset: Int, length: Int) {
        var source = current
        while (true) {
            try {
                readFully(source, position, dst, offset, length)
                return
            } catch (e: IOException) {
                val replacement = current
                if (replacement === source) throw e
                source = replacement
            }
        }
    }

    /**
     * Reads from [replacement] from now on, and closes the source it replaces on a thread of its own. It waits neither for reads of
     * the old source in flight, which go on reading it, nor for the close, which for a file whose provider has stopped answering
     * can wait for good.
     *
     * [replacement] must hold, byte for byte, the bytes the source it replaces held, over the same range. Pages already cached stay
     * valid only because it does, and [readThrough] reads again from it what the old source failed to read. A copy of the file
     * ([Document.adoptCopy]) holds the file's bytes, and the source a save leaves an older original ([Document.finishSave]) maps
     * each of its bytes to where the save put it.
     */
    internal fun replaceSource(replacement: ByteSource) {
        require(replacement.size == size) { "A replacement source of ${replacement.size} bytes for one of $size" }
        val old = synchronized(this) { current.also { current = replacement } }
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
