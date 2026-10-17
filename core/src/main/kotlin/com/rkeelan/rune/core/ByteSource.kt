package com.rkeelan.rune.core

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Random access to an immutable run of bytes: a local file, a SAF file descriptor, or a remote file. The size is fixed when the
 * source is opened; a source that shrinks afterwards makes reads past its new end fail with [SourceChangedException].
 */
interface ByteSource : Closeable {
    val size: Long

    /** Reads up to [length] bytes at [position] into [dst] at [offset]. Returns the number read, or -1 at the end of the source. */
    fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int
}

/**
 * The source no longer holds the bytes it held when opened, typically because another process truncated or rewrote the file, or
 * a read of it failed. [source] is the source whose read failed, so that the app can tell whether it is the file the document
 * was opened from, whose recorded [OriginalIdentity] it then compares with the file's current one, or one of Rune's private
 * files. [position] is where the read failed and [expectedSize] the size the source had when opened, or -1 if unknown.
 */
class SourceChangedException(message: String, val source: ByteSource? = null, val position: Long = -1, val expectedSize: Long = -1, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * A [ByteSource] over a [FileChannel], read with positional reads rather than mapped, because a mapped file that another process
 * truncates raises SIGBUS on access, which the JVM cannot catch. Positional reads are safe to call from several threads.
 */
class FileChannelByteSource(private val channel: FileChannel, override val size: Long = channel.size(), private val onClose: () -> Unit = {}) : ByteSource {
    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val wanted = minOf(length.toLong(), size - position).toInt()
        return channel.read(ByteBuffer.wrap(dst, offset, wanted), position)
    }

    override fun close() {
        channel.close()
        onClose()
    }

    companion object {
        fun open(path: Path): FileChannelByteSource = FileChannelByteSource(FileChannel.open(path, StandardOpenOption.READ))
    }
}

/** A source whose bytes are not available, standing in for an original that replaying a journal never reads. */
internal class UnavailableSource(override val size: Long) : ByteSource {
    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int =
        throw SourceChangedException("This original's bytes are not available", this, position, size)

    override fun close() {}
}

/**
 * A file that grows only at its end and is read at positions within it: the archive of bytes that saving removed from the
 * originals. Its [size] is its current length, which only grows.
 */
internal class AppendFile(val path: Path) : ByteSource {
    private val channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.CREATE)

    @Volatile
    override var size: Long = channel.size()
        private set

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val wanted = minOf(length.toLong(), size - position).toInt()
        return channel.read(ByteBuffer.wrap(dst, offset, wanted), position)
    }

    @Synchronized
    fun append(bytes: ByteArray, offset: Int, length: Int) {
        val buffer = ByteBuffer.wrap(bytes, offset, length)
        var position = size
        while (buffer.hasRemaining()) position += channel.write(buffer, position)
        size = position
    }

    /** Discards everything from [length] on, undoing appends that were never committed. */
    @Synchronized
    fun truncate(length: Long) {
        if (length < size) {
            channel.truncate(length)
            size = length
        }
    }

    fun force() = channel.force(false)

    override fun close() = channel.close()
}

/**
 * An original that saving has moved out of the file it was read from. Each of [segments] maps a run of the original's bytes to
 * the same bytes in another source: the newer original, which holds those bytes the saved version kept, or the archive, which
 * holds the rest. Reading costs one lookup and one read of the target per run.
 */
internal class VirtualByteSource(override val size: Long, private val segments: List<Segment>) : ByteSource {
    /** The bytes at [start] until start + length of the original are at [targetOffset] in [target]. */
    class Segment(val start: Long, val length: Long, val target: TextBuffer, val targetOffset: Long)

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        // The last segment that starts at or before position.
        var lo = 0
        var hi = segments.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (segments[mid].start <= position) lo = mid else hi = mid - 1
        }
        val segment = segments[lo]
        val inSegment = position - segment.start
        val n = minOf(length.toLong(), segment.length - inSegment).toInt()
        segment.target.read(segment.targetOffset + inSegment, dst, offset, n)
        return n
    }

    override fun close() {}
}
