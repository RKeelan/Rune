package com.rkeelan.rune

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.documents.DocumentFile
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.RecoveredFile
import com.rkeelan.rune.documents.SaveState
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
 * Saving a document as a new file: it moves to the new file, with its edits and undo history, saves there, and takes the saved file
 * as the version later merges start from, while the file it was opened from, and its recent file, stay as they were.
 */
@RunWith(RobolectricTestRunner::class)
class SaveAsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var notes: File
    private lateinit var copy: File
    private val main get() = shadowOf(Looper.getMainLooper())

    // Edits made 5 s apart, so that each is an undo step of its own.
    private var clock = 0L

    @Before
    fun setUp() {
        dir = folder.newFolder()
        notes = File(dir, "notes.md").apply { writeText("one\ntwo\nthree\n") }
        // Empty, as the system's create-document picker leaves the file it makes.
        copy = File(dir, "notes-Pixel.md").apply { writeText("") }
    }

    private fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    private fun open(documents: Documents, file: DocumentFile): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(file) { opened = it }
        main.idle()
        return checkNotNull(opened) { "${file.name} did not open" }
    }

    private fun type(document: OpenDocument, offset: Long, text: String) {
        clock += 5_000
        document.document.replace(offset, 0, text.toByteArray(), offset, now = clock)
        document.onEdited(hasSelection = false)
    }

    private fun saver(documents: Documents) =
        SaveAs(documents, { error("No sign-in is needed") }, { _, _ -> error("No file in OneDrive is listed") }, Handler(Looper.getMainLooper()))

    /** Saves [document] as [file], running the main thread until it has moved and saved, and returns the moved document. */
    private fun saveAs(documents: Documents, document: OpenDocument, file: File): OpenDocument {
        var outcome: SaveAs.Outcome? = null
        saver(documents).toFile(document, PathFile(file)) { outcome = it }
        val deadline = System.nanoTime() + 5_000_000_000
        while (outcome == null) {
            check(System.nanoTime() < deadline) { "Timed out saving ${document.name} as ${file.name}" }
            Thread.sleep(5)
            main.idle()
        }
        val moved = (outcome as SaveAs.Outcome.Saving).document
        main.idle()
        assertEquals(SaveState.Idle, moved.saveState)
        return moved
    }

    private fun journalDirectory(root: File, key: String) =
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), InlineExecutor()) { InlineExecutor() }.journalDirectory(key)

    /** A copy of the app's storage as the app being killed now would leave it. */
    private fun killed(): File {
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        File(dir, "recents.json").takeIf { it.exists() }?.copyTo(File(root, "recents.json"))
        return root
    }

    @Test
    fun `the proposed name is the stem, the first word of the device's name, and the extension`() {
        assertEquals("Log-Pixel.md", SaveAs.proposedName("Log.md", "Pixel 10 Pro XL"))
        assertEquals("Ch2-Seq1-Pixel.mdx", SaveAs.proposedName("Ch2-Seq1.mdx", " Pixel"))
        assertEquals("notes-Phone", SaveAs.proposedName("notes", null))
        assertEquals("a.b-Phone.txt", SaveAs.proposedName("a.b.txt", "  "))
        assertEquals(".env-Galaxy", SaveAs.proposedName(".env", "Galaxy S25"))
        assertEquals("Log-SM-G991BDS.md", SaveAs.proposedName("Log.md", "SM-G991B/DS x"))
        assertEquals("Log-Phone.md", SaveAs.proposedName("Log.md", "\"*?"))
    }

    @Test
    fun `saving as a new file moves the document there and saves it, leaving the original and its recent file as they were`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 0, "x")
        assertTrue(document.canSaveAs)

        val moved = saveAs(documents, document, copy)
        assertEquals(copy.path, moved.key)
        assertEquals("xone\ntwo\nthree\n", copy.readText())
        assertEquals("one\ntwo\nthree\n", notes.readText())
        assertFalse(moved.dirty)
        assertEquals(OpenDocument.savedAsMessage("notes.md"), moved.notice)
        assertEquals("Saved as a new file; notes.md unchanged", moved.notice)
        assertNull(documents.find(notes.path))
        assertEquals(listOf(copy.path, notes.path), documents.recents.files.map { it.key })
        assertFalse("the original's journal has moved", Journal.exists(journalDirectory(dir, notes.path).toPath()))

        // The undo history came with it, so undoing past the save leaves edits the new file does not hold.
        assertTrue(moved.canUndo)
        moved.document.undo(0)
        moved.onEdited(hasSelection = false)
        assertEquals("one\ntwo\nthree\n", text(moved))
        assertTrue(moved.dirty)
        moved.clearAnnouncement()
        assertNull(moved.notice)
    }

    @Test
    fun `reopening the original after Save as keeps its own key for a recreated activity`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 0, "x")
        saveAs(documents, document, copy)
        val original = open(documents, PathFile(notes))
        assertEquals(notes.path, original.key)
        // MainActivity.onCreate maps a saved Screen.Editor(notes) through this.
        assertEquals(notes.path, documents.currentKey(notes.path))
    }

    @Test
    fun `a file the system's picker gives that Rune has open is not saved to, and says so`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        val other = open(documents, PathFile(copy))
        type(document, 0, "x")
        for (file in listOf(notes, copy)) {
            var outcome: SaveAs.Outcome? = null
            saver(documents).toFile(document, PathFile(file)) { outcome = it }
            main.idle()
            assertEquals(SaveAs.Outcome.Refused(SaveAs.openInRune(file.name)), outcome)
        }
        assertEquals("notes.md is open in Rune, so not saved. Edits kept.", SaveAs.openInRune("notes.md"))
        assertEquals(setOf(document, other), documents.open.toSet())
        assertEquals("one\ntwo\nthree\n", notes.readText())
        assertEquals("", copy.readText())
    }

    @Test
    fun `once saved, the new file is the version a reload merges edits from`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 0, "x")
        val moved = saveAs(documents, document, copy)
        assertTrue(moved.canMerge)
        type(moved, moved.document.length, "four\n")
        copy.writeText("xone\ntwo\nTHREE\n")
        copy.setLastModified(copy.lastModified() + 2_000)

        documents.reload(moved)
        main.idle()
        val reloaded = documents.find(copy.path)!!
        assertEquals("only the edit made since the save is put back", "xone\ntwo\nTHREE\nfour\n", text(reloaded))
        assertEquals("Reloaded notes-Pixel.md with your edits", reloaded.notice)
    }

    @Test
    fun `killed between the move and the save, the document comes back under the new file, which it saves without asking`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 0, "x")
        var moved: OpenDocument? = null
        assertTrue(documents.move(document, PathFile(copy), FileStamp(0, copy.lastModified()), savingAs = true) { moved = it })
        main.idle()
        val made = checkNotNull(moved)
        assertTrue(made.dirty)
        assertFalse("nothing merges from a file that holds none of the document's versions", made.canMerge)
        made.document.journal!!.flush()

        val after = testDocuments(killed())
        main.idle()
        assertEquals(listOf(copy.path), after.restored.map { it.key })
        val reopened = open(after, PathFile(copy))
        assertEquals("xone\ntwo\nthree\n", text(reopened))
        assertTrue(reopened.dirty)
        reopened.save()
        main.idle()
        assertEquals(SaveState.Idle, reopened.saveState)
        assertEquals("xone\ntwo\nthree\n", copy.readText())
        assertEquals("one\ntwo\nthree\n", notes.readText())
    }

    @Test
    fun `a document that still reads the file it was opened from cannot be saved as a new file`() {
        // Not copied on opening, so that the document reads its file.
        val documents = testDocuments(dir, copyLimit = 0)
        val document = open(documents, PathFile(notes))
        type(document, 0, "x")
        assertTrue(document.readsFile)
        assertFalse(document.canSaveAs)
        assertFalse(documents.move(document, PathFile(copy), FileStamp(0, null), savingAs = true))
        assertEquals("", copy.readText())
    }

    @Test
    fun `text recovered from a kept journal can be saved as a new file`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 0, "x")
        notes.writeText("changed elsewhere\n")
        documents.reloadSettingAside(document)
        main.idle()
        val recovered = open(documents, RecoveredFile(documents.kept.single()))
        type(recovered, 0, "x")
        val before = text(recovered)
        assertTrue(recovered.canSaveAs)
        assertTrue(documents.kept.single().dirty)

        val moved = saveAs(documents, recovered, copy)
        assertEquals(before, copy.readText())
        assertEquals(copy.path, moved.key)
        assertEquals("the kept journal stays on Home", 1, documents.kept.size)
        assertNull("its row no longer reads the document that left it", documents.kept.single().document)
        assertFalse(documents.kept.single().dirty)
        assertEquals(copy.path, documents.recents.files.first().key)
    }
}
