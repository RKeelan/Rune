package com.rkeelan.rune.core

import java.io.IOException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * A least-recently-used cache of fixed-size pages of a [ByteSource]. Only the pages in the cache are in memory, so a document's
 * memory use does not grow with the size of its file. Safe to use from several threads.
 *
 * Saving replaces the source with another holding the same bytes (see [replaceSource]); pages already cached stay valid.
 */
class PageCache(source: ByteSource, val pageSize: Int = DEFAULT_PAGE_SIZE, private val maxPages: Int = 64) {
    val size: Long = source.size

    @Volatile
    private var current: ByteSource = source

    // Held for reading by every read of the source, and for writing while the source is replaced, so that no read is in flight
    // when the old source is closed. Cache hits do not take it.
    private val sourceLock = ReentrantReadWriteLock()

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

    /** Reads exactly [length] bytes from the source, bypassing the cache, for scans that would otherwise evict the pages on screen. */
    fun readThrough(position: Long, dst: ByteArray, offset: Int, length: Int) = sourceLock.read { readFully(current, position, dst, offset, length) }

    /** Reads from [replacement] from now on, once reads in flight finish, and returns the source it replaced for the caller to close. */
    internal fun replaceSource(replacement: ByteSource): ByteSource {
        require(replacement.size == size) { "A replacement source of ${replacement.size} bytes for one of $size" }
        return sourceLock.write {
            val old = current
            current = replacement
            old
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
