package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.QueuedExecutor
import com.rkeelan.rune.core.Journal
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor

/**
 * Opening a file whose provider is slow, or never answers: Cancel, what happens to what the provider gives afterwards, and the
 * opens, saves, and recent files that an open waiting on its provider must not hold up. Opens run on threads of their own here,
 * as in the app.
 */
@RunWith(RobolectricTestRunner::class)
class OpeningTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var notes: File
    private val main get() = shadowOf(Looper.getMainLooper())

    /** Added to by the threads that open files, as each makes its document's file thread, while [tearDown] may be reading it. */
    private val pools = CopyOnWriteArrayList<ExecutorService>()
    private val slowFiles = ArrayList<SlowFile>()
    private val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())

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
        notes = File(dir, "notes.md").apply { writeText("hello\n") }
    }

    @After
    fun tearDown() {
        slowFiles.forEach { it.answer() }
        // Without an interrupt, as the app shuts down its own threads. A thread just answered can still be waiting in the slow
        // provider, which an interrupt would make throw InterruptedException, as no call to a real provider does.
        pools.forEach { it.shutdown() }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    private fun pool(): ThreadPoolExecutor = (Executors.newCachedThreadPool(threads) as ThreadPoolExecutor).also { pools += it }

    private fun singleThread(): ExecutorService = Executors.newSingleThreadExecutor(threads).also { pools += it }

    private lateinit var opens: ThreadPoolExecutor

    /**
     * Documents whose files are in [root], each open on a thread of its own, and each document's work on its file on another. Files
     * are copied on opening unless [copies] is false.
     */
    private fun documents(root: File = dir, copies: Boolean = true, fileThread: (String) -> ExecutorService = { singleThread() }): Documents {
        opens = pool()
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), opens, fileThread)
        if (!copies) host.copyLimit = 0
        return Documents(host, Recents(File(root, "recents.json"), singleThread()))
    }

    private fun slow(file: File, hangOpen: Boolean = true, hangReads: Boolean = false, honoursCancel: Boolean = false) =
        SlowFile(file, hangOpen, hangReads, honoursCancel).also { slowFiles += it }

    /** Waits for [condition], which a background thread makes true, running the main thread meanwhile. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idle()
            Thread.sleep(5)
        }
        main.idle()
    }

    /** Opens [file] in [documents], waiting until it is listed. */
    private fun openAndWait(documents: Documents, file: DocumentFile): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(file) { opened = it }
        waitFor("${file.name} to open") { opened != null }
        return opened!!
    }

    private fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    private fun type(document: OpenDocument, offset: Long, text: String) {
        document.document.replace(offset, 0, text.toByteArray(), offset)
        document.onEdited(hasSelection = false)
    }

    private fun flush(document: OpenDocument) {
        document.flushJournal()
        waitFor("the journal to be flushed") { Journal.exists(document.document.journal!!.directory) }
        document.document.journal!!.flushInBackground().get()
    }

    private fun journalDirectory(root: File, file: DocumentFile) =
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), pool()) { singleThread() }.journalDirectory(file.key)

    @Test
    fun `an open whose provider never answers can be cancelled, and Home says so`() {
        val documents = documents()
        documents.open(slow(File(dir, "Log.md").apply { writeText("log\n") })) {}
        main.idle()
        assertNotNull(documents.openingSince)

        documents.cancelOpening()
        assertNull(documents.openingSince)
        assertTrue(documents.error.orEmpty(), documents.error.orEmpty().startsWith("Opening cancelled after "))
    }

    @Test
    fun `a file its provider gives after its open was cancelled is closed unseen`() {
        val documents = documents()
        val log = slow(File(dir, "Log.md").apply { writeText("log\n") })
        var opened: OpenDocument? = null
        documents.open(log) { opened = it }
        main.idle()
        documents.cancelOpening()
        val cancelled = documents.error

        log.answer()
        waitFor("the late file to be closed") { log.sources.singleOrNull()?.closed == true }
        waitFor("the open to finish") { opens.activeCount == 0 }
        assertNull(opened)
        assertTrue(documents.open.isEmpty())
        assertEquals(cancelled, documents.error)
    }

    @Test
    fun `a file whose open was cancelled can be opened again, and is listed once`() {
        // A copy would close the file the listed document reads as well, once it became the original.
        val documents = documents(copies = false)
        val log = slow(File(dir, "Log.md").apply { writeText("log\n") })
        documents.open(log) {}
        main.idle()
        documents.cancelOpening()
        var opened: OpenDocument? = null
        documents.open(log) { opened = it }
        assertNotNull("opening again starts afresh", documents.openingSince)

        log.answer()
        waitFor("the second open") { opened != null }
        waitFor("the first open's file to be closed") { log.sources.size == 2 && log.sources.count { it.closed } == 1 }
        assertEquals(listOf(log.key), documents.open.map { it.key })
        assertNull(documents.openingSince)
    }

    @Test
    fun `a provider that gives up when the open is cancelled leaves Home saying it was cancelled`() {
        val documents = documents()
        val log = slow(File(dir, "Log.md").apply { writeText("log\n") }, honoursCancel = true)
        documents.open(log) {}
        main.idle()
        documents.cancelOpening()
        val cancelled = documents.error

        waitFor("the provider to give up") { log.gaveUp }
        waitFor("the open to finish") { opens.activeCount == 0 }
        assertEquals(cancelled, documents.error)
        assertTrue(documents.open.isEmpty())
    }

    @Test
    fun `while an open waits on its provider, another file opens, a document saves, and the recent files are written`() {
        val documents = documents()
        val saved = openAndWait(documents, PathFile(notes))
        type(saved, 5, " world")
        documents.open(slow(File(dir, "Log.md").apply { writeText("log\n") })) {}

        val other = openAndWait(documents, PathFile(File(dir, "other.md").apply { writeText("other\n") }))
        assertEquals("other\n", text(other))

        saved.save()
        waitFor("the save") { saved.saveState == SaveState.Idle && notes.readText() == "hello world\n" }

        val recents = File(dir, "recents.json")
        waitFor("the recent files to be written") { recents.exists() && recents.readText().contains("other.md") }
        assertNotNull("Log.md is still opening", documents.openingSince)
    }

    @Test
    fun `an open is never timed out, so a slow provider's file still opens`() {
        val documents = documents()
        val log = slow(File(dir, "Log.md").apply { writeText("log\n") })
        var opened: OpenDocument? = null
        documents.open(log) { opened = it }
        main.idleFor(Duration.ofMinutes(10))
        assertNotNull(documents.openingSince)
        assertNull(opened)

        log.answer()
        waitFor("the open") { opened != null }
        assertNull(documents.openingSince)
        assertNull(documents.error)
        assertEquals("log\n", text(opened!!))
    }

    @Test
    fun `an open cancelled after it replayed the file's journal leaves the journal for the next open`() {
        // Not copied on opening, so that replaying the journal reads the file.
        val before = documents(copies = false)
        val edited = openAndWait(before, slow(notes, hangOpen = false))
        type(edited, 5, " world")
        flush(edited)
        // The app's storage as the app being killed now would leave it.
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))

        val documents = documents(root, copies = false)
        val hanging = slow(notes, hangOpen = false, hangReads = true)
        documents.open(hanging) {}
        waitFor("the open to read the file") { hanging.waitingReads.get() > 0 }
        documents.cancelOpening()
        hanging.answer()
        waitFor("the open to close what it opened") { hanging.sources.singleOrNull()?.closed == true }
        waitFor("the open to finish") { opens.activeCount == 0 }
        assertTrue(documents.open.isEmpty())
        val directory = journalDirectory(root, hanging)
        assertTrue("the journal is where it was", Journal.exists(directory.toPath()))
        assertEquals("no journal was set aside", listOf(directory.name), File(root, "private").list()!!.toList())

        val again = openAndWait(documents, slow(notes, hangOpen = false))
        assertEquals("hello world\n", text(again))
        assertTrue(again.dirty)
    }

    @Test
    fun `a restored document whose open is cancelled stays listed, with its journal`() {
        // Not copied on opening, so that replaying the journal reads the file.
        val before = documents(copies = false)
        val edited = openAndWait(before, slow(notes, hangOpen = false))
        type(edited, 5, " world")
        flush(edited)
        // The app's storage as the app being killed now would leave it.
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))

        val documents = documents(root)
        waitFor("the journal to be found") { documents.restored.isNotEmpty() }
        val hanging = slow(notes)
        documents.open(hanging) {}
        main.idle()
        documents.cancelOpening()
        hanging.answer()
        waitFor("the open to close what it opened") { hanging.sources.singleOrNull()?.closed == true }
        waitFor("the open to finish") { opens.activeCount == 0 }
        assertEquals(listOf(hanging.key), documents.restored.map { it.key })
        assertTrue(Journal.exists(journalDirectory(root, hanging).toPath()))

        val again = openAndWait(documents, slow(notes, hangOpen = false))
        assertEquals("hello world\n", text(again))
        assertTrue(documents.restored.isEmpty())
    }

    @Test
    fun `a restored document whose journal records a copy opens without asking its provider for the file, which may never answer`() {
        val before = documents()
        val edited = openAndWait(before, slow(notes, hangOpen = false))
        waitFor("the copy") { !edited.readsFile }
        type(edited, 5, " world")
        flush(edited)
        // The app's storage as the app being killed now would leave it.
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))

        val documents = documents(root)
        waitFor("the journal to be found") { documents.restored.isNotEmpty() }
        val hanging = slow(notes).apply { hangStamps = true }
        val reopened = openAndWait(documents, hanging)
        assertEquals("hello world\n", text(reopened))
        assertTrue(reopened.dirty)
        assertFalse(reopened.readsFile)
        assertTrue("the provider was not asked for the file", hanging.sources.isEmpty())
        assertTrue(documents.restored.isEmpty())
        waitFor("the file's stamp to be asked for once the document is listed") { hanging.waitingStamps.get() == 1 }
    }

    @Test
    fun `opening a file just closed waits for its journal to be deleted`() {
        val files = QueuedExecutor()
        val documents = documents(fileThread = { files })
        val closed = openAndWait(documents, PathFile(notes))
        type(closed, 5, " world")
        flush(closed)
        documents.close(closed)
        documents.finishClose(closed)

        var reopened: OpenDocument? = null
        documents.open(PathFile(notes)) { reopened = it }
        Thread.sleep(100)
        main.idle()
        assertNull("the open waits while the journal is still to be deleted", reopened)

        // Deletes the journal, as the closed document's thread does once any save of its has stopped.
        files.runAll()
        waitFor("the open") { reopened != null }
        assertEquals("hello\n", text(reopened!!))
        assertFalse(reopened.dirty)
    }
}
