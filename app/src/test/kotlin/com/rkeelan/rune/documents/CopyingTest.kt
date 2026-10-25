package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.MemorySource
import com.rkeelan.rune.QueuedExecutor
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor

/**
 * Copying a file into Rune's storage on opening, so that its journal never depends on the file: the copy becoming the original,
 * edits made before and after it surviving the app being killed, and the copy being abandoned when the file changes during it, or
 * a save or closing the document cancels it.
 */
@RunWith(RobolectricTestRunner::class)
class CopyingTest {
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
        // Without an interrupt, as the app shuts down its own threads.
        pools.forEach { it.shutdown() }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    private lateinit var opens: ThreadPoolExecutor

    /** Documents whose files are in [dir], each open and copy on a thread of its own, and each document's work on its file on another. */
    private fun threaded(): Documents {
        opens = (Executors.newCachedThreadPool(threads) as ThreadPoolExecutor).also { pools += it }
        val host =
            DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), opens) { Executors.newSingleThreadExecutor(threads).also { pools += it } }
        return Documents(host, Recents(File(dir, "recents.json"), Executors.newSingleThreadExecutor(threads).also { pools += it }))
    }

    /** Documents whose opens, copies, and work on their files wait in [io] until the test runs them. */
    private fun queued(io: QueuedExecutor): Documents {
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), io) { io }
        return Documents(host, Recents(File(dir, "recents.json"), io))
    }

    /** A file of several pages, so that copying it reads the file beyond the page the editor's first screen read. */
    private fun largeFile(): File = File(dir, "large.md").apply { writeText("# Large\n" + "a line of text\n".repeat(20_000)) }

    /**
     * [file] as a slow provider gives it: it opens at once, and the editor's first screen is read at once, but every read beyond the
     * first page waits for [SlowFile.answer].
     */
    private fun slowReads(file: File) = SlowFile(file, hangOpen = false, hangReads = true, hangReadsFrom = 64 * 1024).also { slowFiles += it }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idle()
            Thread.sleep(5)
        }
        main.idle()
    }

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

    /** The copies in the journal's directory for [key]. */
    private fun copies(key: String, root: File = dir): List<File> =
        journalDirectory(key, root).listFiles().orEmpty().filter { it.name.startsWith("original-copy-") }

    private fun journalDirectory(key: String, root: File = dir) =
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), QueuedExecutor()) { QueuedExecutor() }.journalDirectory(key)

    /** A copy of the app's storage as the app being killed now would leave it, for another process to open from. */
    private fun afterKill(): File {
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        return root
    }

    /** Opens [notes] in documents made from [root], as a new process would after a kill. */
    private fun reopen(root: File, copyLimit: Long = DocumentHost.DEFAULT_COPY_LIMIT): Pair<Documents, OpenDocument> {
        val documents = testDocuments(root, copyLimit)
        var opened: OpenDocument? = null
        documents.open(PathFile(notes)) { opened = it }
        main.idle()
        return documents to checkNotNull(opened) { "notes.md did not open" }
    }

    @Test
    fun `a file within the limit is copied once it is listed, and the document reads the copy from then on`() {
        val documents = testDocuments(dir)
        val document = openFile(documents, dir, "notes.md", "hello\n")
        assertFalse(document.readsFile)
        val copy = copies(document.key).single()
        assertArrayEquals(notes.readBytes(), copy.readBytes())

        type(document, 5, " world")
        assertEquals("hello world\n", text(document))
    }

    @Test
    fun `a file over the limit is not copied, and the document reads the file`() {
        val document = openFile(testDocuments(dir, copyLimit = 5), dir, "notes.md", "hello\n")
        assertTrue(document.readsFile)
        assertEquals(emptyList<File>(), copies(document.key))
    }

    @Test
    fun `edits made before and after the copy come back after a kill, whatever has happened to the file`() {
        val io = QueuedExecutor()
        val documents = queued(io)
        documents.open(PathFile(notes)) {}
        // Opens the file and lists it, which starts the copy.
        io.runAll()
        main.idle()
        val document = documents.open.single()
        assertTrue(document.readsFile)
        type(document, 5, " world")
        document.document.journal!!.flush()

        // Copies the file, and makes the copy the original.
        io.runAll()
        main.idle()
        assertFalse(document.readsFile)
        type(document, 11, "!")
        document.document.journal!!.flush()
        notes.writeText("changed elsewhere\n")

        val (after, again) = reopen(afterKill())
        assertNull(after.error)
        assertEquals("hello world!\n", text(again))
        assertTrue(again.dirty)
        assertFalse("it reads the copy, so it is not copied again", again.readsFile)
        assertTrue("it says the file has changed", again.fileChanged)
        while (again.document.canUndo) again.document.undo(0)
        assertEquals("the copy holds the bytes the first edit was made against", "hello\n", text(again))
    }

    @Test
    fun `a copy unfinished when the app is killed is deleted, and the journal replays against the file`() {
        val io = QueuedExecutor()
        val documents = queued(io)
        documents.open(PathFile(notes)) {}
        io.runAll()
        main.idle()
        val document = documents.open.single()
        type(document, 5, " world")
        document.document.journal!!.flush()
        val root = afterKill()
        // What a copy part way through leaves.
        File(journalDirectory(document.key, root), "original-copy-99").writeText("hel")

        val (after, again) = reopen(root, copyLimit = 0)
        assertNull(after.error)
        assertEquals("hello world\n", text(again))
        assertTrue(again.readsFile)
        assertEquals(emptyList<File>(), copies(again.key, root))
    }

    @Test
    fun `a journal whose copy is missing is kept and listed in place of its document, and the file then opens without it`() {
        val documents = testDocuments(dir)
        val document = openFile(documents, dir, "notes.md", "hello\n")
        type(document, 5, " world")
        document.document.journal!!.flush()
        val root = afterKill()
        copies(document.key, root).single().delete()

        // The journal needs no file, so the file is not opened to open without it.
        val after = testDocuments(root)
        main.idle()
        assertEquals(listOf(notes.path), after.restored.map { it.key })
        var opened: OpenDocument? = null
        after.open(PathFile(notes)) { opened = it }
        main.idle()
        assertNull(opened)
        assertTrue(after.error.orEmpty(), after.error.orEmpty().startsWith("Could not reopen notes.md with its unsaved edits: "))
        assertTrue(after.restored.isEmpty())
        val kept = File(root, "private").listFiles().orEmpty().filter { it.name.startsWith(journalDirectory(document.key, root).name + "-kept-") }
        assertTrue("the edits are kept", Journal.exists(kept.single().toPath()))
        assertEquals(listOf(kept.single()), after.kept.map { it.directory })

        after.open(PathFile(notes)) { opened = it }
        main.idle()
        assertEquals("hello\n", text(opened!!))
    }

    @Test
    fun `a file that changes while it is copied is not copied, and Rune stops reading it`() {
        val documents = threaded()
        val large = slowReads(largeFile())
        val document = openAndWait(documents, large)
        waitFor("the copy to read the file") { large.waitingReads.get() > 0 }
        File(dir, "large.md").appendText("added elsewhere\n")
        large.answer()

        waitFor("the copy to finish") { document.changedOnDisk && opens.activeCount == 0 }
        assertTrue(document.readsFile)
        assertEquals(emptyList<File>(), copies(document.key))
    }

    @Test
    fun `closing a document while its file is copied deletes what the copy wrote`() {
        val documents = threaded()
        val large = slowReads(largeFile())
        val document = openAndWait(documents, large)
        waitFor("the copy to read the file") { large.waitingReads.get() > 0 }
        documents.close(document)
        documents.finishClose(document)
        val directory = journalDirectory(large.key)
        waitFor("the journal to be deleted") { !File(directory, "log").exists() }

        large.answer()
        // On Windows, which the tests may run on, a directory cannot be deleted while the copy holds a file in it open.
        waitFor("the copy to stop, leaving nothing behind") { opens.activeCount == 0 && directory.listFiles().isNullOrEmpty() }
    }

    @Test
    fun `a copy whose provider fails when asked for the file's stamp is discarded, and the document goes on reading the file`() {
        val documents = threaded()
        val large = slowReads(largeFile())
        val document = openAndWait(documents, large)
        waitFor("the copy to read the file") { large.waitingReads.get() > 0 }
        large.failStamps = true
        large.answer()

        waitFor("the copy to stop") { opens.activeCount == 0 && copies(large.key).isEmpty() }
        assertTrue(document.readsFile)
        assertFalse("failing to give the stamp is no sign that the file has changed", document.changedOnDisk)
    }

    @Test
    fun `a save cancels the copy, which leaves nothing behind and is never recorded`() {
        val documents = threaded()
        val large = slowReads(largeFile())
        val document = openAndWait(documents, large)
        waitFor("the copy to read the file") { large.waitingReads.get() > 0 }
        type(document, 0, "edited ")
        // A save that stops at its stamp check, and is cancelled there, leaves the document reading the file.
        large.hangStamps = true
        document.save()
        waitFor("the save's stamp check") { large.waitingStamps.get() == 1 }
        document.cancelSave()
        large.answer()
        waitFor("the copy to stop") { opens.activeCount == 0 && copies(large.key).isEmpty() }
        assertTrue(document.readsFile)
        document.flushJournal()
        waitFor("the journal to be flushed") { Journal.exists(document.document.journal!!.directory) }
        document.document.journal!!.flushInBackground().get()

        // A journal that recorded the copy would now name a file that is gone, and could not be replayed.
        val root = afterKill()
        val again = Journal.recover(journalDirectory(large.key, root).toPath()) { MemorySource(File(dir, "large.md").readBytes()) }
        assertTrue(String(again.tree.bytes(0, 20)).startsWith("edited # Large"))
        again.abandon()
    }

    @Test
    fun `a copied document whose file changes on disk says so, and goes on showing the copy until a save overwrites the change`() {
        val documents = testDocuments(dir)
        val document = openFile(documents, dir, "notes.md", "hello\n")
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")
        documents.checkForChanges()
        main.idle()
        assertTrue(document.fileChanged)
        assertFalse(document.changedOnDisk)
        assertEquals("hello world\n", text(document))

        document.save()
        main.idle()
        assertEquals(SaveState.Conflict, document.saveState)
        document.save(overwrite = true)
        main.idle()
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals("hello world\n", notes.readText())
        assertFalse(document.fileChanged)
    }
}
