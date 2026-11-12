package com.rkeelan.rune.editor

import android.content.ClipboardManager
import android.os.Looper
import android.view.View
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.linesStatus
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

/**
 * Copy and Cut, which read the selection on a thread of its own and put it on the clipboard once read, and refuse more than the
 * clipboard takes; and what the line under the name says of the lines.
 */
@RunWith(RobolectricTestRunner::class)
class CopyTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())
    private val clipboard get() = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)

    private fun clipText(): String? = clipboard.primaryClip?.getItemAt(0)?.text?.toString()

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

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idle()
            Thread.sleep(5)
        }
    }

    @Test
    fun `Copy puts the selection on the clipboard once it has been read`() {
        val (view, _) = editor("hello world\n")
        view.selectAll()
        assertTrue(view.copy())
        waitFor("the clipboard") { clipText() == "hello world\n" }
    }

    @Test
    fun `Cut deletes the selection at once, and the clipboard has it once it has been read`() {
        val (view, document) = editor("hello world\n")
        view.selectAll()
        view.cut()
        assertEquals(0L, document.document.length)
        waitFor("the clipboard") { clipText() == "hello world\n" }
    }

    @Test
    fun `Copy refuses more than the clipboard takes, and says so until the selection changes`() {
        val (view, document) = editor("x".repeat(300 * 1024) + "\n")
        view.selectAll()
        assertFalse(view.copy())
        assertEquals("Too much to copy: 301 KB selected, and the clipboard takes 256 KB", document.notice)
        view.moveCursorTo(0)
        assertNull(document.notice)
    }

    @Test
    fun `the line under the name gives the lines when they are known, and otherwise says they are being counted`() {
        assertEquals("1 line", linesStatus(1, 1f))
        assertEquals("2 lines", linesStatus(2, 1f))
        assertEquals("1,234 lines", linesStatus(1234, 1f))
        assertEquals("Counting lines, 42%", linesStatus(null, 0.42f))
        assertEquals("Counting lines", linesStatus(null, 1f))
    }
}
