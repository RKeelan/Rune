package com.rkeelan.rune.documents

import android.os.Looper
import com.rkeelan.rune.core.Difference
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
 * A document whose journal was put back on a file that another device changed while Rune was killed: suspect until its edits are
 * checked or saved, with Save asking first, and its changes found for checking.
 */
@RunWith(RobolectricTestRunner::class)
class SuspectTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var notes: File
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        dir = folder.newFolder()
        notes = File(dir, "notes.md").apply { writeText("hello world\n") }
    }

    private fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    private fun open(documents: Documents): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(PathFile(notes)) { opened = it }
        main.idle()
        return checkNotNull(opened) { "notes.md did not open" }
    }

    private fun type(document: OpenDocument, offset: Long, text: String) {
        document.document.replace(offset, 0, text.toByteArray(), offset)
        document.onEdited(hasSelection = false)
        document.document.journal!!.flush()
    }

    /** A copy of the storage in [root] as the app being killed now would leave it. */
    private fun killed(root: File = dir): File {
        val copy = folder.newFolder()
        File(root, "private").copyRecursively(File(copy, "private"))
        File(root, "recents.json").takeIf { it.exists() }?.copyTo(File(copy, "recents.json"))
        return copy
    }

    /** Writes [text] to notes.md as another device would, with a last-modified time of its own. */
    private fun change(text: String) {
        val before = notes.lastModified()
        notes.writeText(text)
        notes.setLastModified(before + 10_000)
    }

    /**
     * notes.md with " big" typed into it, opened again by a process started after the app was killed and another device changed
     * the file, and the documents of that process and their storage.
     */
    private fun suspect(): Triple<Documents, OpenDocument, File> {
        // Not copied on opening, so that the journal depends on the file.
        type(open(testDocuments(dir, copyLimit = 0)), 5, " big")
        change("HELLO WORLD, AND MORE\n")
        val root = killed()
        val documents = testDocuments(root, copyLimit = 0)
        return Triple(documents, open(documents), root)
    }

    @Test
    fun `edits whose file changed while Rune was killed are put back on the file as it now is, and the document is suspect`() {
        val (documents, document, _) = suspect()
        assertNull(documents.error)
        assertEquals("HELLO big WORLD, AND MORE\n", text(document))
        assertTrue(document.suspect)
        assertTrue(document.dirty)
        assertTrue(documents.kept.isEmpty())
        documents.checkForChanges()
        main.idle()
        assertFalse("the file as it now is is the one the edits were put back on", document.changedOnDisk)
    }

    @Test
    fun `saving a suspect document asks first, and Cancel leaves the file alone while Save anyway saves it`() {
        val (_, document, _) = suspect()
        document.save()
        assertEquals(SaveState.Unchecked, document.saveState)
        assertFalse(document.isSaving)
        document.cancelSave()
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals("HELLO WORLD, AND MORE\n", notes.readText())

        document.save()
        document.save(checked = true)
        main.idle()
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals("HELLO big WORLD, AND MORE\n", notes.readText())
        assertFalse(document.suspect)
        document.save()
        assertFalse("a document no longer suspect saves without asking", document.saveState == SaveState.Unchecked)
    }

    @Test
    fun `edits checked stay checked after a kill, and those not yet checked are suspect on Home`() {
        val (_, document, root) = suspect()
        type(document, 0, ">")

        val restored = testDocuments(killed(root), copyLimit = 0)
        main.idle()
        assertTrue("its journal says so before it is opened", restored.restored.single().suspect)

        document.markReviewed()
        assertFalse(document.suspect)
        document.document.journal!!.flush()
        val after = testDocuments(killed(root), copyLimit = 0)
        main.idle()
        assertFalse(after.restored.single().suspect)
        val again = open(after)
        assertEquals(">HELLO big WORLD, AND MORE\n", text(again))
        assertFalse(again.suspect)
    }

    @Test
    fun `the changes to check are found from the pieces, and found again when the document changes`() {
        val (_, document, _) = suspect()
        assertEquals(listOf(Difference(5, 4)), document.changes())
        assertTrue("kept until the version changes", document.changes() === document.changes())
        type(document, document.document.length, "!")
        assertEquals(listOf(Difference(5, 4), Difference(26, 1)), document.changes())
    }

    @Test
    fun `edits the changed file is too short for are kept, and Home lists them`() {
        type(open(testDocuments(dir, copyLimit = 0)), 11, " and more")
        change("hi\n")
        val documents = testDocuments(killed(), copyLimit = 0)
        val document = open(documents)
        assertEquals("hi\n", text(document))
        assertFalse(document.suspect)
        assertEquals(
            "Could not reopen notes.md with its unsaved edits: it has changed since, too much for them to be put back. They are kept, listed as Edits not put back.",
            documents.error,
        )
        assertEquals("notes.md", documents.kept.single().name)
    }
}
