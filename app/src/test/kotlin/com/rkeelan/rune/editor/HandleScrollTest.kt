package com.rkeelan.rune.editor

import android.os.CancellationSignal
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.ImeWindowPolicy
import com.rkeelan.rune.core.MergedOverlap
import com.rkeelan.rune.core.Replacement
import com.rkeelan.rune.documents.DocumentFile
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A handle held past the bottom or top of the text scrolls the text, carrying the selection's end, or the cursor, on with it, while
 * the finger moves or stays still, faster the further past the edge it is held, until the finger lifts or nothing is left to carry
 * it to. Touches are sent as the MotionEvents a finger makes, with native graphics, so that a touch lands where it aims.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HandleScrollTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())

    private val lines = (0 until 6_000).joinToString("") { "Line $it of the test file.\n" }

    private fun lineStart(text: String, n: Int): Long = text.indexOf("Line $n of").toLong()

    /** Released at the end of each test, so that no read is left waiting on it. */
    private val gate = CountDownLatch(1)

    /** Frames 16 ms apart, as on a phone, so that a hold of seconds lays out as many frames as a phone would. */
    @Before
    fun frames() = ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))

    @After
    fun release() = gate.countDown()

    /** An editor [height] pixels tall in an activity's window, so that it can take focus, showing [document]. */
    private fun editor(document: OpenDocument, height: Int = TALL): EditorView {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = EditorView(activity)
        activity.setContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        // Without the gutter, so that each line of the test text is one row in the narrow test window.
        view.lineNumbers = false
        view.show(document)
        main.idle()
        return view
    }

    private fun editor(text: String = lines, height: Int = TALL): EditorView {
        val dir = folder.newFolder()
        return editor(openFile(testDocuments(dir), dir, "test.txt", text), height)
    }

    private fun touch(view: EditorView, action: Int, down: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        view.onTouchEvent(event)
        event.recycle()
    }

    private fun dp(view: EditorView, value: Float) = value * view.resources.displayMetrics.density

    /** Where a finger holds a handle that marks a row [depth] dp below the bottom of the text. */
    private fun below(view: EditorView, x: Float, depth: Float) = x to view.height + dp(view, 20f) + view.rowHeight / 2 + dp(view, depth)

    /** Where a finger holds a handle that marks a row [depth] dp above the top of the text. */
    private fun above(view: EditorView, x: Float, depth: Float) = x to dp(view, 20f) + view.rowHeight / 2 - dp(view, depth)

    /** Puts a finger down on [handle], moves it to [to], and holds it there, still, for [millis]. Returns when it came down. */
    private fun hold(view: EditorView, handle: Pair<Float, Float>, to: Pair<Float, Float>, millis: Long): Long {
        val down = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, down, handle.first, handle.second)
        touch(view, MotionEvent.ACTION_MOVE, down, to.first, to.second)
        pass(millis)
        return down
    }

    private fun lift(view: EditorView, down: Long, at: Pair<Float, Float>) = touch(view, MotionEvent.ACTION_UP, down, at.first, at.second)

    /**
     * Runs the main thread's tasks for [millis], a task at a time, until the clock reaches its end. Robolectric posts each frame as
     * already due and moves the clock on as it runs it, so while the text scrolls under a held handle, asking for a frame every
     * frame, the main thread is never idle, and `idleFor`, which waits for it to be, never returns.
     */
    private fun pass(millis: Long) {
        val end = SystemClock.uptimeMillis() + millis
        while (SystemClock.uptimeMillis() < end) {
            if (main.isIdle) {
                val next = main.nextScheduledTaskTime.toMillis()
                if (next == 0L || next > end) break
            }
            main.runOneTask()
        }
        val left = end - SystemClock.uptimeMillis()
        if (left > 0) ShadowSystemClock.advanceBy(Duration.ofMillis(left))
    }

    private fun selection(view: EditorView): Pair<Long, Long> = view.position().let { it.selectionStart to it.selectionEnd }

    @Test
    fun `an end handle held still below the text scrolls it, carrying the selection on, until the finger lifts`() {
        val view = editor()
        view.showSelected(0, 4)
        main.idle()
        val handle = checkNotNull(view.endHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 1_000)
        val (start, end) = selection(view)
        assertEquals("the start stays", 0L, start)
        assertTrue("the end is carried well past the first screen: $end", end > lineStart(lines, 30))
        assertNotNull("the end is on screen", view.pointAt(end))
        assertTrue("the text has scrolled", view.topRow!!.first > 0)
        assertNotEquals("no tick while the text scrolls", HapticFeedbackConstants.TEXT_HANDLE_MOVE, shadowOf(view).lastHapticFeedbackPerformed())

        lift(view, down, at)
        val top = view.topRow
        pass(1_000)
        assertEquals("the text stops once the finger lifts", top, view.topRow)
        assertEquals(end, selection(view).second)
    }

    @Test
    fun `a start handle held above the text scrolls it back towards the start`() {
        val view = editor()
        val from = lineStart(lines, 1_000)
        view.showSelected(from, from + 4)
        main.idle()
        val handle = checkNotNull(view.startHandlePoint())
        val at = above(view, handle.first, 40f)
        val down = hold(view, handle, at, 1_000)
        val (start, end) = selection(view)
        assertEquals("the end stays", from + 4, end)
        assertTrue("the start is carried back past the screen above: $start", start < lineStart(lines, 970))
        assertNotNull("the start is on screen", view.pointAt(start))
        lift(view, down, at)
    }

    @Test
    fun `a start handle held below the text crosses the end, and the scroll carries it on as the end`() {
        val view = editor()
        view.showSelected(0, 4)
        main.idle()
        val handle = checkNotNull(view.startHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 1_000)
        val (start, end) = selection(view)
        assertEquals("the old end is the start", 4L, start)
        assertTrue("the end is carried well past the first screen: $end", end > lineStart(lines, 30))
        assertNotNull("the end is on screen", view.pointAt(end))
        lift(view, down, at)
    }

    @Test
    fun `an end handle held above the text crosses the start, and the scroll carries it on as the start`() {
        val view = editor()
        val from = lineStart(lines, 1_000)
        view.showSelected(from, from + 4)
        main.idle()
        val handle = checkNotNull(view.endHandlePoint())
        val at = above(view, handle.first, 40f)
        val down = hold(view, handle, at, 1_000)
        val (start, end) = selection(view)
        assertEquals("the old start is the end", from, end)
        assertTrue("the start is carried back past the screen above: $start", start < lineStart(lines, 970))
        lift(view, down, at)
    }

    @Test
    fun `the cursor's handle carries the cursor past the bottom of a short view, as with the keyboard up`() {
        val view = editor(height = SHORT)
        val point = checkNotNull(view.pointAt(6))
        val tap = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, tap, point.first, point.second)
        touch(view, MotionEvent.ACTION_UP, tap, point.first, point.second)
        pass(ViewConfiguration.getDoubleTapTimeout() + 100L)
        val handle = checkNotNull(view.cursorHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 1_000)
        val (start, end) = selection(view)
        assertEquals("nothing is selected", start, end)
        assertTrue("the cursor is carried well past the first screen: $end", end > lineStart(lines, 30))
        assertNotNull("its handle is still shown", view.cursorHandlePoint())
        lift(view, down, at)
    }

    @Test
    fun `the further past the edge a handle is held, the faster the text scrolls`() {
        val view = editor()
        view.showSelected(0, 4)
        main.idle()
        var handle = checkNotNull(view.endHandlePoint())
        var at = below(view, handle.first, 4f)
        var down = hold(view, handle, at, 1_000)
        lift(view, down, at)
        val slow = view.topRow!!.first
        handle = checkNotNull(view.endHandlePoint())
        at = below(view, handle.first, 40f)
        down = hold(view, handle, at, 1_000)
        lift(view, down, at)
        val fast = view.topRow!!.first - slow
        assertTrue("4 dp past the edge scrolls a few lines a second: $slow bytes", slow > 0)
        assertTrue("40 dp past it scrolls many times as fast: $fast bytes", fast > 5 * slow)
    }

    @Test
    fun `the scroll stops at the end of the document, which the selection reaches`() {
        val text = lines.substring(0, lineStart(lines, 100).toInt())
        val view = editor(text)
        view.showSelected(0, 4)
        main.idle()
        val handle = checkNotNull(view.endHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 3_000)
        assertEquals(text.length.toLong(), selection(view).second)
        assertNotNull("the document's end is on screen", view.pointAt(text.length.toLong()))
        lift(view, down, at)
    }

    @Test
    fun `a keyboard call during the scroll leaves the cursor where the handle carried it`() {
        val view = editor()
        // A small window, which the cursor leaves, and the window follows, every second or so.
        view.windowPolicy = ImeWindowPolicy(radius = 512, margin = 64)
        view.moveCursorTo(lineStart(lines, 400))
        main.idle()
        val point = checkNotNull(view.pointAt(lineStart(lines, 400) + 6))
        val tap = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, tap, point.first, point.second)
        touch(view, MotionEvent.ACTION_UP, tap, point.first, point.second)
        pass(ViewConfiguration.getDoubleTapTimeout() + 100L)
        val window = view.windowStart
        val handle = checkNotNull(view.cursorHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 2_000)
        val carried = selection(view).second
        assertTrue("the cursor has left the first window, which has followed it", carried > window + 1_024 && view.windowStart > window)
        // As Gboard does now and then, which takes the selection from the window.
        EditorInputConnection(view, view.imeEditable).finishComposingText()
        assertEquals("the cursor stays where the handle carried it", carried, selection(view).second)
        pass(1_000)
        assertTrue("and the scroll carries it on", selection(view).second > carried)
        assertNotNull("with its handle still shown", view.cursorHandlePoint())
        lift(view, down, at)
    }

    @Test
    fun `a selection larger than the keyboard's window moves it only as the dragged end leaves it`() {
        val view = editor()
        view.showSelected(0, 4)
        main.idle()
        val moves = view.windowMovesMade
        val handle = checkNotNull(view.endHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 9_000)
        val carried = selection(view)
        assertTrue("the selection is larger than the window, 8 KB: $carried", carried.second - carried.first > 8_192)
        // 4 KB either side of the end, which moves about 1 KB a second.
        assertTrue("the window moved ${view.windowMovesMade - moves} times", view.windowMovesMade - moves in 1..4)
        EditorInputConnection(view, view.imeEditable).finishComposingText()
        assertEquals("a keyboard call leaves the selection as it was", carried, selection(view))
        lift(view, down, at)
    }

    @Test
    fun `keyboard calls to a window the drag has moved past leave the text and the selection where they are`() {
        val view = editor()
        val from = lineStart(lines, 1_000)
        view.showSelected(from, from + 4)
        main.idle()
        val old = EditorInputConnection(view, view.imeEditable)
        val moves = view.windowMovesMade
        val handle = checkNotNull(view.startHandlePoint())
        val at = above(view, handle.first, 40f)
        val down = hold(view, handle, at, 6_000)
        assertTrue("the start has carried the window with it", view.windowMovesMade > moves)
        // As Gboard does after the window moves: a call to the window it had, then, as the scroll goes on, one to the window it has.
        old.finishComposingText()
        pass(300)
        val selection = selection(view)
        val top = view.topRow
        EditorInputConnection(view, view.imeEditable).finishComposingText()
        assertEquals("the selection stays", selection, selection(view))
        assertEquals("and so does the text, rather than scrolling to the cursor", top, view.topRow)
        lift(view, down, at)
    }

    @Test
    fun `showing another document ends the drag, and the rest of its touch`() {
        val view = editor()
        view.showSelected(0, 4)
        main.idle()
        val handle = checkNotNull(view.endHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 500)
        val dir = folder.newFolder()
        view.show(openFile(testDocuments(dir), dir, "other.txt", lines))
        main.idle()
        touch(view, MotionEvent.ACTION_MOVE, down, at.first, at.second - 300)
        pass(1_000)
        assertEquals("the other document stays at its start", ScrollAnchor(0), view.position().anchor)
        lift(view, down, at)
        assertEquals(ScrollAnchor(0), view.position().anchor)
    }

    @Test
    fun `a cancelled touch stops the scroll`() {
        val view = editor()
        view.showSelected(0, 4)
        main.idle()
        val handle = checkNotNull(view.endHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 500)
        touch(view, MotionEvent.ACTION_CANCEL, down, at.first, at.second)
        val top = view.topRow
        val end = selection(view).second
        pass(1_000)
        assertEquals("the text stays", top, view.topRow)
        assertEquals("and so does the selection", end, selection(view).second)
    }

    @Test
    fun `a handle in the other side's lines scrolls them, and stops once their last line is on screen`() {
        val theirs = (0 until 100).joinToString("") { "Leave Saturday at eight, says line $it.\n" }
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", "one\ntwo\nthree\n")
        document.document.replaceAll(listOf(Replacement(4, 4, "two!\n".toByteArray())), 0, listOf(MergedOverlap(4, 9, theirs.toByteArray())))
        document.onEdited(hasSelection = false)
        val view = editor(document, SHORT)
        val word = checkNotNull(view.theirsPointAt(1, 8))
        repeat(2) {
            val tap = SystemClock.uptimeMillis()
            touch(view, MotionEvent.ACTION_DOWN, tap, word.first, word.second)
            touch(view, MotionEvent.ACTION_UP, tap, word.first, word.second)
            pass(50)
        }
        assertEquals("Saturday", view.theirsSelected)
        val handle = checkNotNull(view.theirsEndHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 10_000)
        val selected = checkNotNull(view.theirsSelected)
        assertEquals("the selection runs into their last line", 100, selected.split('\n').size)
        assertNotNull("their last line is on screen", view.theirsPointAt(1, theirs.length - 2))
        val top = view.topRow
        pass(500)
        assertEquals("the scroll has stopped", top, view.topRow)
        lift(view, down, at)
    }

    @Test
    fun `a page not yet read pauses the scroll without waiting for it, and the scroll goes on once it arrives`() {
        val dir = folder.newFolder()
        val file = File(dir, "test.txt").apply { writeText(lines) }
        val gated = GatedFile(file, gate)
        val documents = testDocuments(dir, copyLimit = 0)
        var opened: OpenDocument? = null
        documents.open(gated) { opened = it }
        main.idle()
        val document = checkNotNull(opened)
        // The third page, from 128 KB, is read only once the gate opens.
        gated.holdFrom = 2 * 65_536L
        val view = editor(document)
        // A block is read with the 8 KB after its start, so the text stops about that far short of the page. The selection starts
        // far enough before that for its first screen, and for the keyboard's window around it, which is read when it moves.
        val from = lineStart(lines, lines.substring(0, 121_500).count { it == '\n' })
        view.showSelected(from, from + 4)
        waitFor("the selection to be on screen") { view.endHandlePoint() != null }
        val handle = checkNotNull(view.endHandlePoint())
        val at = below(view, handle.first, 40f)
        val down = hold(view, handle, at, 2_500)
        val end = selection(view).second
        assertTrue("the end is carried up to where the text stops: $end", end > from + 500 && end < 2 * 65_536L - Blocks.MAX_BLOCK / 2)
        assertNotNull("and is on screen", view.pointAt(end))
        pass(1_000)
        assertEquals("the scroll waits there", end, selection(view).second)

        gate.countDown()
        waitFor("the scroll to go on past it") { selection(view).second > end + 1_000 }
        lift(view, down, at)
    }

    /** Runs the main thread a frame at a time, letting the page reader's thread run, until [condition] holds. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "No $what within 10 seconds" }
            pass(16)
            Thread.sleep(1)
        }
    }

    /** [file] as a provider gives it, whose reads from [holdFrom] on wait for [gate]. */
    private class GatedFile(private val file: File, private val gate: CountDownLatch) : DocumentFile by PathFile(file) {
        @Volatile
        var holdFrom = Long.MAX_VALUE

        override fun open(cancel: CancellationSignal?): ByteSource {
            val source = PathFile(file).open(cancel)
            return object : ByteSource by source {
                override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
                    // A read that waits this long has held up the test, which fails rather than hangs.
                    if (position >= holdFrom) check(gate.await(30, TimeUnit.SECONDS)) { "A read waited 30 seconds for the gate" }
                    return source.read(position, dst, offset, length)
                }
            }
        }
    }

    private companion object {
        const val TALL = 400
        const val SHORT = 200
    }
}
