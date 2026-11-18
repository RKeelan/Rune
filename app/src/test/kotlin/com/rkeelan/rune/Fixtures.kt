package com.rkeelan.rune

import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.graph.GraphEndpoints
import com.rkeelan.rune.core.graph.TokenKey
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.TabsRecord
import com.rkeelan.rune.onedrive.OneDriveAccount
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.BlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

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

/**
 * A pool of threads, made as [java.util.concurrent.Executors] makes them, that counts the tasks it has been given and not yet
 * finished, so that a test's teardown can wait for them ([shutDownWhenDone]).
 */
class CountingPool private constructor(threads: Int, maxThreads: Int, keepAliveSeconds: Long, queue: BlockingQueue<Runnable>, factory: ThreadFactory) :
    ThreadPoolExecutor(threads, maxThreads, keepAliveSeconds, TimeUnit.SECONDS, queue, factory) {
    private val unfinished = AtomicInteger()

    /** Whether every task given to the pool has finished, including whatever it posted to the main thread on the way. */
    val isDone: Boolean get() = unfinished.get() == 0

    override fun execute(command: Runnable) {
        unfinished.incrementAndGet()
        try {
            super.execute {
                try {
                    command.run()
                } finally {
                    unfinished.decrementAndGet()
                }
            }
        } catch (e: RejectedExecutionException) {
            unfinished.decrementAndGet()
            throw e
        }
    }

    companion object {
        /** A thread for each task, reused once idle, as `Executors.newCachedThreadPool` makes. */
        fun cached(factory: ThreadFactory) = CountingPool(0, Int.MAX_VALUE, 60, SynchronousQueue(), factory)

        /** One thread, which runs the tasks in order, as `Executors.newSingleThreadExecutor` makes. */
        fun single(factory: ThreadFactory) = CountingPool(1, 1, 0, LinkedBlockingQueue(), factory)
    }
}

/**
 * Waits for the tasks given to [pools] to finish, running the main thread meanwhile, since what they post there can give the pools
 * more, and then shuts the pools down, without an interrupt, as the app shuts down its own threads. A test's teardown calls it once
 * whatever its threads wait on has been answered. A task still going when its test ends, as a copy made on opening can be, would
 * otherwise post to the main thread during the next test, which would run it against pools already shut down.
 */
fun shutDownWhenDone(pools: Collection<CountingPool>) {
    val main = shadowOf(Looper.getMainLooper())
    val deadline = System.nanoTime() + 5_000_000_000
    try {
        while (true) {
            main.idle()
            // A task posts before it counts as finished, so once every pool is done, the main thread holds all they posted.
            if (pools.all { it.isDone } && main.isIdle) return
            check(System.nanoTime() < deadline) { "Timed out waiting for the test's threads to finish" }
            Thread.sleep(1)
        }
    } finally {
        pools.forEach { it.shutdown() }
    }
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

/** The choices made in Settings, kept in [dir] and written on the calling thread, which hands the theme to [applyTheme]. */
fun testPreferences(dir: File, applyTheme: (Theme) -> Unit = {}) = Preferences(File(dir, "preferences.json"), InlineExecutor(), applyTheme)

/**
 * Documents whose files are in [dir], opened, copied, and saved on the calling thread, with what the main thread runs left to the
 * test. Files up to [copyLimit] bytes are copied on opening. With [recordTabs], the tabs are kept in `tabs.json` in [dir], as the
 * app keeps them.
 */
fun testDocuments(dir: File, copyLimit: Long = DocumentHost.DEFAULT_COPY_LIMIT, recordTabs: Boolean = false): Documents {
    val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { InlineExecutor() }
    host.copyLimit = copyLimit
    val record = if (recordTabs) TabsRecord(File(dir, "tabs.json"), InlineExecutor()) else null
    return Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()), record)
}

/**
 * Writes [text] over [file] in place, from its start, as another app changing a file a document still reads, without truncating it
 * first. [File.writeText] truncates the file to nothing before it writes, and a document's own threads, such as the one that indexes
 * its lines, can read the file inside that moment under load, find it shorter than when it was opened, and stop reading it, which is
 * a different case from the one a test of a change that keeps every read working means to set up. The file is never shorter than
 * it was, so [text] must be at least as long as the file.
 */
fun overwrite(file: File, text: String) {
    val bytes = text.toByteArray()
    require(bytes.size >= file.length()) { "Overwriting ${file.name} with ${bytes.size} bytes would leave its end as it was" }
    RandomAccessFile(file, "rw").use { it.write(bytes) }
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

/** An AES key made in software, as the Android Keystore would make one, which Robolectric lacks. */
class SoftwareKey : TokenKey {
    var current: SecretKey? = null

    override fun key(): SecretKey = current ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { current = it }

    override fun delete() {
        current = null
    }
}

/** Where nothing answers, so that a call to Graph or the token endpoint fails at once, offline. */
val NOWHERE = GraphEndpoints("http://127.0.0.1:9", "http://127.0.0.1:9")

/** The dev flavour's sign-in redirect, which the tests' build has. */
const val REDIRECT = "${BuildConfig.APPLICATION_ID}://auth"

/**
 * The sign-in to OneDrive, with its refresh token and the picker's listings in [dir] under [key], and Graph and the token endpoint
 * at [endpoints]. It redeems codes and reads and writes the listings on the calling thread, lists folders on [calls], and leaves
 * what the main thread runs to the test.
 */
fun testOneDrive(
    dir: File,
    endpoints: GraphEndpoints = NOWHERE,
    key: TokenKey = SoftwareKey(),
    name: String = "OneDrive",
    calls: Executor = InlineExecutor(),
    files: Executor = InlineExecutor(),
) = OneDriveAccount(
    File(dir, "onedrive/refresh-token"),
    key,
    REDIRECT,
    endpoints,
    InlineExecutor(),
    Handler(Looper.getMainLooper()),
    name,
    files = files,
    calls = calls,
)

/** Rune's file picker over [navigation] and [oneDrive], for a test that never taps a file in OneDrive: one tapped fails it. */
fun testPicker(navigation: Navigation, documents: Documents, oneDrive: OneDriveAccount) =
    Picker(navigation, Picker.FileOpener(documents) { item, _ -> throw AssertionError("${item.name} was tapped") }) { oneDrive }
