package com.rkeelan.rune.editor

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import com.rkeelan.rune.core.ImeWindowPolicy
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

/**
 * Tab, from the bar, the keyboard, or a hardware key, nests a Markdown list item with the cursor right after its marker, and Shift+Tab
 * outdents it; anywhere else, Tab types a tab.
 */
@RunWith(RobolectricTestRunner::class)
class ListTabTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun editor(text: String, name: String = "list.md", policy: ImeWindowPolicy = ImeWindowPolicy()): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, name, text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.windowPolicy = policy
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        shadowOf(Looper.getMainLooper()).idle()
        return view to document
    }

    private fun OpenDocument.text() = String(document.tree.bytes(0, document.length.toInt()))

    private fun EditorView.cursor() = position().selectionEnd

    private fun EditorView.key(keyCode: Int, shift: Boolean = false) {
        val event = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, keyCode, 0, if (shift) KeyEvent.META_SHIFT_ON else 0)
        onKeyDown(keyCode, event)
    }

    @Test
    fun `Tab right after the marker nests the item, and is undone in a step of its own`() {
        val (view, document) = editor("- milk\n- ")
        view.moveCursorTo(9)
        view.tab()
        assertEquals("- milk\n  - ", document.text())
        assertEquals(11L, view.cursor())
        view.typeAsKeyboard("eggs")
        assertEquals("- milk\n  - eggs", document.text())
        view.undo()
        assertEquals("- milk\n  - ", document.text())
        view.undo()
        assertEquals("- milk\n- ", document.text())
    }

    @Test
    fun `a space typed after a nested task box is undone apart from the nesting`() {
        val (view, document) = editor("1. [ ] milk\n2. [ ]")
        view.moveCursorTo(18)
        view.tab()
        assertEquals("1. [ ] milk\n   2. [ ]", document.text())
        view.typeAsKeyboard(" ")
        view.undo()
        assertEquals("1. [ ] milk\n   2. [ ]", document.text())
    }

    @Test
    fun `Tab elsewhere on the line, or in a file that is not Markdown, types a tab`() {
        val (view, document) = editor("- milk")
        view.moveCursorTo(4)
        view.tab()
        assertEquals("- mi\tlk", document.text())

        val (plain, text) = editor("- milk\n- ", name = "list.txt")
        plain.moveCursorTo(9)
        plain.tab()
        assertEquals("- milk\n- \t", text.text())
    }

    @Test
    fun `a tab from the keyboard nests the item too`() {
        val (view, document) = editor("- milk\n- eggs")
        view.moveCursorTo(9)
        view.typeAsKeyboard("\t")
        assertEquals("- milk\n  - eggs", document.text())
        assertEquals(11L, view.cursor())
    }

    @Test
    fun `a hardware Tab nests the item, and Shift+Tab outdents it`() {
        val (view, document) = editor("- milk\n- eggs")
        view.moveCursorTo(9)
        view.key(KeyEvent.KEYCODE_TAB)
        assertEquals("- milk\n  - eggs", document.text())
        view.key(KeyEvent.KEYCODE_TAB, shift = true)
        assertEquals("- milk\n- eggs", document.text())
        assertEquals(9L, view.cursor())
        view.key(KeyEvent.KEYCODE_TAB, shift = true)
        assertEquals("- milk\n- eggs", document.text())
    }

    @Test
    fun `Tab with a selection across lines nests every item in it, and keeps it selected`() {
        val (view, document) = editor("- milk\n- eggs\n  - brown\n- tea")
        view.showSelected(7, 24)
        view.tab()
        assertEquals("- milk\n  - eggs\n    - brown\n- tea", document.text())
        assertEquals(7L, view.position().selectionStart)
        assertEquals(28L, view.position().selectionEnd)
        view.undo()
        assertEquals("- milk\n- eggs\n  - brown\n- tea", document.text())
    }

    @Test
    fun `Shift+Tab outside a list item, or on a selection with none, does nothing`() {
        val (view, document) = editor("- milk\none\ntwo")
        view.moveCursorTo(4)
        view.key(KeyEvent.KEYCODE_TAB, shift = true)
        assertEquals("- milk\none\ntwo", document.text())
        view.showSelected(7, 14)
        view.key(KeyEvent.KEYCODE_TAB, shift = true)
        assertEquals("- milk\none\ntwo", document.text())
        assertEquals(7L, view.position().selectionStart)
        assertEquals(14L, view.position().selectionEnd)
    }

    @Test
    fun `a selection made from its end keeps its direction`() {
        val (view, document) = editor("- milk\n- eggs\n  - brown\n- tea")
        val connection = view.onCreateInputConnection(EditorInfo())!!
        connection.setSelection(24, 7)
        view.tab()
        assertEquals("- milk\n  - eggs\n    - brown\n- tea", document.text())
        assertEquals(28L, view.position().selectionStart)
        assertEquals(7L, view.position().selectionEnd)
    }

    @Test
    fun `a tab from the keyboard finishes the word it is composing, so that its next word does not replace it`() {
        val (view, document) = editor("- milk\n- eggs")
        view.moveCursorTo(9)
        val connection = view.onCreateInputConnection(EditorInfo())!!
        connection.setComposingRegion(9, 13)
        connection.commitText("\t", 1)
        assertEquals("- milk\n  - eggs", document.text())
        connection.setComposingText("x", 1)
        assertEquals("- milk\n  - xeggs", document.text())
    }

    @Test
    fun `a selection keeps its place when the edit moves the keyboard's window`() {
        val text = (0 until 200).joinToString("") { "- line %03d\n".format(it) }
        // A small window, which an edit near its end moves at once.
        val (view, document) = editor(text, policy = ImeWindowPolicy(radius = 200, margin = 199, quietMillis = 0))
        view.showSelected(1320, 1479)
        view.tab()
        assertEquals("  - line 120\n", document.text().substring(1320, 1333))
        assertEquals(1320L, view.position().selectionStart)
        assertEquals(1509L, view.position().selectionEnd)
    }
}
