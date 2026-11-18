package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.QueuedExecutor
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

/** Saving through core's path, which keeps the document and its undo history, and the journal that keeps unsaved edits. */
@RunWith(RobolectricTestRunner::class)
class OpenDocumentTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var file: File
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        dir = folder.newFolder()
        file = File(dir, "notes.md").apply { writeText("hello\n") }
    }

    private fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    private fun open(documents: Documents): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(PathFile(file)) { opened = it }
        main.idle()
        return checkNotNull(opened) { "${file.name} did not open" }
    }

    /** Types [text] at [offset], as the editor does, and tells the document. */
    private fun type(document: OpenDocument, offset: Long, text: String) {
        document.document.replace(offset, 0, text.toByteArray(), offset)
        document.onEdited(hasSelection = false)
    }

    private fun undo(document: OpenDocument) {
        document.document.undo(0)
        document.onEdited(hasSelection = false)
    }

    private fun journalDirectory(root: File) =
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), InlineExecutor()) { InlineExecutor() }.journalDirectory(file.path)

    /** Waits for [condition], which a background thread makes true, running the main thread meanwhile. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idle()
            Thread.sleep(5)
        }
    }

    /** Waits for the journal flush the app started to reach storage. */
    private fun waitForFlush(document: OpenDocument) {
        waitFor("the journal to be flushed") { Journal.exists(document.document.journal!!.directory) }
        // The journal flushes on one thread, so a flush queued behind the app's finds it done.
        document.document.journal!!.flushInBackground().get()
    }

    /** A copy of the app's storage as the app being killed now would leave it, for another process to open from. */
    private fun afterKill(): File {
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        return root
    }

    @Test
    fun `saving writes the file and keeps the document, whose undo history reaches past the save`() {
        val notes = open(testDocuments(dir))
        type(notes, 5, " world")
        assertTrue(notes.dirty)
        notes.save()
        main.idle()
        assertEquals(SaveState.Idle, notes.saveState)
        assertEquals("hello world\n", file.readText())
        assertFalse(notes.dirty)

        undo(notes)
        assertEquals("hello\n", text(notes))
        assertTrue(notes.dirty)
        notes.document.redo(0)
        notes.onEdited(hasSelection = false)
        assertEquals("hello world\n", text(notes))
        assertFalse(notes.dirty)
    }

    @Test
    fun `editing carries on while the save writes, and what was typed meanwhile stays unsaved`() {
        val io = QueuedExecutor()
        val documents = Documents(DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), io) { io }, Recents(File(dir, "recents.json"), io))
        documents.open(PathFile(file)) {}
        io.runAll()
        main.idle()
        val notes = documents.open.single()
        type(notes, 5, " world")

        notes.save()
        // Checks the file's stamp, then begins the save, whose private copy is written next.
        io.runAll()
        main.idle()
        assertTrue(notes.saveState is SaveState.Saving)
        type(notes, 12, "!")
        io.runAll()
        main.idle()
        // Copies the private copy to the file.
        io.runAll()
        main.idle()

        assertEquals(SaveState.Idle, notes.saveState)
        assertEquals("hello world\n", file.readText())
        assertEquals("hello world\n!", text(notes))
        assertTrue(notes.dirty)
        undo(notes)
        assertEquals("hello world\n", text(notes))
        assertFalse(notes.dirty)
    }

    @Test
    fun `unsaved edits are written to storage after a pause in typing`() {
        val notes = open(testDocuments(dir))
        val journal = notes.document.journal!!.directory
        type(notes, 5, " world")
        assertFalse("not while typing", Journal.exists(journal))
        main.idleFor(Duration.ofMillis(Document.PAUSE_MILLIS))
        waitFor("the journal to be flushed") { Journal.exists(journal) }
    }

    @Test
    fun `a document opened after the app was killed has its edits and undo history back`() {
        val documents = testDocuments(dir)
        val notes = open(documents)
        type(notes, 5, " world")
        // As when the app goes to the background.
        documents.flushJournals()
        waitForFlush(notes)

        val after = testDocuments(afterKill())
        val again = open(after)
        assertNull(after.error)
        assertEquals("hello world\n", text(again))
        assertTrue(again.dirty)
        assertTrue(again.canUndo)
        undo(again)
        assertEquals("hello\n", text(again))
        assertFalse(again.dirty)
    }

    @Test
    fun `a document saved before the app was killed comes back from its private copy, whatever happened to the file`() {
        val documents = testDocuments(dir)
        val notes = open(documents)
        type(notes, 5, " world")
        notes.save()
        main.idle()
        type(notes, 12, "!")
        documents.flushJournals()
        waitForFlush(notes)
        // Another device changes the file meanwhile.
        file.writeText("changed elsewhere\n")

        val after = testDocuments(afterKill())
        val again = open(after)
        assertNull(after.error)
        assertEquals("hello world\n!", text(again))
        assertTrue(again.dirty)
        undo(again)
        assertFalse("the save is remembered", again.dirty)
        undo(again)
        assertEquals("hello\n", text(again))
        again.save()
        main.idle()
        assertEquals("saving finds the change", SaveState.Conflict, again.saveState)
    }

    @Test
    fun `a journal that cannot be replayed is kept, and the file opens without it`() {
        // Not copied on opening, so that the journal depends on the file.
        val documents = testDocuments(dir, copyLimit = 0)
        val notes = open(documents)
        type(notes, 5, " world")
        documents.flushJournals()
        waitForFlush(notes)
        // The file becomes too short for the edits before they are saved, so they no longer fit it.
        file.writeText("hi\n")

        val root = afterKill()
        val after = testDocuments(root)
        val again = open(after)
        assertEquals("hi\n", text(again))
        assertFalse(again.dirty)
        assertFalse(again.canUndo)
        assertTrue(after.error.orEmpty(), after.error.orEmpty().startsWith("Could not reopen notes.md with its unsaved edits: "))
        val kept = File(root, "private").listFiles().orEmpty().filter { it.name.startsWith(journalDirectory(root).name + "-kept-") }
        assertEquals(1, kept.size)
        assertTrue("the kept journal is whole", Journal.exists(kept.single().toPath()))
        assertFalse("the new journal has nothing in it yet", Journal.exists(journalDirectory(root).toPath()))
    }

    @Test
    fun `opening at a line finds the line in the document as its journal left it, not in the file`() {
        file.writeText("a\nb\nc\n")
        val edited = open(testDocuments(dir))
        type(edited, 0, "xx\n")
        edited.document.journal!!.flush()
        val root = afterKill()

        val documents = testDocuments(root)
        var opened: OpenDocument? = null
        documents.open(PathFile(file), OpenAt.Line(1)) { opened = it }
        main.idle()
        assertEquals("xx\na\nb\nc\n", text(opened!!))
        assertEquals("the start of \"a\", the document's second line", 3L, opened.position.jump)
    }

    @Test
    fun `a document never edited leaves no journal to recover`() {
        val documents = testDocuments(dir)
        open(documents)
        documents.flushJournals()
        assertFalse(Journal.exists(journalDirectory(dir).toPath()))

        val root = afterKill()
        assertTrue(journalDirectory(root).exists())
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), InlineExecutor()) { InlineExecutor() }.removeUnusedDirectories()
        assertFalse(journalDirectory(root).exists())
    }

    @Test
    fun `closing a document deletes its journal`() {
        val documents = testDocuments(dir)
        val notes = open(documents)
        type(notes, 5, " world")
        documents.flushJournals()
        waitForFlush(notes)
        assertTrue(journalDirectory(dir).exists())

        documents.close(notes)
        documents.finishClose(notes)
        assertFalse(journalDirectory(dir).exists())
    }

    @Test
    fun `opening a file whose document is closing brings that document back, so the two never share a journal`() {
        val documents = testDocuments(dir)
        val notes = open(documents)
        type(notes, 5, " world")
        documents.flushJournals()
        waitForFlush(notes)

        documents.close(notes)
        val again = open(documents)
        assertSame(notes, again)
        assertEquals(listOf(notes), documents.open.toList())
        // As when the offer to undo the close expires.
        documents.finishClose(notes)
        assertEquals(listOf(notes), documents.open.toList())
        assertTrue("its journal is kept", Journal.exists(journalDirectory(dir).toPath()))
        assertEquals("hello world\n", text(again))
    }

    @Test
    fun `a file asked for again while it opens is opened once, whatever was asked for between`() {
        val io = QueuedExecutor()
        val documents = Documents(DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), io) { io }, Recents(File(dir, "recents.json"), io))
        val other = File(dir, "other.md").apply { writeText("other\n") }
        documents.open(PathFile(file)) {}
        documents.open(PathFile(other)) {}
        documents.open(PathFile(file)) {}
        io.runAll()
        main.idle()
        assertEquals(listOf(file.path, other.path), documents.open.map { it.key })
        assertEquals("each is a tab, in the order asked for", listOf(file.path, other.path), documents.tabs.map { it.key })
    }

    @Test
    fun `undoing back to the text as opened leaves no unsaved edits, whatever the line index did meanwhile`() {
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { InlineExecutor() }
        val notes = OpenDocument(PathFile(file), host, PathFile(file).open(), PathFile(file).stamp())
        // An edit before the line index is built, so that the version it undoes to has its line counts filled in afterwards.
        type(notes, 0, "x")
        notes.startIndex()
        waitFor("the line index") { notes.indexed == 1f }
        undo(notes)
        assertEquals("hello\n", text(notes))
        assertFalse(notes.dirty)
    }
}
