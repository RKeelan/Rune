package com.rkeelan.rune

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.TextUnit
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.SnippetDate
import com.rkeelan.rune.core.SnippetPart
import com.rkeelan.rune.core.SnippetText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Clock

/** The snippets' screens: Settings' row, the list, and the edit screen, with what it refuses, and what it keeps. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class SnippetsScreenTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 2)
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var preferences: Preferences

    // The screen shown: null for the list, -1 for a new snippet, or a snippet's index.
    private var editing: Int? by mutableStateOf(null)
    private var done = 0

    @Before
    fun setUp() {
        dir = folder.newFolder()
        preferences = testPreferences(dir)
    }

    private fun show(recentTypes: List<String> = emptyList()) {
        compose.setContent {
            MaterialTheme {
                when (val at = editing) {
                    null -> SnippetsScreen(
                        preferences.snippets,
                        onOpen = { editing = it ?: -1 },
                        onBack = {},
                        snackbar = preferences.deletedSnippet?.message,
                        onUndo = preferences::undoDeleteSnippet,
                    )

                    else -> SnippetScreen(at.takeIf { it >= 0 }, preferences, recentTypes) {
                        done++
                        editing = null
                    }
                }
            }
        }
    }

    private fun kept() = testPreferences(dir).snippets

    @Test
    fun `Settings' row lists the triggers and opens the snippets`() {
        var opened = 0
        compose.setContent {
            MaterialTheme {
                SettingsScreen(testOneDrive(dir), preferences, onSignIn = {}, onBack = {}, onSnippets = { opened++ })
            }
        }
        compose.onNodeWithTag("snippets-summary", useUnmergedTree = true).assertTextEquals("\$r, #D")
        compose.onNodeWithTag("snippets").performClick()
        assertEquals(1, opened)
        preferences.snippets = emptyList()
        compose.onNodeWithTag("snippets-summary", useUnmergedTree = true).assertTextEquals("None")
    }

    @Test
    fun `the list shows each snippet's trigger, text, and file types`() {
        show()
        compose.onNodeWithText("\$RK $SHOWN_CURSOR \$").assertExists()
        compose.onNodeWithText("All files").assertExists()
        compose.onNodeWithText("# ⟨date⟩: ").assertExists()
        compose.onNodeWithText("md, mdx · Start of a line").assertExists()
    }

    @Test
    fun `with no snippets the list says how to make one`() {
        preferences.snippets = emptyList()
        show()
        compose.onNodeWithTag("no-snippets").assertTextEquals("No snippets. Add makes one.")
    }

    @Test
    fun `the edit screen shows a snippet as it is kept`() {
        show()
        compose.onNodeWithTag("snippet-1").performClick()
        compose.onNodeWithTag("title").assertTextEquals("#D")
        compose.onNodeWithTag("trigger-field").assertTextEquals("#D")
        compose.onNodeWithTag("text-field").assertTextEquals("# ⟨date⟩: ")
        compose.onNodeWithTag("type-md").assertIsOn()
        compose.onNodeWithTag("type-mdx").assertIsOn()
        compose.onNodeWithTag("type-all").assertIsOff()
        compose.onNodeWithTag("line-start").assertIsOn()
        compose.onNodeWithTag("delete-snippet").assertIsEnabled()
    }

    @Test
    fun `Add makes a snippet, saved at the end of the list and kept`() {
        show(recentTypes = listOf("log"))
        compose.onNodeWithTag("add-snippet").performClick()
        compose.onNodeWithTag("title").assertTextEquals("New snippet")
        compose.onNodeWithTag("delete-snippet").assertIsNotEnabled()
        compose.onNodeWithTag("type-all").assertIsOn()
        compose.onNodeWithTag("trigger-field").performTextInput("td")
        compose.onNodeWithTag("text-field").performTextInput("Today ")
        compose.onNodeWithTag("date-here").performClick()
        compose.onNodeWithTag("type-log").performClick()
        compose.onNodeWithTag("type-all").assertIsOff()
        compose.onNodeWithTag("save-snippet").performClick()
        assertEquals(1, done)
        val made = Snippet("td", listOf(SnippetPart.Text("Today "), SnippetPart.Date), listOf("log"))
        assertEquals(Snippet.DEFAULTS + made, preferences.snippets)
        assertEquals("read again as the app starts", Snippet.DEFAULTS + made, kept())
    }

    @Test
    fun `Save refuses an empty trigger and text, and says so under each`() {
        show()
        compose.onNodeWithTag("add-snippet").performClick()
        compose.onNodeWithTag("save-snippet").performClick()
        compose.onNodeWithTag("trigger-help").assertTextEquals("Type a trigger, such as \$r.")
        compose.onNodeWithTag("text-help").assertTextEquals("Type the text the trigger offers.")
        assertEquals(0, done)
        compose.onNodeWithTag("trigger-field").performTextInput("a b")
        compose.onNodeWithTag("trigger-help").assertTextEquals("Typing it in a document offers the text in a chip at the cursor.")
        compose.onNodeWithTag("text-field").performTextInput("x‸y‸")
        compose.onNodeWithTag("save-snippet").performClick()
        compose.onNodeWithTag("trigger-help").assertTextEquals("A trigger can't have spaces in it.")
        compose.onNodeWithTag("text-help").assertTextEquals("Mark only one place for the cursor.")
        assertEquals(Snippet.DEFAULTS, kept())
    }

    @Test
    fun `the same trigger is refused where file types overlap, and allowed where they do not`() {
        show()
        compose.onNodeWithTag("add-snippet").performClick()
        compose.onNodeWithTag("trigger-field").performTextInput("#d")
        compose.onNodeWithTag("text-field").performTextInput("Done")
        compose.onNodeWithTag("save-snippet").performClick()
        compose.onNodeWithTag("trigger-help").assertTextEquals("#D is already a trigger in md and mdx files.")
        compose.onNodeWithTag("type-txt").performClick()
        compose.onNodeWithTag("trigger-help").assertTextEquals("Typing it in a document offers the text in a chip at the cursor.")
        compose.onNodeWithTag("save-snippet").performClick()
        assertEquals(1, done)
        assertEquals(Snippet("#d", listOf(SnippetPart.Text("Done")), listOf("txt")), kept().last())
    }

    @Test
    fun `a snippet's own trigger is no clash with itself`() {
        show()
        compose.onNodeWithTag("snippet-1").performClick()
        compose.onNodeWithTag("line-start").performClick()
        compose.onNodeWithTag("save-snippet").performClick()
        assertEquals(1, done)
        assertEquals(listOf(Snippet.DEFAULTS[0], Snippet.DEFAULTS[1].copy(lineStart = false)), kept())
    }

    @Test
    fun `another file type is added from its field, or refused`() {
        show()
        compose.onNodeWithTag("add-snippet").performClick()
        compose.onNodeWithTag("add-type").performClick()
        compose.onNodeWithTag("type-help").assertTextEquals("Type a file type, such as log.")
        compose.onNodeWithTag("type-field").performTextInput("my log")
        compose.onNodeWithTag("type-help").assertTextEquals("Offered only in files of these types.")
        compose.onNodeWithTag("add-type").performClick()
        compose.onNodeWithTag("type-help").assertTextEquals("Type the letters after the dot, such as log.")
        compose.onNodeWithTag("type-field").performTextReplacement("*.LOG")
        compose.onNodeWithTag("add-type").performClick()
        compose.onNodeWithTag("type-log").assertIsOn()
        compose.onNodeWithTag("type-field").assertTextEquals("Other type", "")
        compose.onNodeWithTag("type-all").performClick()
        compose.onNodeWithTag("type-log").assertIsOff()
        compose.onNodeWithTag("type-all").assertIsOn()
    }

    @Test
    fun `Delete deletes the snippet, and Cancel leaves it as it was`() {
        show()
        compose.onNodeWithTag("snippet-0").performClick()
        compose.onNodeWithTag("trigger-field").performTextReplacement("\$x")
        compose.onNodeWithTag("cancel-snippet").performClick()
        assertEquals(Snippet.DEFAULTS, kept())
        compose.onNodeWithTag("snippet-0").performClick()
        compose.onNodeWithTag("delete-snippet").performClick()
        assertEquals(listOf(Snippet.DEFAULTS[1]), kept())
        compose.onNodeWithText("\$RK $SHOWN_CURSOR \$").assertDoesNotExist()
    }

    @Test
    fun `Undo after Delete puts the snippet back where it was, and keeps it`() {
        show()
        compose.onNodeWithTag("snippet-0").performClick()
        compose.onNodeWithTag("delete-snippet").performClick()
        compose.onNodeWithTag("snackbar").assertTextEquals("Deleted \$r")
        compose.onNodeWithTag("undo").performClick()
        compose.onNodeWithTag("snackbar").assertDoesNotExist()
        assertEquals(Snippet.DEFAULTS, preferences.snippets)
        assertEquals("read again as the app starts", Snippet.DEFAULTS, kept())
        compose.onNodeWithTag("snippet-0").assertExists()
    }

    @Test
    fun `the offer to undo a deletion ends after its time, on whichever screen shows it`() {
        preferences.deleteSnippet(1)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                SnippetUndoOffer(preferences)
                SettingsScreen(testOneDrive(dir), preferences, onSignIn = {}, onBack = {})
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("snackbar").assertTextEquals("Deleted #D")
        compose.mainClock.advanceTimeBy(UNDO_MILLIS - 1_000)
        compose.onNodeWithTag("snackbar").assertExists()
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithTag("snackbar").assertDoesNotExist()
        assertEquals("the deletion stays", listOf(Snippet.DEFAULTS[0]), kept())
    }

    @Test
    fun `the text's help gives today's date`() {
        show()
        compose.onNodeWithTag("add-snippet").performClick()
        val today = SnippetDate.format(SnippetDate.today(Clock.systemDefaultZone()))
        compose.onNodeWithTag("text-help").assertTextEquals("$SHOWN_CURSOR marks where the cursor goes, and ⟨date⟩ becomes today's date, as $today.")
    }

    @Test
    fun `the cursor's mark is drawn as a bar in the mono face, one for one, and both marks in the colour given at the text's size`() {
        val text = "a‸b⟨date⟩‸"
        val marked = withMarks(text, Color.Red, FontFamily.Monospace)
        assertEquals("a${SHOWN_CURSOR}b⟨date⟩$SHOWN_CURSOR", marked.text)
        assertEquals("every offset stays as it is", text.length, marked.text.length)
        val styled = marked.spanStyles.map { Triple(it.start, it.end, it.item.color) }.sortedBy { it.first }
        assertEquals(listOf(Triple(1, 2, Color.Red), Triple(3, 9, Color.Red), Triple(9, 10, Color.Red)), styled)
        val caret = marked.spanStyles.first { it.start == 1 }.item
        assertEquals(FontWeight.SemiBold, caret.fontWeight)
        assertEquals(FontFamily.Monospace, caret.fontFamily)
        for (span in marked.spanStyles) {
            assertNull(span.item.baselineShift)
            assertEquals(TextUnit.Unspecified, span.item.fontSize)
        }
    }

    @Test
    fun `Cursor here moves the one mark to the cursor, and Date here replaces the selection`() {
        assertEquals(TextFieldValue("ab‸c", TextRange(3)), cursorHere(TextFieldValue("a‸bc", TextRange(3))))
        assertEquals(TextFieldValue("‸abc", TextRange(1)), cursorHere(TextFieldValue("abc", TextRange(0, 2))))
        assertEquals(TextFieldValue("a${SnippetText.DATE}c", TextRange(7)), dateHere(TextFieldValue("abc", TextRange(1, 2))))
    }
}
