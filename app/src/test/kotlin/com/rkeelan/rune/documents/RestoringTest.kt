package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.QueuedExecutor
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.testDocuments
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

/**
 * Documents an earlier process had open, as a new process lists them after Android killed the old one: found from their journals
 * as the app starts, opened only when asked for, and never losing their journals except by being closed.
 */
@RunWith(RobolectricTestRunner::class)
class RestoringTest {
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

    /** Opens [file], types [text] at its start, and writes the journal to storage. */
    private fun edit(documents: Documents, file: File, text: String = "edited "): OpenDocument {
        val document = open(documents, PathFile(file))
        document.document.replace(0, 0, text.toByteArray(), 0)
        document.onEdited(hasSelection = false)
        document.document.journal!!.flush()
        return document
    }

    /** A copy of the app's storage as the app being killed now would leave it. */
    private fun killedStorage(): File {
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        File(dir, "recents.json").copyTo(File(root, "recents.json"))
        return root
    }

    /** The documents a new process makes from the app's storage as the app being killed now would leave it, and that storage. */
    private fun afterKill(): Pair<Documents, File> {
        val root = killedStorage()
        val documents = testDocuments(root)
        main.idle()
        return documents to root
    }

    /** Documents over the storage in [root], whose work in the background waits in [io] until the test runs it. */
    private fun queued(root: File, io: QueuedExecutor): Documents {
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), io) { InlineExecutor() }
        return Documents(host, Recents(File(root, "recents.json"), io))
    }

    private fun journalDirectory(root: File, key: String) =
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), InlineExecutor()) { InlineExecutor() }.journalDirectory(key)

    @Test
    fun `a document edited before the app was killed is listed as restored, and opening it brings back its edits`() {
        edit(testDocuments(dir), notes)

        val (documents, root) = afterKill()
        assertTrue(documents.open.isEmpty())
        val restored = documents.restored.single()
        assertEquals(notes.path, restored.key)
        assertEquals("notes.md", restored.name)
        assertEquals(dir.path, restored.location)
        assertTrue(restored.dirty)

        val reopened = open(documents, PathFile(notes))
        assertEquals("edited hello\n", text(reopened))
        assertTrue(reopened.dirty)
        assertEquals(listOf(reopened), documents.open.toList())
        assertTrue("an opened document is no longer listed as restored", documents.restored.isEmpty())
        assertTrue(Journal.exists(journalDirectory(root, notes.path).toPath()))
    }

    @Test
    fun `a document saved since its last edit is restored without unsaved edits`() {
        val document = edit(testDocuments(dir), notes)
        document.save()
        main.idle()
        assertEquals(SaveState.Idle, document.saveState)
        document.document.journal!!.flush()

        val (documents, _) = afterKill()
        assertFalse(documents.restored.single().dirty)
    }

    @Test
    fun `a document opened but never edited comes back only as a recent file`() {
        open(testDocuments(dir), PathFile(notes))

        val (documents, root) = afterKill()
        assertTrue(documents.restored.isEmpty())
        assertEquals(listOf(notes.path), documents.recents.files.map { it.key })
        assertEquals("its directory was removed", emptyList<String>(), File(root, "private").list()!!.toList())
    }

    @Test
    fun `restored documents follow the recent files, and those not among them come last`() {
        val before = testDocuments(dir)
        val (a, b, c) = listOf("a.md", "b.md", "c.md").map { File(dir, it).apply { writeText("$it\n") } }
        edit(before, a)
        edit(before, b)
        edit(before, c)
        before.recents.forget(b.path)

        val (documents, _) = afterKill()
        assertEquals(listOf(c.path, a.path, b.path), documents.restored.map { it.key })
        assertEquals("its name from its key", "b.md", documents.restored.last().name)
        assertEquals("", documents.restored.last().location)
    }

    @Test
    fun `closing a restored document deletes its journal, and until then Undo brings it back`() {
        edit(testDocuments(dir), notes)
        val (documents, root) = afterKill()
        val restored = documents.restored.single()
        val journal = journalDirectory(root, notes.path)

        assertEquals(0, documents.close(restored))
        assertTrue(documents.restored.isEmpty())
        assertTrue(documents.isClosing(restored))
        documents.undoClose(restored, 0)
        assertEquals(listOf(restored), documents.restored.toList())
        assertFalse(documents.isClosing(restored))
        assertTrue("Undo keeps the journal", Journal.exists(journal.toPath()))

        documents.close(restored)
        documents.finishClose(restored)
        main.idle()
        assertFalse(journal.exists())
        assertEquals("hello\n", text(open(documents, PathFile(notes))))
    }

    @Test
    fun `opening a restored document's file while Undo is offered for closing it keeps its journal`() {
        edit(testDocuments(dir), notes)
        val (documents, root) = afterKill()
        val restored = documents.restored.single()
        documents.close(restored)

        val reopened = open(documents, PathFile(notes))
        assertFalse(documents.isClosing(restored))
        documents.finishClose(restored)
        main.idle()
        assertEquals("edited hello\n", text(reopened))
        assertTrue(journalDirectory(root, notes.path).exists())
        documents.undoClose(restored, 0)
        assertTrue("Undo does not list it again beside the open document", documents.restored.isEmpty())
    }

    /**
     * Swipes a restored document away while an open of [file], its file, waits in a queue, and has Undo lapse before the open has
     * run, if [lapsesFirst], or after it. Returns the documents, their storage, and the document the open gave, if it gave one.
     */
    private fun closeWhileOpening(file: DocumentFile, lapsesFirst: Boolean): Triple<Documents, File, OpenDocument?> {
        val io = QueuedExecutor()
        val root = killedStorage()
        val documents = queued(root, io)
        // Finding the journals.
        io.runAll()
        main.idle()
        val restored = documents.restored.single()
        var opened: OpenDocument? = null
        documents.open(file) { opened = it }

        assertEquals(0, documents.close(restored))
        if (lapsesFirst) documents.finishClose(restored)
        io.runAll()
        main.idle()
        if (!lapsesFirst) documents.finishClose(restored)
        // Whatever closing it for good asked for.
        io.runAll()
        main.idle()
        assertFalse(documents.isClosing(restored))
        return Triple(documents, root, opened)
    }

    @Test
    fun `a restored document closed while its file is opening opens all the same, and keeps its journal`() {
        edit(testDocuments(dir), notes)
        for (lapsesFirst in listOf(false, true)) {
            val (documents, root, opened) = closeWhileOpening(PathFile(notes), lapsesFirst)
            assertEquals("edited hello\n", text(opened!!))
            assertEquals(listOf(opened), documents.open.toList())
            assertTrue(documents.restored.isEmpty())
            assertTrue("Undo lapsing first: $lapsesFirst", Journal.exists(journalDirectory(root, notes.path).toPath()))
        }
    }

    @Test
    fun `a restored document closed while its file is opening stays listed, with its journal, if the open fails`() {
        // Not copied on opening, so that replaying the journal reads the file.
        edit(testDocuments(dir, copyLimit = 0), notes)
        val lapsed =
            object : DocumentFile by PathFile(notes) {
                override fun open(cancel: CancellationSignal?): ByteSource = throw SecurityException("Permission Denial")
            }
        for (lapsesFirst in listOf(false, true)) {
            val (documents, root, opened) = closeWhileOpening(lapsed, lapsesFirst)
            assertNull(opened)
            assertEquals("No access to notes.md. Its edits are kept: send it to Rune again from its app, or choose it with Open.", documents.error)
            assertEquals(listOf(notes.path), documents.restored.map { it.key })
            assertTrue("Undo lapsing first: $lapsesFirst", Journal.exists(journalDirectory(root, notes.path).toPath()))
        }
    }

    @Test
    fun `a restored document whose file cannot be opened while Undo is offered for closing it is listed again, with its journal`() {
        // Not copied on opening, so that replaying the journal reads the file.
        edit(testDocuments(dir, copyLimit = 0), notes)
        val (documents, root) = afterKill()
        val restored = documents.restored.single()
        documents.close(restored)
        val lapsed =
            object : DocumentFile by PathFile(notes) {
                override fun open(cancel: CancellationSignal?): ByteSource = throw SecurityException("Permission Denial")
            }

        documents.open(lapsed) {}
        main.idle()
        assertEquals("No access to notes.md. Its edits are kept: send it to Rune again from its app, or choose it with Open.", documents.error)
        assertEquals(listOf(restored), documents.restored.toList())
        documents.finishClose(restored)
        main.idle()
        assertTrue(Journal.exists(journalDirectory(root, notes.path).toPath()))
    }

    @Test
    fun `a restored document whose file is gone stays listed, with its journal`() {
        // Not copied on opening, so that replaying the journal reads the file.
        val before = edit(testDocuments(dir, copyLimit = 0), notes)
        val (documents, root) = afterKill()
        // As the killed process would have, so that the file can be deleted.
        before.abandon()
        assertTrue(notes.delete())

        documents.open(PathFile(notes)) {}
        main.idle()
        assertTrue(documents.error.orEmpty(), documents.error.orEmpty().startsWith("Could not open notes.md: "))
        assertEquals(listOf(notes.path), documents.restored.map { it.key })
        assertTrue(Journal.exists(journalDirectory(root, notes.path).toPath()))
    }

    @Test
    fun `a restored document whose access has lapsed says its edits are kept and how to open it again, and keeps its journal`() {
        // Not copied on opening, so that replaying the journal reads the file.
        edit(testDocuments(dir, copyLimit = 0), notes)
        val (documents, root) = afterKill()
        val lapsed =
            object : DocumentFile by PathFile(notes) {
                // The stand-in a provider's file has until its provider is asked for its name.
                override val name = "document-1234"

                override fun open(cancel: CancellationSignal?): ByteSource = throw SecurityException("Permission Denial")
            }

        documents.open(lapsed) {}
        main.idle()
        assertEquals("No access to notes.md. Its edits are kept: send it to Rune again from its app, or choose it with Open.", documents.error)
        assertEquals(listOf(notes.path), documents.restored.map { it.key })
        assertTrue(Journal.exists(journalDirectory(root, notes.path).toPath()))

        assertEquals("opened again, it has its edits", "edited hello\n", text(open(documents, PathFile(notes))))
    }

    @Test
    fun `a restored document whose journal records a copy opens though its access has lapsed, and finds a change to its file once listed`() {
        val before = edit(testDocuments(dir), notes)
        assertFalse("the file was copied on opening", before.readsFile)
        val (documents, _) = afterKill()
        var describedOnceListed: Boolean? = null
        val lapsed =
            object : DocumentFile by PathFile(notes) {
                // The stand-in a provider's file has until its provider is asked for its name, which the journal's open never does.
                override val name = "document-1234"

                override fun open(cancel: CancellationSignal?): ByteSource = throw SecurityException("Permission Denial")

                override fun describe(cancel: CancellationSignal?) {
                    describedOnceListed = documents.find(key) != null
                }
            }
        notes.writeText("changed elsewhere\n")

        val reopened = open(documents, lapsed)
        assertEquals("edited hello\n", text(reopened))
        assertTrue(reopened.dirty)
        assertNull(documents.error)
        assertEquals("the provider is asked for the name only once the document is listed", true, describedOnceListed)
        assertTrue("the file's stamp no longer matches the journal's", reopened.fileChanged)
        assertFalse(reopened.changedOnDisk)
    }

    @Test
    fun `a restored document opened without its file opens though its provider throws when asked for the name and stamp`() {
        edit(testDocuments(dir), notes)
        val (documents, _) = afterKill()
        val failing =
            object : DocumentFile by PathFile(notes) {
                override fun describe(cancel: CancellationSignal?) = throw IllegalStateException("the provider failed")

                override fun stamp(cancel: CancellationSignal?) = throw IllegalStateException("the provider failed")
            }

        // The document's file thread runs on this one here, so an exception left uncaught on it would fail the test.
        val reopened = open(documents, failing)
        assertEquals("edited hello\n", text(reopened))
        assertEquals("notes.md", reopened.name)
        assertFalse(reopened.fileChanged)
        assertNull(documents.error)
    }

    @Test
    fun `a restored document opened without its file goes by its name among the recent files until its provider gives another`() {
        edit(testDocuments(dir), notes)
        val (documents, _) = afterKill()
        var renamed = false
        val file =
            object : DocumentFile by PathFile(notes) {
                override val name get() = if (renamed) "Renamed.md" else "notes.md"

                override fun describe(cancel: CancellationSignal?) {
                    renamed = true
                }
            }

        val reopened = open(documents, file)
        assertEquals("Renamed.md", reopened.name)
        assertEquals(listOf("Renamed.md"), documents.recents.files.map { it.name })
    }

    @Test
    fun `a provider that throws when asked for the file, its stamp, or its name fails the open with what it said, and the journal stays`() {
        // Not copied on opening, so that replaying the journal reads the file.
        edit(testDocuments(dir, copyLimit = 0), notes)
        val (documents, root) = afterKill()
        for (call in listOf("open", "stamp", "describe")) {
            val failing =
                object : DocumentFile by PathFile(notes) {
                    private fun fail(asked: String) {
                        if (asked == call) throw IllegalStateException("the provider failed to $call")
                    }

                    override fun open(cancel: CancellationSignal?): ByteSource = PathFile(notes).also { fail("open") }.open(cancel)

                    override fun stamp(cancel: CancellationSignal?): FileStamp? = PathFile(notes).also { fail("stamp") }.stamp(cancel)

                    override fun describe(cancel: CancellationSignal?) = fail("describe")
                }

            // The open runs on this thread here, so an exception left uncaught on it would fail the test.
            documents.open(failing) {}
            main.idle()
            assertEquals(call, "Could not open notes.md: the provider failed to $call", documents.error)
            assertEquals(call, listOf(notes.path), documents.restored.map { it.key })
            assertTrue(call, Journal.exists(journalDirectory(root, notes.path).toPath()))
        }

        assertEquals("opened again, it has its edits", "edited hello\n", text(open(documents, PathFile(notes))))
    }

    @Test
    fun `kept journals are listed apart from restored documents, and journals that name no file are left where they are, unlisted`() {
        edit(testDocuments(dir), notes)
        val private = File(dir, "private")
        val journal = private.listFiles()!!.single()
        journal.copyRecursively(File(private, "${journal.name}${DocumentHost.KEPT}1"))
        File(private, "torn").apply { mkdirs() }.resolve("log").writeBytes(byteArrayOf(0x52, 0x75, 0x6e))

        val (documents, root) = afterKill()
        assertEquals(listOf(notes.path), documents.restored.map { it.key })
        assertEquals(listOf("${journal.name}${DocumentHost.KEPT}1"), documents.kept.map { it.directory.name })
        val restored = documents.restored.single()
        documents.close(restored)
        documents.finishClose(restored)
        main.idle()
        assertEquals(listOf("${journal.name}${DocumentHost.KEPT}1", "torn"), File(root, "private").list()!!.sorted())
    }

    @Test
    fun `an open asked for before the journals are found waits for them, and lists the document once`() {
        edit(testDocuments(dir), notes)
        val io = QueuedExecutor()
        val documents = queued(killedStorage(), io)
        var opened: OpenDocument? = null
        documents.open(PathFile(notes)) { opened = it }

        // Finding the journals, and then the open, in the order they were asked for.
        io.runAll()
        main.idle()
        assertEquals("edited hello\n", text(opened!!))
        assertEquals(listOf(opened), documents.open.toList())
        assertTrue(documents.restored.isEmpty())
    }

    @Test
    fun `restored documents are listed when found, if the activity stopped waiting for them`() {
        edit(testDocuments(dir), notes)
        val io = QueuedExecutor()
        val documents = queued(killedStorage(), io)

        documents.awaitRestored(1)
        assertTrue(documents.restored.isEmpty())
        io.runAll()
        main.idle()
        assertEquals(listOf(notes.path), documents.restored.map { it.key })
        documents.awaitRestored(1)
        assertEquals("listed once", 1, documents.restored.size)
        assertNull(documents.error)
    }
}
