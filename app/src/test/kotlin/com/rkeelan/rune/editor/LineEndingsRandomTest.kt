package com.rkeelan.rune.editor

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.text.Selection
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.rkeelan.rune.core.ImeWindowPolicy
import com.rkeelan.rune.core.LineBreaks
import com.rkeelan.rune.core.Utf8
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
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import kotlin.random.Random

/**
 * Random documents of LF and CR LF lines, some exactly as long as a block, edited and moved through by random taps, drags, keys,
 * and keyboard calls. After every step no caret or selection end, the view's or the keyboard's, is between a CR and its LF; the
 * document holds no CR without its LF; the keyboard's window holds what the document does; and no CR is laid out on screen. Enter,
 * text the keyboard commits, and Paste put in each line break with the ending of the document's first.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LineEndingsRandomTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())

    private val clipboard get() = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)

    private var clock = SystemClock.uptimeMillis() + 10_000

    private val letters = listOf("a", "b", " ", "é", "€", "-")

    private val typed = listOf("x", "é", " ", "\n", "ab", "\r\n", "y\nz")

    private fun document(random: Random): String = buildString {
        repeat(random.nextInt(1, 40)) {
            if (random.nextInt(12) == 0) {
                append("x".repeat(Blocks.MAX_BLOCK + random.nextInt(-2, 3)))
            } else {
                repeat(random.nextInt(12)) { append(letters[random.nextInt(letters.size)]) }
            }
            append(if (random.nextBoolean()) "\r\n" else "\n")
        }
        if (random.nextBoolean()) append("end")
    }

    private fun editor(text: String): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        // Until the line index reaches the first line break, Enter types LF, while [firstBreak] reads the document itself.
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            main.idle()
            if (document.lineCount != null) break
            check(System.nanoTime() < deadline) { "Timed out waiting for the line index" }
            Thread.sleep(2)
        }
        return view to document
    }

    private fun touch(view: EditorView, action: Int, down: Long, time: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, time, action, x, y, 0)
        view.onTouchEvent(event)
        event.recycle()
    }

    private fun EditorView.keyboard(): InputConnection = checkNotNull(onCreateInputConnection(EditorInfo()))

    private fun EditorView.press(keyCode: Int, shift: Boolean) {
        onKeyDown(keyCode, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, keyCode, 0, if (shift) KeyEvent.META_SHIFT_ON else 0))
    }

    /**
     * [offset], or the start of the character it falls in, as every way of placing the cursor finds; it may be between a CR and
     * its LF, which each is a character of its own.
     */
    private fun charStart(document: OpenDocument, offset: Long): Long {
        val tree = document.document.tree
        var p = offset
        while (p > 0 && p < tree.length && Utf8.isContinuation(tree.byteAt(p))) p--
        return p
    }

    private fun quote(text: String) = "\"" + text.replace("\r", "\\r").replace("\n", "\\n") + "\""

    /** Does one random thing to [view], and says what. */
    private fun step(random: Random, view: EditorView, document: OpenDocument): String {
        val length = document.document.length
        val shift = random.nextInt(4) == 0
        return when (random.nextInt(24)) {
            0, 1 -> {
                // One to three taps in a row at a random point.
                val x = random.nextFloat() * 1000f
                val y = random.nextFloat() * 1600f
                val count = if (random.nextInt(4) == 0) random.nextInt(2, 4) else 1
                repeat(count) {
                    touch(view, MotionEvent.ACTION_DOWN, clock, clock, x, y)
                    touch(view, MotionEvent.ACTION_UP, clock, clock + 50, x, y)
                    clock += 150
                }
                clock += 1_000
                "tap $count at $x,$y"
            }

            2 -> {
                // A drag, which moves a handle if it starts on one, and otherwise scrolls.
                val from = random.nextFloat() * 1000f to random.nextFloat() * 1600f
                val to = random.nextFloat() * 1000f to random.nextFloat() * 1600f
                touch(view, MotionEvent.ACTION_DOWN, clock, clock, from.first, from.second)
                touch(view, MotionEvent.ACTION_MOVE, clock, clock + 50, (from.first + to.first) / 2, (from.second + to.second) / 2)
                touch(view, MotionEvent.ACTION_MOVE, clock, clock + 100, to.first, to.second)
                touch(view, MotionEvent.ACTION_UP, clock, clock + 600, to.first, to.second)
                clock += 1_000
                "drag $from to $to"
            }

            3 -> view.press(KeyEvent.KEYCODE_DPAD_LEFT, shift).let { "Left shift=$shift" }

            4 -> view.press(KeyEvent.KEYCODE_DPAD_RIGHT, shift).let { "Right shift=$shift" }

            5 -> view.press(if (random.nextBoolean()) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN, shift).let { "Up or Down shift=$shift" }

            6 -> view.press(if (random.nextBoolean()) KeyEvent.KEYCODE_MOVE_HOME else KeyEvent.KEYCODE_MOVE_END, shift).let { "Home or End shift=$shift" }

            7 -> view.press(KeyEvent.KEYCODE_DEL, false).let { "Backspace" }

            8 -> view.press(KeyEvent.KEYCODE_FORWARD_DEL, false).let { "Delete" }

            9 -> {
                typedBeforeCursor = firstBreak(document)
                view.press(KeyEvent.KEYCODE_ENTER, false)
                "Enter"
            }

            10 -> view.press(KeyEvent.KEYCODE_A, false).let { "a key" }

            11, 12 -> {
                val text = typed[random.nextInt(typed.size)]
                typedBeforeCursor = LineBreaks.converted(text, firstBreak(document)).first
                view.keyboard().commitText(text, 1)
                "commitText ${quote(text)}"
            }

            13, 14 -> {
                val before = random.nextInt(4)
                val after = random.nextInt(3)
                val keyboard = view.keyboard()
                val inCodePoints = random.nextBoolean()
                if (inCodePoints) keyboard.deleteSurroundingTextInCodePoints(before, after) else keyboard.deleteSurroundingText(before, after)
                "deleteSurroundingText${if (inCodePoints) "InCodePoints" else ""} $before $after"
            }

            15 -> {
                val n = view.imeEditable.length + 1
                val start = random.nextInt(n)
                val end = if (random.nextBoolean()) start else random.nextInt(n)
                view.keyboard().setSelection(start, end)
                "setSelection $start $end"
            }

            16 -> {
                // Moving the cursor and typing there in one batch, before the editor hears that the keyboard has finished.
                val at = random.nextInt(view.imeEditable.length + 1)
                val text = typed[random.nextInt(typed.size)]
                val keyboard = view.keyboard()
                keyboard.beginBatchEdit()
                keyboard.setSelection(at, at)
                keyboard.commitText(text, 1)
                keyboard.endBatchEdit()
                "batch of setSelection $at and commitText ${quote(text)}"
            }

            17 -> {
                val n = view.imeEditable.length + 1
                val start = random.nextInt(n)
                val end = minOf(n - 1, start + random.nextInt(4))
                val text = typed[random.nextInt(typed.size)]
                val keyboard = view.keyboard()
                if (random.nextBoolean()) {
                    keyboard.replaceText(start, end, text, 1, null)
                    "replaceText $start $end ${quote(text)}"
                } else {
                    keyboard.setComposingRegion(start, end)
                    keyboard.setComposingText(text, 1)
                    keyboard.finishComposingText()
                    "setComposingRegion $start $end, setComposingText ${quote(text)}"
                }
            }

            18 -> {
                val offset = charStart(document, random.nextLong(length + 1))
                view.moveCursorTo(offset)
                "moveCursorTo $offset"
            }

            19 -> {
                val a = charStart(document, random.nextLong(length + 1))
                val b = charStart(document, random.nextLong(length + 1))
                view.showSelected(minOf(a, b), maxOf(a, b))
                "showSelected $a $b"
            }

            20 -> {
                if (random.nextBoolean()) view.undo() else view.redo()
                "undo or redo"
            }

            21 -> {
                when (random.nextInt(3)) {
                    0 -> view.cut()

                    1 -> view.copy()

                    else -> {
                        val clip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                        if (!clip.isNullOrEmpty()) typedBeforeCursor = LineBreaks.converted(clip, firstBreak(document)).first
                        view.paste()
                    }
                }
                "cut, copy, or paste"
            }

            22 -> {
                val by = random.nextInt(-3_000, 3_000)
                view.scrollByPixels(by)
                "scroll $by"
            }

            else -> {
                // Long enough for the keyboard's window to move, if it is waiting to.
                main.idleFor(Duration.ofMillis(500))
                "pause"
            }
        }
    }

    /** Checks what every step must leave true, saying [history] if it does not. */
    private fun check(view: EditorView, document: OpenDocument, history: List<String>) {
        val tree = document.document.tree
        val bytes = tree.bytes(0, tree.length.toInt())
        fun splits(offset: Long) = offset in 1 until bytes.size && bytes[offset.toInt()] == LineBreaks.LF && bytes[offset.toInt() - 1] == LineBreaks.CR
        val case = (listOf(history.first()) + history.drop(1).takeLast(12)).joinToString("\n")
        for (i in bytes.indices) {
            assertTrue("a CR without its LF at $i after\n$case", bytes[i] != LineBreaks.CR || (i + 1 < bytes.size && bytes[i + 1] == LineBreaks.LF))
        }
        val (start, end) = view.position().let { it.selectionStart to it.selectionEnd }
        assertTrue("selection $start..$end in ${bytes.size} after\n$case", start in 0..bytes.size && end in 0..bytes.size)
        assertTrue("selection $start..$end splits a CR LF after\n$case", !splits(start) && !splits(end))
        val window = view.imeEditable.toString()
        val windowStart = view.windowStart
        val windowLength = Utf8.length(window)
        assertTrue("window $windowStart+$windowLength in ${bytes.size} after\n$case", windowStart >= 0 && windowStart + windowLength <= bytes.size)
        assertEquals("the window after\n$case", String(bytes, windowStart.toInt(), windowLength.toInt(), Charsets.UTF_8), window)
        assertTrue("the window starts or ends between a CR and its LF after\n$case", !splits(windowStart) && !splits(windowStart + windowLength))
        val keyboardStart = Selection.getSelectionStart(view.imeEditable)
        val keyboardEnd = Selection.getSelectionEnd(view.imeEditable)
        assertTrue(
            "keyboard selection $keyboardStart..$keyboardEnd after\n$case",
            !LineBreaks.splits(window, keyboardStart) && !LineBreaks.splits(window, keyboardEnd),
        )
        assertTrue("a CR on screen after\n$case", view.textsOnScreen.none { '\r' in it })
        typedBeforeCursor?.let { typed ->
            val text = typed.toByteArray()
            assertTrue(
                "${quote(typed)} not before the cursor after\n$case",
                end >= text.size && bytes.copyOfRange((end - text.size).toInt(), end.toInt()).contentEquals(text),
            )
            typedBeforeCursor = null
        }
    }

    /** What the step just taken typed, which must be just before the cursor once it is done. */
    private var typedBeforeCursor: String? = null

    /** The ending of the first line break in [document], or LF if it has none: the one Enter types. */
    private fun firstBreak(document: OpenDocument): String {
        val tree = document.document.tree
        val bytes = tree.bytes(0, tree.length.toInt())
        val lf = bytes.indexOf(LineBreaks.LF)
        return if (lf > 0 && bytes[lf - 1] == LineBreaks.CR) "\r\n" else "\n"
    }

    private fun run(seed: Int, steps: Int) {
        val random = Random(seed)
        val (view, document) = editor(document(random))
        // A small window, so that it moves often and its edges meet line breaks.
        view.windowPolicy = ImeWindowPolicy(radius = random.nextInt(24, 200), margin = 8)
        val canvas = Canvas(Bitmap.createBitmap(1080, 1600, Bitmap.Config.ARGB_8888))
        val history = ArrayList<String>()
        history += "seed $seed"
        repeat(steps) {
            history += step(random, view, document)
            main.idle()
            check(view, document, history)
            if (random.nextInt(8) == 0) view.draw(canvas)
        }
        view.show(null)
    }

    @Test
    fun `no edit, move, or keyboard call splits a CR LF`() {
        for (seed in 0 until DOCUMENTS) run(seed, STEPS)
    }

    private companion object {
        // Enough to run quickly in the suite; raised by hand for a long run.
        const val DOCUMENTS = 12
        const val STEPS = 150
    }
}
