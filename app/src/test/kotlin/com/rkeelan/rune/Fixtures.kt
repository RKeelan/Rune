package com.rkeelan.rune

import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.Recents
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

/** An executor that runs each task at once, on the calling thread, so that tests need not wait for one. */
class InlineExecutor : AbstractExecutorService() {
    private var shutdown = false

    override fun execute(command: Runnable) = command.run()

    override fun shutdown() {
        shutdown = true
    }

    override fun shutdownNow(): MutableList<Runnable> {
        shutdown = true
        return mutableListOf()
    }

    override fun isShutdown() = shutdown

    override fun isTerminated() = shutdown

    override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
}

/** An executor that queues its tasks until the test runs them, so that a test can act between the steps of a save. */
class QueuedExecutor : AbstractExecutorService() {
    private val queued = ArrayList<Runnable>()

    /** Runs the tasks queued so far, and none they queue. */
    fun runAll() {
        val tasks = queued.toList()
        queued.clear()
        tasks.forEach { it.run() }
    }

    override fun execute(command: Runnable) {
        queued += command
    }

    override fun shutdown() = Unit

    override fun shutdownNow(): MutableList<Runnable> = mutableListOf()

    override fun isShutdown() = false

    override fun isTerminated() = false

    override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
}

/** A [ByteSource] over [bytes] in memory. */
class MemorySource(private val bytes: ByteArray) : ByteSource {
    var closed = false
        private set

    override val size: Long = bytes.size.toLong()

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val n = minOf(length.toLong(), size - position).toInt()
        System.arraycopy(bytes, position.toInt(), dst, offset, n)
        return n
    }

    override fun close() {
        closed = true
    }
}

/**
 * Documents whose files are in [dir], opened, copied, and saved on the calling thread, with what the main thread runs left to the
 * test. Files up to [copyLimit] bytes are copied on opening.
 */
fun testDocuments(dir: File, copyLimit: Long = DocumentHost.DEFAULT_COPY_LIMIT): Documents {
    val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { InlineExecutor() }
    host.copyLimit = copyLimit
    return Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
}

/** Writes [text] to a file named [name] in [dir], and opens it in [documents], running the main thread until it has opened. */
fun openFile(documents: Documents, dir: File, name: String, text: String = "# $name\n\nSome text.\n"): OpenDocument {
    val file = File(dir, name).apply { writeText(text) }
    var opened: OpenDocument? = null
    documents.open(PathFile(file)) { opened = it }
    shadowOf(Looper.getMainLooper()).idle()
    return checkNotNull(opened) { "$name did not open" }
}

/**
 * Declares the activity that Compose tests show their content in, ComponentActivity, which the app's manifest does not declare.
 * Order it before the Compose rule, which starts the activity: `@get:Rule(order = 0)`.
 */
class ComposeActivityRule : ExternalResource() {
    override fun before() {
        val app = RuntimeEnvironment.getApplication()
        val activity =
            ActivityInfo().apply {
                name = ComponentActivity::class.java.name
                packageName = app.packageName
            }
        shadowOf(app.packageManager).addOrUpdateActivity(activity)
    }
}
