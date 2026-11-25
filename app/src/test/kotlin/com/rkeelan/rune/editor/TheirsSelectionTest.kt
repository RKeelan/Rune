package com.rkeelan.rune.editor

import android.content.ClipboardManager
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.rkeelan.rune.core.MergedOverlap
import com.rkeelan.rune.core.Replacement
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/**
 * The other side's lines of an overlap can be selected and copied, though they take no caret: a double tap or a long press selects
 * a word, the handles move the selection within them, and the editor's own selection and theirs never coexist.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TheirsSelectionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())
    private var clock = SystemClock.uptimeMillis() + 10_000

    // The other side's lines: "Saturday" is at 6 until 14 of their text, and "brings" at 29 until 35.
    private val theirs = "Leave Saturday at eight.\nSam brings the pot.\n"

    /** An editor showing "one\ntwo!\nthree\n", whose second line overlaps the other side's [theirs]. */
    private fun editor(): EditorView {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", "one\ntwo\nthree\n")
        document.document.replaceAll(listOf(Replacement(4, 4, "two!\n".toByteArray())), 0, listOf(MergedOverlap(4, 9, theirs.toByteArray())))
        document.onEdited(hasSelection = false)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        main.idle()
        return view
    }

    private fun touch(view: EditorView, action: Int, downTime: Long, time: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, time, action, x, y, 0)
        view.onTouchEvent(event)
        event.recycle()
    }

    private fun tap(view: EditorView, point: Pair<Float, Float>) {
        val down = clock
        touch(view, MotionEvent.ACTION_DOWN, down, down, point.first, point.second)
        touch(view, MotionEvent.ACTION_UP, down, down + 50, point.first, point.second)
        clock += 150
    }

    private fun drag(view: EditorView, from: Pair<Float, Float>, to: Pair<Float, Float>) {
        val down = clock
        touch(view, MotionEvent.ACTION_DOWN, down, down, from.first, from.second)
        touch(view, MotionEvent.ACTION_MOVE, down, down + 50, to.first, to.second)
        touch(view, MotionEvent.ACTION_UP, down, down + 100, to.first, to.second)
        clock += 200
    }

    private fun theirsPoint(view: EditorView, position: Int) = checkNotNull(view.theirsPointAt(1, position)) { "$position is not on screen" }

    private fun doubleTap(view: EditorView, point: Pair<Float, Float>) = repeat(2) { tap(view, point) }

    @Test
    fun `a double tap on the other side's lines selects the word there, and no text`() {
        val view = editor()
        doubleTap(view, theirsPoint(view, 8))
        assertEquals("Saturday", view.theirsSelected)
        assertFalse(view.selectsText)
    }

    @Test
    fun `a long press on the other side's lines selects the word there`() {
        val view = editor()
        val (x, y) = theirsPoint(view, 31)
        val down = SystemClock.uptimeMillis()
        touch(view, MotionEvent.ACTION_DOWN, down, down, x, y)
        main.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 100L))
        touch(view, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x, y)
        assertEquals("brings", view.theirsSelected)
    }

    @Test
    fun `the handles move the selection across the other side's lines, which Copy puts on the clipboard`() {
        val view = editor()
        doubleTap(view, theirsPoint(view, 8))
        val handle = checkNotNull(view.theirsEndHandlePoint())
        val target = theirsPoint(view, 35)
        // The finger is below the handle, which is below the row it marks.
        drag(view, handle, target.first to target.second + (handle.second - theirsPoint(view, 14).second))
        assertEquals("Saturday at eight.\nSam brings", view.theirsSelected)
        assertTrue(view.copy())
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        assertEquals("Saturday at eight.\nSam brings", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun `a handle dragged past the other side's lines stays within them`() {
        val view = editor()
        doubleTap(view, theirsPoint(view, 8))
        val handle = checkNotNull(view.theirsEndHandlePoint())
        drag(view, handle, handle.first to 1500f)
        // To the last line, at the finger, as in the text, and never beyond the other side's lines.
        assertTrue(view.theirsSelected!!, view.theirsSelected!!.startsWith("Saturday at eight.\nSam"))
        assertFalse(view.selectsText)
    }

    @Test
    fun `a handle in the other side's lines crosses the other, and stays a character short where they meet`() {
        val view = editor()
        doubleTap(view, theirsPoint(view, 8))
        var handle = checkNotNull(view.theirsEndHandlePoint())
        drag(view, handle, theirsPoint(view, 2).first to handle.second)
        assertEquals("ave ", view.theirsSelected)
        val other = editor()
        doubleTap(other, theirsPoint(other, 8))
        handle = checkNotNull(other.theirsEndHandlePoint())
        drag(other, handle, theirsPoint(other, 6).first to handle.second)
        assertEquals("S", other.theirsSelected)
    }

    @Test
    fun `selecting text clears the selection in the other side's lines, and selecting there clears the text's`() {
        val view = editor()
        doubleTap(view, theirsPoint(view, 8))
        assertEquals("Saturday", view.theirsSelected)
        doubleTap(view, checkNotNull(view.pointAt(1)))
        assertNull(view.theirsSelected)
        assertTrue(view.selectsText)
        doubleTap(view, theirsPoint(view, 8))
        assertEquals("Saturday", view.theirsSelected)
        assertFalse(view.selectsText)
        // A single tap on the other side's lines clears it, and puts no caret there.
        clock += 1000
        tap(view, theirsPoint(view, 8))
        assertNull(view.theirsSelected)
    }
}
