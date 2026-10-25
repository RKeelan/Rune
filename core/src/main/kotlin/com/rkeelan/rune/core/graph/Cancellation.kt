package com.rkeelan.rune.core.graph

import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * What a Cancel button holds of a call to Graph, or of a run of calls, such as a download's. [cancel] ends the call: it
 * disconnects each connection the call has open and wakes a wait for `Retry-After`, and the call returns [GraphResult.Cancelled].
 *
 * Cancel never interrupts a thread, since interrupting a thread blocked in a read of a `FileChannel` closes the channel, and a
 * call's thread may also be reading a file. Nor does it wait for the connection to close: it disconnects on a thread of its
 * own. On Android, `HttpURLConnection` is OkHttp's, whose `disconnect` closes the socket at once and so ends any read or write
 * in progress. On the JDK, `disconnect` ends a write or a wait for the answer's headers at once, but waits while another thread
 * reads the answer's body, so a body that has stopped arriving holds the call until its read timeout. On either, disconnecting a
 * connection that is still connecting does nothing, and the call returns once it has connected or its connect timeout has passed.
 */
class Cancellation {
    private val lock = Any()

    // The connections of the calls in progress, guarded by lock. A download asks for an item while its own answer is open.
    private val connections = ArrayList<HttpURLConnection>(1)

    private val cancelled = CountDownLatch(1)

    val isCancelled: Boolean get() = cancelled.count == 0L

    /** Ends the calls in progress, and any made with this cancellation afterwards, without waiting for them. */
    fun cancel() {
        val current: List<HttpURLConnection>
        synchronized(lock) {
            if (isCancelled) return
            cancelled.countDown()
            current = connections.toList()
        }
        current.forEach(::disconnectAside)
    }

    /** Throws [CancelledException] if cancelled. */
    internal fun check() {
        if (isCancelled) throw CancelledException()
    }

    /** Makes [connection] one that [cancel] disconnects, or throws [CancelledException] if already cancelled. */
    internal fun attach(connection: HttpURLConnection) {
        synchronized(lock) {
            check()
            connections += connection
        }
    }

    internal fun detach(connection: HttpURLConnection) {
        synchronized(lock) {
            connections.removeAll { it === connection }
        }
    }

    /** Waits [millis], or throws [CancelledException] once cancelled. */
    internal fun sleep(millis: Long) {
        if (cancelled.await(millis, TimeUnit.MILLISECONDS)) throw CancelledException()
    }

    /** Waits until [done] reaches zero, or throws [CancelledException] once cancelled. */
    internal fun await(done: CountDownLatch) {
        while (!done.await(POLL_MILLIS, TimeUnit.MILLISECONDS)) check()
    }

    private companion object {
        const val POLL_MILLIS = 20L

        fun disconnectAside(connection: HttpURLConnection) {
            thread(name = "graph-disconnect", isDaemon = true) { connection.disconnect() }
        }
    }
}

/** A call to Graph ended by [Cancellation.cancel]. */
internal class CancelledException : IOException("Cancelled")
