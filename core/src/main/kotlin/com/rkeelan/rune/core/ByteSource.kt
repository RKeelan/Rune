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

/** The source no longer holds the bytes it held when opened, typically because another process truncated the file. */
class SourceChangedException(message: String) : IOException(message)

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
