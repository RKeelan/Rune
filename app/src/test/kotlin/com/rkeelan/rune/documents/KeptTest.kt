package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.QueuedExecutor
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/**
 * Journals kept because they could not be replayed: listed on Home, opened as the text recovered from them, whose own edits never
 * touch the kept journal, and discarded, with Undo, only from Home.
 */
@RunWith(RobolectricTestRunner::class)
class KeptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var notes: File
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        dir = folder.newFolder()
        notes = File(dir, "notes.md").apply { writeText("hello\n") }
    }

    private fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    private fun open(documents: Documents, file: DocumentFile): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(file) { opened = it }
        main.idle()
        return checkNotNull(opened) { "${file.name} did not open" }
    }

    private fun type(document: OpenDocument, offset: Long, text: String) {
        document.document.replace(offset, 0, text.toByteArray(), offset)
        document.onEdited(hasSelection = false)
        document.document.journal!!.flush()
    }

    /** A copy of the storage in [root] as the app being killed now would leave it. */
    private fun killed(root: File): File {
        val copy = folder.newFolder()
        File(root, "private").copyRecursively(File(copy, "private"))
        File(root, "recents.json").takeIf { it.exists() }?.copyTo(File(copy, "recents.json"))
        return copy
    }

    private fun journalDirectory(root: File, key: String) =
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), InlineExecutor()) { InlineExecutor() }.journalDirectory(key)

    /**
     * Storage in which notes.md's journal has been kept, because the file became too short for its edits before they were saved,
     * and the documents a process made from it, which kept the journal as it opened the file.
     */
    private fun keptStorage(): Pair<Documents, File> {
        // Not copied on opening, so that the journal depends on the file.
        type(open(testDocuments(dir, copyLimit = 0), PathFile(notes)), 5, " world")
        // Too short now for the edit to be put back.
        notes.writeText("hi\n")
        val root = killed(dir)
        val documents = testDocuments(root)
        open(documents, PathFile(notes))
        return documents to root
    }

    @Test
    fun `a journal that cannot be replayed is listed as kept at once, and opens as the text typed into the file`() {
        val (documents, root) = keptStorage()
        val kept = documents.kept.single()
        assertEquals("notes.md", kept.name)
        assertEquals("recovered.md", kept.recovered.name)
        assertEquals("Edits not put back", kept.location)
        assertFalse(kept.dirty)

        val recovered = open(documents, RecoveredFile(kept))
        assertEquals("Edits to notes.md", recovered.name)
        val markdown = text(recovered)
        assertTrue(markdown, markdown.startsWith("# Edits to notes.md that could not be put back\n"))
        assertTrue(markdown, markdown.contains("\n## At byte 5\n\n```\n world\n```\n"))
        assertTrue("the kept journal is whole", Journal.exists(kept.directory.toPath()))
        assertNotEquals("its edits go in a journal of its own", kept.directory, journalDirectory(root, recovered.key))
        assertFalse("it is not a recent file", documents.recents.files.any { it.key == recovered.key })
    }

    @Test
    fun `kept journals an earlier process left are listed apart from the restored documents, newest first, by their files' names`() {
        val (_, root) = keptStorage()
        val private = File(root, "private")
        val first = private.listFiles()!!.single { DocumentHost.KEPT in it.name }
        first.copyRecursively(File(private, first.name.substringBefore(DocumentHost.KEPT) + DocumentHost.KEPT + "1"))
        val other = File(dir, "other.md").apply { writeText("other\n") }
        val before = testDocuments(root)
        type(open(before, PathFile(other)), 0, "edited ")

        val documents = testDocuments(killed(root))
        main.idle()
        assertEquals(listOf(other.path), documents.restored.map { it.key })
        assertEquals(listOf(first.name, first.name.substringBefore(DocumentHost.KEPT) + DocumentHost.KEPT + "1"), documents.kept.map { it.directory.name })
        assertEquals(listOf("notes.md", "notes.md"), documents.kept.map { it.name })
    }

    @Test
    fun `a kept journal swiped away while its recovered text is opening stays, with the text open`() {
        val (_, root) = keptStorage()
        val copy = killed(root)
        val io = QueuedExecutor()
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(copy, "private"), io) { InlineExecutor() }
        val documents = Documents(host, Recents(File(copy, "recents.json"), io))
        // Finding the journals.
        io.runAll()
        main.idle()
        val kept = documents.kept.single()
        var opened: OpenDocument? = null
        documents.open(RecoveredFile(kept)) { opened = it }

        // The open waits in the queue; the journal's row is swiped away, and Undo lapses, before it has run.
        assertEquals(0, documents.close(kept))
        documents.finishClose(kept)
        assertEquals(listOf(kept), documents.kept.toList())
        io.runAll()
        main.idle()
        // Whatever closing it for good asked for.
        io.runAll()
        main.idle()
        assertTrue(opened!! in documents.open)
        assertTrue("the kept journal is whole", Journal.exists(kept.directory.toPath()))
        assertTrue(kept.recovered.exists())
    }

    @Test
    fun `closing the recovered text for good leaves its kept journal listed, without unsaved edits`() {
        val (documents, _) = keptStorage()
        val kept = documents.kept.single()
        val recovered = open(documents, RecoveredFile(kept))
        type(recovered, 0, "x")
        assertTrue(kept.dirty)

        documents.close(recovered)
        documents.finishClose(recovered)
        main.idle()
        assertEquals(listOf(kept), documents.kept.toList())
        assertFalse("the edits went with the text's own journal", kept.dirty)
        assertEquals("opened again, it is the text as recovered", false, open(documents, RecoveredFile(kept)).dirty)
    }

    @Test
    fun `discarding a kept journal deletes it, with its recovered text and that text's own edits, and Undo before then keeps them`() {
        val (documents, root) = keptStorage()
        val kept = documents.kept.single()
        val recovered = open(documents, RecoveredFile(kept))
        type(recovered, 0, "x")
        assertTrue(kept.dirty)
        val ownJournal = journalDirectory(root, recovered.key)
        assertTrue(Journal.exists(ownJournal.toPath()))

        assertEquals(0, documents.close(kept))
        assertTrue(documents.kept.isEmpty())
        assertFalse("its document goes with it", recovered in documents.open)
        documents.undoClose(kept, 0)
        assertEquals(listOf(kept), documents.kept.toList())
        assertTrue(recovered in documents.open)

        documents.close(kept)
        documents.finishClose(kept)
        main.idle()
        assertFalse(kept.directory.exists())
        assertFalse(ownJournal.exists())
        assertFalse(recovered in documents.open)
    }

    @Test
    fun `recovered text edited before a kill comes back through its kept journal, not as a restored document`() {
        val (documents, root) = keptStorage()
        val recovered = open(documents, RecoveredFile(documents.kept.single()))
        type(recovered, 0, "x")

        // A process of its own over the same storage, since the recovered text's key is its path.
        val after = testDocuments(root)
        main.idle()
        assertTrue(after.restored.isEmpty())
        val kept = after.kept.single()
        assertTrue("its edits are unsaved", kept.dirty)
        assertNull(after.recoveredFile(notes.path))
        val again = open(after, after.recoveredFile(kept.key)!!)
        assertTrue(text(again).startsWith("x# Edits to notes.md"))
        assertTrue(Journal.exists(kept.directory.toPath()))
    }

    @Test
    fun `the recovered text is named for the type of its file, with any extension that is not plain letters and digits taken as none`() {
        assertEquals("recovered.md", KeptJournal.recoveredName("notes.md"))
        assertEquals("recovered.md", KeptJournal.recoveredName("Notes.MD"))
        assertEquals("recovered.mdx", KeptJournal.recoveredName("page.mdx"))
        assertEquals("recovered.log", KeptJournal.recoveredName("app.log"))
        assertEquals("recovered.gz", KeptJournal.recoveredName("logs.tar.gz"))
        assertEquals("recovered.txt", KeptJournal.recoveredName("Makefile"))
        assertEquals("recovered.txt", KeptJournal.recoveredName(".bashrc"))
        assertEquals("recovered.txt", KeptJournal.recoveredName("notes."))
        assertEquals("recovered.txt", KeptJournal.recoveredName("x.verylongextension"))
        assertEquals("recovered.txt", KeptJournal.recoveredName("x.a\\b"))
        assertEquals("recovered.txt", KeptJournal.recoveredName("x.é"))
    }

    @Test
    fun `text recovered for a file that is not Markdown is laid out plainly, and shown as its own type`() {
        val log = File(dir, "app.log").apply { writeText("started\n") }
        type(open(testDocuments(dir, copyLimit = 0), PathFile(log)), 8, "typed\n")
        log.writeText("x\n")
        val documents = testDocuments(killed(dir))
        open(documents, PathFile(log))
        val kept = documents.kept.single()
        assertEquals("recovered.log", kept.recovered.name)

        val recovered = open(documents, RecoveredFile(kept))
        val text = text(recovered)
        assertTrue(text, text.startsWith("Edits to app.log that could not be put back\n"))
        assertTrue(text, text.endsWith("\n--- At byte 8 of 14 ---\ntyped\n"))
        assertTrue("a log is set in a monospaced font", recovered.monospace)
        assertFalse(recovered.highlighted)
        assertFalse("Markdown is not", open(documents, RecoveredFile(keptStorage().first.kept.single())).monospace)
    }

    @Test
    fun `recovered text once written keeps its name, whatever the kept journal's file is called later`() {
        val (_, root) = keptStorage()
        val directory = File(root, "private").listFiles()!!.single { DocumentHost.KEPT in it.name }
        File(directory, "recovered.log").writeText("written earlier\n")

        val documents = testDocuments(killed(root))
        main.idle()
        val kept = documents.kept.single()
        assertEquals("notes.md", kept.name)
        assertEquals("recovered.log", kept.recovered.name)
        assertEquals("written earlier\n", text(open(documents, RecoveredFile(kept))))
    }

    @Test
    fun `a kept journal cannot be discarded while its recovered text is saving`() {
        val (documents, _) = keptStorage()
        val kept = documents.kept.single()
        val recovered = open(documents, RecoveredFile(kept))
        type(recovered, 0, "x")
        recovered.save()
        assertTrue(kept.isSaving)
        assertEquals(-1, documents.close(kept))
        assertEquals(listOf(kept), documents.kept.toList())
        assertTrue(recovered in documents.open)

        main.idle()
        assertEquals(SaveState.Idle, recovered.saveState)
        assertFalse(kept.isSaving)
        assertEquals(0, documents.close(kept))
    }
}
