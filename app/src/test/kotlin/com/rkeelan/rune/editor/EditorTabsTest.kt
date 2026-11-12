package com.rkeelan.rune.editor

import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.rkeelan.rune.bundledEditorFaces
import com.rkeelan.rune.core.TAB_SPACES
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import kotlin.math.floor

/**
 * A tab advances to the next stop, every [TAB_SPACES] spaces of the text's face, measured from the start of its row. The caret,
 * taps, and the arrow keys all place it there, in the fonts the app bundles, with native graphics so that characters have widths.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditorTabsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())
    private var clock = SystemClock.uptimeMillis() + 10_000

    private fun editor(text: String, name: String = "test.txt"): EditorView {
        val context = RuntimeEnvironment.getApplication()
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, name, text)
        val view = EditorView(context, bundledEditorFaces(context.assets, EDITOR_TEXT_SP))
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 2400)
        view.show(document)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (document.highlighted && document.highlights()?.exact != true) {
            main.idle()
            check(System.nanoTime() < deadline) { "No highlighting within 10 seconds" }
            Thread.sleep(1)
        }
        main.idle()
        return view
    }

    private fun x(view: EditorView, offset: Long): Float = checkNotNull(view.pointAt(offset)) { "$offset is not on screen" }.first

    private fun y(view: EditorView, offset: Long): Float = checkNotNull(view.pointAt(offset)) { "$offset is not on screen" }.second

    /** The width of a space, from a run of [TAB_SPACES] spaces at [from] in [view]'s text. */
    private fun space(view: EditorView, from: Long): Float = (x(view, from + TAB_SPACES) - x(view, from)) / TAB_SPACES

    private fun assertAt(expected: Float, actual: Float, what: String) = assertEquals(what, expected, actual, 1.5f)

    private fun tap(view: EditorView, x: Float, y: Float) {
        val down = clock
        for ((action, time) in listOf(MotionEvent.ACTION_DOWN to down, MotionEvent.ACTION_UP to down + 50)) {
            val event = MotionEvent.obtain(down, time, action, x, y, 0)
            view.onTouchEvent(event)
            event.recycle()
        }
        clock += 1000
        main.idle()
    }

    private fun cursor(view: EditorView): Long = view.position().also { assertEquals(it.selectionStart, it.selectionEnd) }.selectionEnd

    @Test
    fun `a tab at a line's start reaches the first stop`() {
        // The second line's spaces measure a space in the same face.
        val view = editor("\tx\na    b\n")
        val left = x(view, 0)
        val space = space(view, 4)
        assertAt(left + TAB_SPACES * space, x(view, 1), "x after the tab")
        assertAt(left + (TAB_SPACES + 1) * space, x(view, 2), "the end of the line")
    }

    @Test
    fun `a tab within a line reaches the next stop`() {
        // Columns 2 and 5 go to stops 4 and 8; a tab just before a stop goes to it, not past it.
        val view = editor("ab\tx\nabcde\tx\nabc\tx\na    b\n")
        val left = x(view, 0)
        val space = space(view, 20)
        assertAt(left + 4 * space, x(view, 3), "after ab and a tab")
        assertAt(left + 8 * space, x(view, 11), "after abcde and a tab")
        assertAt(left + 4 * space, x(view, 17), "after abc and a tab")
    }

    @Test
    fun `consecutive tabs each reach a stop of their own`() {
        val view = editor("\t\tx\na\t\tx\na    b\n")
        val left = x(view, 0)
        val space = space(view, 10)
        assertAt(left + 4 * space, x(view, 1), "after one tab")
        assertAt(left + 8 * space, x(view, 2), "after two tabs")
        assertAt(left + 8 * space, x(view, 7), "after a and two tabs")
    }

    @Test
    fun `stops in a proportional face are four of its spaces apart`() {
        val view = editor("Some prose\tand more\n\nA    b\n", "test.md")
        val left = x(view, 0)
        val space = space(view, 22)
        val stop = TAB_SPACES * space
        val column = (x(view, 10) - left) / stop
        assertAt(left + (floor(column) + 1) * stop, x(view, 11), "after the tab")
    }

    @Test
    fun `a tab on a wrapped row reaches a stop measured from that row's start`() {
        // A run of x with no break wraps within itself, so the tab lands somewhere along the second row.
        val run = 200
        val view = editor("x".repeat(run) + "\ty\na    b\n")
        val left = x(view, 0)
        val space = space(view, run + 4L)
        assertNotEquals("the run wraps", y(view, 0), y(view, run.toLong()))
        val column = (x(view, run.toLong()) - left) / space
        assertAt(left + (floor(column / TAB_SPACES) + 1) * TAB_SPACES * space, x(view, run + 1L), "y after the tab")
    }

    @Test
    fun `a tab near the row's end wraps what follows to the next row`() {
        val probe = editor("x".repeat(200) + "\n")
        val left = x(probe, 0)
        val perRow = (1..200).first { y(probe, it.toLong()) != y(probe, 0) }
        // The tab starts two columns before the edge, so its stop is beyond it, and the word after it starts the next row.
        val view = editor("x".repeat(perRow - 2) + "\tyyyy\n")
        val tab = (perRow - 2).toLong()
        assertEquals("the tab stays on the first row", y(view, 0), y(view, tab))
        assertNotEquals("yyyy wraps", y(view, 0), y(view, tab + 1))
        assertAt(left, x(view, tab + 1), "yyyy at the second row's start")
    }

    @Test
    fun `a tap on a tab's space places the cursor at its nearer side`() {
        val view = editor("\tx\na    b\n")
        val left = x(view, 0)
        val space = space(view, 4)
        val y = y(view, 0)
        tap(view, left + space, y)
        assertEquals(0L, cursor(view))
        tap(view, left + 3 * space, y)
        assertEquals(1L, cursor(view))
        tap(view, left + 4.3f * space, y)
        assertEquals(1L, cursor(view))
    }

    @Test
    fun `down from a column past a tab lands at the same column`() {
        // The cursor before x, at column 4, goes down to before y, which the tab puts at column 4.
        val view = editor("abcdx\n\tyz\n")
        tap(view, x(view, 4), y(view, 4))
        assertEquals(4L, cursor(view))
        view.onKeyDown(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(7L, cursor(view))
        view.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(4L, cursor(view))
    }
}
