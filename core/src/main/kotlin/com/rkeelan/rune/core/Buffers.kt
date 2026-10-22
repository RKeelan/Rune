package com.rkeelan.rune.core

import java.nio.file.Path

/** A count of newlines that is not yet known, because the line index of the original file is still being built. */
const val UNKNOWN = -1L

/** A buffer that pieces refer to: an original or the add buffer. Positions are within the buffer. */
internal interface TextBuffer {
    fun read(position: Long, dst: ByteArray, offset: Int, length: Int)

    /** Reads like [read], but around any page cache, for scans that would otherwise evict the pages on screen. */
    fun readThrough(position: Long, dst: ByteArray, offset: Int, length: Int) = read(position, dst, offset, length)

    /** The number of newlines in start until end, or [UNKNOWN]. */
    fun countNewlines(start: Long, end: Long): Long

    /** The position of the newline with zero-based ordinal [n] in start until end, or -1 if its position is not yet known. */
    fun nthNewline(start: Long, end: Long, n: Long): Long
}

/**
 * An original: the file as opened, or a file that saving wrote, read through a page cache. Its bytes never change, though saving
 * may move them to other files and replace the source the cache reads (see [PageCache.replaceSource]). Its newline counts become
 * known as [index] is built.
 */
class OriginalBuffer(val cache: PageCache) : TextBuffer {
    @Volatile
    var index: LineIndex? = null

    /** The file in the journal's directory that holds this original, if saving wrote it, to delete once it is no longer read. */
    internal var file: Path? = null

    val size: Long get() = cache.size

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int) = cache.read(position, dst, offset, length)

    override fun readThrough(position: Long, dst: ByteArray, offset: Int, length: Int) = cache.readThrough(position, dst, offset, length)

    override fun countNewlines(start: Long, end: Long): Long {
        val index = index ?: return UNKNOWN
        // Both, so that the pages either needs are asked for together.
        val a = index.newlinesBefore(start, cache)
        val b = index.newlinesBefore(end, cache)
        return if (a == UNKNOWN || b == UNKNOWN) UNKNOWN else b - a
    }

    override fun nthNewline(start: Long, end: Long, n: Long): Long {
        val index = index ?: return -1
        val before = index.newlinesBefore(start, cache)
        if (before == UNKNOWN || before + n >= index.knownNewlines) return -1
        val position = index.nthNewline(before + n, cache)
        return if (position < end) position else -1
    }

    /**
     * Builds [index] by reading this original from the start, bypassing the cache, and publishes each page's count as it goes.
     * Reads go through the cache's current source, so a scan that a save overtakes reads the same bytes from where saving moved
     * them. Returns false if [cancelled] becomes true first; calling it again resumes from where it stopped.
     */
    fun buildIndex(progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }): Boolean {
        val index = index ?: LineIndex(cache.pageSize, size).also { index = it }
        return index.scan(cache::readThrough, progress, cancelled)
    }
}

/** Saving's archive: the bytes of earlier originals that no version saved since holds, read by their virtual sources. */
internal class ArchiveBuffer(val file: AppendFile) : TextBuffer {
    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int) = readFully(file, position, dst, offset, length)

    override fun countNewlines(start: Long, end: Long): Long = UNKNOWN

    override fun nthNewline(start: Long, end: Long, n: Long): Long = -1
}

/** The append-only buffer that holds every byte ever inserted. Pieces of old versions stay valid because it never changes. */
class AddBuffer : TextBuffer {
    private val chunks = ArrayList<ByteArray>()

    @Volatile
    var size = 0L
        private set

    /** Appends [bytes] and returns the position at which they start. */
    @Synchronized
    fun append(bytes: ByteArray): Long = append(bytes, 0, bytes.size)

    @Synchronized
    internal fun append(bytes: ByteArray, from: Int, length: Int): Long {
        val start = size
        var done = 0
        while (done < length) {
            val inChunk = (size % CHUNK).toInt()
            if (inChunk == 0) chunks.add(ByteArray(CHUNK))
            val n = minOf(length - done, CHUNK - inChunk)
            System.arraycopy(bytes, from + done, chunks.last(), inChunk, n)
            done += n
            size += n
        }
        return start
    }

    @Synchronized
    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int) {
        require(position >= 0 && position + length <= size)
        var done = 0
        while (done < length) {
            val pos = position + done
            val chunk = chunks[(pos / CHUNK).toInt()]
            val inChunk = (pos % CHUNK).toInt()
            val n = minOf(length - done, CHUNK - inChunk)
            System.arraycopy(chunk, inChunk, dst, offset + done, n)
            done += n
        }
    }

    @Synchronized
    override fun countNewlines(start: Long, end: Long): Long {
        var count = 0L
        var pos = start
        while (pos < end) {
            val inChunk = (pos % CHUNK).toInt()
            val n = minOf(end - pos, (CHUNK - inChunk).toLong()).toInt()
            count += countNewlines(chunks[(pos / CHUNK).toInt()], inChunk, inChunk + n)
            pos += n
        }
        return count
    }

    @Synchronized
    override fun nthNewline(start: Long, end: Long, n: Long): Long {
        var remaining = n
        var pos = start
        while (pos < end) {
            val chunk = chunks[(pos / CHUNK).toInt()]
            val inChunk = (pos % CHUNK).toInt()
            val len = minOf(end - pos, (CHUNK - inChunk).toLong()).toInt()
            val i = nthNewlineIn(chunk, inChunk, inChunk + len, remaining)
            if (i >= 0) return pos - inChunk + i
            remaining -= countNewlines(chunk, inChunk, inChunk + len)
            pos += len
        }
        error("Newline $n is not in $start until $end")
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}
