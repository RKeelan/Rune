package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.core.graph.AccessTokens
import com.rkeelan.rune.core.graph.DownloadStoppedException
import com.rkeelan.rune.core.graph.FakeGraph
import com.rkeelan.rune.core.graph.GraphClient
import com.rkeelan.rune.core.graph.GraphEndpoints
import com.rkeelan.rune.core.graph.GraphTimeouts
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.core.graph.OneDriveKey
import com.rkeelan.rune.core.graph.RefreshTokenStore
import com.rkeelan.rune.editorStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * Opening a file in OneDrive, against the fake Graph: the editor showing once the file's first page has arrived, the download
 * becoming the document's original once whole, and replaying without the network; a file changed on OneDrive meanwhile; a file
 * that stops arriving, or cannot be opened at all, saying why; Cancel and closing the document stopping the download; saving
 * refused; and a journal made before the file had arrived replaying onto it again. Nothing logged holds a token or a URL.
 */
@RunWith(RobolectricTestRunner::class)
class OneDriveOpeningTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val fake = FakeGraph()
    private val refreshTokens = MemoryTokens(fake.signIn())

    // A short read timeout, since on the JDK cancelling a download whose answer has stopped arriving waits for it.
    private var client = clientAt(fake.endpoints)
    private val text = "a line of a log kept in OneDrive\n".repeat(10_000)
    private val logId = fake.addFile(fake.rootId, "Log.md", text.toByteArray())

    private lateinit var dir: File
    private lateinit var documents: Documents
    private lateinit var host: DocumentHost
    private var free = Long.MAX_VALUE
    private val main get() = shadowOf(Looper.getMainLooper())

    /** Added to by the threads that open files, as each makes its document's file thread, while [tearDown] may be reading it. */
    private val pools = CopyOnWriteArrayList<ExecutorService>()
    private val releases = ArrayList<CountDownLatch>()
    private val opened = ArrayList<Documents>()
    private val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    /** Daemon threads, whose uncaught exceptions fail the test. */
    private val threads = ThreadFactory { task ->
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
        // Without an interrupt, as the app shuts down its own threads.
        pools.forEach { it.shutdown() }
        fake.close()
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        assertEquals(emptyList<Throwable>(), uncaught.toList())
        val logged = ShadowLog.getLogs().joinToString("\n") { it.msg }
        for (part in listOf("://", "access-", "refresh-", "Bearer", "/download/")) assertFalse("The log holds $part", logged.contains(part))
    }

    /** A refresh token kept in memory. */
    private class MemoryTokens(@Volatile var token: String?) : RefreshTokenStore {
        override fun load(): String? = token

        override fun save(token: String) {
            this.token = token
        }

        override fun wipe() {
            token = null
        }
    }

    private fun clientAt(endpoints: GraphEndpoints) =
        GraphClient(AccessTokens(fake.clientId, refreshTokens, endpoints), endpoints, GraphTimeouts(readMillis = 500))

    /** Documents whose private files are in [root], each open on a thread of its own, and each document's work on its file on another. */
    private fun threaded(root: File): Documents {
        val opens = Executors.newCachedThreadPool(threads).also { pools += it }
        host = DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), opens) { Executors.newSingleThreadExecutor(threads).also { pools += it } }
        return Documents(host, Recents(File(root, "recents.json"), Executors.newSingleThreadExecutor(threads).also { pools += it })).also { opened += it }
    }

    /** Log.md in the fake's drive, whose journal [host] keeps, as the picker gives it. */
    private fun log(host: DocumentHost = this.host) =
        OneDriveFile(ItemRef(fake.givenDriveId, logId), "Log.md", "OneDrive", { client }, host::journalDirectory) { free }

    private fun release() = CountDownLatch(1).also(releases::add)

    private fun isDownload(request: FakeGraph.Recorded) = request.path.startsWith("/download/")

    /** A fetch of the item for its stamp alone, as once the download is whole, rather than for its download URL. */
    private fun isStampFetch(request: FakeGraph.Recorded) =
        request.method == "GET" && request.path.startsWith("/v1.0/drives/") && request.query["\$select"]?.contains("downloadUrl") == false

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idle()
            Thread.sleep(5)
        }
        main.idle()
    }

    /** What came of an open: its document, or why it failed. */
    private class Outcome {
        var document: OpenDocument? = null
        var failure: String? = null
    }

    private fun open(documents: Documents, file: DocumentFile): Outcome {
        val outcome = Outcome()
        documents.open(file, onFailed = { outcome.failure = it }) { outcome.document = it }
        return outcome
    }

    private fun openAndWait(documents: Documents, file: DocumentFile): OpenDocument {
        val outcome = open(documents, file)
        waitFor("${file.name} to open") { outcome.document != null || outcome.failure != null }
        return checkNotNull(outcome.document) { "${file.name} did not open: ${outcome.failure}" }
    }

    private fun failureOf(documents: Documents, file: DocumentFile): String {
        val outcome = open(documents, file)
        waitFor("${file.name} to fail") { outcome.document != null || outcome.failure != null }
        assertNull(outcome.document)
        return outcome.failure!!
    }

    private fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    private fun type(document: OpenDocument, offset: Long, text: String) {
        document.document.replace(offset, 0, text.toByteArray(), offset)
        document.onEdited(hasSelection = false)
    }

    /** The names of the files in the journal's directory for [key], in [host]'s private files. */
    private fun files(key: String, host: DocumentHost = this.host): List<String> = host.journalDirectory(key).list().orEmpty().sorted()

    /** The downloads in the journal's directory for [key]. */
    private fun downloads(key: String): List<String> = files(key).filter { it.startsWith(OneDriveFile.DOWNLOAD_PREFIX) }

    /** A copy of the app's storage as the app being killed now would leave it, for another process to open from. */
    private fun afterKill(): File {
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        return root
    }

    @Test
    fun `a file opens once its first page has arrived, and once whole becomes its original, which replays offline`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        val file = log()
        val document = openAndWait(documents, file)
        assertTrue("it opened before the rest arrived", document.readsFile)
        assertEquals(1, downloads(file.key).size)
        assertEquals("OneDrive", document.location)
        type(document, 0, "# Today\n")

        release.countDown()
        waitFor("the download to become the original") { !document.readsFile }
        assertEquals(emptyList<String>(), downloads(file.key))
        assertEquals(1, files(file.key).count { it.startsWith("original-copy-") })
        assertFalse(document.fileChanged)
        assertEquals("# Today\n$text", text(document))
        document.document.journal!!.flush()

        // Another process, offline, replays the journal from the download alone.
        val root = afterKill()
        fake.close()
        val again = threaded(root)
        val reopened = openAndWait(again, log())
        assertFalse(reopened.readsFile)
        assertEquals("# Today\n$text", text(reopened))
        assertTrue(reopened.dirty)
    }

    @Test
    fun `a file changed on OneDrive by the time it has arrived shows the version it opened, and says it has changed`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Stall(release), matches = { isStampFetch(it) && fake.requests.any(::isDownload) })
        val document = openAndWait(documents, log())
        fake.awaitStall()
        fake.write(logId, "changed elsewhere\n".toByteArray())
        release.countDown()

        waitFor("the download to become the original") { !document.readsFile }
        assertTrue(document.fileChanged)
        assertFalse(document.changedOnDisk)
        assertEquals(text, text(document))
        assertEquals("on OneDrive", document.file.changedWhere)
    }

    @Test
    fun `a file that stops arriving once the editor shows it keeps what arrived, and says why, with its edits kept`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        fake.delete(logId)
        release.countDown()

        waitFor("the download to stop") { document.arrivalStopped != null }
        assertEquals("Deleted from OneDrive; only part arrived. Edits kept.", document.arrivalStopped)
        // Without the line count, which never reaches the end of a file that stopped arriving.
        assertEquals("Deleted from OneDrive; only part arrived. Edits kept.", editorStatus(document))
        assertTrue(document.changedOnDisk)
        assertTrue(document.readsFile)
        assertTrue(document.dirty)
        assertEquals("# Today\na line", String(document.document.tree.bytes(0, 14)))
        assertTrue(files(document.key).none { it.startsWith("original-copy-") })
    }

    @Test
    fun `the line under the name gives the lines after its state while the file arrives`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val document = openAndWait(documents, log())
        assertEquals("OneDrive · Counting lines, 0%", editorStatus(document))
    }

    @Test
    fun `a change on OneDrive found while the file arrives is left to its download to find`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        val document = openAndWait(documents, log())
        fake.write(logId, "changed elsewhere\n".toByteArray())
        documents.checkForChanges()
        Thread.sleep(200)
        main.idle()
        assertFalse("returning to the foreground does not stop the download", document.changedOnDisk)

        release.countDown()
        waitFor("the download to stop") { document.arrivalStopped != null }
        assertEquals("Changed on OneDrive; only part arrived. Edits kept.", document.arrivalStopped)
    }

    @Test
    fun `each reason a file stops arriving has words of its own, and a cancelled one has none`() {
        val expected =
            mapOf(
                DownloadStoppedException.Reason.CHANGED to "Changed on OneDrive; only part arrived. Edits kept.",
                DownloadStoppedException.Reason.DELETED to "Deleted from OneDrive; only part arrived. Edits kept.",
                DownloadStoppedException.Reason.SIGN_IN_NEEDED to "Sign-in expired; only part arrived. Edits kept.",
                DownloadStoppedException.Reason.STORAGE_FAILED to "Phone full; only part arrived. Edits kept.",
                DownloadStoppedException.Reason.FAILED to "OneDrive refused the rest. Edits kept.",
            )
        for ((reason, message) in expected) assertEquals(message, OneDriveFile.stoppedMessage(reason))
        assertNull(OneDriveFile.stoppedMessage(DownloadStoppedException.Reason.CANCELLED))
    }

    @Test
    fun `Cancel before the first page has arrived stops the download and deletes what arrived`() {
        fake.fail(FakeGraph.Fault.Cut(10_000, release()), matches = ::isDownload)
        val file = log()
        val outcome = open(documents, file)
        fake.awaitStall()
        assertEquals(1, downloads(file.key).size)
        documents.cancelOpening(file.key)

        waitFor("what arrived to be deleted") { downloads(file.key).isEmpty() }
        Thread.sleep(200)
        main.idle()
        assertNull(outcome.document)
        assertNull("whoever cancelled says so", outcome.failure)
        assertNull(documents.error)
        assertTrue(documents.open.isEmpty())
    }

    @Test
    fun `closing a document while its file arrives stops the download and deletes it with the journal`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        documents.close(document)
        documents.finishClose(document)
        val directory = host.journalDirectory(document.key)
        // On Windows, which the tests may run on, a directory cannot be deleted while the download holds a file in it open.
        waitFor("the journal and the download to be deleted") { directory.listFiles().isNullOrEmpty() }
        val downloads = fake.requests.count(::isDownload)
        Thread.sleep(700)
        assertEquals("the download is not resumed", downloads, fake.requests.count(::isDownload))
    }

    @Test
    fun `saving a file in OneDrive is refused at once, and its edits are kept`() {
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        document.save()
        assertEquals(SaveState.Failed("Rune can't save to OneDrive yet. Your edits are kept."), document.saveState)
        assertTrue(document.dirty)
        main.idle()
        assertEquals(text, String(fake.item(logId)!!.content))
    }

    @Test
    fun `a file with no room for it does not open, and leaves nothing behind`() {
        free = 1000
        val file = log()
        assertEquals("Not enough space to open Log.md: it needs 322.3 KB free", failureOf(documents, file))
        assertFalse(host.journalDirectory(file.key).exists())
        assertTrue(fake.requests.none(::isDownload))
    }

    @Test
    fun `a file that cannot be reached, is gone, needs a sign-in, or is refused says so`() {
        client = clientAt(GraphEndpoints("http://127.0.0.1:9", "http://127.0.0.1:9"))
        assertEquals("Log.md can't be opened while offline", failureOf(documents, log()))

        client = clientAt(fake.endpoints)
        fake.fail(FakeGraph.Fault.Status(403)) { it.path.startsWith("/v1.0/") }
        assertEquals("OneDrive couldn't open Log.md", failureOf(documents, log()))

        refreshTokens.token = null
        client = clientAt(fake.endpoints)
        assertEquals("Sign in again to open Log.md", failureOf(documents, log()))

        refreshTokens.token = fake.signIn()
        client = clientAt(fake.endpoints)
        fake.delete(logId)
        assertEquals("Log.md is no longer in OneDrive", failureOf(documents, log()))
        assertEquals(emptyList<String>(), files(log().key))
    }

    @Test
    fun `nothing the download throws escapes its thread`() {
        val file = OneDriveFile(ItemRef(fake.givenDriveId, logId), "Log.md", "OneDrive", { error("no Graph") }, host::journalDirectory)
        assertEquals("OneDrive couldn't open Log.md", failureOf(documents, file))
    }

    @Test
    fun `a journal made before the file had arrived downloads it again, and replays onto it as it now is if it has changed`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        document.document.journal!!.flush()
        val unchanged = afterKill()
        val changed = afterKill()

        val again = threaded(unchanged)
        again.awaitRestored(5_000)
        assertEquals(listOf(document.key), again.restored.map { it.key })
        assertEquals("an unfinished download is deleted as the app starts", emptyList<String>(), downloads(document.key))
        val replayed = openAndWait(again, log())
        assertEquals("# Today\n$text", text(replayed))
        assertFalse(replayed.suspect)

        fake.write(logId, "changed elsewhere\n".toByteArray())
        val onto = openAndWait(threaded(changed), log())
        assertEquals("# Today\nchanged elsewhere\n", text(onto))
        assertTrue(onto.suspect)
    }

    @Test
    fun `a restored document whose file cannot be opened says that its edits are kept`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        document.document.journal!!.flush()
        val root = afterKill()
        fake.delete(logId)

        val again = threaded(root)
        again.awaitRestored(5_000)
        assertEquals(listOf(document.key), again.restored.map { it.key })
        // A journal made before the download was recorded needs the file. From Home, which shows what failed.
        var shown: OpenDocument? = null
        again.open(log()) { shown = it }
        waitFor("the open to fail") { again.error != null }
        assertNull(shown)
        assertEquals("Log.md is no longer in OneDrive. Its edits are kept.", again.error)
    }

    @Test
    fun `the recent files keep Graph's own IDs, by which the file reopens from Home`() {
        val recents = Recents(File(dir, "recents.json"), InlineExecutor())
        recents.opened(OneDriveFile(ItemRef(fake.givenDriveId, logId), "Log.md", "OneDrive › Notes", { client }, host::journalDirectory))
        val recent = Recents(File(dir, "recents.json"), InlineExecutor()).files.single()
        assertEquals(ItemRef(fake.givenDriveId, logId), recent.ref)

        val file = OneDriveFile.of(recent.key, recent, { client }, host::journalDirectory)
        assertEquals(ItemRef(fake.givenDriveId, logId), file.ref)
        assertEquals("Log.md", file.name)
        assertEquals("OneDrive › Notes", file.location)

        // A key no recent file remembers is reached by the IDs it holds.
        val bare = OneDriveFile.of(recent.key, null, { client }, host::journalDirectory)
        assertEquals(OneDriveKey.refOf(recent.key), bare.ref)
        assertEquals(OneDriveFile.STAND_IN_NAME, bare.name)
        assertEquals("OneDrive", bare.location)
    }
}
