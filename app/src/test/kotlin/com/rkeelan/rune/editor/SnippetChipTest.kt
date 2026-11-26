package com.rkeelan.rune.editor

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.activity.ComponentActivity
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.SnippetText
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * A trigger typed before the cursor offers its snippets in a chip, and tapping one, or Enter for the first, replaces the trigger in one undo step. The defaults
 * are `$r`, for every file, and `#D`, at the start of a line in Markdown and MDX, which offers a log's heading for today.
 */
@RunWith(RobolectricTestRunner::class)
class SnippetChipTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val heading = "# 12-Nov-2026: "
    private val note = "\$RK  \$"

    private fun editor(text: String, name: String = "AI-Log.md", snippets: List<Snippet> = Snippet.DEFAULTS): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, name, text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        view.snippets = snippets
        view.snippetClock = Clock.fixed(Instant.parse("2026-11-13T04:30:00Z"), ZoneId.of("America/Toronto"))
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
        assertEquals(emptyList<String>(), view.snippetsOffered)
        view.typeAsKeyboard("D")
        assertEquals(listOf(heading), view.snippetsOffered)
        assertTrue(view.insertSnippet())
        assertEquals("Intro\n# 12-Nov-2026: \n# 11-Nov-2026: Before\n", document.text())
        assertEquals(21L, view.cursor())
        assertEquals(emptyList<String>(), view.snippetsOffered)
        view.typeAsKeyboard("Ending")
        assertEquals("Intro\n# 12-Nov-2026: Ending\n# 11-Nov-2026: Before\n", document.text())
        view.undo()
        assertEquals("Intro\n# 12-Nov-2026: \n# 11-Nov-2026: Before\n", document.text())
        view.undo()
        assertEquals("Intro\n#D\n# 11-Nov-2026: Before\n", document.text())
        assertEquals(8L, view.cursor())
        assertEquals("the trigger is offered again", listOf(heading), view.snippetsOffered)
    }

    @Test
    fun `a lowercase d is offered the heading too, at the start of the document`() {
        val (view, document) = editor("")
        view.typeAsKeyboard("#d")
        assertEquals(listOf(heading), view.snippetsOffered)
        assertTrue(view.insertSnippet())
        assertEquals(heading, document.text())
    }

    @Test
    fun `text after the cursor stays after the heading`() {
        val (view, document) = editor("#DTitle\n")
        view.moveCursorTo(2)
        assertTrue(view.insertSnippet())
        assertEquals("# 12-Nov-2026: Title\n", document.text())
        assertEquals(15L, view.cursor())
    }

    @Test
    fun `nothing else on the line before the cursor is offered the heading`() {
        val (view, document) = editor("x#D\n #D\n##D\n#Dx\n")
        for (cursor in listOf(3L, 7L, 11L, 15L)) {
            view.moveCursorTo(cursor)
            assertEquals("at $cursor", emptyList<String>(), view.snippetsOffered)
            assertFalse(view.insertSnippet())
        }
        assertEquals("x#D\n #D\n##D\n#Dx\n", document.text())
    }

    @Test
    fun `moving the cursor or selecting withdraws the offer`() {
        val (view, _) = editor("#D\n")
        view.moveCursorTo(2)
        assertEquals(listOf(heading), view.snippetsOffered)
        view.moveCursorTo(1)
        assertEquals(emptyList<String>(), view.snippetsOffered)
        view.showSelected(0, 2)
        assertEquals(emptyList<String>(), view.snippetsOffered)
    }

    @Test
    fun `a file that is not Markdown is not offered the heading, but is offered a snippet for every file`() {
        val (view, document) = editor("#D \$r\n", name = "log.txt")
        view.moveCursorTo(2)
        assertEquals(emptyList<String>(), view.snippetsOffered)
        assertFalse(view.insertSnippet())
        view.moveCursorTo(5)
        assertEquals(listOf(note), view.snippetsOffered)
        assertTrue(view.insertSnippet())
        assertEquals("#D \$RK  \$\n", document.text())
    }

    @Test
    fun `a snippet puts the cursor where it marks it, and one undo gives back the trigger`() {
        val (view, document) = editor("")
        view.typeAsKeyboard("Fix this \$r")
        assertEquals(listOf(note), view.snippetsOffered)
        assertTrue(view.insertSnippet())
        assertEquals("Fix this \$RK  \$", document.text())
        assertEquals(13L, view.cursor())
        view.typeAsKeyboard("why")
        assertEquals("Fix this \$RK why \$", document.text())
        view.undo()
        assertEquals("Fix this \$RK  \$", document.text())
        view.undo()
        assertEquals("Fix this \$r", document.text())
        assertEquals(listOf(note), view.snippetsOffered)
    }

    @Test
    fun `a trigger after a letter is not offered, and case is ignored`() {
        val (view, _) = editor("this\$r \$R")
        view.moveCursorTo(6)
        assertEquals(emptyList<String>(), view.snippetsOffered)
        view.moveCursorTo(9)
        assertEquals(listOf(note), view.snippetsOffered)
    }

    @Test
    fun `every snippet whose trigger matches is offered, the longest first, and each can be chosen`() {
        val rune = Snippet("r", SnippetText.parts("Rune"))
        val (view, document) = editor(" \$r", snippets = listOf(rune) + Snippet.DEFAULTS)
        view.moveCursorTo(3)
        assertEquals(listOf(note, "Rune"), view.snippetsOffered)
        assertTrue(view.insertSnippet(1))
        assertEquals(" \$Rune", document.text())
        assertEquals(6L, view.cursor())
    }

    @Test
    fun `a snippet's text may hold characters of more than one byte`() {
        val (view, document) = editor("", snippets = listOf(Snippet("-e", SnippetText.parts("é‸ — ⟨date⟩"))))
        view.typeAsKeyboard("-e")
        assertTrue(view.insertSnippet())
        assertEquals("é — 12-Nov-2026", document.text())
        assertEquals(2L, view.cursor())
    }

    @Test
    fun `a chip shown before midnight and tapped after it puts in the new day`() {
        val (view, document) = editor("#D")
        view.moveCursorTo(2)
        val (at, shown) = view.snippetOffers().single()
        assertEquals(heading, shown.label)
        view.snippetClock = Clock.fixed(Instant.parse("2026-11-14T05:01:00Z"), ZoneId.of("America/Toronto"))
        assertTrue(view.insertSnippet(at, shown))
        assertEquals("# 14-Nov-2026: ", document.text())
    }

    @Test
    fun `without snippets nothing is offered`() {
        val (view, _) = editor("#D", snippets = emptyList())
        view.moveCursorTo(2)
        assertEquals(emptyList<String>(), view.snippetsOffered)
        view.snippets = Snippet.DEFAULTS
        assertEquals(listOf(heading), view.snippetsOffered)
    }

    /** An editor in an activity's window, focused, so that it shows the chip, which Enter takes. */
    private fun focusedEditor(text: String, snippets: List<Snippet> = Snippet.DEFAULTS): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "AI-Log.md", text)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = EditorView(activity)
        activity.setContentView(view)
        view.show(document)
        view.snippets = snippets
        view.snippetClock = Clock.fixed(Instant.parse("2026-11-13T04:30:00Z"), ZoneId.of("America/Toronto"))
        view.requestFocus()
        shadowOf(Looper.getMainLooper()).idle()
        return view to document
    }

    private fun enter(meta: Int = 0) = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, meta)

    @Test
    fun `Enter from the keyboard takes the chip's offer, types no line break, and one undo gives back the trigger`() {
        val (view, document) = focusedEditor("")
        view.typeAsKeyboard("Fix this \$r")
        assertEquals(listOf(note), view.snippetChipLabels)
        view.typeAsKeyboard("\n")
        assertEquals("Fix this \$RK  \$", document.text())
        assertEquals(13L, view.cursor())
        assertEquals(emptyList<String>(), view.snippetChipLabels)
        view.undo()
        assertEquals("Fix this \$r", document.text())
        assertEquals(listOf(note), view.snippetChipLabels)
    }

    @Test
    fun `a hardware Enter takes the chip's offer`() {
        val (view, document) = focusedEditor("Intro\n\n")
        view.moveCursorTo(6)
        view.typeAsKeyboard("#D")
        assertEquals(listOf(heading), view.snippetChipLabels)
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, enter())
        assertEquals("Intro\n# 12-Nov-2026: \n", document.text())
        assertEquals(21L, view.cursor())
    }

    @Test
    fun `Enter takes the longest trigger, which the chip shows first`() {
        val rune = Snippet("r", SnippetText.parts("Rune"))
        val (view, document) = focusedEditor("", snippets = listOf(rune) + Snippet.DEFAULTS)
        view.typeAsKeyboard(" \$r")
        assertEquals(listOf(note, "Rune"), view.snippetChipLabels)
        view.typeAsKeyboard("\n")
        assertEquals(" \$RK  \$", document.text())
    }

    @Test
    fun `Enter puts in today's date, as a tap does, though the chip was shown the day before`() {
        val (view, document) = focusedEditor("")
        view.typeAsKeyboard("#D")
        assertEquals(listOf(heading), view.snippetChipLabels)
        view.snippetClock = Clock.fixed(Instant.parse("2026-11-14T05:01:00Z"), ZoneId.of("America/Toronto"))
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, enter())
        assertEquals("# 14-Nov-2026: ", document.text())
    }

    @Test
    fun `with nothing offered, Enter types a line break`() {
        val (view, document) = focusedEditor("")
        view.typeAsKeyboard("this\$r")
        assertEquals(emptyList<String>(), view.snippetChipLabels)
        view.typeAsKeyboard("\n")
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, enter())
        assertEquals("this\$r\n\n", document.text())
    }

    @Test
    fun `Shift+Enter types a line break, and Ctrl+Shift+Enter opens a line, after a trigger the chip offers`() {
        val (view, document) = focusedEditor("")
        view.typeAsKeyboard("\$r")
        assertEquals(listOf(note), view.snippetChipLabels)
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, enter(KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON))
        assertEquals("\$r\n", document.text())
        view.typeAsKeyboard("\$r")
        assertEquals(listOf(note), view.snippetChipLabels)
        view.onKeyDown(KeyEvent.KEYCODE_ENTER, enter(KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON))
        assertEquals("\$r\n\$r\n", document.text())
        assertEquals(5L, view.cursor())
    }

    @Test
    fun `without the chip, as when the editor does not have focus, Enter types a line break after a trigger`() {
        val (view, document) = editor("")
        view.typeAsKeyboard("\$r")
        assertEquals(listOf(note), view.snippetsOffered)
        assertEquals(emptyList<String>(), view.snippetChipLabels)
        view.typeAsKeyboard("\n")
        assertEquals("\$r\n", document.text())
    }
}
