package com.rkeelan.rune.core

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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
open class SourceChangedException(
    message: String,
    val source: ByteSource? = null,
    val position: Long = -1,
    val expectedSize: Long = -1,
    cause: Throwable? = null,
) : IOException(message, cause)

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

/**
 * [base], closed without waiting for reads of it in flight. Closing a `FileChannel` waits for every thread blocked in it to leave,
 * and a read stuck in a provider that has stopped answering may never leave. So a close while reads are in flight leaves [base]
 * open, tells [onLeftOpen] how many reads there are, and the last of them to return closes [base], on a thread of its own. A read
 * that never returns leaks [base], which is better than freezing the thread that closed it. A read begun after the close fails.
 */
class ClosesWhenIdle(private val base: ByteSource, private val onLeftOpen: (reads: Int) -> Unit = {}) : ByteSource {
    override val size: Long get() = base.size

    // Twice the number of reads in flight, plus one until [close]. Once it reaches zero, base is closed and no read begins.
    private val state = AtomicInteger(1)

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        while (true) {
            val now = state.get()
            if ((now and 1) == 0) throw SourceChangedException("The source was closed", this, position, size)
            if (state.compareAndSet(now, now + 2)) break
        }
        try {
            return base.read(position, dst, offset, length)
        } finally {
            if (state.addAndGet(-2) == 0) {
                thread(name = "close-source", isDaemon = true) {
                    try {
                        base.close()
                    } catch (_: IOException) {
                        // Nothing reads it any longer.
                    }
                }
            }
        }
    }

    /** Closes [base] at once if no read of it is in flight, and otherwise once the last returns. */
    override fun close() {
        while (true) {
            val now = state.get()
            if ((now and 1) == 0) return
            if (state.compareAndSet(now, now - 1)) {
                if (now == 1) base.close() else onLeftOpen(now shr 1)
                return
            }
        }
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
 * holds the rest. Reading costs one lookup and one read of the target per run. It reads its targets around their caches, since
 * the older original's own cache keeps what it reads, and a scan through it keeps nothing.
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
        segment.target.readThrough(segment.targetOffset + inSegment, dst, offset, n)
        return n
    }

    override fun close() {}
}
