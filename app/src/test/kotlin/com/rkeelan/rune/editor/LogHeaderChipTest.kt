package com.rkeelan.rune.editor

import android.os.Looper
import android.view.View
import com.rkeelan.rune.documents.OpenDocument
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
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/** `#D` at the start of a line offers a log's heading for today, which replaces it in one undo step. */
@RunWith(RobolectricTestRunner::class)
class LogHeaderChipTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun editor(text: String, name: String = "AI-Log.md"): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, name, text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        view.logHeaderClock = Clock.fixed(Instant.parse("2026-11-13T04:30:00Z"), ZoneId.of("America/Toronto"))
        shadowOf(Looper.getMainLooper()).idle()
        return view to document
    }

    private fun OpenDocument.text() = String(document.tree.bytes(0, document.length.toInt()))

    private fun EditorView.cursor() = position().selectionEnd

    @Test
    fun `the heading replaces #D in one undo step, and the title typed after it is a step of its own`() {
        val (view, document) = editor("Intro\n\n# 11-Nov-2026: Before\n")
        view.moveCursorTo(6)
        view.typeAsKeyboard("#")
        assertNull(view.logHeaderOffered)
        view.typeAsKeyboard("D")
        assertEquals("# 12-Nov-2026: ", view.logHeaderOffered)
        assertTrue(view.insertLogHeader())
        assertEquals("Intro\n# 12-Nov-2026: \n# 11-Nov-2026: Before\n", document.text())
        assertEquals(21L, view.cursor())
        assertNull(view.logHeaderOffered)
        view.typeAsKeyboard("Ending")
        assertEquals("Intro\n# 12-Nov-2026: Ending\n# 11-Nov-2026: Before\n", document.text())
        view.undo()
        assertEquals("Intro\n# 12-Nov-2026: \n# 11-Nov-2026: Before\n", document.text())
        view.undo()
        assertEquals("Intro\n#D\n# 11-Nov-2026: Before\n", document.text())
        assertEquals(8L, view.cursor())
    }

    @Test
    fun `a lowercase d is offered the heading too, at the start of the document`() {
        val (view, document) = editor("")
        view.typeAsKeyboard("#d")
        assertEquals("# 12-Nov-2026: ", view.logHeaderOffered)
        assertTrue(view.insertLogHeader())
        assertEquals("# 12-Nov-2026: ", document.text())
    }

    @Test
    fun `text after the cursor stays after the heading`() {
        val (view, document) = editor("#DTitle\n")
        view.moveCursorTo(2)
        assertTrue(view.insertLogHeader())
        assertEquals("# 12-Nov-2026: Title\n", document.text())
        assertEquals(15L, view.cursor())
    }

    @Test
    fun `nothing else on the line before the cursor is offered the heading`() {
        val (view, document) = editor("x#D\n #D\n##D\n#Dx\n")
        for (cursor in listOf(3L, 7L, 11L, 15L)) {
            view.moveCursorTo(cursor)
            assertNull("at $cursor", view.logHeaderOffered)
            assertFalse(view.insertLogHeader())
        }
        assertEquals("x#D\n #D\n##D\n#Dx\n", document.text())
    }

    @Test
    fun `moving the cursor or selecting withdraws the offer`() {
        val (view, _) = editor("#D\n")
        view.moveCursorTo(2)
        assertEquals("# 12-Nov-2026: ", view.logHeaderOffered)
        view.moveCursorTo(1)
        assertNull(view.logHeaderOffered)
        view.showSelected(0, 2)
        assertNull(view.logHeaderOffered)
    }

    @Test
    fun `a file that is not Markdown is not offered the heading`() {
        val (view, document) = editor("#D\n", name = "log.txt")
        view.moveCursorTo(2)
        assertNull(view.logHeaderOffered)
        assertFalse(view.insertLogHeader())
        assertEquals("#D\n", document.text())
    }
}
