package com.rkeelan.rune

import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.SaveState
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
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/** Home, the editor, and Settings as the stack of screens shows them, and Back between them. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class ScreensTest {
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
    private val opened = ArrayList<String>()

    @Before
    fun setUp() {
        dir = folder.newFolder()
        documents = testDocuments(dir)
        closing = Closing(documents)
    }

    private fun show() {
        val actions =
            ScreenActions(
                open = {},
                new = {},
                reopen = { opened += it },
                createEditor = { EditorView(it) },
            )
        compose.setContent { MaterialTheme { RuneScreens(navigation, documents, closing, actions) } }
    }

    /** Documents as a new process makes them after Android killed one that had [name] open, with unsaved edits. */
    private fun restoring(name: String): Documents {
        val storage = folder.newFolder()
        val killed = openFile(testDocuments(storage), dir, name)
        compose.runOnUiThread {
            killed.document.replace(0, 0, "x".toByteArray(), 0)
            killed.onEdited(hasSelection = false)
        }
        killed.document.journal!!.flush()
        return testDocuments(storage).also { shadowOf(Looper.getMainLooper()).idle() }
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test
    fun `Home lists open documents above recent files, and leaves out of the recent files those open`() {
        val notes = File(dir, "notes.md").apply { writeText("notes") }
        compose.runOnUiThread { documents.recents.opened(PathFile(notes), now = 1) }
        val log = openFile(documents, dir, "Log.md")
        show()

        compose.onAllNodesWithTag("document").assertCountEquals(1)
        compose.onNodeWithTag("document").assertTextContains("Log.md", substring = true)
        compose.onAllNodesWithTag("recent").assertCountEquals(1)
        compose.onNodeWithTag("recent").assertTextContains("notes.md", substring = true)
        assertEquals("the newest recent file is the one opened", log.key, documents.recents.files.first().key)

        compose.onNodeWithTag("recent").performClick()
        assertEquals(listOf(notes.path), opened)
    }

    @Test
    fun `Home lists the documents an earlier process had open after those opened since, and tapping one opens its file`() {
        documents = restoring("notes.md")
        closing = Closing(documents)
        openFile(documents, dir, "Log.md")
        show()

        val rows = compose.onAllNodesWithTag("document")
        rows.assertCountEquals(2)
        rows[0].assertTextContains("Log.md", substring = true)
        rows[1].assertTextContains("notes.md", substring = true)
        rows[1].assertTextContains("Unsaved edits", substring = true)
        compose.onAllNodesWithTag("recent").assertCountEquals(0)

        rows[1].performClick()
        assertEquals(listOf(File(dir, "notes.md").path), opened)
    }

    @Test
    fun `swiping a restored document away closes it, and Undo brings it back`() {
        documents = restoring("notes.md")
        closing = Closing(documents)
        show()

        compose.onNodeWithTag("document").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("document").assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed notes.md")
        compose.onNodeWithTag("recent").assertTextContains("notes.md", substring = true)

        compose.onNodeWithTag("undo").performClick()
        compose.onAllNodesWithTag("document").assertCountEquals(1)
        compose.onAllNodesWithTag("recent").assertCountEquals(0)
    }

    @Test
    fun `an open document with unsaved edits says so on Home`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
        }
        show()
        compose.onNodeWithTag("document").assertTextContains("Unsaved edits", substring = true)
    }

    @Test
    fun `swiping an open document away closes it, and Undo brings it back as it was`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread { log.document.replace(0, 0, "edit ".toByteArray(), 0) }
        show()

        compose.onNodeWithTag("document").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("document").assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
        assertTrue("closed, it is a recent file again", documents.recents.files.any { it.key == log.key })

        compose.onNodeWithTag("undo").performClick()
        compose.onAllNodesWithTag("document").assertCountEquals(1)
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertSame(log, documents.find(log.key))
        assertEquals("its edits are kept", "edit # Log.md", String(log.document.tree.bytes(0, 13)))
    }

    @Test
    fun `opening a closed document again while Undo is offered brings it back, and withdraws the offer`() {
        val log = openFile(documents, dir, "Log.md")
        show()
        compose.onNodeWithTag("document").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertExists()

        compose.runOnUiThread { documents.open(PathFile(File(dir, "Log.md"))) {} }
        compose.waitForIdle()
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertSame(log, documents.find(log.key))
        compose.mainClock.advanceTimeBy(UNDO_MILLIS + 100)
        assertSame("the closing it undid does not finish later", log, documents.find(log.key))
    }

    @Test
    fun `a closed document is closed for good once Undo is no longer offered`() {
        val log = openFile(documents, dir, "Log.md")
        show()
        compose.onNodeWithTag("document").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(UNDO_MILLIS + 100)
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertNull(documents.find(log.key))
        assertNull(closing.closed)
    }

    @Test
    fun `closing a second document closes the first for good`() {
        val log = openFile(documents, dir, "Log.md")
        openFile(documents, dir, "Notes.md")
        show()
        compose.onAllNodesWithTag("document")[0].performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("document").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
        compose.onNodeWithTag("undo").performClick()
        assertEquals(listOf(log), documents.open.toList())
    }

    @Test
    fun `tapping an open document shows its editor, and Back returns to Home with it still open`() {
        val log = openFile(documents, dir, "Log.md")
        show()
        compose.onNodeWithTag("document").performClick()
        assertEquals(Screen.Editor(log.key), navigation.current)
        compose.onNodeWithTag("title").assertTextEquals("Log.md")
        compose.onNodeWithTag("bar").assertExists()

        back()
        assertEquals(Screen.Home, navigation.current)
        assertSame("Back never closes a document", log, documents.find(log.key))
        compose.onNodeWithTag("document").assertExists()
    }

    @Test
    fun `the editor's back arrow returns to Home too`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread { navigation.reset(listOf(Screen.Home, Screen.Editor(log.key))) }
        show()
        compose.onNodeWithTag("back").performClick()
        assertEquals(Screen.Home, navigation.current)
    }

    @Test
    fun `Settings opens from Home's menu, and Back returns to Home`() {
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-settings").performClick()
        assertEquals(Screen.Settings, navigation.current)
        compose.onNodeWithTag("title").assertTextEquals("Settings")
        back()
        assertEquals(Screen.Home, navigation.current)
    }

    @Test
    fun `an editor for a document no longer open gives way to Home`() {
        compose.runOnUiThread { navigation.reset(listOf(Screen.Home, Screen.Editor("/gone.md"))) }
        show()
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home), navigation.stack)
        compose.onNodeWithTag("open").assertExists()
    }

    @Test
    fun `a slow open shows how long it has taken, with Cancel in place of Open and New, and Cancel says so`() {
        // Opens that are never run, as if each waited on a provider that never answers.
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), QueuedExecutor()) { InlineExecutor() }
        documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        closing = Closing(documents)
        show()
        compose.runOnUiThread { documents.open(PathFile(File(dir, "Log.md"))) {} }
        compose.onNodeWithTag("status").assertTextEquals("Opening…")
        compose.onNodeWithTag("open").assertExists()

        ShadowSystemClock.advanceBy(Duration.ofSeconds(14))
        compose.mainClock.advanceTimeBy(14_000)
        compose.onNodeWithTag("opening").assertTextEquals("Opening… 14 s")
        compose.onNodeWithTag("status").assertTextEquals("")
        compose.onNodeWithTag("open").assertDoesNotExist()
        compose.onNodeWithTag("new").assertDoesNotExist()

        compose.onNodeWithTag("cancel-opening").performClick()
        compose.onNodeWithTag("status").assertTextEquals("Opening cancelled after 14 s")
        compose.onNodeWithTag("opening").assertDoesNotExist()
        compose.onNodeWithTag("open").assertExists()
    }

    @Test
    fun `a slow save shows how long it has taken, with Cancel in place of the bar, and Cancel says what became of the file`() {
        // Each document's work on its file is never run, as if its provider never answered.
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { QueuedExecutor() }
        documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        closing = Closing(documents)
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("save").performClick()
        compose.onNodeWithTag("subtitle").assertTextContains("Saving…", substring = true)
        compose.onNodeWithTag("bar").assertExists()
        compose.onNodeWithTag("save").assertIsNotEnabled()

        ShadowSystemClock.advanceBy(Duration.ofSeconds(14))
        compose.mainClock.advanceTimeBy(14_000)
        compose.onNodeWithTag("saving").assertTextEquals("Saving… 14 s")
        compose.onNodeWithTag("bar").assertDoesNotExist()

        compose.onNodeWithTag("cancel-save").performClick()
        compose.onNodeWithTag("bar").assertExists()
        compose.onNodeWithTag("saving").assertDoesNotExist()
        compose.onNodeWithTag("subtitle").assertTextContains("Save cancelled after 14 s; Log.md is unchanged", substring = true)
        compose.onNodeWithTag("save").assertIsEnabled()
    }

    @Test
    fun `the editor of a copied document says when its file has changed on disk`() {
        val log = openFile(documents, dir, "Log.md")
        File(dir, "Log.md").writeText("changed elsewhere\n")
        compose.runOnUiThread {
            documents.checkForChanges()
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("subtitle").assertTextContains("Changed on disk since opened", substring = true)
    }

    @Test
    fun `a document being saved says so on Home, and a swipe leaves it open and says how to close it sooner`() {
        // The document's work on its file waits for the test to run it.
        val fileThread = QueuedExecutor()
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { fileThread }
        documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        closing = Closing(documents)
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            log.save()
        }
        show()
        compose.onNodeWithTag("document").assertTextContains("Saving…", substring = true)
        val left = compose.onNodeWithTag("document").getUnclippedBoundsInRoot().left

        compose.onNodeWithTag("document").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("document").assertLeftPositionInRootIsEqualTo(left)
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertSame(log, documents.find(log.key))
        assertFalse(documents.isClosing(log))
        compose.onNodeWithTag("status").assertTextEquals("Log.md is saving; open it to cancel the save")

        // Each step of the save queues the next.
        repeat(8) {
            fileThread.runAll()
            compose.waitForIdle()
        }
        assertEquals(SaveState.Idle, log.saveState)
        compose.onNodeWithTag("status").assertTextEquals("")
        compose.onNodeWithTag("document").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("document").assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
    }

    @Test
    fun `a document whose stuck save is cancelled in its editor can then be swiped away`() {
        // Each document's work on its file is never run, as if its provider never answered.
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { QueuedExecutor() }
        documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        closing = Closing(documents)
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            log.save()
        }
        show()
        compose.onNodeWithTag("document").performClick()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(14))
        compose.mainClock.advanceTimeBy(14_000)
        compose.onNodeWithTag("cancel-save").performClick()
        back()

        compose.onNodeWithTag("document").assertTextContains("Unsaved edits", substring = true)
        compose.onNodeWithTag("document").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("document").assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
    }

    @Test
    fun `a file that cannot be opened says why on Home`() {
        show()
        compose.runOnUiThread { documents.open(PathFile(File(dir, "missing.md"))) {} }
        shadowOf(Looper.getMainLooper()).idle()
        compose.onNodeWithTag("status").assertTextContains("Could not open missing.md", substring = true)
    }
}
