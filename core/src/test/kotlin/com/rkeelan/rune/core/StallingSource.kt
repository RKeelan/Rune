package com.rkeelan.rune.core

import org.junit.Assert.assertFalse
import java.io.IOException
import java.nio.channels.ClosedChannelException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * [bytes] as a provider that has stopped answering gives them: a read for which [stalls] is true waits until [answer], and then
 * fails if [failOnAnswer]. A stuck read ignores an interrupt, as a read stuck in a provider can, but [interrupted] records it.
 * Closing it waits for the reads of it in flight to return, as closing a `FileChannel` does, so that closing it while a read is
 * stuck waits for good.
 */
class StallingSource(private val bytes: ByteArray, private val stalls: (position: Long) -> Boolean) : ByteSource {
    override val size: Long = bytes.size.toLong()

    private val answered = CountDownLatch(1)
    private val stalledLatch = CountDownLatch(1)
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()

    // Reads in flight, guarded by lock.
    private var reading = 0

    /** The reads made of it, stuck or not, and those that have returned. */
    val reads = AtomicInteger()
    val returned = AtomicInteger()

    /** Whether a stuck read's thread was interrupted. */
    @Volatile
    var interrupted = false
        private set

    @Volatile
    var failOnAnswer = false

    @Volatile
    var closed = false
        private set

    fun answer() = answered.countDown()

    /** Waits for a read to stall, and fails if none does. */
    fun awaitStall() = check(stalledLatch.await(5, TimeUnit.SECONDS)) { "No read stalled" }

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        lock.withLock {
            if (closed) throw ClosedChannelException()
            reading++
        }
        try {
            reads.incrementAndGet()
            if (stalls(position)) {
                stalledLatch.countDown()
                while (true) {
                    try {
                        answered.await()
                        break
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (failOnAnswer) throw IOException("The provider gave up on a read at $position")
            }
            if (position >= size) return -1
            val n = minOf(length.toLong(), size - position).toInt()
            System.arraycopy(bytes, position.toInt(), dst, offset, n)
            return n
        } finally {
            returned.incrementAndGet()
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

/** Runs [block] on a thread of its own, and fails unless it returns within five seconds. Returns what it returned, or throws what it threw. */
fun <T> returnsAtOnce(what: String, block: () -> T): T {
    var result: Result<T>? = null
    val runner = thread(name = "returns-at-once", isDaemon = true) { result = runCatching(block) }
    runner.join(5_000)
    assertFalse("$what waited", runner.isAlive)
    return result!!.getOrThrow()
}

/** Waits up to five seconds for [condition], which another thread makes true. */
fun eventually(what: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + 5_000_000_000
    while (!condition()) {
        check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
        Thread.sleep(5)
    }
}
