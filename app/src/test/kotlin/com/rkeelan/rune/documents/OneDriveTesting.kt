package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.CountingPool
import com.rkeelan.rune.core.graph.AccessTokens
import com.rkeelan.rune.core.graph.FakeGraph
import com.rkeelan.rune.core.graph.GraphClient
import com.rkeelan.rune.core.graph.GraphEndpoints
import com.rkeelan.rune.core.graph.GraphTimeouts
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.core.graph.RefreshTokenStore
import com.rkeelan.rune.onedrive.OneDriveAccount
import com.rkeelan.rune.shutDownWhenDone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadFactory

/**
 * What the tests of files in OneDrive share: a fake Graph holding Log.md, documents whose private files are in a folder of their
 * own, each opened on a thread of its own, and ways to open a file and wait for it. Each test fails if a thread it started threw,
 * or if anything logged holds a token or a URL.
 */
abstract class OneDriveTesting {
    @get:Rule
    val folder = TemporaryFolder()

    // Rune's own client ID, so that a sign-in made with OneDriveAccount, as renaming needs, is accepted too.
    protected val fake = FakeGraph(clientId = OneDriveAccount.CLIENT_ID)
    protected val refreshTokens = MemoryTokens(fake.signIn())

    // A short read timeout, since on the JDK cancelling a download whose answer has stopped arriving waits for it.
    protected var client = clientAt(fake.endpoints)
    protected val text = "a line of a log kept in OneDrive\n".repeat(10_000)
    protected val logId = fake.addFile(fake.rootId, "Log.md", text.toByteArray())

    protected lateinit var dir: File
    protected lateinit var documents: Documents
    protected lateinit var host: DocumentHost
    protected var free = Long.MAX_VALUE
    protected val main get() = shadowOf(Looper.getMainLooper())

    /** Added to by the threads that open files, as each makes its document's file thread, while [tearDown] may be reading it. */
    protected val pools = CopyOnWriteArrayList<CountingPool>()
    protected val releases = ArrayList<CountDownLatch>()
    protected val opened = ArrayList<Documents>()
    protected val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())
    protected var previousHandler: Thread.UncaughtExceptionHandler? = null

    /** Daemon threads, whose uncaught exceptions fail the test. */
    protected val threads = ThreadFactory { task ->
        Thread(task).apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, e -> uncaught += e }
        }
    }

    @Before
    fun setUp() {
        dir = folder.newFolder()
        // The download's own thread, which the app makes, reports here.
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        documents = threaded(dir)
    }

    @After
    fun tearDown() {
        for (each in opened) {
            for (document in each.open.toList()) {
                each.close(document)
                each.finishClose(document)
            }
        }
        releases.forEach { it.countDown() }
        shutDownWhenDone(pools)
        fake.close()
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        assertEquals(emptyList<Throwable>(), uncaught.toList())
        val logged = ShadowLog.getLogs().joinToString("\n") { it.msg }
        for (part in listOf("://", "access-", "refresh-", "Bearer", "/download/", "/upload/")) assertFalse("The log holds $part", logged.contains(part))
    }

    /** A refresh token kept in memory. */
    protected class MemoryTokens(@Volatile var token: String?) : RefreshTokenStore {
        override fun load(): String? = token

        override fun save(token: String) {
            this.token = token
        }

        override fun wipe() {
            token = null
        }
    }

    protected fun clientAt(endpoints: GraphEndpoints, readMillis: Int = 500) =
        GraphClient(AccessTokens(fake.clientId, refreshTokens, endpoints), endpoints, GraphTimeouts(readMillis = readMillis))

    /** Documents whose private files are in [root], each open on a thread of its own, and each document's work on its file on another. */
    protected fun threaded(root: File): Documents {
        val opens = CountingPool.cached(threads).also { pools += it }
        host = DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), opens) { CountingPool.single(threads).also { pools += it } }
        return Documents(host, Recents(File(root, "recents.json"), CountingPool.single(threads).also { pools += it })).also { opened += it }
    }

    /** Log.md in the fake's drive, whose journal [host] keeps, as the picker gives it. */
    protected fun log(host: DocumentHost = this.host) =
        OneDriveFile(ItemRef(fake.givenDriveId, logId), "Log.md", "OneDrive", { client }, host::journalDirectory) { free }

    protected fun release() = CountDownLatch(1).also(releases::add)

    protected fun isDownload(request: FakeGraph.Recorded) = request.path.startsWith("/download/")

    /** A fetch of the item for its stamp alone, as once the download is whole, rather than for its download URL. */
    protected fun isStampFetch(request: FakeGraph.Recorded) = request.method == "GET" && request.path.startsWith("/v1.0/drives/") && "\$select" in request.query

    protected fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idle()
            Thread.sleep(5)
        }
        main.idle()
    }

    /** What came of an open: its document, or why it failed. */
    protected class Outcome {
        var document: OpenDocument? = null
        var failure: String? = null
    }

    protected fun open(documents: Documents, file: DocumentFile): Outcome {
        val outcome = Outcome()
        documents.open(file, onFailed = { outcome.failure = it }) { outcome.document = it }
        return outcome
    }

    protected fun openAndWait(documents: Documents, file: DocumentFile): OpenDocument {
        val outcome = open(documents, file)
        waitFor("${file.name} to open") { outcome.document != null || outcome.failure != null }
        return checkNotNull(outcome.document) { "${file.name} did not open: ${outcome.failure}" }
    }

    protected fun failureOf(documents: Documents, file: DocumentFile): String {
        val outcome = open(documents, file)
        waitFor("${file.name} to fail") { outcome.document != null || outcome.failure != null }
        assertNull(outcome.document)
        return outcome.failure!!
    }

    protected fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    protected fun type(document: OpenDocument, offset: Long, text: String) {
        document.document.replace(offset, 0, text.toByteArray(), offset)
        document.onEdited(hasSelection = false)
    }

    /** The names of the files in the journal's directory for [key], in [host]'s private files. */
    protected fun files(key: String, host: DocumentHost = this.host): List<String> = host.journalDirectory(key).list().orEmpty().sorted()

    /** The downloads in the journal's directory for [key]. */
    protected fun downloads(key: String): List<String> = files(key).filter { it.startsWith(OneDriveFile.DOWNLOAD_PREFIX) }

    /** A copy of the app's storage as the app being killed now would leave it, for another process to open from. */
    protected fun afterKill(): File {
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        return root
    }
}
