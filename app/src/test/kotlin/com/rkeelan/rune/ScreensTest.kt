package com.rkeelan.rune

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.lifecycle.Lifecycle
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.RecoveredFile
import com.rkeelan.rune.documents.SafFile
import com.rkeelan.rune.documents.SaveState
import com.rkeelan.rune.editor.EditorPosition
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
    private val phoneFolders = ArrayList<String>()

    @Before
    fun setUp() {
        dir = folder.newFolder()
        documents = testDocuments(dir)
        closing = Closing(documents)
    }

    /** What Home's Update calls, which shows only while this is not null. */
    private var install: (() -> Unit)? by mutableStateOf(null)

    private fun show() {
        val actions =
            ScreenActions(
                openOnPhone = {},
                openOnPhoneIn = { phoneFolders += it },
                new = {},
                reopen = { opened += it },
                createEditor = { EditorView(it) },
            )
        val oneDrive = testOneDrive(dir)
        val picker = testPicker(navigation, documents, oneDrive)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalInstallUpdate provides install) {
                    RuneScreens(navigation, documents, closing, picker, oneDrive, testPreferences(dir), actions)
                }
            }
        }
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

    /**
     * Documents as a new process makes them, with [make], when an earlier one kept the journal of [name], which could not be
     * replayed.
     */
    private fun keeping(name: String, make: (File) -> Documents = { testDocuments(it) }): Documents {
        val storage = folder.newFolder()
        // Not copied on opening, as a journal that depends on its file is the kind that cannot be replayed.
        val edited = openFile(testDocuments(storage, copyLimit = 0), dir, name)
        compose.runOnUiThread {
            edited.document.replace(0, 0, "x".toByteArray(), 0)
            edited.onEdited(hasSelection = false)
        }
        edited.document.journal!!.flush()
        val journal = edited.document.journal!!.directory.toFile()
        edited.abandon()
        // Set aside, as a journal that cannot be replayed is.
        assertTrue(journal.renameTo(File(journal.parentFile, journal.name + DocumentHost.KEPT + "1")))
        return make(storage).also { shadowOf(Looper.getMainLooper()).idle() }
    }

    /** Home's rows of recent files open in tabs, marked Open. */
    private fun openRows() = compose.onAllNodes(hasTestTag("recent").and(hasText("Open")))

    private fun openRow() = compose.onNode(hasTestTag("recent").and(hasText("Open")))

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test
    fun `Home lists the files open in tabs among the recent files, marked Open, and tapping one shows its tab`() {
        val notes = File(dir, "notes.md").apply { writeText("notes") }
        compose.runOnUiThread { documents.recents.opened(PathFile(notes), now = 1) }
        val log = openFile(documents, dir, "Log.md")
        show()

        compose.onAllNodesWithTag("recent").assertCountEquals(2)
        openRows().assertCountEquals(1)
        openRow().assertTextContains("Log.md", substring = true)
        compose.onAllNodesWithTag("recent")[1].assertTextContains("notes.md", substring = true)
        assertEquals("the newest recent file is the one opened", log.key, documents.recents.files.first().key)

        compose.onAllNodesWithTag("recent")[1].performClick()
        assertEquals(listOf(notes.path), opened)
        openRow().performClick()
        assertEquals(listOf(Screen.Home, Screen.Editor(log.key)), navigation.stack)
    }

    @Test
    fun `a document an earlier process had open is marked Open among the recent files, with its state, and tapping it opens its file`() {
        documents = restoring("notes.md")
        closing = Closing(documents)
        openFile(documents, dir, "Log.md")
        show()

        val rows = openRows()
        rows.assertCountEquals(2)
        rows[0].assertTextContains("Log.md", substring = true)
        rows[1].assertTextContains("notes.md", substring = true)
        rows[1].assertTextContains("Unsaved edits", substring = true)
        compose.onAllNodesWithTag("recent").assertCountEquals(2)

        rows[1].performClick()
        assertEquals(listOf(File(dir, "notes.md").path), opened)
    }

    @Test
    fun `swiping a restored document away closes it, and Undo brings it back`() {
        documents = restoring("notes.md")
        closing = Closing(documents)
        show()

        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        openRows().assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed notes.md and discarded its edits")
        compose.onNodeWithTag("recent").assertTextContains("notes.md", substring = true)

        compose.onNodeWithTag("undo").performClick()
        openRows().assertCountEquals(1)
        compose.onAllNodesWithTag("recent").assertCountEquals(1)
    }

    @Test
    fun `a kept journal is listed at the top, opens its recovered text, and swiping it away discards it, with Undo`() {
        documents = keeping("notes.md")
        closing = Closing(documents)
        openFile(documents, dir, "Log.md")
        show()

        val kept = compose.onNodeWithTag("kept")
        kept.assertTextContains("notes.md", substring = true)
        kept.assertTextContains("Edits not put back", substring = true)
        assertTrue("above the recent files", kept.getUnclippedBoundsInRoot().top < compose.onNodeWithTag("recent-files").getUnclippedBoundsInRoot().top)
        kept.performClick()
        assertEquals(listOf(documents.kept.single().key), opened)

        kept.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("kept").assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Discarded the edits to notes.md")
        compose.onNodeWithTag("undo").performClick()
        compose.onAllNodesWithTag("kept").assertCountEquals(1)
    }

    @Test
    fun `swiping an open recent file closes its tab and leaves it a recent file, which a second swipe removes`() {
        val log = openFile(documents, dir, "Log.md")
        show()
        compose.onNodeWithTag("recent").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
        openRows().assertCountEquals(0)
        compose.onAllNodesWithTag("recent").assertCountEquals(1)
        assertTrue(documents.isClosing(log))

        compose.onNodeWithTag("recent").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Removed Log.md from Recent files")
        compose.onAllNodesWithTag("recent").assertCountEquals(0)
        assertFalse("removing it closed the document for good", documents.isClosing(log))
        assertNull(documents.find(log.key))
    }

    @Test
    fun `a document with a tab whose file is not among the recent files is listed after them, marked Open`() {
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        // As when the list has been cut at its length.
        compose.runOnUiThread { documents.recents.forget(log.key) }
        show()
        compose.onAllNodesWithTag("recent").assertCountEquals(2)
        openRows().assertCountEquals(2)
        openRows()[0].assertTextContains("Notes.md", substring = true)
        openRows()[1].assertTextContains("Log.md", substring = true)
        openRows()[1].performClick()
        assertEquals(listOf(Screen.Home, Screen.Editor(log.key)), navigation.stack)
        assertTrue(notes in documents.open)
    }

    @Test
    fun `swiping away a restored document whose file is opening stops the open, so that the close stands and its recent file can go`() {
        val storage = folder.newFolder()
        val killed = openFile(testDocuments(storage), dir, "notes.md")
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
        val restored = documents.tabs.single()
        show()
        // As tapping its row does, with a provider slow to answer.
        compose.runOnUiThread { documents.open(PathFile(File(restored.key))) {} }
        compose.waitForIdle()
        assertTrue(restored.key in documents.openingKeys)

        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed notes.md and discarded its edits")
        runOpens()
        compose.waitForIdle()
        assertEquals("the open, finishing, does not bring it back", emptyList<Any>(), documents.tabs.toList())

        compose.onNodeWithTag("recent").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        runOpens()
        assertEquals(emptyList<Any>(), documents.tabs.toList())
        assertTrue(documents.recents.files.none { it.key == restored.key })
    }

    @Test
    fun `removing a recent file whose document has a tab leaves the tab knowing its file`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            closing.close(log)
            // Opened again while Undo is offered, as an open under way brings a restored document back.
            documents.open(PathFile(File(dir, "Log.md"))) {}
            closing.remove(documents.recents.files.single())
        }
        assertTrue(documents.recents.files.none { it.key == log.key })
        assertSame(log, documents.find(log.key))
        assertEquals("Log.md", documents.identityOf(log.key)?.name)
    }

    @Test
    fun `Tabs counts the tabs, is disabled with none, and shows the tab the editor showed last`() {
        show()
        compose.onNodeWithTag("tabs-button").assertIsNotEnabled()
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        openFile(documents, dir, "TODO.md")
        compose.waitForIdle()
        compose.onNodeWithTag("tabs-button").assertIsEnabled().assertTextEquals("Tabs 3")
        compose.onNodeWithTag("tabs-button").performClick()
        assertEquals("with none shown yet, the first", listOf(Screen.Home, Screen.Editor(log.key)), navigation.stack)

        compose.runOnUiThread { navigation.showEditor(Screen.Editor(notes.key)) }
        compose.waitForIdle()
        back()
        assertEquals(listOf(Screen.Home), navigation.stack)
        compose.onNodeWithTag("tabs-button").performClick()
        assertEquals(listOf(Screen.Home, Screen.Editor(notes.key)), navigation.stack)
    }

    @Test
    fun `Tabs opens the tab shown last if it is not yet open again`() {
        documents = restoring("notes.md")
        closing = Closing(documents)
        show()
        compose.onNodeWithTag("tabs-button").assertTextEquals("Tabs 1").performClick()
        assertEquals(listOf(File(dir, "notes.md").path), opened)
    }

    @Test
    fun `an open document with unsaved edits says so on Home`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
        }
        show()
        openRow().assertTextContains("Unsaved edits", substring = true)
    }

    @Test
    fun `swiping an open document away closes it, and Undo brings it back as it was`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "edit ".toByteArray(), 0)
            log.onEdited(hasSelection = false)
        }
        show()

        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        openRows().assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md and discarded its edits")
        assertTrue("closed, it is a recent file again", documents.recents.files.any { it.key == log.key })

        compose.onNodeWithTag("undo").performClick()
        openRows().assertCountEquals(1)
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertSame(log, documents.find(log.key))
        assertEquals("its edits are kept", "edit # Log.md", String(log.document.tree.bytes(0, 13)))
    }

    @Test
    fun `opening a closed document again while Undo is offered brings it back, and withdraws the offer`() {
        val log = openFile(documents, dir, "Log.md")
        show()
        openRow().performTouchInput { swipeLeft() }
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
        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(UNDO_MILLIS + 100)
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertNull(documents.find(log.key))
        assertNull(closing.closed)
    }

    @Test
    fun `leaving Rune while Undo is offered closes the document for good, deleting its journal`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
        }
        log.document.journal!!.flush()
        val private = File(dir, "private")
        show()
        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertExists()
        assertTrue("the journal stays while Undo is offered", private.listFiles().orEmpty().isNotEmpty())

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(closing.closed)
        assertFalse(documents.isClosing(log))
        assertTrue("a process started later finds nothing to restore", private.listFiles().orEmpty().isEmpty())

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        openRows().assertCountEquals(0)
    }

    @Test
    fun `closing a second document closes the first for good`() {
        val log = openFile(documents, dir, "Log.md")
        openFile(documents, dir, "Notes.md")
        show()
        // The most recent first: Notes.md, then Log.md.
        openRows()[0].performTouchInput { swipeLeft() }
        compose.waitForIdle()
        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
        compose.onNodeWithTag("undo").performClick()
        assertEquals(listOf(log), documents.open.toList())
    }

    /** A file in the phone's shared storage, by its document ID, as the system's picker gives it. */
    private fun phoneFile(id: String) = SafFile(compose.activity, Uri.parse("content://com.android.externalstorage.documents/document/" + Uri.encode(id)))

    private fun texts(tag: String): List<String> = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { node ->
        node.config[SemanticsProperties.Text].joinToString(" | ") { it.text }
    }

    @Test
    fun `Home lists the recent files, then the folders they are in, and tapping a folder on the phone starts Android's picker there`() {
        compose.runOnUiThread {
            documents.recents.opened(phoneFile("primary:Download/rune-test/README.md"), now = 1)
            documents.recents.opened(phoneFile("primary:Download/Notes.md"), now = 2)
        }
        show()

        assertEquals(listOf("Notes.md | Download", "README.md | Download/rune-test"), texts("recent"))
        assertEquals(listOf("Download | This phone · Download", "rune-test | This phone · Download/rune-test"), texts("recent-folder"))
        val files = compose.onNodeWithTag("recent-files").getUnclippedBoundsInRoot()
        val folders = compose.onNodeWithTag("recent-folders").getUnclippedBoundsInRoot()
        assertTrue("the recent files come first", files.top < folders.top)

        compose.onAllNodesWithTag("recent-folder")[1].performClick()
        assertEquals(listOf(documents.recents.folders[1].uri), phoneFolders)
    }

    @Test
    fun `tapping a section's label collapses it to its count, which it stays at, and tapping it again shows it`() {
        compose.runOnUiThread {
            documents.recents.opened(phoneFile("primary:Download/a.md"), now = 1)
            documents.recents.opened(phoneFile("primary:Notes/b.md"), now = 2)
        }
        show()
        compose.onNodeWithTag("recent-files").performClick()
        compose.onAllNodesWithTag("recent").assertCountEquals(0)
        compose.onNodeWithTag("recent-files-count", useUnmergedTree = true).assertTextEquals("2")
        compose.onAllNodesWithTag("recent-folder").assertCountEquals(2)
        compose.onNodeWithTag("recent-folders").performClick()
        compose.onAllNodesWithTag("recent-folder").assertCountEquals(0)
        compose.onNodeWithTag("recent-folders-count", useUnmergedTree = true).assertTextEquals("2")
        assertFalse(testPreferences(dir).recentFilesShown)
        assertFalse(testPreferences(dir).recentFoldersShown)

        compose.onNodeWithTag("recent-files").performClick()
        compose.onAllNodesWithTag("recent").assertCountEquals(2)
        compose.onAllNodesWithTag("recent-files-count", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `swiping a recent file or folder away removes it from its list, and Undo puts it back where it was`() {
        compose.runOnUiThread {
            for ((at, id) in listOf(
                "primary:a/a.md",
                "primary:b/b.md",
                "primary:c/c.md",
            ).withIndex()) {
                documents.recents.opened(phoneFile(id), now = at.toLong())
            }
        }
        show()

        compose.onAllNodesWithTag("recent")[1].performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(listOf("c.md", "a.md"), documents.recents.files.map { it.name })
        compose.onNodeWithTag("snackbar").assertTextEquals("Removed b.md from Recent files")
        compose.onNodeWithTag("undo").performClick()
        assertEquals(listOf("c.md", "b.md", "a.md"), documents.recents.files.map { it.name })
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)

        compose.onAllNodesWithTag("recent-folder")[0].performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertEquals(listOf("b", "a"), documents.recents.folders.map { it.name })
        compose.onNodeWithTag("snackbar").assertTextEquals("Removed c from Recent folders")
        compose.mainClock.advanceTimeBy(UNDO_MILLIS + 100)
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertEquals("the removal stands once Undo has gone", listOf("b", "a"), documents.recents.folders.map { it.name })
        assertEquals(3, documents.recents.files.size)
    }

    @Test
    fun `the offer to put back what was removed is kept beside the documents, so that Home made again still offers it`() {
        compose.runOnUiThread {
            documents.recents.opened(phoneFile("primary:a/a.md"), now = 0)
            // As a swipe on the Home of an activity since made again for a change of configuration.
            closing.remove(documents.recents.files.single())
        }
        show()
        compose.onNodeWithTag("snackbar").assertTextEquals("Removed a.md from Recent files")
        compose.onNodeWithTag("undo").performClick()
        assertEquals(listOf("a.md"), documents.recents.files.map { it.name })
    }

    @Test
    fun `removing a recent file closes for good the document whose close Undo offered, and closing one withdraws the removal's Undo`() {
        compose.runOnUiThread { documents.recents.opened(phoneFile("primary:a/a.md"), now = 0) }
        val log = openFile(documents, dir, "Log.md")
        show()
        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("recent").assertCountEquals(2)
        compose.onAllNodesWithTag("recent")[1].performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Removed a.md from Recent files")
        assertNull(closing.closed)
        assertFalse(documents.isClosing(log))

        openFile(documents, dir, "Notes.md")
        compose.waitForIdle()
        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Notes.md")
        compose.onNodeWithTag("undo").performClick()
        openRows().assertCountEquals(1)
        assertTrue("the file removed stays removed", documents.recents.files.none { it.name == "a.md" })
    }

    @Test
    fun `Back with the editor's menu open closes the menu and stays in the editor`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread { navigation.reset(listOf(Screen.Home, Screen.Editor(log.key))) }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-close").assertExists()

        back()
        compose.onAllNodesWithTag("menu-close").assertCountEquals(0)
        assertEquals(Screen.Editor(log.key), navigation.current)

        back()
        assertEquals(Screen.Home, navigation.current)
    }

    @Test
    fun `Close in the editor's menu goes Home and closes the document, and Undo brings it back where it was`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.position = EditorPosition.at(5)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-close").assertIsEnabled()
        compose.onNodeWithTag("menu-close").performClick()
        compose.waitForIdle()

        assertEquals(listOf(Screen.Home), navigation.stack)
        openRows().assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
        assertTrue(documents.isClosing(log))

        compose.onNodeWithTag("undo").performClick()
        openRows().assertCountEquals(1)
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertSame(log, documents.find(log.key))
        assertEquals("its position is kept", 5L, log.position.selectionStart)
    }

    @Test
    fun `closing a document with unsaved edits says they were discarded, from the editor's menu and from a swipe alike`() {
        val log = openFile(documents, dir, "Log.md")
        val notes = openFile(documents, dir, "Notes.md")
        compose.runOnUiThread {
            for (document in listOf(log, notes)) {
                document.document.replace(0, 0, "x".toByteArray(), 0)
                document.onEdited(hasSelection = false)
            }
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-close").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md and discarded its edits")
        assertEquals("the next tab shows", Screen.Editor(notes.key), navigation.current)
        back()

        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Notes.md and discarded its edits")

        compose.onNodeWithTag("undo").performClick()
        assertEquals("x# Notes.md", String(notes.document.tree.bytes(0, 11)))
    }

    @Test
    fun `Close in the editor's menu is disabled while the document is saving`() {
        // The document's work on its file waits for the test to run it.
        val fileThread = QueuedExecutor()
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { fileThread }
        documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        closing = Closing(documents)
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
            log.save()
        }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-close").assertExists().assertIsNotEnabled()
        compose.onNodeWithTag("menu-close").performClick()
        compose.waitForIdle()
        assertEquals(Screen.Editor(log.key), navigation.current)
        assertFalse(documents.isClosing(log))
        assertNull(closing.closed)

        // Each step of the save queues the next.
        repeat(8) {
            fileThread.runAll()
            compose.waitForIdle()
        }
        assertEquals(SaveState.Idle, log.saveState)
        compose.onNodeWithTag("menu-close").assertIsEnabled()
    }

    @Test
    fun `tapping an open document shows its editor, and Back returns to Home with it still open`() {
        val log = openFile(documents, dir, "Log.md")
        show()
        openRow().performClick()
        assertEquals(Screen.Editor(log.key), navigation.current)
        compose.onNodeWithTag("title").assertTextEquals("Log.md")
        compose.onNodeWithTag("bar").assertExists()

        back()
        assertEquals(Screen.Home, navigation.current)
        assertSame("Back never closes a document", log, documents.find(log.key))
        openRow().assertExists()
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
    fun `Home shows Update beside its menu only while an update is offered, and the editor never does`() {
        show()
        compose.onNodeWithTag("update").assertDoesNotExist()
        var installs = 0
        compose.runOnUiThread { install = { installs++ } }
        compose.onNodeWithTag("update").assertExists()
        assertTrue(compose.onNodeWithTag("update").getUnclippedBoundsInRoot().right <= compose.onNodeWithTag("menu").getUnclippedBoundsInRoot().left)
        compose.onNodeWithTag("update").performClick()
        assertEquals(1, installs)
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread { navigation.reset(listOf(Screen.Home, Screen.Editor(log.key))) }
        compose.waitForIdle()
        compose.onNodeWithTag("update").assertDoesNotExist()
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
    fun `saving a file changed since it was opened asks in place of the bar, with Cancel, Save as, and Resolve, which opens the conflicts`() {
        val log = openFile(documents, dir, "Log.md")
        File(dir, "Log.md").writeText("changed elsewhere\n")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("save").performClick()
        compose.onNodeWithTag("subtitle").assertTextEquals("Changed on disk since opened")
        compose.onNodeWithTag("conflict").assertExists()
        compose.onNodeWithTag("cancel").assertIsEnabled()
        compose.onNodeWithTag("conflict-save-as").assertIsEnabled()
        compose.onNodeWithTag("reload").assertDoesNotExist()
        compose.onNodeWithTag("bar").assertDoesNotExist()

        // The edit conflicts with the change, so Resolve opens the conflict to settle, and nothing is saved.
        compose.onNodeWithTag("resolve").assertIsEnabled().performClick()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        compose.onNodeWithTag("conflicts-left").assertTextEquals("1 conflict left")
        compose.onNodeWithTag("subtitle").assertTextEquals("Your edits conflict with the changes from disk")
        assertEquals("changed elsewhere\n", File(dir, "Log.md").readText())
    }

    @Test
    fun `a file read in place that changed has Resolve disabled, saying why, and Reload in place of Save as, which sets the edits aside`() {
        // Not copied on opening, so that the document reads its file.
        documents = testDocuments(dir, copyLimit = 0)
        closing = Closing(documents)
        val log = openFile(documents, dir, "Log.md")
        // The same size, so that every read of the file still succeeds, and the save's own check finds the change.
        overwrite(File(dir, "Log.md"), "# Log.md\n\nSome TEXT.\n")
        File(dir, "Log.md").setLastModified(File(dir, "Log.md").lastModified() + 2_000)
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("save").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("subtitle").assertTextEquals("Changed on disk while Rune was still reading it")
        compose.onNodeWithTag("resolve").assertIsNotEnabled()
        compose.onNodeWithTag("conflict-save-as").assertDoesNotExist()

        compose.onNodeWithTag("reload").assertIsEnabled().performClick()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        compose.onNodeWithTag("subtitle").assertTextEquals(Documents.RELOADED_SETTING_ASIDE)
        assertEquals("# Log.md\n\nSome TEXT.\n", File(dir, "Log.md").readText())
        back()
        compose.onNodeWithText("Edits not put back").assertExists()
    }

    @Test
    fun `Save as in the bar that asks about a changed file opens the picker titled Save as`() {
        val log = openFile(documents, dir, "Log.md")
        File(dir, "Log.md").writeText("changed elsewhere\n")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("save").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("conflict-save-as").performClick()
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home, Screen.Editor(log.key), Screen.Picker), navigation.stack)
        compose.onNodeWithTag("title").assertTextEquals("Save as")
        compose.onNodeWithTag("back").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("conflict").assertExists()
    }

    @Test
    fun `Reload in the editor's menu says when the file has not changed, and leaves the edits`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-reload").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("subtitle").assertTextContains("Log.md hasn't changed · ", substring = true)
        assertSame(log, documents.find(log.key))
        assertTrue(log.dirty)
    }

    @Test
    fun `Resolve in the bar that Reload brings up opens the new version in the same editor, with the conflict to settle`() {
        val log = openFile(documents, dir, "Log.md")
        File(dir, "Log.md").writeText("changed elsewhere\n")
        compose.runOnUiThread {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-reload").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("subtitle").assertTextEquals("Changed on disk since opened; 1 edit conflicts")

        compose.onNodeWithTag("resolve").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home, Screen.Editor(log.key)), navigation.stack)
        compose.onNodeWithTag("conflicts-left").assertTextEquals("1 conflict left")
        val reloaded = documents.find(log.key)!!
        assertEquals(1, reloaded.openOverlaps)

        back()
        openRows().assertCountEquals(1)
        openRows()[0].assertTextContains("Conflicts to resolve", substring = true)
    }

    @Test
    fun `Resolve shows the overlaps to settle, with Save and Reload disabled until none are left`() {
        val log = openFile(documents, dir, "Log.md", "one\ntwo\nthree\n")
        File(dir, "Log.md").writeText("ONE\ntwo\nTHREE\n")
        compose.runOnUiThread {
            log.document.replace(13, 0, "!".toByteArray(), 13)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-reload").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("resolve").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        val reloaded = documents.find(log.key)!!
        assertEquals("ONE\ntwo\nthree!\n", String(reloaded.document.tree.bytes(0, reloaded.document.length.toInt())))
        compose.onNodeWithTag("subtitle").assertTextEquals("Merged 1 change from disk")
        compose.onNodeWithTag("conflicts-left").assertTextEquals("1 conflict left")
        compose.onNodeWithTag("save").assertIsNotEnabled()
        compose.onNodeWithTag("bar").assertDoesNotExist()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-reload").assertIsNotEnabled()
        compose.onNodeWithTag("menu-save-as").assertIsNotEnabled()
        compose.onNodeWithTag("menu-close").assertIsEnabled()
        compose.onNodeWithTag("menu-start").performClick()

        compose.runOnUiThread { reloaded.listener.let { it as EditorView }.settle(1, com.rkeelan.rune.core.Choice.THEIRS) }
        compose.waitForIdle()
        assertEquals("ONE\ntwo\nTHREE\n", String(reloaded.document.tree.bytes(0, reloaded.document.length.toInt())))
        compose.onNodeWithTag("bar").assertExists()
        compose.onNodeWithTag("subtitle").assertTextContains("No conflicts left · ", substring = true)
        compose.onNodeWithTag("save").assertIsEnabled()
    }

    @Test
    fun `Save as in the editor's menu opens the picker titled Save as`() {
        val log = openFile(documents, dir, "Log.md")
        compose.runOnUiThread { navigation.reset(listOf(Screen.Home, Screen.Editor(log.key))) }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-save-as").assertTextEquals("Save as").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home, Screen.Editor(log.key), Screen.Picker), navigation.stack)
        compose.onNodeWithTag("title").assertTextEquals("Save as")
        compose.onNodeWithTag("back").performClick()
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home, Screen.Editor(log.key)), navigation.stack)
    }

    @Test
    fun `Save as in the editor's menu is disabled while the text still reads its file`() {
        // Not copied on opening, so that the document reads its file.
        documents = testDocuments(dir, copyLimit = 0)
        closing = Closing(documents)
        val big = openFile(documents, dir, "Big.md")
        assertTrue(big.readsFile)
        compose.runOnUiThread { navigation.reset(listOf(Screen.Home, Screen.Editor(big.key))) }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-save-as").assertTextEquals("Save as").assertIsNotEnabled()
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
        openRow().assertTextContains("Saving…", substring = true)
        val left = openRow().getUnclippedBoundsInRoot().left

        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        openRow().assertLeftPositionInRootIsEqualTo(left)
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
        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        openRows().assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md")
    }

    @Test
    fun `a kept journal whose recovered text is being saved says so, and a swipe leaves it and names the text`() {
        // The recovered text's work on its file waits for the test to run it.
        val fileThread = QueuedExecutor()
        documents =
            keeping("notes.md") { storage ->
                val host = DocumentHost(Handler(Looper.getMainLooper()), File(storage, "private"), InlineExecutor()) { fileThread }
                Documents(host, Recents(File(storage, "recents.json"), InlineExecutor()))
            }
        closing = Closing(documents)
        val kept = documents.kept.single()
        var recovered: OpenDocument? = null
        compose.runOnUiThread { documents.open(RecoveredFile(kept)) { recovered = it } }
        shadowOf(Looper.getMainLooper()).idle()
        val text = checkNotNull(recovered) { "the recovered text did not open" }
        compose.runOnUiThread {
            text.document.replace(0, 0, "x".toByteArray(), 0)
            text.onEdited(hasSelection = false)
            text.save()
        }
        show()
        compose.onNodeWithTag("kept").assertTextContains("Edits not put back · Saving…", substring = true)

        compose.onNodeWithTag("kept").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("snackbar").assertCountEquals(0)
        assertEquals(listOf(kept), documents.kept.toList())
        compose.onNodeWithTag("status").assertTextEquals("Edits to notes.md are saving; open them to cancel the save")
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
        openRow().performClick()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(14))
        compose.mainClock.advanceTimeBy(14_000)
        compose.onNodeWithTag("cancel-save").performClick()
        back()

        openRow().assertTextContains("Unsaved edits", substring = true)
        openRow().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        openRows().assertCountEquals(0)
        compose.onNodeWithTag("snackbar").assertTextEquals("Closed Log.md and discarded its edits")
    }

    @Test
    fun `a file that cannot be opened says why on Home`() {
        show()
        compose.runOnUiThread { documents.open(PathFile(File(dir, "missing.md"))) {} }
        shadowOf(Looper.getMainLooper()).idle()
        compose.onNodeWithTag("status").assertTextContains("Could not open missing.md", substring = true)
    }

    @Test
    fun `Close while overlaps are open leaves the document open, for Home to list as having overlaps to resolve`() {
        val log = openFile(documents, dir, "Log.md", "one\ntwo\nthree\n")
        File(dir, "Log.md").writeText("one\ntwo\nTHREE\n")
        compose.runOnUiThread {
            log.document.replace(13, 0, "!".toByteArray(), 13)
            log.onEdited(hasSelection = false)
            navigation.reset(listOf(Screen.Home, Screen.Editor(log.key)))
        }
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-reload").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("resolve").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()

        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-close").performClick()
        compose.waitForIdle()
        assertEquals(listOf(Screen.Home), navigation.stack)
        assertTrue(documents.find(log.key)!!.overlapsOpen)
        openRows()[0].assertTextContains("Conflicts to resolve", substring = true)
    }
}
