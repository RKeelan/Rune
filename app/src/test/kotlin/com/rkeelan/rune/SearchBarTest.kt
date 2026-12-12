package com.rkeelan.rune

import android.os.Looper
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import com.rkeelan.rune.core.search.Match
import com.rkeelan.rune.core.search.SearchOptions
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.editor.EditorView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The search bar: what it opens with, how it moves between matches, what it says, and how it closes. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
@OptIn(ExperimentalTestApi::class)
class SearchBarTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 2)
    val folder = TemporaryFolder()

    private lateinit var editor: EditorView
    private val settings = MemorySearchSettings()
    private var shown by mutableStateOf<OpenDocument?>(null)

    private fun open(text: String, name: String = "search.md"): OpenDocument {
        val dir = folder.newFolder()
        return openFile(testDocuments(dir), dir, name, text)
    }

    private fun show(text: String): OpenDocument {
        val document = open(text)
        shown = document
        compose.setContent {
            MaterialTheme {
                val showing = shown!!
                key(showing) {
                    EditorScreen(
                        showing,
                        lineNumbers = false,
                        searchSettings = settings,
                        createEditor = { EditorView(it).also { view -> editor = view } },
                        onReleased = {},
                        onBack = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        return document
    }

    /** Runs what other threads post to the main thread until [condition] holds. */
    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(5)
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
        }
        compose.waitForIdle()
    }

    private fun count(): String = compose.onNodeWithTag("search-count").fetchSemanticsNode().config
        .getOrNull(SemanticsProperties.Text)?.joinToString { it.text } ?: ""

    private fun waitForCount(expected: String) = waitUntil("the count to say $expected, not ${count()}") { count() == expected }

    private fun field(): String = compose.onNodeWithTag("search-field").fetchSemanticsNode().config
        .getOrNull(SemanticsProperties.EditableText)?.text ?: ""

    private fun select(start: Long, end: Long) {
        compose.runOnUiThread { editor.showSelected(start, end) }
        compose.waitForIdle()
    }

    private fun press(code: Int, meta: Int = 0) {
        compose.runOnUiThread { editor.onKeyDown(code, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)) }
        compose.waitForIdle()
    }

    private fun current(document: OpenDocument): Match? = document.search?.current

    @Test
    fun `Search opens with a one-line selection, finds its matches, and steps through them, wrapping`() {
        val document = show("cat dog cat\nbird cat\n")
        select(0, 3)
        compose.onNodeWithTag("search").performClick()
        compose.waitForIdle()
        assertEquals("cat", field())
        waitForCount("1 of 3")
        assertEquals(Match(0, 3), current(document))

        compose.onNodeWithTag("next-match").performClick()
        waitForCount("2 of 3")
        assertEquals(Match(8, 11), current(document))
        compose.onNodeWithTag("next-match").performClick()
        compose.onNodeWithTag("next-match").performClick()
        waitForCount("1 of 3")
        compose.onNodeWithTag("previous-match").performClick()
        waitForCount("3 of 3")
        assertEquals(Match(17, 20), current(document))
    }

    @Test
    fun `without a selection the field holds the last pattern, and with Regular Expression on a selection is escaped`() {
        show("a.b axb\n")
        settings.lastSearch = "axb"
        compose.onNodeWithTag("search").performClick()
        compose.waitForIdle()
        assertEquals("axb", field())
        waitForCount("1 of 1")
        compose.onNodeWithTag("close-search").performClick()
        compose.waitForIdle()

        settings.searchOptions = SearchOptions(regex = true)
        select(0, 3)
        compose.onNodeWithTag("search").performClick()
        compose.waitForIdle()
        assertEquals("a\\.b", field())
        waitForCount("1 of 1")
    }

    @Test
    fun `a pattern found nowhere says so, and the arrows are disabled`() {
        show("nothing here\n")
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search-field").performTextReplacement("absent")
        waitForCount("No results")
        compose.onNodeWithTag("next-match").assertIsNotEnabled()
        compose.onNodeWithTag("previous-match").assertIsNotEnabled()
    }

    @Test
    fun `an invalid regular expression says Invalid and keeps the last valid pattern's search`() {
        val document = show("ab ab ab\n")
        settings.searchOptions = SearchOptions(regex = true)
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search-field").performTextReplacement("ab")
        waitForCount("1 of 3")
        compose.onNodeWithTag("search-field").performTextReplacement("(ab")
        compose.waitForIdle()
        compose.onNodeWithTag("search-count").assertTextEquals("Invalid")
        assertEquals("ab", document.search?.query?.pattern)
        assertEquals(3L, document.search?.status?.found)
    }

    @Test
    fun `a regular expression using a feature RE2J lacks says Not supported, and one that does not compile says Invalid`() {
        show("ab ab\n")
        settings.searchOptions = SearchOptions(regex = true)
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search-field").performTextReplacement("(ab) \\1")
        compose.waitForIdle()
        compose.onNodeWithTag("search-count").assertTextEquals("Not supported")
        compose.onNodeWithTag("search-field").performTextReplacement("(ab")
        compose.waitForIdle()
        compose.onNodeWithTag("search-count").assertTextEquals("Invalid")
    }

    @Test
    fun `a toggle changes the search and is kept in the settings`() {
        val document = show("Cat cat\n")
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search-field").performTextReplacement("cat")
        waitForCount("1 of 2")
        compose.onNodeWithTag("match-case").performClick()
        waitForCount("1 of 1")
        assertTrue(settings.searchOptions.matchCase)
        assertEquals(Match(4, 7), current(document))
        compose.onNodeWithTag("search-field").performKeyInput { withKeyDown(Key.AltLeft) { pressKey(Key.C) } }
        waitForCount("1 of 2")
        assertFalse(settings.searchOptions.matchCase)
    }

    @Test
    fun `Enter and Shift+Enter in the field step through the matches, and Escape closes, leaving the match selected`() {
        val document = show("x x x\n")
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search-field").performTextReplacement("x")
        waitForCount("1 of 3")
        compose.onNodeWithTag("search-field").performKeyInput { pressKey(Key.Enter) }
        waitForCount("2 of 3")
        compose.onNodeWithTag("search-field").performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Enter) } }
        waitForCount("1 of 3")
        compose.onNodeWithTag("search-field").performKeyInput { pressKey(Key.Enter) }
        waitForCount("2 of 3")
        compose.onNodeWithTag("search-field").performKeyInput { pressKey(Key.Escape) }
        compose.waitForIdle()
        compose.onNodeWithTag("search-bar").assertDoesNotExist()
        assertFalse(settings.searchOpen)
        assertNull(document.search)
        assertTrue(document.hasSelection)
        compose.runOnUiThread { assertEquals(2L, editor.searchFrom) }
    }

    @Test
    fun `Ctrl+F opens the bar from the editor, F3 goes on from there, and Back closes it`() {
        val document = show("one two one\n")
        compose.runOnUiThread { editor.requestFocus() }
        select(0, 3)
        press(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
        compose.onNodeWithTag("search-bar").assertExists()
        waitForCount("1 of 2")
        select(5, 5)
        press(KeyEvent.KEYCODE_F3)
        waitForCount("2 of 2")
        assertEquals(Match(8, 11), current(document))

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithTag("search-bar").assertDoesNotExist()
        compose.onNodeWithTag("bar").assertExists()
    }

    @Test
    fun `an edit before the current match moves it, and one inside it moves the search on`() {
        val document = show("aa xyz bb xyz\n")
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search-field").performTextReplacement("xyz")
        waitForCount("1 of 2")
        compose.runOnUiThread {
            document.document.replace(0, 0, "++".toByteArray(), 0)
            document.onEdited(hasSelection = false)
        }
        waitUntil("the match to move") { current(document) == Match(5, 8) }
        compose.runOnUiThread {
            document.document.replace(6, 1, ByteArray(0), 0)
            document.onEdited(hasSelection = false)
        }
        waitUntil("the search to move on") { current(document) == Match(11, 14) }
        waitForCount("1 of 1")
    }

    @Test
    fun `a match deep in a long line is scrolled into view, a quarter of the way down`() {
        val document = show("word ".repeat(4000) + "needle\n")
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search-field").performTextReplacement("needle")
        waitForCount("1 of 1")
        waitUntil("the match to be shown") {
            var shown = false
            compose.runOnUiThread {
                val point = editor.pointAt(current(document)!!.start)
                shown = point != null && point.second > 0 && point.second < editor.height / 2
            }
            shown
        }
    }

    @Test
    fun `the bar stays open with the same pattern when another document is shown`() {
        show("first match\n")
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search-field").performTextReplacement("match")
        waitForCount("1 of 1")

        val other = open("match match\n", "other.md")
        compose.runOnUiThread { shown = other }
        compose.waitForIdle()
        compose.onNodeWithTag("search-bar").assertExists()
        assertEquals("match", field())
        waitForCount("1 of 2")
    }
}
