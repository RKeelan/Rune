package com.rkeelan.rune.editor

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import com.rkeelan.rune.bundledEditorFaces
import com.rkeelan.rune.core.MergedOverlap
import com.rkeelan.rune.core.Replacement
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

/**
 * An overlap's strip and the other side's lines, which the editor draws between lines of the text: the arrow keys pass over them,
 * and a very large other side is laid out once, and only in part.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditorOverlapsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())

    /** An editor showing "a\nb\nc\nd\n" with [replacement] made in it, leaving [overlap] open. */
    private fun editor(replacement: Replacement, overlap: MergedOverlap): Pair<EditorView, OpenDocument> {
        val context = RuntimeEnvironment.getApplication()
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", "a\nb\nc\nd\n")
        document.document.replaceAll(listOf(replacement), 0, listOf(overlap))
        document.onEdited(hasSelection = false)
        val view = EditorView(context, bundledEditorFaces(context.assets, EDITOR_TEXT_SP))
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 2400)
        view.show(document)
        main.idle()
        return view to document
    }

    private fun EditorView.press(key: Int) {
        onKeyDown(key, KeyEvent(KeyEvent.ACTION_DOWN, key))
        main.idle()
    }

    private fun cursor(view: EditorView): Long = view.position().selectionEnd

    @Test
    fun `the arrow keys pass over an overlap's strip and the other side's lines`() {
        val (view, _) = editor(Replacement(2, 2, "b!\n".toByteArray()), MergedOverlap(2, 5, "B\n".toByteArray()))
        view.moveCursorTo(0)
        view.press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("into the user's lines, past the strip", 2L, cursor(view))
        view.press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("past the other side's lines", 5L, cursor(view))
        view.press(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(2L, cursor(view))
        view.press(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(0L, cursor(view))
    }

    @Test
    fun `the arrow keys pass over an empty overlap`() {
        // c is deleted, where the other side has it.
        val (view, _) = editor(Replacement(4, 2, ByteArray(0)), MergedOverlap(4, 4, "c\n".toByteArray()))
        view.moveCursorTo(2)
        view.press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(4L, cursor(view))
        view.press(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(2L, cursor(view))
    }

    @Test
    fun `a very large other side is laid out once, and only in part`() {
        val theirs = (1..200_000).joinToString("") { "line $it\n" }.toByteArray()
        val (view, _) = editor(Replacement(2, 2, "b!\n".toByteArray()), MergedOverlap(2, 5, theirs))
        val laid = view.theirsLinesLaidOut
        assertTrue("$laid lines laid out", laid in 1..200)
        val built = view.theirsLayoutsBuilt
        view.moveCursorTo(3)
        repeat(3) { view.typeAsKeyboard("x") }
        main.idle()
        assertEquals("typing lays out none of them again", built, view.theirsLayoutsBuilt)
    }
}
