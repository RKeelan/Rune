package com.rkeelan.rune.editor

import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import com.rkeelan.rune.core.MergedOverlap
import com.rkeelan.rune.core.Replacement
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/**
 * The cursor's handle: a tap shows it under the cursor, dragging it moves the cursor, it moves with the text as it scrolls, and
 * typing, a selection, or four seconds untouched hide it. Touches are sent as the MotionEvents a finger makes, with native graphics,
 * so that characters have widths and a touch lands where it aims.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CursorHandleTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())

    /** The time of the next touch. */
    private var clock = SystemClock.uptimeMillis() + 10_000

    /** An editor in an activity's window, so that it can take focus, which the caret and its handle need. */
    private fun editor(text: String): EditorView {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", text)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = EditorView(activity)
        activity.setContentView(view)
        view.show(document)
        main.idle()
        return view
    }

    private fun touch(view: EditorView, action: Int, downTime: Long, time: Long, point: Pair<Float, Float>) {
        val event = MotionEvent.obtain(downTime, time, action, point.first, point.second, 0)
        view.onTouchEvent(event)
        event.recycle()
    }

    /** Taps at [point], down and up 50 ms apart. */
    private fun tap(view: EditorView, point: Pair<Float, Float>) {
        val down = clock
        touch(view, MotionEvent.ACTION_DOWN, down, down, point)
        touch(view, MotionEvent.ACTION_UP, down, down + 50, point)
        clock += 150
    }

    /** Taps once on the character at [offset], and lets the double-tap timeout pass, so that the next tap starts a run. */
    private fun tapAt(view: EditorView, offset: Long) {
        tap(view, checkNotNull(view.pointAt(offset)) { "$offset is not on screen" })
        clock += 1_000
    }

    /** Drags from [from] to [to], touching, moving, and lifting there. */
    private fun drag(view: EditorView, from: Pair<Float, Float>, to: Pair<Float, Float>) {
        val down = clock
        touch(view, MotionEvent.ACTION_DOWN, down, down, from)
        touch(view, MotionEvent.ACTION_MOVE, down, down + 50, to)
        touch(view, MotionEvent.ACTION_UP, down, down + 100, to)
        clock += 1_000
    }

    private fun selection(view: EditorView): Pair<Long, Long> = view.position().let { it.selectionStart to it.selectionEnd }

    private fun pass(millis: Long) = main.idleFor(Duration.ofMillis(millis))

    @Test
    fun `a tap shows the handle under the cursor`() {
        val view = editor("hello world\nsecond line\n")
        assertNull("no handle before a tap", view.cursorHandlePoint())
        tapAt(view, 8)
        val caret = checkNotNull(view.pointAt(8))
        val handle = checkNotNull(view.cursorHandlePoint())
        assertEquals(caret.first, handle.first, 0.5f)
        assertEquals("below the caret's row", true, handle.second > caret.second + view.rowHeight / 2)
    }

    @Test
    fun `the handle hides after four seconds untouched`() {
        val view = editor("hello world\nsecond line\n")
        tapAt(view, 8)
        pass(CURSOR_HANDLE_MILLIS - 100)
        assertNotNull(view.cursorHandlePoint())
        pass(200)
        assertNull(view.cursorHandlePoint())
        assertEquals("the cursor stays", 8L to 8L, selection(view))
    }

    @Test
    fun `the timer waits while the handle is held, and starts again when it is let go`() {
        val view = editor("hello world\nsecond line\n")
        tapAt(view, 8)
        val handle = checkNotNull(view.cursorHandlePoint())
        val down = clock
        // Dragged a little past the touch slop, to the same character, and held there.
        val held = handle.first + 2 * ViewConfiguration.get(view.context).scaledTouchSlop to handle.second
        touch(view, MotionEvent.ACTION_DOWN, down, down, handle)
        touch(view, MotionEvent.ACTION_MOVE, down, down + 50, held)
        pass(CURSOR_HANDLE_MILLIS + 1_000)
        assertNotNull("held", view.cursorHandlePoint())
        touch(view, MotionEvent.ACTION_UP, down, down + CURSOR_HANDLE_MILLIS + 1_000, held)
        pass(CURSOR_HANDLE_MILLIS - 100)
        assertNotNull("a full four seconds from the lift", view.cursorHandlePoint())
        pass(200)
        assertNull(view.cursorHandlePoint())
    }

    @Test
    fun `dragging the handle moves the cursor, which it stays under, and ticks`() {
        val view = editor("hello world\nsecond line\n")
        tapAt(view, 8)
        val handle = checkNotNull(view.cursorHandlePoint())
        drag(view, handle, checkNotNull(view.pointAt(3)).first to handle.second)
        assertEquals(3L to 3L, selection(view))
        assertEquals(HapticFeedbackConstants.TEXT_HANDLE_MOVE, shadowOf(view).lastHapticFeedbackPerformed())
        assertEquals(checkNotNull(view.pointAt(3)).first, checkNotNull(view.cursorHandlePoint()).first, 0.5f)
    }

    @Test
    fun `dragging the handle down a row moves the cursor to that row`() {
        val view = editor("hello world\nsecond line\n")
        tapAt(view, 2)
        val handle = checkNotNull(view.cursorHandlePoint())
        drag(view, handle, handle.first to handle.second + view.rowHeight)
        assertEquals(14L to 14L, selection(view))
    }

    @Test
    fun `a tap on the handle is a tap on the text there`() {
        // Monospaced, so that the character under the handle on the row below is the one 12 bytes on.
        val view = editor("hello world\nsecond line\n")
        tapAt(view, 8)
        tap(view, checkNotNull(view.cursorHandlePoint()))
        assertEquals(20L to 20L, selection(view))
        assertNotEquals(HapticFeedbackConstants.TEXT_HANDLE_MOVE, shadowOf(view).lastHapticFeedbackPerformed())
        assertEquals("the handle shows under the new cursor", checkNotNull(view.pointAt(20)).first, checkNotNull(view.cursorHandlePoint()).first, 0.5f)
    }

    @Test
    fun `a touch on the handle that moves within the touch slop is a tap`() {
        val view = editor("hello world\nsecond line\n")
        tapAt(view, 8)
        val handle = checkNotNull(view.cursorHandlePoint())
        drag(view, handle, handle.first to handle.second - ViewConfiguration.get(view.context).scaledTouchSlop / 2)
        assertEquals(20L to 20L, selection(view))
    }

    @Test
    fun `a touch on the handle stops a fling`() {
        val text = (0 until 400).joinToString("") { "line ${it.toString().padStart(3, '0')}\n" }
        val view = editor(text)
        tapAt(view, 20 * 9L + 2)
        val handle = checkNotNull(view.cursorHandlePoint())
        // A fast upward swipe away from the handle.
        val x = view.width - 200f
        val down = clock
        touch(view, MotionEvent.ACTION_DOWN, down, down, x to handle.second + 300)
        touch(view, MotionEvent.ACTION_MOVE, down, down + 10, x to handle.second + 250)
        touch(view, MotionEvent.ACTION_MOVE, down, down + 20, x to handle.second + 200)
        touch(view, MotionEvent.ACTION_UP, down, down + 30, x to handle.second + 150)
        clock += 1_000
        assertTrue("flinging", view.flinging)
        val now = checkNotNull(view.cursorHandlePoint()) { "the handle scrolled off screen" }
        touch(view, MotionEvent.ACTION_DOWN, clock, clock, now)
        assertFalse("the fling stopped", view.flinging)
        touch(view, MotionEvent.ACTION_UP, clock, clock + 50, now)
    }

    @Test
    fun `the handle is not drawn over an overlap's strip or the other side's lines`() {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", "one\ntwo\nthree\n")
        document.document.replaceAll(listOf(Replacement(4, 4, "two!\n".toByteArray())), 0, listOf(MergedOverlap(4, 9, "Leave at eight.\n".toByteArray())))
        document.onEdited(hasSelection = false)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = EditorView(activity)
        activity.setContentView(view)
        view.show(document)
        main.idle()
        // "one" is just above the overlap's strip.
        tapAt(view, 1)
        assertEquals(1L to 1L, selection(view))
        assertNull(view.cursorHandlePoint())
        tapAt(view, document.document.length - 3)
        assertNotNull("clear of the overlap", view.cursorHandlePoint())
    }

    @Test
    fun `typing hides the handle at once`() {
        val view = editor("hello world\nsecond line\n")
        tapAt(view, 8)
        view.typeAsKeyboard("x")
        assertEquals(9L to 9L, selection(view))
        assertNull(view.cursorHandlePoint())
    }

    @Test
    fun `a double tap selects the word and hides the handle, though its second tap lands on the handle`() {
        val view = editor("hello world\nsecond line\n")
        tap(view, checkNotNull(view.pointAt(8)))
        tap(view, checkNotNull(view.cursorHandlePoint()))
        assertEquals(6L to 11L, selection(view))
        assertNull(view.cursorHandlePoint())
        assertNotNull("the selection's handles show instead", view.endHandlePoint())
    }

    @Test
    fun `Select all hides the handle`() {
        val view = editor("hello world\nsecond line\n")
        tapAt(view, 8)
        view.selectAll()
        assertNull(view.cursorHandlePoint())
    }

    @Test
    fun `the handle moves with the cursor as the text scrolls`() {
        val text = (0 until 200).joinToString("") { "line ${it.toString().padStart(3, '0')}\n" }
        val view = editor(text)
        val offset = 20 * 9L + 2
        tapAt(view, offset)
        val before = checkNotNull(view.cursorHandlePoint())
        view.scrollByPixels(3 * view.rowHeight)
        val after = checkNotNull(view.cursorHandlePoint())
        assertEquals(before.first, after.first, 0.5f)
        assertEquals(before.second - 3 * view.rowHeight, after.second, 0.5f)
        assertEquals(offset to offset, selection(view))
    }
}
