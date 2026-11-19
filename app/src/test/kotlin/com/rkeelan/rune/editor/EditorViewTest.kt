package com.rkeelan.rune.editor

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.rkeelan.rune.documents.SaveState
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
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

/** The editor view's scroll position, kept as an anchor of block, row, and pixel, and its jumps by byte position. */
@RunWith(RobolectricTestRunner::class)
class EditorViewTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val lines = (0 until 2_000).joinToString("") { "Line $it of the test file.\n" }

    private fun editor(text: String = lines): Pair<EditorView, com.rkeelan.rune.documents.OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        shadowOf(Looper.getMainLooper()).idle()
        return view to document
    }

    @Test
    fun `a document opens at its start, with the cursor there`() {
        val (view, _) = editor()
        assertEquals(EditorPosition(ScrollAnchor(0), 0, 0), view.position())
    }

    @Test
    fun `scrolling moves the anchor through the lines, and back`() {
        val (view, _) = editor()
        view.scrollByPixels(10)
        assertEquals(ScrollAnchor(0, 0, 10), view.position().anchor)
        view.scrollByPixels(10_000)
        val far = view.position().anchor
        assertTrue("the top line is far into the file", far.start > 1_000)
        assertEquals("each line is one row", 0, far.row)
        assertEquals("a line starts after a newline", '\n', lines[far.start.toInt() - 1])
        view.scrollByPixels(-10_010)
        assertEquals(ScrollAnchor(0, 0, 0), view.position().anchor)
    }

    @Test
    fun `scrolling stops at the start`() {
        val (view, _) = editor()
        view.scrollByPixels(-500)
        assertEquals(ScrollAnchor(0), view.position().anchor)
    }

    /** Drags a finger up from [y] by each of [steps] in turn, 8 ms apart, and lifts it after a pause, so that it does not fling. */
    private fun dragUp(view: EditorView, y: Float, steps: List<Float>) {
        val down = SystemClock.uptimeMillis()
        var time = down
        var at = y
        fun send(action: Int) {
            val event = MotionEvent.obtain(down, time, action, 500f, at, 0)
            view.onTouchEvent(event)
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN)
        for (step in steps) {
            time += 8
            at -= step
            send(MotionEvent.ACTION_MOVE)
        }
        time += 500
        send(MotionEvent.ACTION_MOVE)
        send(MotionEvent.ACTION_UP)
    }

    @Test
    fun `a drag moves the text as far as the finger moves past the touch slop, fractions of a pixel included`() {
        val (view, _) = editor()
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        dragUp(view, 1_000f, listOf(slop + 2f) + List(20) { 1.5f })
        val (scrolled, _) = editor()
        scrolled.scrollByPixels(32)
        assertEquals(scrolled.position().anchor, view.position().anchor)
    }

    @Test
    fun `a fling goes on through a frame in which it does not move, and stops at the start of the document`() {
        val (view, _) = editor()
        view.scrollByPixels(600)
        view.fling(-5_000)
        assertTrue("flinging", view.flinging)
        // The clock stands still, so the scroller has not moved since the fling began.
        view.computeScroll()
        view.computeScroll()
        assertTrue("still flinging", view.flinging)
        repeat(1_000) {
            if (view.flinging) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                view.computeScroll()
            }
        }
        assertEquals(ScrollAnchor(0), view.position().anchor)
        assertFalse("the fling stopped at the start", view.flinging)
    }

    @Test
    fun `the scrollbar jumps to the line holding a byte position`() {
        val (view, _) = editor()
        view.jumpTo(0.5)
        val anchor = view.position().anchor
        val middle = lines.length / 2
        assertTrue("${anchor.start} is the start of the line holding $middle", anchor.start <= middle && lines.indexOf('\n', anchor.start.toInt()) >= middle)
        assertEquals('\n', lines[anchor.start.toInt() - 1])
    }

    @Test
    fun `a jump to the end shows a screenful, not one line`() {
        val (view, _) = editor()
        view.jumpTo(1.0)
        val anchor = view.position().anchor
        assertTrue(anchor.start < lines.length - 20 * 27)
        assertTrue(anchor.start > lines.length - 200 * 27)
    }

    @Test
    fun `a line of more than 8 KB is laid out in segments`() {
        val long = "word ".repeat(10_000) + "\nend\n"
        val (view, _) = editor(long)
        val starts = ArrayList<Long>()
        repeat(2_000) {
            view.scrollByPixels(10)
            val start = view.position().anchor.start
            if (start != starts.lastOrNull()) starts += start
        }
        // Segments of ASCII start every 8 KB, mid-line, then the next line, "end", and the empty line after it.
        assertEquals(listOf(0L, 8192, 16384, 24576, 32768, 40960, 49152, 50001, 50005), starts)
    }

    @Test
    fun `the editor keeps its position in the document when it shows another`() {
        val (view, document) = editor()
        view.scrollByPixels(3_000)
        val where = view.position()
        view.show(null)
        assertEquals(where, document.position)
        view.show(document)
        assertEquals(where.anchor, view.position().anchor)
    }

    @Test
    fun `typing goes through the keyboard's window into the document`() {
        val (view, document) = editor()
        view.moveCursorTo(5)
        view.typeAsKeyboard("zero ")
        assertEquals("Line zero 0 of", String(document.document.tree.bytes(0, 14)))
        assertEquals(10L, view.position().selectionEnd)
        assertTrue(document.dirty)
        view.undo()
        assertEquals("Line 0 of", String(document.document.tree.bytes(0, 9)))
    }

    @Test
    fun `Tab types a tab in place of the selection, and Undo takes it back`() {
        val (view, document) = editor()
        view.showSelected(5, 6)
        view.tab()
        assertEquals("Line 	 of", String(document.document.tree.bytes(0, 9)))
        assertEquals(6L, view.position().selectionStart)
        assertEquals(6L, view.position().selectionEnd)
        assertTrue(document.dirty)
        view.undo()
        assertEquals("Line 0 of", String(document.document.tree.bytes(0, 9)))
    }

    @Test
    fun `a save keeps the text on screen while the pages of the file it wrote are read`() {
        val (view, document) = editor()
        val main = shadowOf(Looper.getMainLooper())
        view.moveCursorTo(0)
        view.typeAsKeyboard("x")
        main.idle()
        val shown = view.textsOnScreen.map { it.toString() }
        assertTrue(shown.first().startsWith("xLine 0"))
        val before = document.document.buffers.original
        document.save()
        // A task at a time, so that the screen is seen as the save makes its file the original, before any of that file's pages
        // can have been read.
        waitFor(main, "the save's file to become the original", oneTask = true) { document.document.buffers.original !== before }
        assertEquals(shown, view.textsOnScreen.map { it.toString() })

        waitFor(main, "the save") { document.saveState == SaveState.Idle && !document.dirty }
        assertEquals(shown, view.textsOnScreen.map { it.toString() })
    }

    /** Runs the main thread, all its tasks or [oneTask] at a time, until [condition] holds. */
    private fun waitFor(main: ShadowLooper, what: String, oneTask: Boolean = false, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "No $what within 10 seconds" }
            when {
                main.isIdle -> Thread.sleep(1)
                oneTask -> main.runOneTask()
                else -> main.idle()
            }
        }
    }
}
