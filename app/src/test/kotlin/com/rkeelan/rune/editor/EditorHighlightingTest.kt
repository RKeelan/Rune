package com.rkeelan.rune.editor

import android.os.Looper
import android.text.Spanned
import android.text.style.CharacterStyle
import android.view.KeyEvent
import android.view.View
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.SaveState
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** The editor drawing Markdown with the highlighter's spans, and telling the highlighter of every change. */
@RunWith(RobolectricTestRunner::class)
class EditorHighlightingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())

    private fun editor(text: String, name: String = "test.md"): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, name, text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        // The line index gives the document a new version once it is built; waiting for it keeps the version steady after.
        idleUntil("the line index") { document.lineCount != null }
        return view to document
    }

    /** Runs the main thread, which results from the highlighter's thread are posted to, until [condition] holds. */
    private fun idleUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            main.idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "No $what within 10 seconds" }
            Thread.sleep(1)
        }
    }

    /** Runs the main thread until the highlighter's exact result for the document's current version has arrived. */
    private fun highlighted(document: OpenDocument) = idleUntil("highlighting") {
        document.highlights()?.let { it.version === document.document.tree && it.exact } == true
    }

    /** The highlighted runs of the line on screen that starts with [prefix], in order. */
    private fun styled(view: EditorView, prefix: String): List<String> {
        val text = view.textsOnScreen.first { it.startsWith(prefix) }
        val spanned = text as? Spanned ?: return emptyList()
        return spanned.getSpans(0, text.length, CharacterStyle::class.java).map { text.substring(spanned.getSpanStart(it), spanned.getSpanEnd(it)) }
    }

    /** Asserts that the highlighting followed the change just made, rather than being dropped while the highlighter catches up. */
    private fun assertFollowed(document: OpenDocument) {
        val highlights = document.highlights()
        assertSame(document.document.tree, highlights?.version)
        assertFalse(highlights!!.exact)
    }

    @Test
    fun `a Markdown file is drawn with its spans, in char indices of text with multi-byte characters`() {
        val (view, document) = editor("# Café ☕\n\nSome *naïve* text with `código` and 😀 [enlace](u).\n")
        highlighted(document)
        assertEquals(listOf("#", "Café ☕"), styled(view, "# Café"))
        assertEquals(listOf("*naïve*", "`código`", "[enlace]", "(u)"), styled(view, "Some"))
    }

    @Test
    fun `a file that is not Markdown is drawn plain`() {
        val (view, document) = editor("# Title\n\nSome `code`.\n", name = "notes.txt")
        main.idle()
        assertFalse(document.highlighted)
        assertNull(document.highlights())
        assertEquals(listOf<String>(), styled(view, "# Title"))
    }

    @Test
    fun `a result for a version no longer on screen is dropped`() {
        val (view, document) = editor("# Title\n\nText.\n")
        highlighted(document)
        view.moveCursorTo(7)
        var arrived = 0
        document.requestHighlighting(0, 10) { arrived++ }
        val deadline = System.nanoTime() + 10_000_000_000L
        while (main.isIdle) {
            check(System.nanoTime() < deadline) { "No result within 10 seconds" }
            Thread.sleep(1)
        }
        // The result is waiting to run on the main thread when typing makes a new version.
        view.typeAsKeyboard("s")
        val moved = document.highlights()
        assertFollowed(document)
        main.runOneTask()
        assertEquals(1, arrived)
        assertSame("the result for the version before is dropped", moved, document.highlights())
        highlighted(document)
        assertEquals(listOf("#", "Titles"), styled(view, "# Titles"))
    }

    @Test
    fun `every kind of edit is reported, and the highlighting follows it`() {
        val (view, document) = editor("# Title\n\nSome `code` here.\n\nLast line.\n")
        highlighted(document)

        // Typing.
        view.moveCursorTo(7)
        view.typeAsKeyboard("s")
        assertFollowed(document)
        assertEquals("a heading grows as it is typed at its end", listOf("#", "Titles"), styled(view, "# Titles"))
        highlighted(document)
        assertEquals(listOf("#", "Titles"), styled(view, "# Titles"))

        // Backspace.
        view.onKeyDown(KeyEvent.KEYCODE_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        assertFollowed(document)
        highlighted(document)
        assertEquals(listOf("#", "Title"), styled(view, "# Title"))

        // Opening a fence makes the lines after it code, which only the highlighter, told of the edit, can know.
        view.moveCursorTo(9)
        view.typeAsKeyboard("```\n")
        assertFollowed(document)
        highlighted(document)
        assertEquals(listOf("Some `code` here."), styled(view, "Some"))
        assertEquals(listOf("Last line."), styled(view, "Last"))

        view.undo()
        assertFollowed(document)
        highlighted(document)
        assertEquals(listOf("`code`"), styled(view, "Some"))
        assertEquals(listOf<String>(), styled(view, "Last"))

        view.redo()
        assertFollowed(document)
        highlighted(document)
        assertEquals(listOf("Some `code` here."), styled(view, "Some"))

        // Replacing a selection.
        view.selectAll()
        view.typeAsKeyboard("# New\n\nPlain `text`.\n")
        assertFollowed(document)
        highlighted(document)
        assertEquals(listOf("#", "New"), styled(view, "# New"))
        assertEquals(listOf("`text`"), styled(view, "Plain"))
    }

    @Test
    fun `the highlighter lexes through the document keeping only the pages around the lines asked for`() {
        val text = "```\n" + (0 until 60_000).joinToString("") { "Line $it of code in a fence.\n" }
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "long.md", text)
        idleUntil("the line index") { document.lineCount != null }
        val kept = document.pages.residentPages
        val last = text.lastIndexOf('\n', text.length - 2) + 1L
        document.requestHighlighting(last, 1) {}
        // Exact only once the background pass has reached the end, through the fence opened at the start.
        idleUntil("highlighting of the last line") { document.highlights()?.let { it.exact && it.lineAt(last) >= 0 } == true }
        assertTrue("${text.length / 65536} pages lexed", text.length / 65536 > 20)
        // Those that lexing the last line reads, from the start of its page, through the lexer's buffer.
        assertTrue("${document.pages.residentPages} pages kept, from $kept", document.pages.residentPages <= kept + 6)
    }

    @Test
    fun `saving makes a version with the same bytes, which keeps the highlighting`() {
        val (view, document) = editor("# Title\n\nSome `code` here.\n")
        view.moveCursorTo(7)
        view.typeAsKeyboard("s")
        highlighted(document)
        val before = document.document.tree
        document.save()
        idleUntil("the save") { document.saveState == SaveState.Idle && !document.dirty }
        assertNotSame(before, document.document.tree)
        val kept = document.highlights()
        assertSame(document.document.tree, kept?.version)
        assertTrue("the spans are kept, not dropped for the highlighter to start again", kept!!.exact)
        assertEquals(listOf("#", "Titles"), styled(view, "# Titles"))
        assertEquals(listOf("`code`"), styled(view, "Some"))

        view.moveCursorTo(0)
        view.typeAsKeyboard("#")
        assertFollowed(document)
        highlighted(document)
        assertEquals(listOf("##", "Titles"), styled(view, "## Titles"))
    }
}
