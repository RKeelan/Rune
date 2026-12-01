package com.rkeelan.rune.editor

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.SnippetPart
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * A line break the editor puts in takes the ending of the document's first line break, or LF if it has none: Enter, from either
 * keyboard, a list's continuation, Open line, and the line breaks of a snippet and of pasted text, from Paste, Ctrl+V, or the
 * keyboard's clipboard. Each editor waits for its document's line index, since until the index reaches the first line break, the
 * editor types the ending it last found, or LF.
 */
@RunWith(RobolectricTestRunner::class)
class TypedLineBreaksTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun editor(text: String, name: String = "test.txt"): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, name, text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        waitFor("the line index") { document.lineCount != null }
        return view to document
    }

    /** Runs the main thread until [condition] holds. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(2)
        }
    }

    private fun OpenDocument.text() = String(document.tree.bytes(0, document.length.toInt()), Charsets.UTF_8)

    private fun EditorView.cursor() = position().selectionEnd

    private fun EditorView.enter() {
        onKeyDown(KeyEvent.KEYCODE_ENTER, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
    }

    @Test
    fun `Enter types CR LF in a document whose first line break is CR LF`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        view.moveCursorTo(8)
        view.enter()
        assertEquals("one\r\ntwo\r\n\r\n", document.text())
        assertEquals(10L, view.cursor())
    }

    @Test
    fun `Enter types LF in a document whose first line break is LF, whatever the breaks after it`() {
        val (view, document) = editor("one\ntwo\r\n")
        view.moveCursorTo(7)
        view.enter()
        assertEquals("one\ntwo\n\r\n", document.text())
    }

    @Test
    fun `Enter follows the first line break, not the line it is on`() {
        val (view, document) = editor("one\r\ntwo\nthree")
        view.moveCursorTo(14)
        view.enter()
        assertEquals("one\r\ntwo\nthree\r\n", document.text())
    }

    @Test
    fun `Enter types LF in a document with no line break`() {
        val (view, document) = editor("one")
        view.moveCursorTo(3)
        view.enter()
        assertEquals("one\n", document.text())
    }

    @Test
    fun `with its only CR LF deleted, a document types LF`() {
        val (view, document) = editor("one\r\n")
        view.moveCursorTo(0)
        view.onKeyDown(KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL))
        view.moveCursorTo(2)
        view.onKeyDown(KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals("ne", document.text())
        view.enter()
        assertEquals("ne\n", document.text())
    }

    @Test
    fun `the keyboard's Enter types CR LF, and Undo takes both bytes back`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        view.moveCursorTo(3)
        view.typeAsKeyboard("\n")
        assertEquals("one\r\n\r\ntwo\r\n", document.text())
        assertEquals(5L, view.cursor())
        view.undo()
        assertEquals("one\r\ntwo\r\n", document.text())
        assertEquals(3L, view.cursor())
    }

    @Test
    fun `text the keyboard commits, as a paste from its clipboard, takes the document's ending in each line break`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        val keyboard = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        view.moveCursorTo(3)
        keyboard.commitText("a\nb\r\nc", 1)
        assertEquals("onea\r\nb\r\nc\r\ntwo\r\n", document.text())
        assertEquals(10L, view.cursor())
        val (lf, lfDocument) = editor("one\ntwo\n")
        lf.moveCursorTo(3)
        checkNotNull(lf.onCreateInputConnection(EditorInfo())).replaceText(3, 3, "a\r\nb", 1, null)
        assertEquals("onea\nb\ntwo\n", lfDocument.text())
    }

    @Test
    fun `text the keyboard commits without a line break goes in as it is`() {
        val (view, document) = editor("one\r\n")
        view.moveCursorTo(3)
        checkNotNull(view.onCreateInputConnection(EditorInfo())).commitText("a\rb", 1)
        assertEquals("a CR without its LF is not a line break", "onea\rb\r\n", document.text())
    }

    @Test
    fun `a list item continues with CR LF in a CR LF document`() {
        val (view, document) = editor("- milk\r\n", name = "list.md")
        view.moveCursorTo(6)
        view.typeAsKeyboard("\n")
        assertEquals("- milk\r\n- \r\n", document.text())
        assertEquals(10L, view.cursor())
        view.enter()
        assertEquals("Enter on an empty item types a plain CR LF", "- milk\r\n- \r\n\r\n", document.text())
    }

    @Test
    fun `Open line puts in CR LF and leaves the cursor before it`() {
        val (view, document) = editor("abcdef\r\n")
        view.moveCursorTo(3)
        view.openLine()
        assertEquals("abc\r\ndef\r\n", document.text())
        assertEquals(3L, view.cursor())
    }

    @Test
    fun `a snippet's line breaks take the document's ending, and the cursor its place among them`() {
        val (view, document) = editor("one\r\n")
        view.snippets = listOf(Snippet("#L", listOf(SnippetPart.Text("a\nb"), SnippetPart.Cursor, SnippetPart.Text("\nc"))))
        view.moveCursorTo(5)
        view.typeAsKeyboard("#L")
        assertTrue(view.insertSnippet())
        assertEquals("one\r\na\r\nb\r\nc", document.text())
        assertEquals(9L, view.cursor())
    }

    private fun clip(text: String) {
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("test", text))
    }

    @Test
    fun `Paste gives each line break of the clipboard's text the document's ending`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        clip("x\ny\r\nz")
        view.moveCursorTo(3)
        view.paste()
        assertEquals("onex\r\ny\r\nz\r\ntwo\r\n", document.text())
        assertEquals(10L, view.cursor())
        val (lf, lfDocument) = editor("one\ntwo\n")
        lf.moveCursorTo(3)
        lf.paste()
        assertEquals("onex\ny\nz\ntwo\n", lfDocument.text())
    }

    @Test
    fun `Ctrl+V pastes as Paste does, and the clipboard keeps its own line breaks`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        clip("x\ny")
        view.moveCursorTo(3)
        view.onKeyDown(KeyEvent.KEYCODE_V, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0, KeyEvent.META_CTRL_ON))
        assertEquals("onex\r\ny\r\ntwo\r\n", document.text())
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        assertEquals("x\ny", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun `a pasted CR without its LF stays, and before an LF the cursor goes before it`() {
        val (view, document) = editor("one\ntwo\n")
        clip("a\rb\r")
        view.moveCursorTo(3)
        view.paste()
        assertEquals("onea\rb\r\ntwo\n", document.text())
        assertEquals("not between the CR and the LF it now goes with", 6L, view.cursor())
    }
}
