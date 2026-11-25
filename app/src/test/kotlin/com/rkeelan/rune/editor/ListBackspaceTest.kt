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

/** Backspace, from a hardware key or the keyboard, at the start of a Markdown item's or quoted line's text outdents it. */
@RunWith(RobolectricTestRunner::class)
class ListBackspaceTest {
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

    private fun EditorView.backspace() {
        onKeyDown(KeyEvent.KEYCODE_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
    }

    @Test
    fun `Backspace outdents a nested item to its parent, and Undo puts it back`() {
        val (view, document) = editor("- a\n  - b\n")
        view.moveCursorTo(8)
        view.backspace()
        assertEquals("- a\n- b\n", document.text())
        assertEquals(6L, view.cursor())
        view.undo()
        assertEquals("- a\n  - b\n", document.text())
        assertEquals(8L, view.cursor())
    }

    @Test
    fun `Backspace removes the marker of an item that is not indented, then deletes as usual`() {
        val (view, document) = editor("x\n- [ ] milk\n")
        view.moveCursorTo(8)
        view.backspace()
        assertEquals("x\nmilk\n", document.text())
        assertEquals(2L, view.cursor())
        view.backspace()
        assertEquals("xmilk\n", document.text())
        assertEquals(1L, view.cursor())
    }

    @Test
    fun `Backspace removes the innermost quote`() {
        val (view, document) = editor("> > quote\n")
        view.moveCursorTo(4)
        view.backspace()
        assertEquals("> quote\n", document.text())
        assertEquals(2L, view.cursor())
    }

    @Test
    fun `the outdent is an undo step apart from the deletions before it`() {
        val (view, document) = editor("- ab\n")
        view.moveCursorTo(4)
        view.backspace()
        view.backspace()
        assertEquals("- \n", document.text())
        view.backspace()
        assertEquals("\n", document.text())
        view.undo()
        assertEquals("- \n", document.text())
        view.undo()
        assertEquals("- ab\n", document.text())
    }

    @Test
    fun `a keyboard's one-character deletion outdents an item too`() {
        val (view, document) = editor("1. one\n    1. two\n")
        view.moveCursorTo(14)
        EditorInputConnection(view, view.imeEditable).deleteSurroundingText(1, 0)
        assertEquals("1. one\n1. two\n", document.text())
        assertEquals(10L, view.cursor())
    }

    @Test
    fun `Backspace outdents an item in a document whose lines end in CR LF`() {
        val (view, document) = editor("- a\r\n  - b\r\n")
        view.moveCursorTo(9)
        view.backspace()
        assertEquals("- a\r\n- b\r\n", document.text())
        assertEquals(7L, view.cursor())
    }

    @Test
    fun `Backspace elsewhere deletes a character`() {
        val (view, document) = editor("- milk\n")
        view.moveCursorTo(3)
        view.backspace()
        assertEquals("- ilk\n", document.text())
        view.moveCursorTo(1)
        view.backspace()
        assertEquals(" ilk\n", document.text())
    }

    @Test
    fun `Backspace with a selection deletes it`() {
        val (view, document) = editor("- milk\n")
        view.showSelected(2, 4)
        view.backspace()
        assertEquals("- lk\n", document.text())
    }

    @Test
    fun `Backspace in a file that is not Markdown deletes a character`() {
        val (view, document) = editor("- milk\n", name = "list.txt")
        view.moveCursorTo(2)
        view.backspace()
        assertEquals("-milk\n", document.text())
        assertEquals(1L, view.cursor())
    }
}
