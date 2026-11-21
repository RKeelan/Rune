package com.rkeelan.rune.editor

import android.os.Looper
import android.text.Selection
import android.view.KeyEvent
import android.view.View
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** Open line, from the menu or Ctrl+Shift+Enter, breaks the line at the cursor and leaves the cursor before the break. */
@RunWith(RobolectricTestRunner::class)
class OpenLineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun editor(text: String, name: String = "log.md"): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, name, text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        shadowOf(Looper.getMainLooper()).idle()
        return view to document
    }

    private fun OpenDocument.text() = String(document.tree.bytes(0, document.length.toInt()))

    private fun EditorView.cursor() = position().selectionEnd

    /** The selection the keyboard is shown, in its window. */
    private fun EditorView.keyboardSelection() = Selection.getSelectionStart(imeEditable) to Selection.getSelectionEnd(imeEditable)

    private fun ctrlShiftEnter() = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)

    @Test
    fun `at the start of the document it opens an empty first line with the cursor on it, and the top stays on screen`() {
        val log = (0 until 2_000).joinToString("") { "Entry $it of the log.\n" }
        val (view, document) = editor(log)
        view.moveCursorTo(0)
        view.openLine()
        view.openLine()
        assertEquals("\n\n$log", document.text())
        assertEquals(0L, view.cursor())
        assertEquals(ScrollAnchor(0), view.position().anchor)
        assertEquals(0L, view.topRow!!.first)
        assertTrue(view.textsOnScreen[0].isBlank())
        assertTrue(view.textsOnScreen[2].startsWith("Entry 0 of"))
        val (_, y) = view.pointAt(0)!!
        assertTrue("the cursor is on the first row", y < view.rowHeight)
        assertEquals(0 to 0, view.keyboardSelection())
        assertTrue(view.imeEditable.startsWith("\n\nEntry 0 of"))
    }

    @Test
    fun `mid-line it breaks the line after the cursor`() {
        val (view, document) = editor("abcdef\n")
        view.moveCursorTo(3)
        view.openLine()
        assertEquals("abc\ndef\n", document.text())
        assertEquals(3L, view.cursor())
        assertEquals(3 to 3, view.keyboardSelection())
        view.typeAsKeyboard("X")
        assertEquals("abcX\ndef\n", document.text())
    }

    @Test
    fun `at the end of the document it adds a line break after the cursor`() {
        val (view, document) = editor("abc")
        view.moveCursorTo(3)
        view.openLine()
        assertEquals("abc\n", document.text())
        assertEquals(3L, view.cursor())
    }

    @Test
    fun `it replaces a selection with the break, leaving the cursor before it`() {
        val (view, document) = editor("abcdef\n")
        view.showSelected(1, 4)
        view.openLine()
        assertEquals("a\nef\n", document.text())
        assertEquals(EditorPosition(ScrollAnchor(0), 1, 1), view.position())
        assertEquals(1 to 1, view.keyboardSelection())
    }

    @Test
    fun `it never continues a list, as Enter does`() {
        val (view, document) = editor("- milk\n")
        view.moveCursorTo(6)
        view.openLine()
        assertEquals("- milk\n\n", document.text())
        assertEquals(6L, view.cursor())
    }

    @Test
    fun `it is an undo step of its own, apart from the typing before it`() {
        val (view, document) = editor("one\n")
        view.moveCursorTo(3)
        view.typeAsKeyboard(" two")
        view.openLine()
        assertEquals("one two\n\n", document.text())
        view.undo()
        assertEquals("one two\n", document.text())
        assertEquals(7L, view.cursor())
        view.redo()
        assertEquals("one two\n\n", document.text())
        view.undo()
        view.undo()
        assertEquals("one\n", document.text())
    }

    @Test
    fun `Ctrl+Shift+Enter opens a line, and Enter alone still moves the cursor past the break`() {
        val (view, document) = editor("abcdef\n")
        view.moveCursorTo(3)
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, ctrlShiftEnter())
        assertEquals("abc\ndef\n", document.text())
        assertEquals(3L, view.cursor())
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        assertEquals("abc\n\ndef\n", document.text())
        assertEquals(4L, view.cursor())
    }

    @Test
    fun `nothing happens while the document takes no edits`() {
        val (view, document) = editor("abcdef\n")
        view.moveCursorTo(3)
        document.beginReload(0L)
        view.openLine()
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, ctrlShiftEnter())
        assertEquals("abcdef\n", document.text())
        assertEquals(3L, view.cursor())
        assertFalse(document.dirty)
    }
}
