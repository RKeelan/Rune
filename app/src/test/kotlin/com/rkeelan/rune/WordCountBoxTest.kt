package com.rkeelan.rune

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.editor.EditorView
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Word count in the editor's menu shows the box, which counts the text shown, unsaved edits and all, and Close closes it. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class WordCountBoxTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 2)
    val folder = TemporaryFolder()

    private lateinit var editor: EditorView

    private fun show(text: String): OpenDocument {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "words.md", text)
        compose.setContent {
            MaterialTheme {
                EditorScreen(document, lineNumbers = false, createEditor = { EditorView(it).also { view -> editor = view } }, onReleased = {}, onBack = {})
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
        }
        compose.waitForIdle()
    }

    private fun countWords() {
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-word-count").performClick()
        compose.waitForIdle()
    }

    /** Whether the whole file has been counted, so that its row shows numbers rather than dashes. */
    private fun counted(): Boolean = compose.onAllNodes(hasTestTag("file-words")).fetchSemanticsNodes().isNotEmpty() &&
        compose.onAllNodes(hasTestTag("file-words") and hasText("–")).fetchSemanticsNodes().isEmpty()

    @Test
    fun `the box counts the text shown, with its unsaved edits, in the selection and either side of it`() {
        val document = show("Hello world\n")
        compose.runOnUiThread {
            document.document.replace(0, 0, "Three more words ".toByteArray(), 0)
            document.onEdited(hasSelection = false)
            editor.showSelected(0, 5)
        }
        compose.waitForIdle()

        countWords()
        waitUntil("the count") { counted() }
        compose.onNodeWithTag("file-words").assertTextEquals("5")
        compose.onNodeWithTag("file-characters").assertTextEquals("28")
        compose.onNodeWithTag("selection-words").assertTextEquals("1")
        compose.onNodeWithTag("selection-characters").assertTextEquals("5")
        compose.onNodeWithTag("before-words").assertTextEquals("0")
        compose.onNodeWithTag("after-words").assertTextEquals("4")
        compose.onNodeWithTag("after-characters").assertTextEquals("23")
        compose.onNodeWithTag("word-count-status").assertTextEquals("")

        compose.onNodeWithTag("word-count-close").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("word-count").assertDoesNotExist()
    }

    @Test
    fun `with nothing selected, the box says so and counts either side of the cursor`() {
        show("one two\nthree")
        compose.runOnUiThread { editor.showSelected(4, 4) }
        compose.waitForIdle()

        countWords()
        waitUntil("the count") { counted() }
        compose.onNodeWithTag("selection-none").assertTextEquals("No selection")
        compose.onNodeWithTag("before-words").assertTextEquals("1")
        compose.onNodeWithTag("after-words").assertTextEquals("2")
        compose.onNodeWithTag("file-words").assertTextEquals("3")
        compose.onNodeWithTag("file-characters").assertTextEquals("12")
    }
}
