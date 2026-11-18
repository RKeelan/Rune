package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.Looper
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.testDocuments
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * The record of the editor's tabs, and every tab coming back after Android kills Rune: those never edited as tabs that open their
 * files only when asked, those edited with their journals, in the order they had, less any closed, and never twice.
 */
@RunWith(RobolectricTestRunner::class)
class TabsRecordTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var storage: File
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        dir = folder.newFolder()
        storage = folder.newFolder()
        for (name in listOf("a.md", "b.md", "c.md")) File(dir, name).writeText("# $name\n")
    }

    private fun documents(root: File = storage) = testDocuments(root, recordTabs = true).also { main.idle() }

    private fun open(documents: Documents, name: String): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(PathFile(File(dir, name))) { opened = it }
        main.idle()
        return checkNotNull(opened) { "$name did not open" }
    }

    private fun edit(document: OpenDocument) {
        document.document.replace(0, 0, "x".toByteArray(), 0)
        document.onEdited(hasSelection = false)
        document.document.journal!!.flush()
    }

    /** The app's storage as the app being killed now would leave it, copied, so that what the old process holds open is left alone. */
    private fun killed(): File {
        val root = folder.newFolder()
        storage.copyRecursively(root)
        return root
    }

    private fun names(documents: Documents) = documents.tabs.map { it.name }

    @Test
    fun `every tab comes back after a kill, in its place, an edited one with its edits and the others to open when asked`() {
        val documents = documents()
        open(documents, "a.md")
        edit(open(documents, "b.md"))
        open(documents, "c.md")
        documents.shown = File(dir, "b.md").path

        val after = documents(killed())
        assertEquals(listOf("a.md", "b.md", "c.md"), names(after))
        assertTrue(after.tabs.all { it is RestoredDocument })
        assertEquals("only the edited one has unsaved edits", listOf(false, true, false), after.tabs.map { it.dirty })
        assertEquals(File(dir, "b.md").path, after.shown)

        // One never edited opens its file afresh, in its place.
        val clean = after.tabs[0]
        var opened: OpenDocument? = null
        after.open(PathFile(File(dir, "a.md"))) { opened = it }
        main.idle()
        assertEquals(listOf("a.md", "b.md", "c.md"), names(after))
        assertTrue(after.tabs[0] === opened)
        assertFalse(clean in after.tabs)
    }

    @Test
    fun `the tab shown last survives a start that knows no tab shown, and outlasts the record's next write`() {
        val documents = documents()
        open(documents, "a.md")
        open(documents, "b.md")
        documents.shown = File(dir, "b.md").path

        val root = killed()
        val after = documents(root)
        // As an activity with no saved state, before it knows which tab was shown.
        after.shown = null
        after.close(after.tabs[0])
        assertEquals(File(dir, "b.md").path, after.shown)
        assertEquals(File(dir, "b.md").path, documents(killedFrom(root)).shown)
    }

    @Test
    fun `the tab shown last follows a move a kill interrupted to the key its journal is under`() {
        val documents = documents()
        val b = open(documents, "b.md")
        edit(b)
        val other = File(dir, "elsewhere.md").path
        val root = killed()
        recordMove(root, from = other, to = b.key, shown = other)
        assertEquals(b.key, documents(root).shown)
    }

    @Test
    fun `a tab closed while Undo is offered stays closed after a kill if it had no edits, and comes back by its journal if it had`() {
        val documents = documents()
        val a = open(documents, "a.md")
        open(documents, "b.md")
        documents.close(a)
        var after = documents(killed())
        assertEquals(listOf("b.md"), names(after))

        documents.undoClose(a, 0)
        edit(a)
        documents.close(a)
        after = documents(killed())
        assertEquals("its journal, which only closing for good deletes, brings it back after the others", listOf("b.md", "a.md"), names(after))
        assertTrue(after.tabs[1].dirty)
    }

    @Test
    fun `Undo puts a tab back in the record`() {
        val documents = documents()
        val a = open(documents, "a.md")
        open(documents, "b.md")
        val at = documents.close(a)
        documents.undoClose(a, at)
        assertEquals(listOf("a.md", "b.md"), names(documents(killed())))
    }

    @Test
    fun `a tab keeps its file's name though the file has left the recent files`() {
        val documents = documents()
        val a = open(documents, "a.md")
        documents.recents.forget(a.key)
        val after = documents(killed())
        assertEquals(listOf("a.md"), names(after))
        assertEquals("a.md", after.identityOf(a.key)?.name)
    }

    @Test
    fun `a journal the record does not have comes back after the recorded tabs`() {
        val documents = documents()
        open(documents, "a.md")
        val b = open(documents, "b.md")
        edit(b)
        // As a record written before b had a tab.
        File(
            storage,
            "tabs.json",
        ).writeText("""{"tabs":[{"file":{"key":"${File(dir, "a.md").path.replace("\\", "\\\\")}","name":"a.md","location":"","openedAt":0}}]}""")
        assertEquals(listOf("a.md", "b.md"), names(documents(killed())))
    }

    /** Writes a record of one tab, of [from], whose document was being moved to [to], with [shown] the tab shown last. */
    private fun recordMove(root: File, from: String, to: String, shown: String? = null) {
        val json = Json { encodeDefaults = false }
        val tab = RecordedTab(RecentFile(from, File(from).name, "", 0), RecentFile(to, File(to).name, "", 0))
        File(root, "tabs.json").writeText(json.encodeToString(RecordedTabs(listOf(tab), shown)))
    }

    /** A copy of the storage in [root], as a process using it being killed now would leave it. */
    private fun killedFrom(root: File): File {
        val copy = folder.newFolder()
        root.copyRecursively(copy, overwrite = true)
        return copy
    }

    @Test
    fun `a tab whose move a kill interrupted comes back once, under the key its journal is under`() {
        val documents = documents()
        val b = open(documents, "b.md")
        edit(b)
        val journalled = b.key
        val other = File(dir, "elsewhere.md").path

        // The journal had been moved to the new key.
        var root = killed()
        recordMove(root, from = other, to = journalled)
        assertEquals(listOf(journalled), documents(root).tabs.map { it.key })

        // The journal had not been moved yet.
        root = killed()
        recordMove(root, from = journalled, to = other)
        assertEquals(listOf(journalled), documents(root).tabs.map { it.key })
    }

    @Test
    fun `a tab never edited whose file has gone stays, saying why, until closed`() {
        val documents = documents()
        open(documents, "a.md")
        val root = killed()
        val after = documents(root)
        File(dir, "a.md").delete()
        var why: String? = null
        after.open(PathFile(File(dir, "a.md")), onFailed = { why = it }) {}
        main.idle()
        assertNotNull(why)
        assertFalse("it has no edits to keep", why!!.contains(Documents.EDITS_KEPT))
        val tab = after.tabs.single()
        assertTrue(tab is RestoredDocument)

        after.close(tab)
        after.finishClose(tab)
        main.idle()
        assertEquals(emptyList<ListedDocument>(), after.tabs.toList())
        assertEquals("closed, it does not come back", emptyList<String>(), names(documents(root)))
    }

    @Test
    fun `a record that cannot be read leaves the tabs to the journals, as without one`() {
        val documents = documents()
        edit(open(documents, "a.md"))
        open(documents, "b.md")
        val root = killed()
        File(root, "tabs.json").writeText("{not json")
        assertEquals(listOf("a.md"), names(documents(root)))
    }

    /** A file whose grant has lapsed, as a temporary one from another app's "Open in another app" does when the process dies. */
    private class NoAccess(private val file: PathFile) : DocumentFile by file {
        override fun open(cancel: CancellationSignal?): ByteSource = throw SecurityException("Permission Denial")

        override fun stamp(cancel: CancellationSignal?): FileStamp? = throw SecurityException("Permission Denial")
    }

    @Test
    fun `a tab never edited whose file Rune may no longer read says how to give it back, and stays`() {
        val documents = documents()
        open(documents, "a.md")
        val after = documents(killed())
        var why: String? = null
        after.open(NoAccess(PathFile(File(dir, "a.md"))), onFailed = { why = it }) {}
        main.idle()
        assertEquals("No access to a.md: send it to Rune again from its app, or choose it with Open.", why)
        assertTrue(after.tabs.single() is RestoredDocument)
    }
}
