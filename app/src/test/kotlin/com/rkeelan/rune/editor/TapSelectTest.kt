package com.rkeelan.rune.editor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Selection
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import com.rkeelan.rune.CountingPool
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.SlowFile
import com.rkeelan.rune.openFile
import com.rkeelan.rune.shutDownWhenDone
import com.rkeelan.rune.testDocuments
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowInputMethodManager
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory

/**
 * Taps on the text: a single tap puts the cursor there and opens the keyboard at once, a double tap selects a word at the first tap's
 * place, and a triple tap selects a line with its line break; and drags of a selection handle, which tick as the selection changes. Each is sent as the MotionEvents a finger makes, at chosen times,
 * with native graphics, so that characters have widths and a tap lands on the one it aims at.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TapSelectTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())
    private val pools = CopyOnWriteArrayList<CountingPool>()
    private val slowFiles = ArrayList<SlowFile>()
    private val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())

    /** The time of the next touch. Taps in a run are 150 ms apart, 100 ms from one lift to the next touch. */
    private var clock = SystemClock.uptimeMillis() + 10_000

    @After
    fun tearDown() {
        slowFiles.forEach { it.answer() }
        shutDownWhenDone(pools)
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    private fun show(document: OpenDocument): EditorView {
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        main.idle()
        return view
    }

    private fun editor(text: String): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", text)
        return show(document) to document
    }

    private fun touch(view: EditorView, action: Int, downTime: Long, time: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, time, action, x, y, 0)
        view.onTouchEvent(event)
        event.recycle()
    }

    /** Taps at [point], down and up 50 ms apart. */
    private fun tap(view: EditorView, point: Pair<Float, Float>) {
        val (x, y) = point
        val down = clock
        touch(view, MotionEvent.ACTION_DOWN, down, down, x, y)
        touch(view, MotionEvent.ACTION_UP, down, down + 50, x, y)
        clock += 150
    }

    /** Taps [count] times in a row on the character at [offset]. */
    private fun taps(view: EditorView, offset: Long, count: Int) {
        val point = checkNotNull(view.pointAt(offset)) { "$offset is not on screen" }
        repeat(count) { tap(view, point) }
    }

    private fun selection(view: EditorView): Pair<Long, Long> = view.position().let { it.selectionStart to it.selectionEnd }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "No $what within 10 seconds" }
            main.idle()
            Thread.sleep(2)
        }
    }

    /** An editor in an activity's window, so that the view can take focus, which the keyboard needs. */
    private fun editorInWindow(text: String): Pair<EditorView, ShadowInputMethodManager> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", text)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = EditorView(activity)
        activity.setContentView(view)
        view.show(document)
        main.idle()
        return view to shadowOf(activity.getSystemService(InputMethodManager::class.java))
    }

    @Test
    fun `a single tap puts the cursor there and opens the keyboard at once`() {
        val (view, imm) = editorInWindow("hello world\nsecond line\n")
        taps(view, 8, 1)
        assertEquals(8L to 8L, selection(view))
        assertTrue(imm.isSoftInputVisible)
    }

    @Test
    fun `a double tap selects the word, and leaves the keyboard the first tap opened`() {
        val (view, imm) = editorInWindow("hello world\nsecond line\n")
        taps(view, 8, 2)
        assertEquals(6L to 11L, selection(view))
        assertTrue(imm.isSoftInputVisible)
    }

    @Test
    fun `a slow double tap within the double-tap timeout still selects the word`() {
        val (view, _) = editorInWindow("hello world\nsecond line\n")
        val point = checkNotNull(view.pointAt(8))
        tap(view, point)
        // 250 ms from the first tap's lift to the second's touch, within the double-tap timeout.
        clock += 100
        tap(view, point)
        assertEquals(6L to 11L, selection(view))
    }

    @Test
    fun `the second tap selects where the first tap was, though the text has scrolled between them`() {
        val (view, _) = editor((0 until 200).joinToString("") { "word$it other$it\n" })
        val first = 6 * 13L + 1
        val point = checkNotNull(view.pointAt(first))
        tap(view, point)
        // As the keyboard rising can scroll the text to keep the cursor above it.
        view.scrollByPixels(3 * view.rowHeight)
        tap(view, point)
        assertEquals("word6", 6 * 13L to 6 * 13L + 5, selection(view))
    }

    @Test
    fun `two taps too far apart in time are two single taps`() {
        val (view, _) = editor("hello world\nsecond line\n")
        taps(view, 8, 1)
        clock += 1_000
        taps(view, 8, 1)
        assertEquals(8L to 8L, selection(view))
    }

    @Test
    fun `a triple tap selects the line with its line break`() {
        val (view, document) = editor("first line\nsecond line\nthird\n")
        taps(view, 13, 3)
        assertEquals(11L to 23L, selection(view))
        view.cut()
        assertEquals("first line\nthird\n", String(document.document.tree.bytes(0, document.document.length.toInt())))
    }

    @Test
    fun `a fourth tap keeps the line`() {
        val (view, _) = editor("first line\nsecond line\nthird\n")
        taps(view, 13, 4)
        assertEquals(11L to 23L, selection(view))
    }

    @Test
    fun `a triple tap selects a line ending in CR LF with both bytes of its break`() {
        val (view, _) = editor("one\r\ntwo\r\nthree\r\n")
        taps(view, 6, 3)
        assertEquals(5L to 10L, selection(view))
    }

    @Test
    fun `a triple tap on the last line, which has no line break, selects to the end`() {
        val (view, _) = editor("one\ntwo")
        taps(view, 5, 3)
        assertEquals(4L to 7L, selection(view))
    }

    @Test
    fun `a triple tap on a line wrapped across rows selects all its rows`() {
        val long = "word ".repeat(200)
        val (view, _) = editor("a\n$long\nb\n")
        taps(view, 10, 3)
        assertEquals(2L to 2L + long.length + 1, selection(view))
    }

    @Test
    fun `a triple tap on a line drawn in segments selects the whole line once it is found`() {
        val long = "word ".repeat(40_000)
        val (view, _) = editor("a\n$long\nend\n")
        taps(view, 100, 3)
        val line = 2L to 2L + long.length + 1
        assertEquals("the word the second tap selected stays until the line is found", 97L to 101L, selection(view))
        waitFor("the line") { selection(view) == line }
        assertEquals("the view stays where it was, rather than going to the line's end", 0L, view.position().anchor.start)
    }

    @Test
    fun `a line found in the background is not selected if the selection changes first`() {
        val long = "word ".repeat(40_000)
        val (view, _) = editor("a\n$long\nend\n")
        taps(view, 100, 3)
        clock += 1_000
        taps(view, 50, 1)
        Thread.sleep(200)
        main.idle()
        assertEquals(50L to 50L, selection(view))
    }

    @Test
    fun `a double tap that starts on a selection handle drags it rather than selecting a line`() {
        val (view, _) = editor("hello world\nsecond line\n")
        taps(view, 8, 2)
        assertEquals(6L to 11L, selection(view))
        val handle = checkNotNull(view.endHandlePoint())
        tap(view, handle)
        tap(view, handle)
        assertEquals(6L to 11L, selection(view))
        // A tap on the text just after is a first tap, which puts the cursor there.
        taps(view, 2, 1)
        assertEquals(2L to 2L, selection(view))
    }

    /** Drags from [from] to [to], touching, moving, and lifting there. */
    private fun drag(view: EditorView, from: Pair<Float, Float>, to: Pair<Float, Float>) {
        val down = clock
        touch(view, MotionEvent.ACTION_DOWN, down, down, from.first, from.second)
        touch(view, MotionEvent.ACTION_MOVE, down, down + 50, to.first, to.second)
        touch(view, MotionEvent.ACTION_UP, down, down + 100, to.first, to.second)
        clock += 200
    }

    @Test
    fun `dragging a selection handle to another character ticks`() {
        val (view, _) = editor("hello world\nsecond line\n")
        taps(view, 8, 2)
        assertEquals(6L to 11L, selection(view))
        val handle = checkNotNull(view.endHandlePoint())
        drag(view, handle, checkNotNull(view.pointAt(9)).first to handle.second)
        assertEquals(6L to 9L, selection(view))
        assertEquals(HapticFeedbackConstants.TEXT_HANDLE_MOVE, shadowOf(view).lastHapticFeedbackPerformed())
    }

    @Test
    fun `dragging a selection handle within its character does not tick`() {
        val (view, _) = editor("hello world\nsecond line\n")
        taps(view, 8, 2)
        val handle = checkNotNull(view.endHandlePoint())
        drag(view, handle, handle.first + 1 to handle.second)
        assertEquals(6L to 11L, selection(view))
        assertNotEquals(HapticFeedbackConstants.TEXT_HANDLE_MOVE, shadowOf(view).lastHapticFeedbackPerformed())
    }

    /** Puts a finger down at [from], moves it through each of [to] in turn, and lifts it at the last. */
    private fun dragThrough(view: EditorView, from: Pair<Float, Float>, vararg to: Pair<Float, Float>) {
        val down = clock
        touch(view, MotionEvent.ACTION_DOWN, down, down, from.first, from.second)
        to.forEachIndexed { i, (x, y) -> touch(view, MotionEvent.ACTION_MOVE, down, down + 50L * (i + 1), x, y) }
        touch(view, MotionEvent.ACTION_UP, down, down + 50L * (to.size + 1), to.last().first, to.last().second)
        clock += 50L * (to.size + 2)
    }

    /** The keyboard's selection, in the document's offsets, as the editor last set it in the keyboard's window. */
    private fun keyboardSelection(view: EditorView): Pair<Long, Long> =
        view.windowStart + Selection.getSelectionStart(view.imeEditable) to view.windowStart + Selection.getSelectionEnd(view.imeEditable)

    @Test
    fun `the end handle dragged past the start becomes the start, and the selection runs between them`() {
        val (view, _) = editor("hello world\nsecond line\n")
        taps(view, 8, 2)
        val handle = checkNotNull(view.endHandlePoint())
        drag(view, handle, checkNotNull(view.pointAt(2)).first to handle.second)
        assertEquals(2L to 6L, selection(view))
        assertEquals(2L to 6L, keyboardSelection(view))
    }

    @Test
    fun `a handle that crosses the other and comes back is the end again`() {
        val (view, _) = editor("hello world\nsecond line\n")
        taps(view, 8, 2)
        val handle = checkNotNull(view.endHandlePoint())
        dragThrough(view, handle, checkNotNull(view.pointAt(2)).first to handle.second, checkNotNull(view.pointAt(9)).first to handle.second)
        assertEquals(6L to 9L, selection(view))
        // The handle the finger left is the end, at 9.
        assertEquals(checkNotNull(view.pointAt(9)).first, checkNotNull(view.endHandlePoint()).first)
    }

    @Test
    fun `the start handle dragged past the end carries on as the end`() {
        val (view, _) = editor("hello world\nsecond line\n")
        taps(view, 2, 2)
        assertEquals(0L to 5L, selection(view))
        val handle = checkNotNull(view.startHandlePoint())
        drag(view, handle, checkNotNull(view.pointAt(8)).first to handle.second)
        assertEquals(5L to 8L, selection(view))
        assertEquals(HapticFeedbackConstants.TEXT_HANDLE_MOVE, shadowOf(view).lastHapticFeedbackPerformed())
    }

    @Test
    fun `where the handles meet, the dragged one stays a character short of the other`() {
        val (view, _) = editor("hello world\nsecond line\n")
        taps(view, 8, 2)
        val end = checkNotNull(view.endHandlePoint())
        drag(view, end, checkNotNull(view.pointAt(6)).first to end.second)
        assertEquals(6L to 7L, selection(view))
        val (other, _) = editor("hello world\nsecond line\n")
        taps(other, 8, 2)
        val start = checkNotNull(other.startHandlePoint())
        drag(other, start, checkNotNull(other.pointAt(11)).first to start.second)
        assertEquals(10L to 11L, selection(other))
    }

    @Test
    fun `the start handle meeting an end just after a CR LF stays before the CR`() {
        val (view, _) = editor("hello\r\nworld\r\n")
        view.showSelected(3, 7)
        main.idle()
        val handle = checkNotNull(view.startHandlePoint())
        val target = checkNotNull(view.pointAt(7))
        drag(view, handle, target.first to target.second + (handle.second - checkNotNull(view.pointAt(3)).second))
        assertEquals(5L to 7L, selection(view))
    }

    @Test
    fun `dragging the start handle keeps it in view rather than the selection's end`() {
        val text = (0 until 200).joinToString("") { "line ${it.toString().padStart(3, '0')}\n" }
        val (view, _) = editor(text)
        view.selectAll()
        view.scrollByPixels(-1_000_000)
        main.idle()
        val handle = checkNotNull(view.startHandlePoint())
        drag(view, handle, checkNotNull(view.pointAt(3)).first to handle.second)
        assertEquals(3L to text.length.toLong(), selection(view))
        assertNotNull("the start is still on screen", view.pointAt(3))
    }

    @Test
    fun `a triple tap on a line that reaches a page not yet read finds it in the background`() {
        val dir = folder.newFolder()
        // Short lines to 50,000 bytes, then a line of 20,000 that reaches into the second page, then more short lines.
        val head = (0 until 50_000 / 10).joinToString("") { "line ${it.toString().padStart(4, '0')}\n" }
        val long = "word ".repeat(4_000)
        val text = head + long + "\n" + (0 until 10_000).joinToString("") { "tail ${it.toString().padStart(4, '0')}\n" }
        val file = File(dir, "large.txt").apply { writeText(text) }
        // The editor's reader never reads past the first page, so that the second is never ready while the editor looks for the line.
        val slow = SlowFile(file, hangOpen = false).also { slowFiles += it }
        slow.hangRead = { position -> Thread.currentThread().name.startsWith("pages-") && position >= 65_536 }
        val threads =
            ThreadFactory { task ->
                Thread(task).apply {
                    isDaemon = true
                    setUncaughtExceptionHandler { _, e -> uncaught += e }
                }
            }
        val host =
            DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), CountingPool.cached(threads).also { pools += it }) {
                CountingPool.single(threads).also { pools += it }
            }
        host.copyLimit = 0
        val documents = Documents(host, Recents(File(dir, "recents.json"), CountingPool.single(threads).also { pools += it }))
        var opened: OpenDocument? = null
        documents.open(slow) { opened = it }
        waitFor("the file to open") { opened != null }
        val document = opened!!
        waitFor("the line index") { document.lineCount != null }
        val view = show(document)
        val start = head.length.toLong()
        view.jumpToOffset(start)
        main.idle()

        taps(view, start + 12, 3)
        assertEquals("the word the second tap selected stays until the line is found", start + 10 to start + 14, selection(view))
        assertEquals("nothing was read on the main thread to look for it", emptyList<String>(), slow.mainThreadReads.map { it.stackTraceToString() })
        waitFor("the line") { selection(view) == start to start + long.length + 1 }
    }
}
