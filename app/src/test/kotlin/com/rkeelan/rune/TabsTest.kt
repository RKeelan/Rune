package com.rkeelan.rune

import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.RestoredDocument
import com.rkeelan.rune.editor.EditorView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

/** The editor's tabs: their order, showing one, closing one with its × or the menu, Undo, and a tab not yet opened again. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class TabsTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 2)
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var documents: Documents
    private lateinit var closing: Closing
    private val navigation = Navigation()
    private val reopened = ArrayList<String>()

    @Before
    fun setUp() {
        dir = folder.newFolder()
        documents = testDocuments(dir)
        closing = Closing(documents)
    }

    private fun show(on: OpenDocument, reopenTab: (String, Screen, (String) -> Unit) -> Unit = { key, _, _ -> reopened += key }) {
        compose.runOnUiThread { navigation.reset(listOf(Screen.Home, Screen.Editor(on.key))) }
        val actions =
            ScreenActions(
                openOnPhone = {},
                new = {},
                reopen = {},
                reopenTab = reopenTab,
                createEditor = { EditorView(it) },
            )
        val oneDrive = testOneDrive(dir)
        val picker = testPicker(navigation, documents, oneDrive)
        compose.setContent { MaterialTheme { RuneScreens(navigation, documents, closing, picker, oneDrive, testPreferences(dir), actions) } }
    }

    /** The names on the tabs, in order. */
    private fun tabNames(): List<String> = compose.onAllNodesWithTag("tab-name", useUnmergedTree = true).fetchSemanticsNodes().map { node ->
        node.config[SemanticsProperties.Text].joinToString { it.text }
    }

    /** Taps the tab named [name], away from its close, wherever the test's narrow font puts that. */
    private fun selectTab(name: String) {
        compose.onNode(hasText(name).and(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun closeTab(index: Int) {
        compose.onAllNodesWithTag("tab-close", useUnmergedTree = true)[index].performClick()
        compose.waitForIdle()
    }

    private fun shown(): String? = (navigation.current as? Screen.Editor)?.key

    @Test
    fun `each open document is a tab, in the order opened, and tapping one shows it, with Back going Home`() {
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        val todo = openFile(documents, dir, "TODO.md")
        show(log)
        assertEquals(listOf("Log.md", "Notes.md", "TODO.md"), tabNames())
        compose.onNodeWithTag("title").assertTextEquals("Log.md")

        selectTab("TODO.md")
        compose.waitForIdle()
        assertEquals(todo.key, shown())
        compose.onNodeWithTag("title").assertTextEquals("TODO.md")
        assertEquals(listOf(Screen.Home, Screen.Editor(todo.key)), navigation.stack)

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home), navigation.stack)
        assertTrue(notes in documents.open)
    }

    @Test
    fun `closing the tab shown shows the one to its right, or else to its left, and closing the last goes Home`() {
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        val todo = openFile(documents, dir, "TODO.md")
        show(notes)
        closeTab(1)
        assertEquals(todo.key, shown())
        assertEquals(listOf("Log.md", "TODO.md"), tabNames())
        closeTab(1)
        assertEquals(log.key, shown())
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-close").performClick()
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home), navigation.stack)
        assertEquals(emptyList<OpenDocument>(), documents.open.toList())
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
    }

    @Test
    fun `closing a tab not shown leaves the shown one, and Undo in the editor puts it back in its place and shows it`() {
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        openFile(documents, dir, "TODO.md")
        compose.runOnUiThread {
            notes.document.replace(0, 0, "x".toByteArray(), 0)
            notes.onEdited(hasSelection = false)
        }
        show(log)
        closeTab(1)
        assertEquals(log.key, shown())
        assertEquals(listOf("Log.md", "TODO.md"), tabNames())
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Notes.md and discarded its edits")

        compose.onNodeWithTag("snackbar-undo").performClick()
        compose.waitForIdle()
        assertEquals(listOf("Log.md", "Notes.md", "TODO.md"), tabNames())
        assertEquals(notes.key, shown())
        assertSame(notes, documents.find(notes.key))
        assertTrue("its edits are back", notes.dirty)
    }

    @Test
    fun `Undo is offered for as long in the editor, and the closed document is then closed for good`() {
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        show(log)
        closeTab(1)
        compose.mainClock.advanceTimeBy(UNDO_MILLIS + 100)
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertFalse(documents.isClosing(notes))
        assertNull(documents.find(notes.key))
    }

    @Test
    fun `a tab's close is disabled while its document is saving`() {
        val fileThread = QueuedExecutor()
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { fileThread }
        documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        closing = Closing(documents)
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        compose.runOnUiThread {
            notes.document.replace(0, 0, "x".toByteArray(), 0)
            notes.onEdited(hasSelection = false)
            notes.save()
        }
        show(log)
        compose.onAllNodesWithTag("tab-close", useUnmergedTree = true)[1].assertIsNotEnabled()
        compose.onAllNodesWithTag("tab-close", useUnmergedTree = true)[0].assertIsEnabled()
        repeat(8) {
            fileThread.runAll()
            compose.waitForIdle()
        }
        compose.onAllNodesWithTag("tab-close", useUnmergedTree = true)[1].assertIsEnabled()
    }

    @Test
    fun `a tab not yet opened again opens when tapped, and closing the tab shown passes over it`() {
        val storage = folder.newFolder()
        val killed = openFile(testDocuments(storage), dir, "Notes.md")
        compose.runOnUiThread {
            killed.document.replace(0, 0, "x".toByteArray(), 0)
            killed.onEdited(hasSelection = false)
        }
        killed.document.journal!!.flush()
        documents = testDocuments(storage).also { shadowOf(Looper.getMainLooper()).idle() }
        closing = Closing(documents)
        val log = openFile(documents, dir, "Log.md")
        val restored = documents.tabs.first()
        assertTrue(restored is RestoredDocument)
        assertEquals("the restored document's tab comes first, the one opened since after it", listOf(restored, log), documents.tabs.toList())
        show(log)
        assertEquals(listOf("Notes.md", "Log.md"), tabNames())

        selectTab("Notes.md")
        compose.waitForIdle()
        assertEquals(listOf(restored.key), reopened)

        closeTab(1)
        assertEquals("Home, since the only tab left is not yet open", listOf(Screen.Home), navigation.stack)
    }

    @Test
    fun `closing a tab not yet opened again while its file opens stops the open, so that the close stands`() {
        val storage = folder.newFolder()
        val killed = openFile(testDocuments(storage), dir, "Notes.md")
        compose.runOnUiThread {
            killed.document.replace(0, 0, "x".toByteArray(), 0)
            killed.onEdited(hasSelection = false)
        }
        killed.document.journal!!.flush()
        // Opens wait for the test to run them.
        val opens = QueuedExecutor()
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(storage, "private"), opens) { InlineExecutor() }
        documents = Documents(host, Recents(File(storage, "recents.json"), InlineExecutor()))
        closing = Closing(documents)
        fun runOpens() {
            repeat(3) {
                compose.runOnUiThread { opens.runAll() }
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
        runOpens()
        compose.runOnUiThread { documents.open(PathFile(File(dir, "Log.md").apply { writeText("# Log\n") })) {} }
        runOpens()
        val log = documents.open.single()
        val restored = documents.tabs.first()
        assertTrue(restored is RestoredDocument)
        show(log) { key, from, failed -> documents.open(PathFile(File(key)), onFailed = failed) { navigation.showEditor(Screen.Editor(it.key), from) } }

        selectTab("Notes.md")
        assertTrue("its file is opening", restored.key in documents.openingKeys)
        closeTab(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Notes.md and discarded its edits")
        assertFalse(restored.key in documents.openingKeys)

        runOpens()
        compose.waitForIdle()
        assertEquals("the open, had it gone on, would have brought the tab back", listOf<Any>(log), documents.tabs.toList())
        assertNull(documents.find(restored.key))
        assertEquals(Screen.Editor(log.key), navigation.current)
    }

    @Test
    fun `the + after the tabs stays at the strip's end while the tabs scroll beside it`() {
        val log = openFile(documents, dir, "Log.md")
        (1..9).forEach { openFile(documents, dir, "File $it.md") }
        show(log)
        val strip = compose.onNodeWithTag("tabs").getUnclippedBoundsInRoot()
        val plus = compose.onNodeWithTag("tabs-plus").getUnclippedBoundsInRoot()
        assertEquals(strip.right.value, plus.right.value, 0.5f)
        assertEquals(48f, (plus.right - plus.left).value, 0.5f)
    }

    @Test
    fun `the + after the tabs shows the picker over the editor, and the menu holds neither New nor Open`() {
        val log = openFile(documents, dir, "Log.md")
        show(log)
        compose.onNodeWithTag("tabs-plus").performClick()
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home, Screen.Editor(log.key), Screen.Picker), navigation.stack)
        compose.onNodeWithTag("title").assertTextEquals("Open")
        compose.runOnUiThread { navigation.back() }
        compose.waitForIdle()
        compose.onNodeWithTag("menu").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("menu-close").assertExists()
        compose.onNodeWithTag("menu-new").assertDoesNotExist()
        compose.onNodeWithTag("menu-open").assertDoesNotExist()
    }

    @Test
    fun `a document put back by Undo, or kept open because it began saving, returns to its own place among the tabs`() {
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        val todo = openFile(documents, dir, "TODO.md")
        compose.runOnUiThread {
            val at = documents.close(notes)
            documents.undoClose(notes, at)
        }
        assertEquals(listOf(log, notes, todo), documents.tabs.toList())

        // Opened again while Undo is offered.
        compose.runOnUiThread { documents.close(notes) }
        compose.runOnUiThread { documents.open(PathFile(File(dir, "Notes.md"))) {} }
        assertEquals(listOf(log, notes, todo), documents.tabs.toList())
    }
}
