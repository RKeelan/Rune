package com.rkeelan.rune.editor

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** Enter, from the keyboard or a hardware key, continues a Markdown list item or quote, and ends or outdents an empty item. */
@RunWith(RobolectricTestRunner::class)
class ListEnterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun editor(text: String, name: String = "list.md"): Pair<EditorView, OpenDocument> {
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

    @Test
    fun `Enter continues an item, the text typed after it lands after the marker, and Undo takes both back`() {
        val (view, document) = editor("- milk\n")
        view.moveCursorTo(6)
        view.typeAsKeyboard("\n")
        assertEquals("- milk\n- \n", document.text())
        assertEquals(9L, view.cursor())
        view.typeAsKeyboard("eggs")
        assertEquals("- milk\n- eggs\n", document.text())
        assertEquals(13L, view.cursor())
        view.undo()
        assertEquals("- milk\n- \n", document.text())
        view.undo()
        assertEquals("- milk\n", document.text())
        assertEquals(6L, view.cursor())
    }

    @Test
    fun `Enter on an empty item ends the list`() {
        val (view, document) = editor("1. one\n2. \n")
        view.moveCursorTo(10)
        view.typeAsKeyboard("\n")
        assertEquals("1. one\n\n", document.text())
        assertEquals(7L, view.cursor())
        view.undo()
        assertEquals("1. one\n2. \n", document.text())
    }

    @Test
    fun `Enter on an empty nested item outdents it, then ends the list`() {
        val (view, document) = editor("- a\n  - b\n")
        view.moveCursorTo(9)
        view.typeAsKeyboard("\n")
        assertEquals("- a\n  - b\n  - \n", document.text())
        view.typeAsKeyboard("\n")
        assertEquals("- a\n  - b\n- \n", document.text())
        assertEquals(12L, view.cursor())
        view.typeAsKeyboard("\n")
        assertEquals("- a\n  - b\n\n", document.text())
        assertEquals(10L, view.cursor())
    }

    @Test
    fun `Enter in the middle of an item splits it`() {
        val (view, document) = editor("- [x] milkeggs\n")
        view.moveCursorTo(10)
        view.typeAsKeyboard("\n")
        assertEquals("- [x] milk\n- [ ] eggs\n", document.text())
        assertEquals(17L, view.cursor())
    }

    @Test
    fun `Enter replaces a selection with the next item`() {
        val (view, document) = editor("> - one two\n")
        view.showSelected(7, 11)
        view.typeAsKeyboard("\n")
        assertEquals("> - one\n> - \n", document.text())
        assertEquals(12L, view.cursor())
    }

    @Test
    fun `a hardware Enter continues an item too`() {
        val (view, document) = editor("* one\n")
        view.moveCursorTo(5)
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        assertEquals("* one\n* \n", document.text())
        assertEquals(8L, view.cursor())
    }

    @Test
    fun `Enter in a file that is not Markdown types a plain newline`() {
        val (view, document) = editor("- milk\n", name = "list.txt")
        view.moveCursorTo(6)
        view.typeAsKeyboard("\n")
        assertEquals("- milk\n\n", document.text())
        assertEquals(7L, view.cursor())
    }
}
