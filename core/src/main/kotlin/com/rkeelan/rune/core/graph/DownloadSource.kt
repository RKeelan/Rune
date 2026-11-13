package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.SourceChangedException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A file in OneDrive as its download writes it to [path], read as it arrives: a read waits until the download has passed the
 * bytes it asks for. If the download stops without them, a read of bytes it never brought throws [DownloadStoppedException],
 * which says why, while the bytes it did bring stay readable. [size] is the file's size as the download began, [opened] its stamp
 * then, with its `cTag`, [name] its name then, and [parent] the folder it was in then, if Graph gave it.
 *
 * Nothing that ends the download closes the file or interrupts a thread: a read waiting for bytes wakes once the download stops.
 * [close] closes the file, and wakes a read still waiting, which then fails. A download that stopped can be resumed into the same
 * file through the same source (see [GraphClient.resumeDownload]), after which reads of the missing bytes wait for them again.
 */
class DownloadSource internal constructor(path: Path, override val size: Long, val opened: FileStamp, val name: String, val parent: ItemRef? = null) :
    ByteSource {
    private val channel: FileChannel = FileChannel.open(path, StandardOpenOption.READ)
    private val lock = ReentrantLock()
    private val arrived = lock.newCondition()

    // Guarded by lock for writes, and read without it on the way into a read.
    @Volatile
    private var available = 0L

    @Volatile
    private var stopped: DownloadStoppedException.Reason? = null

    @Volatile
    private var closed = false

    /** How many of the file's bytes have arrived. */
    val downloaded: Long get() = available

    /** Why the download stopped before it brought every byte, or null if it has not. */
    val stoppedBecause: DownloadStoppedException.Reason? get() = stopped

    /** The `ETag` the download's last answer gave, if any, which a resume compares its first answer's with. */
    @Volatile
    internal var etag: String? = null

    /** The first [bytes] of the file have been written. */
    internal fun arrived(bytes: Long) = lock.withLock {
        available = bytes
        arrived.signalAll()
    }

    /**
     * The download has stopped, so that a read of bytes it never brought fails rather than waiting. A resume that stops again gives
     * the reason it stopped for.
     */
    internal fun stop(reason: DownloadStoppedException.Reason) = lock.withLock {
        if (available < size) {
            stopped = reason
            arrived.signalAll()
        }
    }

    /** A resume has found the file as the download began it, so reads of the missing bytes wait for them again. */
    internal fun restart() = lock.withLock {
        stopped = null
    }

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val end = minOf(position + length, size)
        if (available < end) {
            lock.withLock {
                while (available < end) {
                    if (closed) throw SourceChangedException("The download's source was closed", this, position, size)
                    stopped?.let { throw DownloadStoppedException(it, this, position, size) }
                    arrived.awaitUninterruptibly()
                }
            }
        }
        return channel.read(ByteBuffer.wrap(dst, offset, (end - position).toInt()), position)
    }

    override fun close() {
        lock.withLock {
            closed = true
            arrived.signalAll()
        }
        channel.close()
    }
}

/**
 * A read of a file in OneDrive that needs bytes its download stopped without, for [reason]. As a [SourceChangedException], it
 * stops the document reading the file, as a file that changed does, and [reason] says why.
 */
class DownloadStoppedException(val reason: Reason, source: ByteSource, position: Long, size: Long) :
    SourceChangedException("The download stopped before byte $position: $reason", source, position, size) {
    enum class Reason {
        /** The file changed on OneDrive while it was downloading, so the rest of the version the download began with is gone. */
        CHANGED,

        /** The file was deleted from OneDrive. */
        DELETED,

        /** The sign-in has expired or been revoked. */
        SIGN_IN_NEEDED,

        /** The download could not be written to Rune's storage, as when it is full. */
        STORAGE_FAILED,

        /** Graph refused the download for another reason. */
        FAILED,

        /** The download was cancelled, as closing its document does. */
        CANCELLED,
    }
}
