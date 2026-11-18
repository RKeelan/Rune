package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.CountingPool
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PageNotReadyException
import com.rkeelan.rune.overwrite
import com.rkeelan.rune.shutDownWhenDone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * Saving a file whose provider is slow, or never answers: Cancel at each step of a save, what it leaves the file and the document
 * as, and the saves and closes that a save, or a read, stuck on its provider must not hold up. Each document works on its file on
 * threads of its own, as in the app.
 */
@RunWith(RobolectricTestRunner::class)
class SavingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var notes: File
    private val main get() = shadowOf(Looper.getMainLooper())

    /** Added to by the threads that open files, as each makes its document's file thread, while [tearDown] may be reading it. */
    private val pools = CopyOnWriteArrayList<CountingPool>()
    private val slowFiles = ArrayList<SlowFile>()
    private val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())

    /** The threads documents have worked on their files with, in the order they were made. */
    private val fileThreads: MutableList<ExecutorService> = Collections.synchronizedList(ArrayList())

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
        shutDownWhenDone(pools)
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    private fun singleThread(): ExecutorService = CountingPool.single(threads).also { pools += it }

    /**
     * Documents whose files are in [root], each opened on a thread of its own, and each document's work on its file on another.
     * Unless [copies], no file is copied on opening, so that the document goes on reading its file.
     */
    private fun documents(root: File = dir, copies: Boolean = true): Documents {
        val host =
            DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), CountingPool.cached(threads).also { pools += it }) {
                singleThread().also { fileThreads += it }
            }
        if (!copies) host.copyLimit = 0
        return Documents(host, Recents(File(root, "recents.json"), singleThread()))
    }

    /** [notes] as a slow provider gives it, which opens at once. */
    private fun slow(honoursCancel: Boolean = false) = SlowFile(notes, hangOpen = false, honoursCancel = honoursCancel).also { slowFiles += it }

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

    private fun undo(document: OpenDocument) {
        document.document.undo(0)
        document.onEdited(hasSelection = false)
    }

    private fun saveAndWait(document: OpenDocument) {
        document.save()
        waitFor("the save") { document.saveState == SaveState.Idle }
    }

    /** Waits for the thread a cancelled save was stuck on, once its provider has answered, to finish what it was doing. */
    private fun waitForAbandonedThread() {
        assertTrue("the abandoned thread finishes", fileThreads.first().awaitTermination(5, TimeUnit.SECONDS))
        main.idle()
    }

    private fun assertCancelled(document: OpenDocument, outcome: String) {
        val message = (document.saveState as SaveState.Failed).message
        assertTrue(message, message.startsWith("Save cancelled after ") && message.endsWith("; $outcome"))
    }

    /**
     * A file of several pages as a slow provider gives it, which opens at once, and answers every read but those of the line index
     * and of the pages the editor asks for, which wait for [SlowFile.answer], as reads from a provider that has stopped answering
     * do. The index reads the first page from the editor's first screen, and the file only beyond it.
     */
    private fun stuckForTheIndex(): SlowFile {
        val large = File(dir, "large.md").apply { writeText("# Large\n" + "a line of text\n".repeat(10_000)) }
        val slow = SlowFile(large, hangOpen = false).also { slowFiles += it }
        slow.hangRead = { Thread.currentThread().name.let { it.startsWith("index-") || it.startsWith("pages-") } }
        return slow
    }

    /** Whether the app has logged that it left a file of [name] open, with a read of it in flight. */
    private fun loggedLeftOpen(name: String) = ShadowLog.getLogsForTag("Rune").any { "source of $name left open" in it.msg }

    private fun journalDirectory(file: DocumentFile) =
        DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), singleThread()) { singleThread() }.journalDirectory(file.key)

    @Test
    fun `a save that finds a change to the file the document still reads stops reading it, so that nothing saves over the change`() {
        val documents = documents(copies = false)
        val document = openAndWait(documents, PathFile(notes))
        type(document, 5, " world")
        // The same size, so that every read of the file still succeeds, though it gives the other app's bytes.
        overwrite(notes, "HELLO\n")
        notes.setLastModified(notes.lastModified() + 2_000)

        document.save()
        waitFor("the save to find the change") { document.saveState == SaveState.Conflict }
        assertTrue(document.changedOnDisk)
        assertFalse(document.canResolve)
        assertFalse(document.canSaveAs)

        document.save()
        main.idle()
        assertEquals(SaveState.Conflict, document.saveState)
        assertEquals("HELLO\n", notes.readText())
    }

    @Test
    fun `a save whose stamp check never answers can be cancelled, leaving the file as it was, and the next save goes ahead`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        slow.hangStamps = true
        notesDocument.save()
        waitFor("the stamp check") { slow.waitingStamps.get() == 1 }
        assertTrue(notesDocument.saveState is SaveState.Saving)

        notesDocument.cancelSave()
        assertCancelled(notesDocument, "notes.md is unchanged")
        assertEquals("hello\n", notes.readText())
        assertTrue(notesDocument.dirty)

        // The old thread still waits on the provider, but the next save has a thread of its own.
        slow.hangStamps = false
        saveAndWait(notesDocument)
        assertEquals("hello world\n", notes.readText())
        assertFalse(notesDocument.dirty)
    }

    @Test
    fun `a save whose provider fails when asked for the file's stamp says the file is unchanged, and the next save goes ahead`() {
        val documents = documents(copies = false)
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        slow.failStamps = true
        notesDocument.save()
        waitFor("the save to fail") { notesDocument.saveState is SaveState.Failed }

        assertEquals(SaveState.Failed("Could not save notes.md, which is unchanged: the provider failed"), notesDocument.saveState)
        assertEquals("hello\n", notes.readText())
        assertTrue(notesDocument.dirty)
        slow.failStamps = false
        saveAndWait(notesDocument)
        assertEquals("hello world\n", notes.readText())
        assertFalse(notesDocument.dirty)
    }

    @Test
    fun `a save cancelled while it copies leaves the document unsaved, even undone to the version last saved, until a save finishes`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        saveAndWait(notesDocument)
        type(notesDocument, 12, "!")
        slow.hangWriteOpens = true
        notesDocument.save()
        waitFor("the open for writing") { slow.waitingWriteOpens.get() == 1 }

        notesDocument.cancelSave()
        assertCancelled(notesDocument, "notes.md may be incomplete")
        assertEquals("the provider truncated the file before it stopped answering", "", notes.readText())
        undo(notesDocument)
        assertEquals("hello world\n", text(notesDocument))
        assertTrue("the version last saved is no longer in the file", notesDocument.dirty)

        // As the app being killed now would leave its storage.
        notesDocument.flushJournal()
        notesDocument.document.journal!!.flushInBackground().get()
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        val recovered = openAndWait(documents(root), SlowFile(notes, hangOpen = false))
        assertEquals("hello world\n", text(recovered))
        assertTrue("the journal remembers that the file is incomplete", recovered.dirty)

        // The file changed under Rune's own write, which is no conflict to ask about.
        slow.hangWriteOpens = false
        saveAndWait(notesDocument)
        assertEquals("hello world\n", notes.readText())
        assertFalse(notesDocument.dirty)
    }

    @Test
    fun `a provider that gives up when the save is cancelled leaves it cancelled`() {
        val documents = documents()
        val slow = slow(honoursCancel = true)
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        slow.hangWriteOpens = true
        notesDocument.save()
        waitFor("the open for writing") { slow.waitingWriteOpens.get() == 1 }

        notesDocument.cancelSave()
        waitFor("the provider to give up") { slow.gaveUp }
        waitForAbandonedThread()
        assertCancelled(notesDocument, "notes.md may be incomplete")
        assertTrue(notesDocument.dirty)
    }

    @Test
    fun `a save stuck on its provider writes nothing once Cancel has moved on, even when the provider answers`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        slow.hangWriteOpens = true
        notesDocument.save()
        waitFor("the open for writing") { slow.waitingWriteOpens.get() == 1 }
        notesDocument.cancelSave()
        slow.hangWriteOpens = false
        type(notesDocument, 12, "!")
        saveAndWait(notesDocument)
        assertEquals("hello world\n!", notes.readText())

        slow.answer()
        waitForAbandonedThread()
        assertEquals("hello world\n!", notes.readText())
        assertEquals(SaveState.Idle, notesDocument.saveState)
        assertFalse(notesDocument.dirty)
    }

    @Test
    fun `Cancel once the copy is done counts the save as saved`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        slow.hangStampsAfterWriting = true
        notesDocument.save()
        waitFor("the stamp after the copy") { slow.waitingStamps.get() == 1 }

        notesDocument.cancelSave()
        assertEquals(SaveState.Idle, notesDocument.saveState)
        assertFalse(notesDocument.dirty)
        assertEquals("hello world\n", notes.readText())
    }

    @Test
    fun `a save whose access to the file has lapsed says so, and leaves the file and every version's saved state as they were`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        saveAndWait(notesDocument)
        type(notesDocument, 12, "!")
        slow.writeAccessLapsed = true
        notesDocument.save()
        waitFor("the save to fail") { notesDocument.saveState is SaveState.Failed }

        assertEquals(SaveState.Failed(OpenDocument.noAccessToSave("notes.md")), notesDocument.saveState)
        assertEquals("hello world\n", notes.readText())
        undo(notesDocument)
        assertFalse("the file still holds the version last saved", notesDocument.dirty)

        // As the app being killed now would leave its storage.
        notesDocument.flushJournal()
        notesDocument.document.journal!!.flushInBackground().get()
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        val recovered = openAndWait(documents(root), SlowFile(notes, hangOpen = false))
        assertEquals("hello world\n", text(recovered))
        assertFalse("the journal does not count the file as incomplete", recovered.dirty)
    }

    @Test
    fun `a save to a file written whole, cancelled while it writes, leaves the file and every version's saved state as they were`() {
        val documents = documents()
        val slow = SlowFile(notes, hangOpen = false, writesWhole = true).also { slowFiles += it }
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        saveAndWait(notesDocument)
        type(notesDocument, 12, "!")
        slow.hangWrites = true
        notesDocument.save()
        waitFor("the write") { slow.waitingWrites.get() == 1 }

        notesDocument.cancelSave()
        assertCancelled(notesDocument, "notes.md is unchanged")
        undo(notesDocument)
        assertFalse("the file still holds the version last saved", notesDocument.dirty)

        slow.answer()
        waitForAbandonedThread()
        assertEquals("hello world\n", notes.readText())
    }

    @Test
    fun `closing a document whose save is stuck before the copy is refused, and the save finishes when its provider answers`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        notesDocument.flushJournal()
        waitFor("the journal to be flushed") { Journal.exists(notesDocument.document.journal!!.directory) }
        slow.hangStamps = true
        notesDocument.save()
        waitFor("the stamp check") { slow.waitingStamps.get() == 1 }

        assertEquals(-1, documents.close(notesDocument))
        documents.finishClose(notesDocument)
        assertSame(notesDocument, documents.find(slow.key))
        assertFalse(documents.isClosing(notesDocument))
        assertTrue(notesDocument.saveState is SaveState.Saving)

        slow.answer()
        waitFor("the save") { notesDocument.saveState == SaveState.Idle }
        assertEquals("hello world\n", notes.readText())
        assertTrue("the journal is kept", Journal.exists(journalDirectory(slow).toPath()))
    }

    @Test
    fun `closing a document while its save copies is refused, and once the save is done the document closes`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        slow.hangWrites = true
        notesDocument.save()
        waitFor("the copy") { slow.waitingWrites.get() == 1 }

        assertEquals(-1, documents.close(notesDocument))
        assertSame(notesDocument, documents.find(slow.key))
        val directory = journalDirectory(slow)
        assertTrue("the journal is kept", Journal.exists(directory.toPath()))

        slow.answer()
        waitFor("the save") { notesDocument.saveState == SaveState.Idle }
        assertEquals("hello world\n", notes.readText())
        assertEquals(0, documents.close(notesDocument))
        documents.finishClose(notesDocument)
        waitFor("the journal to be deleted") { !directory.exists() }
    }

    @Test
    fun `a document saved after it was closed, before the close finished, goes back on the list with its journal`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        notesDocument.flushJournal()
        waitFor("the journal to be flushed") { Journal.exists(notesDocument.document.journal!!.directory) }
        assertEquals(0, documents.close(notesDocument))
        slow.hangStamps = true
        notesDocument.save()
        waitFor("the stamp check") { slow.waitingStamps.get() == 1 }

        documents.finishClose(notesDocument)
        assertSame(notesDocument, documents.find(slow.key))
        assertFalse(documents.isClosing(notesDocument))
        slow.answer()
        waitFor("the save") { notesDocument.saveState == SaveState.Idle }
        assertEquals("hello world\n", notes.readText())
        assertTrue("the journal is kept", Journal.exists(journalDirectory(slow).toPath()))
    }

    @Test
    fun `once a stuck save is cancelled, closing the document deletes its journal at once, and the file opens again`() {
        val documents = documents()
        val slow = slow()
        val notesDocument = openAndWait(documents, slow)
        type(notesDocument, 5, " world")
        notesDocument.flushJournal()
        waitFor("the journal to be flushed") { Journal.exists(notesDocument.document.journal!!.directory) }
        slow.hangStamps = true
        notesDocument.save()
        waitFor("the stamp check") { slow.waitingStamps.get() == 1 }
        notesDocument.cancelSave()

        documents.close(notesDocument)
        documents.finishClose(notesDocument)
        val directory = journalDirectory(slow)
        waitFor("the journal to be deleted") { !directory.exists() }
        val again = openAndWait(documents, SlowFile(notes, hangOpen = false))
        assertEquals("hello\n", text(again))
        assertFalse(again.dirty)
    }

    @Test
    fun `a save finishes while the line index is stuck in a read of the file, which is closed once the read returns`() {
        val documents = documents(copies = false)
        val slow = stuckForTheIndex()
        val large = openAndWait(documents, slow)
        waitFor("the line index to read the file") { slow.waitingReads.get() == 1 }
        type(large, 0, "edited ")

        saveAndWait(large)
        assertTrue(File(dir, "large.md").readText().startsWith("edited # Large"))
        waitFor("the file to be left open") { loggedLeftOpen("large.md") }
        val file = slow.sources.single()
        assertFalse(file.closed)

        slow.answer()
        waitFor("the file to be closed") { file.closed }
    }

    @Test
    fun `closing a document whose line index is stuck in a read of its file deletes its journal at once, and the file opens again`() {
        val documents = documents(copies = false)
        val slow = stuckForTheIndex()
        val large = openAndWait(documents, slow)
        waitFor("the line index to read the file") { slow.waitingReads.get() == 1 }
        type(large, 0, "edited ")
        large.flushJournal()
        waitFor("the journal to be flushed") { Journal.exists(large.document.journal!!.directory) }
        // As the editor asks for a page it draws.
        assertThrows(PageNotReadyException::class.java) { PageCache.whileDrawing { large.document.buffers.original!!.cache.page(1) } }
        waitFor("the page to be read") { slow.waitingReads.get() == 2 }

        documents.close(large)
        documents.finishClose(large)
        val directory = journalDirectory(slow)
        waitFor("the journal to be deleted") { !directory.exists() }
        assertTrue(loggedLeftOpen("large.md"))
        val again = openAndWait(documents, SlowFile(File(dir, "large.md"), hangOpen = false))
        assertTrue(text(again).startsWith("# Large"))

        val file = slow.sources.single()
        assertFalse(file.closed)
        slow.answer()
        waitFor("the file to be closed") { file.closed }
        // Interrupting a thread blocked in a read of a FileChannel closes the channel, and waits for every read of it to return.
        assertFalse("closing interrupted a read", slow.readInterrupted)
    }
}
