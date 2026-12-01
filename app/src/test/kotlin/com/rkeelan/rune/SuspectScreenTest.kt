package com.rkeelan.rune

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.SaveState
import com.rkeelan.rune.editor.EditorView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * The screens for a document whose edits were put back on a file changed while Rune was killed: the line under its name, Save
 * asking first in place of the bar, the bar for checking its changes, and its row on Home.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class SuspectScreenTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 2)
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var notes: File
    private lateinit var documents: Documents
    private lateinit var document: OpenDocument
    private lateinit var editor: EditorView
    private val navigation = Navigation()
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        dir = folder.newFolder()
        notes = File(dir, "notes.md").apply { writeText("hello world\n") }
        // Edited, and not copied on opening, so that the journal depends on the file.
        val storage = folder.newFolder()
        val before = testDocuments(storage, copyLimit = 0)
        val edited = open(before)
        compose.runOnUiThread {
            edited.document.replace(5, 0, " big".toByteArray(), 5)
            edited.onEdited(hasSelection = false)
        }
        edited.document.journal!!.flush()
        edited.abandon()
        // Another device changes the file before Rune opens it again.
        val modified = notes.lastModified()
        notes.writeText("HELLO WORLD, AND MORE\n")
        notes.setLastModified(modified + 10_000)
        documents = testDocuments(storage, copyLimit = 0)
        document = open(documents)
        compose.runOnUiThread {
            document.document.replace(0, 0, ">".toByteArray(), 0)
            document.onEdited(hasSelection = false)
        }
    }

    private fun open(documents: Documents): OpenDocument {
        var opened: OpenDocument? = null
        compose.runOnUiThread { documents.open(PathFile(notes)) { opened = it } }
        main.idle()
        return checkNotNull(opened) { "notes.md did not open" }
    }

    private fun show(screens: List<Screen>) {
        compose.runOnUiThread { navigation.reset(screens) }
        val actions = ScreenActions(openOnPhone = {}, new = {}, reopen = {}, createEditor = { context -> EditorView(context).also { editor = it } })
        val oneDrive = testOneDrive(dir)
        val picker = testPicker(navigation, documents, oneDrive)
        compose.setContent { MaterialTheme { RuneScreens(navigation, documents, Closing(documents), picker, oneDrive, testPreferences(dir), actions) } }
    }

    private fun selection() = editor.position().let { it.selectionStart to it.selectionEnd }

    @Test
    fun `Home says a suspect document's edits are to be checked`() {
        show(listOf(Screen.Home))
        compose.onNodeWithTag("recent").assertTextContains("Edits to check", substring = true)
    }

    @Test
    fun `Save asks first, in place of the bar, and Cancel returns to the bar without saving`() {
        show(listOf(Screen.Home, Screen.Editor(document.key)))
        compose.onNodeWithTag("subtitle").assertTextContains("Edits put back on a changed file", substring = true)

        compose.onNodeWithTag("save").performClick()
        compose.onNodeWithTag("bar").assertDoesNotExist()
        compose.onNodeWithTag("save-anyway").assertExists()
        compose.onNodeWithTag("cancel-unchecked").performClick()
        compose.onNodeWithTag("bar").assertExists()
        assertEquals("HELLO WORLD, AND MORE\n", notes.readText())

        compose.onNodeWithTag("save").performClick()
        compose.onNodeWithTag("save-anyway").performClick()
        compose.waitForIdle()
        main.idle()
        compose.waitForIdle()
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals(">HELLO big WORLD, AND MORE\n", notes.readText())
        compose.onNodeWithTag("subtitle").assertTextContains(dir.path, substring = true)
    }

    @Test
    fun `Check edits steps through the changes in place of the bar, and Done counts them checked`() {
        show(listOf(Screen.Home, Screen.Editor(document.key)))
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-check-edits").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("bar").assertDoesNotExist()
        compose.onNodeWithTag("review").assertTextEquals("Change 1 of 2")
        assertEquals(0L to 1L, selection())
        compose.onNodeWithTag("previous-change").assertIsNotEnabled()

        compose.onNodeWithTag("next-change").performClick()
        compose.onNodeWithTag("review").assertTextEquals("Change 2 of 2")
        assertEquals("the text put back, selected", 6L to 10L, selection())
        compose.onNodeWithTag("next-change").assertIsNotEnabled()
        compose.onNodeWithTag("previous-change").assertIsEnabled().performClick()
        compose.onNodeWithTag("review").assertTextEquals("Change 1 of 2")
        assertTrue(document.suspect)

        compose.onNodeWithTag("review-done").performClick()
        compose.onNodeWithTag("bar").assertExists()
        assertFalse(document.suspect)
        compose.onNodeWithTag("subtitle").assertTextContains("Unsaved edits", substring = true)
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-check-edits").assertDoesNotExist()
    }

    @Test
    fun `the back arrow closes the bar for checking the changes before it leaves the editor`() {
        show(listOf(Screen.Home, Screen.Editor(document.key)))
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-check-edits").performClick()
        compose.onNodeWithTag("review").assertExists()

        compose.onNodeWithTag("back").performClick()
        compose.onNodeWithTag("bar").assertExists()
        compose.onNodeWithTag("review").assertDoesNotExist()
        assertEquals(Screen.Editor(document.key), navigation.current)
        assertTrue("the edits are still to check", document.suspect)

        compose.onNodeWithTag("back").performClick()
        compose.waitForIdle()
        assertEquals(Screen.Home, navigation.current)
    }
}
