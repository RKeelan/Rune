package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.PieceTree
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Highlights one document on a background thread of its own. The editor reports each edit, and asks for the lines it shows and a
 * margin around them; results arrive on the background thread, keyed by the version they were lexed from. While idle, the thread
 * lexes on through the document, without spans, so that requests far into it become exact, and settles the effect of edits.
 *
 * Every method may be called from any thread; calls take effect in the order made. [around] runs the whole of the background
 * thread's life, so that the caller can set how reads behave on it, such as not keeping the pages they read in a cache.
 */
class Highlighter(dialect: Dialect, version: PieceTree, around: (() -> Unit) -> Unit = { it() }) : Closeable {
    private val engine = HighlightEngine(dialect, version)
    private val executor =
        ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { task ->
            // The lowest priority, so that lexing ahead never competes with drawing or input for a core.
            Thread({ around { task.run() } }, "Rune highlighter").also {
                it.isDaemon = true
                it.priority = Thread.MIN_PRIORITY
            }
        }
    private val latest = AtomicReference<Request?>()

    // Touched only on the background thread.
    private var sliceQueued = false
    private var failed = false

    // Set by [close], after which the tasks still queued do nothing.
    @Volatile
    private var closed = false

    /** A request for highlighting, which [cancel] stops. A request whose result was not exact is answered again once it is. */
    class Request internal constructor(val version: PieceTree, val start: Long, val lineCount: Int, internal val onResult: (HighlightResult) -> Unit) {
        @Volatile
        var cancelled = false
            private set

        @Volatile
        internal var answeredExactly = false

        fun cancel() {
            cancelled = true
        }
    }

    /**
     * Records that [version] replaced [removed] bytes at [offset] of the version before with [inserted] bytes. An edit that removes
     * and inserts nothing says that [version] holds the same bytes, as after a save.
     */
    fun edit(version: PieceTree, offset: Long, removed: Long, inserted: Long) = submit { engine.edit(version, offset, removed, inserted) }

    /** Records a [Document]'s change to [version], from [Document.lastChange]; a change that is not known starts again. */
    fun change(version: PieceTree, change: Document.Change?) {
        if (change == null) reset(version) else edit(version, change.offset, change.removed, change.inserted)
    }

    /** Starts again from [version], for a change whose extent is not known, such as a reload. */
    fun reset(version: PieceTree) = submit { engine.reset(version) }

    /**
     * Asks for [lineCount] lines of [version] from [start], which must be the offset of a line start. [onResult] is called on the
     * background thread, and again if the first result was not exact and the background pass later makes it so. A new request
     * cancels the one before. A request for a version that was not reported resets the highlighter to it.
     */
    fun request(version: PieceTree, start: Long, lineCount: Int, onResult: (HighlightResult) -> Unit): Request {
        val request = Request(version, start, lineCount, onResult)
        latest.getAndSet(request)?.cancel()
        submit { answer(request) }
        return request
    }

    /**
     * Stops highlighting, without waiting for the background thread. The thread is not interrupted: interrupting a thread blocked
     * in a read of a `FileChannel` closes the channel on the interrupting thread, which then waits for every read of the channel
     * to return, and a read stuck in a provider that has stopped answering never does.
     */
    override fun close() {
        closed = true
        latest.getAndSet(null)?.cancel()
        executor.shutdown()
    }

    private fun answer(request: Request) {
        if (request.cancelled) return
        if (engine.version !== request.version) engine.reset(request.version)
        val result = engine.highlight(request.start, request.lineCount) { request.cancelled } ?: return
        if (request.cancelled) return
        request.answeredExactly = result.exact
        request.onResult(result)
    }

    private fun submit(task: () -> Unit) {
        execute {
            guarded(task)
            scheduleSlice()
        }
    }

    private fun execute(task: () -> Unit) {
        try {
            executor.execute(task)
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    // A read that fails means the file changed on disk, which the editor learns of from its own reads, so highlighting stops.
    private fun guarded(task: () -> Unit) {
        if (failed || closed) return
        try {
            task()
        } catch (_: IOException) {
            failed = true
        }
    }

    /** Queues a slice of background lexing behind anything already queued, if there is work to do. */
    private fun scheduleSlice() {
        if (sliceQueued || failed || !engine.hasWork || executor.isShutdown) return
        sliceQueued = true
        execute {
            sliceQueued = false
            // Requests and edits go first; the slice is queued again behind them.
            if (executor.queue.isEmpty()) {
                guarded {
                    engine.advance(SLICE_BYTES)
                    val request = latest.get()
                    if (request != null && !request.cancelled && !request.answeredExactly && engine.version === request.version &&
                        engine.canBeExact(request.start)
                    ) {
                        answer(request)
                    }
                }
            }
            scheduleSlice()
        }
    }

    private companion object {
        // About a millisecond's lexing, so that a request waits little behind a slice.
        const val SLICE_BYTES = 256L * 1024
    }
}
