package com.rkeelan.rune.core

/** A count of newlines that is not yet known, because the line index of the original file is still being built. */
const val UNKNOWN = -1L

/** One of the two buffers that a piece refers to. Positions are within the buffer. */
internal interface TextBuffer {
    fun read(position: Long, dst: ByteArray, offset: Int, length: Int)

    /** The number of newlines in start until end, or [UNKNOWN]. */
    fun countNewlines(start: Long, end: Long): Long

    /** The position of the newline with zero-based ordinal [n] in start until end. Valid only when counts are known. */
    fun nthNewline(start: Long, end: Long, n: Long): Long
}

/** The file as opened, read through a page cache. Its newline counts become known once [index] is set. */
class OriginalBuffer(val cache: PageCache) : TextBuffer {
    @Volatile
    var index: LineIndex? = null

    val size: Long get() = cache.size

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int) = cache.read(position, dst, offset, length)

    override fun countNewlines(start: Long, end: Long): Long {
        val index = index ?: return UNKNOWN
        return index.newlinesBefore(end, cache) - index.newlinesBefore(start, cache)
    }

    override fun nthNewline(start: Long, end: Long, n: Long): Long {
        val index = checkNotNull(index) { "The line index is not built" }
        return index.nthNewline(index.newlinesBefore(start, cache) + n, cache)
    }
}

/** The append-only buffer that holds every byte ever inserted. Pieces of old versions stay valid because it never changes. */
class AddBuffer : TextBuffer {
    private val chunks = ArrayList<ByteArray>()

    @Volatile
    var size = 0L
        private set

    /** Appends [bytes] and returns the position at which they start. */
    @Synchronized
    fun append(bytes: ByteArray): Long {
        val start = size
        var done = 0
        while (done < bytes.size) {
            val inChunk = (size % CHUNK).toInt()
            if (inChunk == 0) chunks.add(ByteArray(CHUNK))
            val n = minOf(bytes.size - done, CHUNK - inChunk)
            System.arraycopy(bytes, done, chunks.last(), inChunk, n)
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
