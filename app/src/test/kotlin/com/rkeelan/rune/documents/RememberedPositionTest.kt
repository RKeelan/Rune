package com.rkeelan.rune.documents

import android.os.Looper
import android.view.View
import com.rkeelan.rune.editor.EditorPosition
import com.rkeelan.rune.editor.EditorView
import com.rkeelan.rune.editor.ScrollAnchor
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File

/**
 * Where the editor was in a document, kept in the record of the tabs and among the recent files, so that a tab restored after
 * Android kills Rune, and a recent file closed and opened again, return there, and a file changed since opens near it.
 */
@RunWith(RobolectricTestRunner::class)
class RememberedPositionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var storage: File
    private lateinit var notes: File
    private val main get() = shadowOf(Looper.getMainLooper())

    private val lines = (0 until 2_000).joinToString("") { "Line $it of the test file.\n" }

    // The start of line 1,000, and an offset partway along it.
    private val lineStart = lines.indexOf("Line 1000 ").toLong()
    private val within = lineStart + 7

    @Before
    fun setUp() {
        dir = folder.newFolder()
        storage = folder.newFolder()
        notes = File(dir, "notes.md").apply { writeText(lines) }
    }

    private fun documents(root: File = storage) = testDocuments(root, recordTabs = true).also { main.idle() }

    private fun open(documents: Documents, at: OpenAt = OpenAt.Remembered, file: DocumentFile = PathFile(notes)): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(file, at) { opened = it }
        main.idle()
        return checkNotNull(opened) { "${file.name} did not open" }
    }

    /** The app's storage as the app being killed now would leave it, copied, so that what the old process holds open is left alone. */
    private fun killed(): File {
        val root = folder.newFolder()
        storage.copyRecursively(root)
        return root
    }

    private fun closeForGood(documents: Documents, document: ListedDocument) {
        documents.close(document)
        documents.finishClose(document)
        main.idle()
    }

    private val deep get() = EditorPosition(ScrollAnchor(lineStart, 0, 12), within, within + 4)

    @Test
    fun `a tab restored after a kill opens where the editor was, with its selection`() {
        val documents = documents()
        open(documents).position = deep
        documents.rememberPositions()

        val after = documents(killed())
        assertTrue(after.tabs.single() is RestoredDocument)
        assertEquals(deep, open(after).position)
    }

    @Test
    fun `an edited tab restored after a kill opens where the editor was, in its edited text`() {
        val documents = documents()
        val document = open(documents)
        document.document.replace(0, 0, "edited ".toByteArray(), 0)
        document.onEdited(hasSelection = false)
        document.document.journal!!.flush()
        val edited = EditorPosition(ScrollAnchor(lineStart + 7), within + 7, within + 7)
        document.position = edited
        documents.rememberPositions()

        val after = documents(killed())
        assertTrue(after.tabs.single().dirty)
        assertEquals(edited, open(after).position)
    }

    @Test
    fun `a recent file closed and opened again opens where the editor was`() {
        val documents = documents()
        val document = open(documents)
        document.position = deep
        closeForGood(documents, document)
        assertEquals(SavedPosition(lineStart, 0, 12, within, within + 4), documents.recents.files.single().position)

        assertEquals(deep, open(documents).position)
        // And after a kill, from the recent files alone.
        closeForGood(documents, documents.open.single())
        assertEquals(deep, open(documents(killed())).position)
    }

    @Test
    fun `the editor's place is taken from the view showing the document, not where the last view left it`() {
        val documents = documents()
        val document = open(documents)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        main.idle()
        view.moveCursorTo(within)
        view.scrollByPixels(7)
        main.idle()
        val shown = view.position()
        assertNotEquals(0L, shown.anchor.start)
        assertEquals("the document has yet to hear where the view is", EditorPosition.at(0), document.position)
        documents.rememberPositions()

        val after = documents(killed())
        val reopened = open(after)
        val again = EditorView(RuntimeEnvironment.getApplication())
        again.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        again.layout(0, 0, 1080, 1600)
        again.show(reopened)
        main.idle()
        assertEquals(shown, again.position())
    }

    @Test
    fun `a place within a line too long to be one block comes back exactly`() {
        val long = File(dir, "long.md").apply { writeText("# Long\n" + "word ".repeat(20_000) + "\nend\n") }
        val documents = documents()
        val document = open(documents, file = PathFile(long))
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        main.idle()
        // Into one of the line's later segments, a few pixels down it.
        while (view.position().anchor.start < 2 * 8192) view.scrollByPixels(3)
        main.idle()
        val shown = view.position()
        assertTrue("the top is a segment within the line, not its start: $shown", shown.anchor.start in 7 + 8192 until 100_006)
        documents.rememberPositions()

        val root = killed()
        val reopened = open(documents(root), file = PathFile(long))
        assertEquals(shown.anchor, reopened.position.anchor)
        assertNull(reopened.position.jump)

        // Robolectric lays a segment out as one row, so a row within one is checked against the record directly.
        val segment = SavedPosition(7 + 8192, row = 5, pixel = 3)
        assertEquals(EditorPosition(ScrollAnchor(7 + 8192, 5, 3), 0, 0), Documents.restoredPosition(reopened.document.tree, segment))
        // In a line of one block, a top partway along it is moved to the line's start.
        val short = openFile(documents(root), dir, "short.md", "# Short\n" + "word ".repeat(100) + "\n").document.tree
        assertEquals(EditorPosition(ScrollAnchor(0), 0, 0, jump = 20), Documents.restoredPosition(short, SavedPosition(20, row = 5, pixel = 3)))
    }

    @Test
    fun `a restored tab recorded without a position leaves the recent files' position in place`() {
        File(storage, "recents.json").writeText(Json.encodeToString(listOf(RecentFile(notes.path, "notes.md", "", 1, position = SavedPosition(lineStart)))))
        File(storage, "tabs.json").writeText(Json.encodeToString(RecordedTabs(listOf(RecordedTab(RecentFile(notes.path, "notes.md", "", 0))))))

        val documents = documents()
        documents.rememberPositions()
        assertEquals(SavedPosition(lineStart), documents.recents.files.single().position)
        assertEquals(EditorPosition(ScrollAnchor(lineStart), 0, 0), open(documents).position)
    }

    @Test
    fun `opening at the start ignores a remembered position, and a document at its start keeps nothing`() {
        val documents = documents()
        val document = open(documents)
        document.position = deep
        documents.rememberPositions()
        document.position = EditorPosition.at(0)
        closeForGood(documents, document)
        assertNull(documents.recents.files.single().position)

        val other = documents(killed())
        other.recents.remember(mapOf(notes.path to SavedPosition(lineStart)))
        assertEquals(EditorPosition.at(0), open(other, OpenAt.Start).position)
    }

    @Test
    fun `a file shortened since opens near the remembered place, within its text`() {
        val documents = documents()
        open(documents).position = deep
        documents.rememberPositions()
        val root = killed()
        notes.writeText(lines.substring(0, (lineStart - 100).toInt()))

        val position = open(documents(root)).position
        val length = lineStart - 100
        assertEquals(EditorPosition(ScrollAnchor(0), length, length, jump = length), position)
    }

    @Test
    fun `records written before positions were kept still read, and open at the start`() {
        val recents = File(storage, "recents.json")
        recents.writeText("""[{"key":"${notes.path.replace("\\", "\\\\")}","name":"notes.md","location":"","openedAt":1}]""")
        val tabs = File(storage, "tabs.json")
        tabs.writeText(Json.encodeToString(RecordedTabs(listOf(RecordedTab(RecentFile(notes.path, "notes.md", "", 0))))).replace(",\"position\":null", ""))

        val documents = documents()
        assertNull(documents.recents.files.single().position)
        assertTrue(documents.tabs.single() is RestoredDocument)
        assertEquals(EditorPosition.at(0), open(documents).position)
    }

    @Test
    fun `a saved position is clamped to the text, kept on characters, and a top within a line moves to its line`() {
        val tree = openFile(documents(), dir, "small.md", "one\nwé\nthree\n").document.tree
        // The é is two bytes, at 5 and 6.
        assertEquals(
            "a top that starts a line keeps its row and pixels",
            EditorPosition(ScrollAnchor(4, 1, 3), 2, 2),
            Documents.restoredPosition(tree, SavedPosition(4, 1, 3, 2, 2)),
        )
        assertEquals(
            "an offset inside a character moves to its start",
            EditorPosition(ScrollAnchor(4), 5, 5),
            Documents.restoredPosition(tree, SavedPosition(4, selectionStart = 6, selectionEnd = 6)),
        )
        assertEquals(
            "a top within a line is jumped to, and the editor finds its line",
            EditorPosition(ScrollAnchor(0), 0, 0, jump = 5),
            Documents.restoredPosition(tree, SavedPosition(5)),
        )
        assertEquals(
            "offsets past the end are kept at the end",
            EditorPosition(ScrollAnchor(0), 14, 14, jump = 14),
            Documents.restoredPosition(tree, SavedPosition(100, 2, 2, 100, 200)),
        )
    }
}
