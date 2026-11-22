package com.rkeelan.rune.editor

import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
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
import org.robolectric.annotation.GraphicsMode

/**
 * A CR LF is one line break: its CR is not drawn, no caret or selection end rests between it and its LF, and the arrow keys,
 * Backspace, Delete, and the keyboard's calls step over or remove both bytes together. The file's bytes are kept as they are.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LineEndingsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())

    private var clock = SystemClock.uptimeMillis() + 10_000

    private fun editor(text: String): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        main.idle()
        return view to document
    }

    private fun OpenDocument.text() = String(document.tree.bytes(0, document.length.toInt()), Charsets.UTF_8)

    private fun EditorView.selection() = position().let { it.selectionStart to it.selectionEnd }

    private fun EditorView.cursorAt(offset: Long) = assertEquals(offset to offset, selection())

    private fun EditorView.press(keyCode: Int, meta: Int = 0) {
        onKeyDown(keyCode, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
    }

    private fun EditorView.keyboard(): InputConnection = checkNotNull(onCreateInputConnection(EditorInfo()))

    private fun tap(view: EditorView, x: Float, y: Float) {
        val down = clock
        val press = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0)
        view.onTouchEvent(press)
        press.recycle()
        val lift = MotionEvent.obtain(down, down + 50, MotionEvent.ACTION_UP, x, y, 0)
        view.onTouchEvent(lift)
        lift.recycle()
        clock += 1_000
    }

    @Test
    fun `the CR of a CR LF is not drawn`() {
        val (view, _) = editor("one\r\ntwo\r\n\r\nthree")
        assertEquals(listOf("one", "two", "", "three"), view.textsOnScreen.map { it.toString() })
    }

    @Test
    fun `a tap past a line's end puts the cursor before its CR, where typing goes`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        val (_, y) = checkNotNull(view.pointAt(0))
        tap(view, 900f, y)
        view.cursorAt(3)
        view.typeAsKeyboard("!")
        assertEquals("one!\r\ntwo\r\n", document.text())
        view.cursorAt(4)
    }

    @Test
    fun `End goes to just before the CR, and Home to the line's start`() {
        val (view, _) = editor("one\r\ntwo\r\nthree")
        view.moveCursorTo(6)
        view.press(KeyEvent.KEYCODE_MOVE_END)
        view.cursorAt(8)
        view.press(KeyEvent.KEYCODE_MOVE_HOME)
        view.cursorAt(5)
        view.press(KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_SHIFT_ON)
        assertEquals(5L to 8L, view.selection())
    }

    @Test
    fun `Right at a line's end goes to the next line's start, and Left at its start back before the CR`() {
        val (view, _) = editor("one\r\ntwo\r\n")
        view.moveCursorTo(3)
        view.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        view.cursorAt(5)
        view.press(KeyEvent.KEYCODE_DPAD_LEFT)
        view.cursorAt(3)
        view.press(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.META_SHIFT_ON)
        assertEquals("Shift+Right selects the whole break", 3L to 5L, view.selection())
    }

    @Test
    fun `Backspace at a line's start and Delete at its end remove both bytes of a CR LF`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        view.moveCursorTo(5)
        view.press(KeyEvent.KEYCODE_DEL)
        assertEquals("onetwo\r\n", document.text())
        view.cursorAt(3)
        view.undo()
        assertEquals("one\r\ntwo\r\n", document.text())
        view.moveCursorTo(3)
        view.press(KeyEvent.KEYCODE_FORWARD_DEL)
        assertEquals("onetwo\r\n", document.text())
        view.cursorAt(3)
    }

    @Test
    fun `an LF on its own is still one byte to step over and delete`() {
        val (view, document) = editor("one\ntwo\r\n")
        view.moveCursorTo(3)
        view.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        view.cursorAt(4)
        view.press(KeyEvent.KEYCODE_DEL)
        assertEquals("onetwo\r\n", document.text())
    }

    @Test
    fun `a cursor or selection put between a CR and its LF goes before the CR`() {
        val (view, _) = editor("one\r\ntwo\r\n")
        view.moveCursorTo(4)
        view.cursorAt(3)
        view.showSelected(1, 9)
        assertEquals(1L to 8L, view.selection())
    }

    @Test
    fun `a line exactly as long as a block, ending in CR LF, is laid out whole, scrolling down or up`() {
        val long = "x".repeat(Blocks.MAX_BLOCK)
        val text = "$long\r\nnext\r\n" + (0 until 200).joinToString("") { "line $it\r\n" }
        val (view, _) = editor(text)
        val next = Blocks.MAX_BLOCK + 2L
        val lines = listOf(0L, next, next + 6, next + 14)
        // Scrolling down lays out each block after the one before, and up, each before the one after.
        val down = ArrayList<Long>()
        while (down.size < lines.size) {
            val start = view.position().anchor.start
            if (start != down.lastOrNull()) down += start
            view.scrollByPixels(10)
        }
        assertEquals(lines, down)
        val up = ArrayList<Long>()
        while (up.lastOrNull() != 0L) {
            view.scrollByPixels(-10)
            val start = view.position().anchor.start
            if (start != up.lastOrNull()) up += start
        }
        assertEquals(lines.reversed(), up)
        assertEquals(long, view.textsOnScreen.first().toString())
    }

    @Test
    fun `the keyboard's delete before a line's start and after its end take the whole CR LF`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        view.moveCursorTo(5)
        view.keyboard().deleteSurroundingText(1, 0)
        assertEquals("onetwo\r\n", document.text())
        view.cursorAt(3)
        view.undo()
        view.moveCursorTo(3)
        view.keyboard().deleteSurroundingText(0, 1)
        assertEquals("onetwo\r\n", document.text())
        view.cursorAt(3)
        view.undo()
        view.undo()
        view.moveCursorTo(5)
        view.keyboard().deleteSurroundingTextInCodePoints(1, 0)
        assertEquals("onetwo\r\n", document.text())
        view.cursorAt(3)
    }

    @Test
    fun `the keyboard's cursor steps over a CR LF one way and back before it the other`() {
        val (view, _) = editor("one\r\ntwo\r\n")
        view.moveCursorTo(3)
        view.keyboard().setSelection(4, 4)
        view.cursorAt(5)
        view.keyboard().setSelection(4, 4)
        view.cursorAt(3)
        view.keyboard().setSelection(1, 4)
        assertEquals(1L to 5L, view.selection())
    }

    @Test
    fun `the keyboard's replacements and composing text take a CR LF whole`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        view.keyboard().replaceText(4, 6, "X", 1, null)
        assertEquals("oneXwo\r\n", document.text())
        view.undo()
        assertEquals("one\r\ntwo\r\n", document.text())
        val keyboard = view.keyboard()
        keyboard.setComposingRegion(4, 7)
        keyboard.commitText("Y", 1)
        assertEquals("oneYo\r\n", document.text())
        view.cursorAt(4)
    }

    @Test
    fun `Undo puts the cursor back outside a CR LF`() {
        val (view, document) = editor("one\r\ntwo\r\n")
        view.moveCursorTo(5)
        view.press(KeyEvent.KEYCODE_DEL)
        view.typeAsKeyboard("-")
        view.undo()
        view.undo()
        assertEquals("one\r\ntwo\r\n", document.text())
        view.cursorAt(5)
    }
}
