package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.FileStamp
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.channels.ClosedChannelException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * [file] as a slow provider gives it. If [hangOpen], an open waits until [answer]; if [hangReads], so do reads of what it opened
 * that reach [hangReadsFrom], and so does any read for which [hangRead] is true. A waiting read ignores an interrupt, as a read
 * stuck in a provider can, but [readInterrupted] records it. Closing what it opened waits for reads of it in flight to return, as
 * closing a `FileChannel` does.
 * Once the file is open, [hangStamps], [hangWriteOpens], and [hangWrites] make asking for its stamp, opening it for writing, and
 * each write wait until [answer] as well. If [honoursCancel], a wait that is cancelled gives up at once, as a provider honouring
 * the cancellation signal does; a write never gives up. If [writesWhole], a write goes to a file beside it, renamed over it once
 * the write is closed, so that one that stops part way leaves the file as it was. Once [failStamps] is set, asking for the stamp
 * throws [IllegalStateException], as a provider can throw anything across Binder.
 */
class SlowFile(
    private val file: File,
    private val hangOpen: Boolean = true,
    private val hangReads: Boolean = false,
    private val honoursCancel: Boolean = false,
    private val hangReadsFrom: Long = 0,
    override val writesWhole: Boolean = false,
) : DocumentFile {
    override val key = "content://slow/${file.name}"
    override val name: String = file.name
    override val location = "Slow"

    private val answered = CountDownLatch(1)

    /** What each open gave, in order. */
    val sources: MutableList<Source> = Collections.synchronizedList(ArrayList())

    /** How many reads are waiting for [answer]. */
    val waitingReads = AtomicInteger()

    /** How many stamps, opens for writing, and writes have waited for [answer]. */
    val waitingStamps = AtomicInteger()
    val waitingWriteOpens = AtomicInteger()
    val waitingWrites = AtomicInteger()

    @Volatile
    var hangStamps = false

    /** Whether asking for the stamp waits once the file has been written and closed, as after a save's copy. */
    @Volatile
    var hangStampsAfterWriting = false

    @Volatile
    var hangWriteOpens = false

    @Volatile
    var hangWrites = false

    @Volatile
    var failStamps = false

    /** Whether Rune's access to write the file has lapsed, as a temporary grant's does when the app that gave it restarts. */
    @Volatile
    var writeAccessLapsed = false

    /** Whether a read at a position waits until [answer], as well as those [hangReads] makes wait, such as reads on one thread. */
    @Volatile
    var hangRead: (Long) -> Boolean = { false }

    /** Where each read on the main thread was made from, which the main thread never should, since storage can stall it. */
    val mainThreadReads: MutableList<Throwable> = Collections.synchronizedList(ArrayList())

    /** Whether a waiting read's thread was interrupted. */
    @Volatile
    var readInterrupted = false
        private set

    @Volatile
    private var written = false

    @Volatile
    var gaveUp = false
        private set

    fun answer() = answered.countDown()

    override fun describe(cancel: CancellationSignal?) = Unit

    override fun open(cancel: CancellationSignal?): ByteSource {
        if (hangOpen) await(cancel)
        return Source(file.readBytes()).also { sources += it }
    }

    override fun stamp(cancel: CancellationSignal?): FileStamp {
        if (failStamps) throw IllegalStateException("the provider failed")
        if (hangStamps || (hangStampsAfterWriting && written)) {
            waitingStamps.incrementAndGet()
            await(cancel)
        }
        return FileStamp(file.length(), file.lastModified())
    }

    override fun write(from: Path, cancel: CancellationSignal, progress: WriteProgress, recorded: FileStamp?, overwrite: Boolean): FileStamp? =
        writeThrough(from, cancel, progress, ::openForWriting)

    private fun openForWriting(cancel: CancellationSignal?): Writing {
        // As SafFile reports the SecurityException Android raises before the provider is asked.
        if (writeAccessLapsed) throw FileUnchangedException(SecurityException("Permission Denial: writing $key"))
        // Unless written whole, truncated first, as a provider can before it stops answering.
        val target = if (writesWhole) File(file.path + ".partial") else file
        val out = FileOutputStream(target)
        var abandoned = false
        if (hangWriteOpens) {
            waitingWriteOpens.incrementAndGet()
            try {
                await(cancel)
            } catch (e: OperationCanceledException) {
                out.close()
                throw e
            }
        }
        return Writing(
            object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (hangWrites) {
                        waitingWrites.incrementAndGet()
                        answered.await()
                    }
                    out.write(b, off, len)
                }

                override fun close() {
                    out.close()
                    if (target != file) {
                        if (abandoned) target.delete() else Files.move(target.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    written = true
                }
            },
        ) { abandoned = true }
    }

    private fun await(cancel: CancellationSignal?) {
        while (!answered.await(5, TimeUnit.MILLISECONDS)) {
            if (honoursCancel && cancel?.isCanceled == true) {
                gaveUp = true
                throw OperationCanceledException()
            }
        }
    }

    inner class Source(private val bytes: ByteArray) : ByteSource {
        @Volatile
        var closed = false
            private set

        override val size: Long = bytes.size.toLong()

        // Reads in flight, guarded by lock.
        private var reading = 0
        private val lock = ReentrantLock()
        private val idle = lock.newCondition()

        override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
            lock.withLock {
                if (closed) throw ClosedChannelException()
                reading++
            }
            try {
                if (Looper.myLooper() == Looper.getMainLooper()) mainThreadReads += Throwable("A read at $position on the main thread")
                if ((hangReads && position + length > hangReadsFrom) || hangRead(position)) {
                    waitingReads.incrementAndGet()
                    while (true) {
                        try {
                            answered.await()
                            break
                        } catch (_: InterruptedException) {
                            readInterrupted = true
                        }
                    }
                }
                if (position >= size) return -1
                val n = minOf(length.toLong(), size - position).toInt()
                System.arraycopy(bytes, position.toInt(), dst, offset, n)
                return n
            } finally {
                lock.withLock {
                    reading--
                    idle.signalAll()
                }
            }
        }

        override fun close() {
            lock.withLock {
                while (reading > 0) idle.awaitUninterruptibly()
                closed = true
            }
        }
    }
}
