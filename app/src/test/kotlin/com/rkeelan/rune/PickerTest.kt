package com.rkeelan.rune

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.EncryptedTokenFile
import com.rkeelan.rune.core.graph.FakeGraph
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.documents.DocumentFile
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OneDriveFile
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PathFile
import com.rkeelan.rune.documents.RecentFolder
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.SafFile
import com.rkeelan.rune.editor.EditorView
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.OneDriveAccount
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ThreadFactory

/**
 * Rune's file picker against the fake Graph: its top level, folders listed and entered, the last folder entered, a folder that is
 * slow to list, unreachable, deleted, or reached without a sign-in, a file tapped, which opens, a new file made in a folder,
 * there or from Home's New, and a new folder made in one. After every test, the log holds no token and no URL.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric puts Conscrypt first among the security providers, and the JDK refuses to load a cipher from it.
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(qualifiers = "w411dp-h891dp")
class PickerTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 2)
    val folder = TemporaryFolder()

    private val fake = FakeGraph(clientId = OneDriveAccount.CLIENT_ID)
    private val key = SoftwareKey()
    private val navigation = Navigation()
    private lateinit var dir: File
    private lateinit var documents: Documents
    private lateinit var oneDrive: OneDriveAccount
    private lateinit var picker: Picker
    private lateinit var host: DocumentHost
    private var phone = 0
    private var signIns = 0
    private var news = 0
    private val newOnPhoneIn = ArrayList<Pair<String, String>>()
    private val openedOnPhoneIn = ArrayList<String>()
    private val savedOnPhone = ArrayList<String>()

    private lateinit var readme: String
    private lateinit var notes: String
    private lateinit var projects: String

    /** The threads that open documents and work on their files, as the app's do. */
    private val pools = CopyOnWriteArrayList<CountingPool>()
    private val releases = ArrayList<CountDownLatch>()

    @Before
    fun setUp() {
        dir = folder.newFolder()
        val root = fake.rootId
        readme = fake.addFile(root, "README.md", ByteArray(86))
        fake.addFolder(root, "Archive")
        notes = fake.addFolder(root, "Notes")
        fake.addFile(notes, "Log.md", ByteArray(1_258_291))
        fake.addFile(notes, "ideas.md", ByteArray(2_458))
        fake.addFolder(notes, "Old")
        projects = fake.addFolder(root, "Projects")
        fake.addFolder(projects, "Rune")
    }

    @After
    fun tearDown() {
        for (document in documents.open.toList()) {
            documents.close(document)
            documents.finishClose(document)
        }
        releases.forEach { it.countDown() }
        shutDownWhenDone(pools)
        fake.close()
        val logged = ShadowLog.getLogs().joinToString("\n") { it.msg }
        for (part in listOf("://", "access-", "refresh-", "Bearer")) assertFalse("The log holds $part", logged.contains(part))
    }

    /** The sign-in, signed in to the fake, which lists folders on [calls]. */
    private fun signedIn(calls: Executor = InlineExecutor(), files: Executor = InlineExecutor()): OneDriveAccount {
        EncryptedTokenFile(File(dir, "onedrive/refresh-token"), key).save(fake.signIn())
        return signedOut(calls, files)
    }

    private fun signedOut(calls: Executor = InlineExecutor(), files: Executor = InlineExecutor()) =
        testOneDrive(dir, fake.endpoints, key, calls = calls, files = files)

    /** Shows the screens over [account]. A file tapped opens, on threads of its own, as the app opens files. */
    private fun show(account: OneDriveAccount) {
        oneDrive = account
        val daemons = ThreadFactory { task -> Thread(task).apply { isDaemon = true } }
        val opens = CountingPool.cached(daemons).also { pools += it }
        host =
            DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), opens) {
                CountingPool.single(daemons).also { pools += it }
            }
        documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        // As the activity has the screens follow a document moved to another key.
        documents.onKeyMoved = navigation::rekey
        val opener = Picker.FileOpener(documents) { item, chain ->
            // As the activity makes them.
            OneDriveFile(
                ItemRef(item.driveId, item.itemId),
                item.name,
                Picker.pathOf(chain),
                { oneDrive.graph },
                host::journalDirectory,
                lastParent = chain.lastOrNull()?.ref,
                folder = chain,
            )
        }
        picker = Picker(navigation, opener) { oneDrive }
        val actions = ScreenActions(
            openOnPhone = { phone++ },
            openOnPhoneIn = { openedOnPhoneIn += it },
            new = { news++ },
            newOnPhoneIn = { folder, name -> newOnPhoneIn += folder to name },
            saveAsOnPhone = { savedOnPhone += it },
            reopen = {},
            createEditor = { EditorView(it) },
            signIn = { signIns++ },
        )
        compose.setContent { MaterialTheme { RuneScreens(navigation, documents, Closing(documents), picker, oneDrive, testPreferences(dir), actions) } }
    }

    /** Taps the row or button that says [text], and waits for what that posts to the main thread. */
    private fun tap(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    private fun back() {
        compose.onNodeWithTag("back").performClick()
        compose.waitForIdle()
    }

    /** Taps the × at the end of the picker's top. */
    private fun close() {
        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitForIdle()
    }

    private fun title(text: String) = compose.onNodeWithTag("title").assertTextEquals(text)

    private fun subtitle(text: String) = compose.onNodeWithTag("subtitle").assertTextEquals(text)

    /** Each folder's and file's row, as its name and the line below it. */
    private fun rows(): List<String> {
        compose.waitForIdle()
        return compose.onAllNodes(hasTestTag("folder") or hasTestTag("file")).fetchSemanticsNodes().map { node ->
            node.config[SemanticsProperties.Text].joinToString(" | ") { it.text }
        }
    }

    private fun onUi(action: () -> Unit) {
        compose.runOnUiThread(action)
        compose.waitForIdle()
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

    private fun waitFor(seconds: Long) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
        compose.mainClock.advanceTimeBy(seconds * 1_000)
    }

    @Test
    fun `Open shows OneDrive, This phone, and New file on this phone, which hand off to the system's pickers, and Back returns Home`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        title("Open")
        subtitle(OPEN_SUBTITLE)
        compose.onNodeWithTag("picker-onedrive").assertTextEquals("OneDrive", "Signed in")
        compose.onNodeWithTag("picker-phone").assertTextEquals("This phone", THIS_PHONE_DETAIL)
        compose.onNodeWithTag("picker-phone-new").assertTextEquals("New file on this phone", NEW_ON_PHONE_DETAIL)
        compose.onNodeWithTag("picker-phone-new").performClick()
        assertEquals("New file on this phone starts the system's create-document picker where it last was", 1, news)
        compose.onNodeWithTag("picker-phone").performClick()
        assertEquals(1, phone)
        back()
        assertEquals(listOf(Screen.Home), navigation.stack)
        compose.onNodeWithTag("new").assertExists()
    }

    @Test
    fun `a folder lists its folders, then its files, each by name, with what each holds or its size`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        title("OneDrive")
        subtitle("OneDrive")
        val rows = rows()
        assertEquals(listOf("Archive | Empty", "Notes | 3 items", "Projects | 1 item"), rows.take(3))
        assertEquals(1, rows.drop(3).size)
        assertTrue(rows[3], rows[3].startsWith("README.md | 86 bytes · "))
        tap("Notes")
        title("Notes")
        subtitle("OneDrive › Notes")
        assertEquals(listOf("Old | Empty", "ideas.md | 2.4 KB", "Log.md | 1.2 MB"), rows().map { it.substringBefore(" · ") })
    }

    @Test
    fun `Back goes up a level at a time, through the top level to Home`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Projects")
        tap("Rune")
        subtitle("OneDrive › Projects › Rune")
        compose.onNodeWithTag("note").assertTextEquals("Rune is empty.")
        back()
        title("Projects")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        title("OneDrive")
        back()
        title("Open")
        back()
        assertEquals(listOf(Screen.Home), navigation.stack)
    }

    @Test
    fun `the top's close button returns Home from a folder deep in the picker in one step, and Open starts there again`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        compose.onNodeWithContentDescription("Close").assertExists()
        tap("OneDrive")
        tap("Projects")
        tap("Rune")
        close()
        assertEquals(listOf(Screen.Home), navigation.stack)
        compose.onNodeWithTag("new").assertExists()

        compose.onNodeWithTag("open").performClick()
        title("Rune")
        subtitle("OneDrive › Projects › Rune")
        assertEquals(listOf("Home", "Picker", "OneDrive", "Projects", "Rune"), navigation.stack.map { (it as? Screen.Folder)?.folder?.name ?: it.toString() })
    }

    @Test
    fun `Open starts at the last folder entered, with the folders on the way to it behind it`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Projects")
        tap("Rune")
        repeat(4) { back() }
        assertTrue(File(dir, "onedrive/picker.json").exists())

        compose.onNodeWithTag("open").performClick()
        title("Rune")
        subtitle("OneDrive › Projects › Rune")
        assertEquals(listOf("Home", "Picker", "OneDrive", "Projects", "Rune"), navigation.stack.map { (it as? Screen.Folder)?.folder?.name ?: it.toString() })
        back()
        title("Projects")
        assertEquals(listOf("Rune | Empty"), rows())
    }

    @Test
    fun `a folder listed before appears at once, and is listed again as it is entered`() {
        val calls = QueuedExecutor()
        show(signedIn(calls))
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        onUi(calls::runAll)
        tap("Notes")
        onUi(calls::runAll)
        back()
        fake.addFile(notes, "From the laptop.md", ByteArray(1_130))

        tap("Notes")
        title("Notes")
        assertEquals(3, rows().size)
        onUi(calls::runAll)
        assertEquals(4, rows().size)
        assertTrue(rows().any { it.startsWith("From the laptop.md | 1.1 KB") })
    }

    @Test
    fun `a folder not listed before appears once listed, and after a second says how long it has waited, with Cancel`() {
        val calls = QueuedExecutor()
        show(signedIn(calls))
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        title("Open")
        subtitle("Opening…")
        compose.onNodeWithTag("opening").assertDoesNotExist()

        waitFor(3)
        compose.onNodeWithTag("opening").assertTextEquals("Opening OneDrive… 3 s")
        subtitle(OPEN_SUBTITLE)
        compose.onNodeWithTag("cancel-opening").performClick()
        subtitle("Stopped opening OneDrive after 3 s")
        compose.onNodeWithTag("opening").assertDoesNotExist()
        onUi(calls::runAll)
        title("Open")

        tap("OneDrive")
        onUi(calls::runAll)
        title("OneDrive")
        compose.onNodeWithTag("opening").assertDoesNotExist()
    }

    @Test
    fun `offline, a kept listing says when it was listed, and a folder never listed says it can't be`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        fake.close()
        onUi(picker::foreground)
        compose.onNodeWithTag("subtitle").assertTextEquals(
            "Offline · as listed ${formatListedAt(oneDrive.kept[FolderStep.ROOT]!!.listedAt, System.currentTimeMillis())}",
        )
        assertEquals(4, rows().size)

        tap("Projects")
        title("OneDrive")
        subtitle("Projects can't be listed while offline")
    }

    @Test
    fun `without a sign-in, a folder asks for one, and is listed once Rune is signed in`() {
        show(signedOut())
        compose.onNodeWithTag("open").performClick()
        compose.onNodeWithTag("picker-onedrive").assertTextEquals("OneDrive", "Not signed in")
        tap("OneDrive")
        title("OneDrive")
        subtitle("Not signed in")
        compose.onNodeWithTag("note").assertTextEquals(SIGN_IN_NOTE)
        compose.onNodeWithTag("new-file").assertDoesNotExist()
        compose.onNodeWithTag("new-folder").assertDoesNotExist()
        compose.onNodeWithTag("sign-in").assertIsEnabled().performClick()
        assertEquals(1, signIns)

        // As the redirect's code is redeemed.
        val verifier = "v".repeat(43)
        onUi { oneDrive.tokens.redeem(fake.authorisationCode(verifier, REDIRECT), verifier, REDIRECT, Cancellation()) }
        assertEquals(4, rows().size)
        subtitle("OneDrive")
        compose.onNodeWithTag("sign-in").assertDoesNotExist()
    }

    @Test
    fun `a sign-in that has expired keeps the listings, and asks to sign in again`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        back()
        fake.refusal = "invalid_grant"
        fake.expireAccessTokens()

        // Entering lists it again, which finds the sign-in refused.
        tap("OneDrive")
        val listedAt = oneDrive.kept[FolderStep.ROOT]!!.listedAt
        subtitle("Sign-in expired · as listed ${formatListedAt(listedAt, System.currentTimeMillis())}")
        assertEquals(4, rows().size)
        compose.onNodeWithTag("sign-in").assertIsEnabled()
        back()
        compose.onNodeWithTag("picker-onedrive").assertTextEquals("OneDrive", "Sign-in expired")
    }

    @Test
    fun `a folder deleted elsewhere closes, and its parent says so and becomes the last folder entered`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        fake.delete(notes)
        onUi(picker::foreground)
        title("OneDrive")
        subtitle("Notes is no longer in OneDrive")
        assertEquals(listOf("Archive", "Projects", "README.md"), rows().map { it.substringBefore(" | ") })
        assertEquals(listOf(FolderStep.ROOT), oneDrive.kept.last)
    }

    @Test
    fun `a file tapped opens in the editor, with Home below it, so that Back goes Home`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        val document = documents.open.single()
        assertEquals("ideas.md", document.name)
        assertEquals(listOf(Screen.Home, Screen.Editor(document.key)), navigation.stack)
        title("ideas.md")
        compose.onNodeWithTag("subtitle").assert(hasText("OneDrive › Notes · ", substring = true))

        back()
        assertEquals(listOf(Screen.Home), navigation.stack)
        assertEquals("OneDrive › Notes", documents.recents.files.single().location)
    }

    /** Opens [name], a file in Notes, from the picker, and goes Home. */
    private fun openInNotes(name: String) {
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        compose.onNodeWithText(name).performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        back()
    }

    @Test
    fun `a file opened in a folder makes it a recent folder, which shows the picker there, with Back going up from it`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        assertEquals("entering a folder makes it no recent folder", emptyList<RecentFolder>(), documents.recents.folders)
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        back()
        compose.onNodeWithTag("recent-folder").assertTextEquals("Notes", "OneDrive › Notes")
        compose.onNodeWithTag("recent-folder").performClick()
        compose.waitForIdle()
        title("Notes")
        assertEquals(listOf("Home", "Picker", "OneDrive", "Notes"), navigation.stack.map { (it as? Screen.Folder)?.folder?.name ?: it.toString() })
        assertEquals("it becomes the last folder entered", "Notes", oneDrive.kept.last?.last()?.name)
        back()
        title("OneDrive")
    }

    @Test
    fun `a file made in a folder makes it a recent folder`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Projects")
        tap("Rune")
        tap("New file here")
        tap("Create")
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        assertEquals(listOf("OneDrive › Projects › Rune"), documents.recents.folders.map { it.location })
    }

    @Test
    fun `a recent folder outlives Sign out, and shows the picker there asking to sign in`() {
        show(signedIn())
        openInNotes("ideas.md")
        onUi(oneDrive::signOut)

        compose.onNodeWithTag("recent-folder").performClick()
        compose.waitForIdle()
        title("Notes")
        compose.onNodeWithTag("note").assertTextEquals(SIGN_IN_NOTE)
        back()
        title("OneDrive")
    }

    @Test
    fun `a recent folder the picker finds gone from OneDrive is forgotten`() {
        show(signedIn())
        openInNotes("ideas.md")
        fake.delete(notes)
        compose.onNodeWithTag("recent-folder").performClick()
        compose.waitForIdle()
        title("OneDrive")
        subtitle("Notes is no longer in OneDrive")
        assertEquals(emptyList<RecentFolder>(), documents.recents.folders)
    }

    @Test
    fun `a file slow to open says so, after a second with Cancel, which stops waiting for it`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        val release = CountDownLatch(1).also(releases::add)
        fake.fail(FakeGraph.Fault.Stall(release)) { it.path.startsWith("/download/") }
        tap("Log.md")
        subtitle("Opening…")
        compose.onNodeWithTag("opening").assertDoesNotExist()

        waitFor(2)
        compose.onNodeWithTag("opening").assertTextEquals("Opening Log.md… 2 s")
        compose.onNodeWithTag("cancel-opening").performClick()
        subtitle("Stopped opening Log.md after 2 s")
        compose.onNodeWithTag("opening").assertDoesNotExist()
        release.countDown()
        // The download finishes, and the open it was for runs to its end, all it posts to the main thread included.
        val main = shadowOf(Looper.getMainLooper())
        waitUntil("the stopped open to finish") {
            main.idle()
            pools.all { it.isDone } && main.isIdle
        }
        title("Notes")
        assertTrue(documents.open.isEmpty())
    }

    @Test
    fun `the close button stops a file opening without saying so, and its editor never shows`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        val release = CountDownLatch(1).also(releases::add)
        fake.fail(FakeGraph.Fault.Stall(release)) { it.path.startsWith("/download/") }
        tap("Log.md")
        waitFor(2)
        compose.onNodeWithTag("opening").assertTextEquals("Opening Log.md… 2 s")
        close()
        assertEquals(listOf(Screen.Home), navigation.stack)
        assertEquals(null, picker.waiting)
        release.countDown()
        val main = shadowOf(Looper.getMainLooper())
        waitUntil("the stopped open to finish") {
            main.idle()
            pools.all { it.isDone } && main.isIdle
        }
        assertEquals(listOf(Screen.Home), navigation.stack)
        assertTrue(documents.open.isEmpty())
        assertEquals("Home says nothing of the open stopped", null, documents.error)

        compose.onNodeWithTag("open").performClick()
        title("Notes")
        subtitle("OneDrive › Notes")
    }

    @Test
    fun `a file that can't be opened says why under the title, and its folder is listed again`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        fake.delete(readme)
        tap("README.md")
        waitUntil("the open to fail") { picker.messageFor(navigation.current) != null }
        title("OneDrive")
        subtitle("README.md is no longer in OneDrive")
        assertEquals(listOf("Archive", "Notes", "Projects"), rows().map { it.substringBefore(" | ") })
        assertTrue(documents.open.isEmpty())
    }

    /** The requests that made a file, as `createEmptyFile` does. */
    private fun creations() = fake.graphRequests.filter { it.method == "PUT" && it.path.endsWith(":/content") }

    /** Opens the picker at Notes, and opens the field that names a new file. */
    private fun naming(calls: Executor = InlineExecutor()) {
        show(signedIn(calls))
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        if (calls is QueuedExecutor) onUi(calls::runAll)
        tap("Notes")
        if (calls is QueuedExecutor) onUi(calls::runAll)
        compose.onNodeWithTag("new-file").performClick()
        compose.waitForIdle()
    }

    /** Names the new file [name] and taps Create. */
    private fun create(name: String) {
        compose.onNodeWithTag("name-field").performTextReplacement(name)
        compose.onNodeWithTag("create").performClick()
        compose.waitForIdle()
    }

    @Test
    fun `each folder's bar holds New file here, which opens a field named Untitled md with its stem selected, and Back closes it`() {
        naming()
        compose.onNodeWithTag("name-field").assertTextEquals("Untitled.md")
        compose.onNodeWithTag("name-field").assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, 8)))
        subtitle("New file in OneDrive › Notes")
        compose.onNodeWithTag("new-file").assertDoesNotExist()

        back()
        title("Notes")
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        compose.onNodeWithTag("new-file").assertTextEquals("New file here")
        subtitle("OneDrive › Notes")
    }

    @Test
    fun `Create makes an empty file in the folder, refusing a name taken, and opens it with Home below it`() {
        naming()
        create("Plan.md")
        waitUntil("the new file to open") { navigation.current is Screen.Editor }
        val made = fake.childNames(notes)
        assertTrue(made.toString(), "Plan.md" in made)
        val creation = creations().single()
        assertEquals("fail", creation.query["@microsoft.graph.conflictBehavior"])
        val document = documents.open.single()
        assertEquals("Plan.md", document.name)
        assertEquals(0L, document.document.length)
        assertEquals(listOf(Screen.Home, Screen.Editor(document.key)), navigation.stack)
        assertEquals("OneDrive › Notes", documents.recents.files.single().location)
        waitUntil("the folder's listing to hold the file") {
            oneDrive.kept[FolderStep("Notes", fake.givenDriveId, notes)]?.items?.any { it.name == "Plan.md" } ==
                true
        }
    }

    @Test
    fun `a name the folder's listing holds, whatever its case, is refused before Graph is asked, until the name changes`() {
        naming()
        create("Ideas.md")
        subtitle("Ideas.md is already in Notes, so choose another name")
        assertTrue(creations().isEmpty())
        compose.onNodeWithTag("name-field").assertTextEquals("Ideas.md")

        compose.onNodeWithTag("name-field").performTextReplacement("Ideas 2.md")
        subtitle("New file in OneDrive › Notes")
    }

    @Test
    fun `a name taken since the folder was listed is refused before the file is made, as one Graph refuses is`() {
        naming()
        val plan = fake.addFile(notes, "Plan.md", ByteArray(10))
        create("Plan.md")
        subtitle("Plan.md is already in Notes, so choose another name")
        assertTrue(creations().isEmpty())
        assertEquals("the file made elsewhere is left as it was", 10, fake.item(plan)!!.content.size)

        fake.fail(FakeGraph.Fault.Status(409, code = "nameAlreadyExists")) { it.method == "PUT" && it.path.endsWith(":/content") }
        create("Other.md")
        subtitle("Other.md is already in Notes, so choose another name")
        assertTrue(navigation.current is Screen.Folder)
    }

    @Test
    fun `an empty name, or one with a character OneDrive refuses, is refused`() {
        naming()
        create("  ")
        subtitle(Picker.NO_NAME)
        create("a/b.md")
        subtitle(Picker.FORBIDDEN_CHARACTERS)
        assertTrue(creations().isEmpty())
    }

    @Test
    fun `a file OneDrive will not make says so, and offline, says it can't be made, and New file here is disabled`() {
        naming()
        fake.fail(FakeGraph.Fault.Status(500, code = "generalException")) { it.method == "PUT" && it.path.endsWith(":/content") }
        create("Plan.md")
        subtitle("OneDrive couldn't create Plan.md")
        assertTrue(navigation.current is Screen.Folder)

        fake.close()
        create("Plan.md")
        subtitle("Plan.md can't be created while offline")
        back()
        onUi(picker::foreground)
        compose.onNodeWithTag("new-file").assertIsNotEnabled()
    }

    @Test
    fun `a file slow to make says so, after a second with Cancel, which stops waiting for it`() {
        val calls = QueuedExecutor()
        naming(calls)
        create("Plan.md")
        subtitle("Creating…")
        waitFor(2)
        compose.onNodeWithTag("opening").assertTextEquals("Creating Plan.md… 2 s")
        compose.onNodeWithTag("cancel-opening").performClick()
        subtitle("Stopped creating Plan.md after 2 s")
        onUi(calls::runAll)
        title("Notes")
        assertTrue(creations().isEmpty())
    }

    @Test
    fun `the close button leaves the picker while a file is being made, and makes nothing`() {
        val calls = QueuedExecutor()
        naming(calls)
        create("Plan.md")
        subtitle("Creating…")
        close()
        assertEquals(listOf(Screen.Home), navigation.stack)
        onUi(calls::runAll)
        assertEquals(listOf(Screen.Home), navigation.stack)
        assertTrue(creations().isEmpty())
        assertTrue(documents.open.isEmpty())
    }

    /** The requests that made a folder, as `createFolder` does. */
    private fun folderCreations() = fake.graphRequests.filter { it.method == "POST" && it.path.endsWith("/children") }

    /** Opens the picker at Notes, and opens the field that names a new folder. */
    private fun namingFolder(calls: Executor = InlineExecutor()) {
        show(signedIn(calls))
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        if (calls is QueuedExecutor) onUi(calls::runAll)
        tap("Notes")
        if (calls is QueuedExecutor) onUi(calls::runAll)
        compose.onNodeWithTag("new-folder").performClick()
        compose.waitForIdle()
    }

    /** Names the new folder [name] and taps Create. */
    private fun createFolder(name: String) {
        compose.onNodeWithTag("name-field").performTextReplacement(name)
        compose.onNodeWithTag("create-folder").performClick()
        compose.waitForIdle()
    }

    /** The names on the way to the last folder entered. */
    private fun lastFolder() = oneDrive.kept.last?.map { it.name }

    @Test
    fun `each folder's bar holds New folder beside New file here, which opens a field named New folder, and Back closes it`() {
        namingFolder()
        compose.onNodeWithTag("name-field").assertTextEquals("New folder")
        compose.onNodeWithTag("name-field").assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, 10)))
        compose.onNodeWithTag("create-folder").assertTextEquals("Create")
        subtitle("New folder in OneDrive › Notes")
        compose.onNodeWithTag("new-file").assertDoesNotExist()
        compose.onNodeWithTag("new-folder").assertDoesNotExist()

        back()
        title("Notes")
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        compose.onNodeWithTag("new-file").assertTextEquals("New file here")
        compose.onNodeWithTag("new-folder").assertTextEquals("New folder")
        subtitle("OneDrive › Notes")
        assertTrue(folderCreations().isEmpty())
    }

    @Test
    fun `Create makes an empty folder and enters it, as the last folder entered, and its parent's listing holds it`() {
        namingFolder()
        createFolder("Plan")
        title("Plan")
        subtitle("OneDrive › Notes › Plan")
        compose.onNodeWithText("Plan is empty.").assertExists()
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        assertEquals(listOf("OneDrive", "Notes", "Plan"), (navigation.current as Screen.Folder).chain.map { it.name })
        assertEquals(listOf("OneDrive", "Notes", "Plan"), lastFolder())
        val plan = fake.itemAt("Notes/Plan")!!
        assertTrue(plan.isFolder)
        val body = folderCreations().single().body.decodeToString()
        assertTrue(body, body.contains("\"@microsoft.graph.conflictBehavior\":\"fail\""))
        assertTrue(documents.open.isEmpty())

        back()
        title("Notes")
        assertTrue(rows().any { it.startsWith("Plan | ") })
    }

    @Test
    fun `a folder name that is empty, holds a character OneDrive refuses, or is taken, whatever its case, is refused`() {
        namingFolder()
        createFolder("  ")
        subtitle(Picker.NO_FOLDER_NAME)
        createFolder("a:b")
        subtitle(Picker.FORBIDDEN_CHARACTERS)
        createFolder("old")
        subtitle("old is already in Notes, so choose another name")
        createFolder("IDEAS.md")
        subtitle("IDEAS.md is already in Notes, so choose another name")
        assertTrue(folderCreations().isEmpty())
        compose.onNodeWithTag("name-field").assertTextEquals("IDEAS.md")

        compose.onNodeWithTag("name-field").performTextReplacement("Plan")
        subtitle("New folder in OneDrive › Notes")
    }

    @Test
    fun `a folder name taken since the folder was listed is refused before the folder is made, as one Graph refuses is`() {
        namingFolder()
        fake.addFile(notes, "Plan", ByteArray(10))
        createFolder("Plan")
        subtitle("Plan is already in Notes, so choose another name")
        assertTrue(folderCreations().isEmpty())

        fake.fail(FakeGraph.Fault.Status(409, code = "nameAlreadyExists")) { it.method == "POST" && it.path.endsWith("/children") }
        createFolder("Other")
        subtitle("Other is already in Notes, so choose another name")
        title("Notes")
        assertEquals(null, fake.itemAt("Notes/Other"))
    }

    @Test
    fun `a folder OneDrive will not make says so, and offline, says it can't be made, and New folder is disabled`() {
        namingFolder()
        fake.fail(FakeGraph.Fault.Status(500, code = "generalException")) { it.method == "POST" && it.path.endsWith("/children") }
        createFolder("Plan")
        subtitle("OneDrive couldn't create Plan")
        title("Notes")
        compose.onNodeWithTag("name-field").assertTextEquals("Plan")

        fake.close()
        createFolder("Plan")
        subtitle("Plan can't be created while offline")
        compose.onNodeWithTag("name-field").assertTextEquals("Plan")
        back()
        onUi(picker::foreground)
        compose.onNodeWithTag("new-folder").assertIsNotEnabled()
        compose.onNodeWithTag("new-file").assertIsNotEnabled()
    }

    @Test
    fun `a folder made whose answer is lost is found in the folder's listing, and entered`() {
        namingFolder()
        fake.fail(FakeGraph.Fault.LoseAnswer) { it.method == "POST" && it.path.endsWith("/children") }
        createFolder("Plan")
        title("Plan")
        assertEquals(listOf("OneDrive", "Notes", "Plan"), lastFolder())
        assertEquals(1, fake.childNames(notes).count { it == "Plan" })
    }

    @Test
    fun `a folder slow to make says so, after a second with Cancel, which stops waiting for it`() {
        val calls = QueuedExecutor()
        namingFolder(calls)
        createFolder("Plan")
        subtitle("Creating…")
        waitFor(2)
        compose.onNodeWithTag("opening").assertTextEquals("Creating Plan… 2 s")
        compose.onNodeWithTag("cancel-opening").performClick()
        subtitle("Stopped creating Plan after 2 s")
        onUi(calls::runAll)
        title("Notes")
        assertTrue(folderCreations().isEmpty())
    }

    @Test
    fun `a folder made from New has the field that names a new file open in it`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        repeat(3) { back() }
        compose.onNodeWithTag("new").performClick()
        title("Notes")
        compose.onNodeWithTag("name-field").assertTextEquals("Untitled.md")
        back()
        compose.onNodeWithTag("new-folder").performClick()
        compose.waitForIdle()
        createFolder("Plan")
        title("Plan")
        compose.onNodeWithTag("name-field").assertTextEquals("Untitled.md")
        subtitle("New file in OneDrive › Notes › Plan")

        create("Draft.md")
        waitUntil("the new file to open") { navigation.current is Screen.Editor }
        assertEquals(listOf("Draft.md"), fake.childNames(fake.itemAt("Notes/Plan")!!.id))
    }

    @Test
    fun `a folder made from Save as has the field open in it with the name Save as offers`() {
        val ideas = savingAs()
        back()
        compose.onNodeWithTag("new-folder").performClick()
        compose.waitForIdle()
        subtitle("New folder in OneDrive › Notes")
        createFolder("Plan")
        title("Plan")
        compose.onNodeWithTag("name-field").assertTextEquals(proposed("ideas.md"))
        compose.onNodeWithTag("save-as").assertTextEquals("Save")
        subtitle("Save as a new file in OneDrive › Notes › Plan")
        assertTrue(ideas.dirty)
    }

    /** The requests that renamed an item, as `rename` does. */
    private fun patches() = fake.graphRequests.filter { it.method == "PATCH" }

    /** Opens the picker at Notes, long presses [file], and taps Rename in the menu that opens. */
    private fun renaming(file: String = "ideas.md", calls: Executor = InlineExecutor()) {
        show(signedIn(calls))
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        if (calls is QueuedExecutor) onUi(calls::runAll)
        tap("Notes")
        if (calls is QueuedExecutor) onUi(calls::runAll)
        compose.onNodeWithText(file).performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithTag("menu-rename").performClick()
        compose.waitForIdle()
    }

    /** Names the file [name] and taps Rename. */
    private fun renameTo(name: String) {
        compose.onNodeWithTag("name-field").performTextReplacement(name)
        compose.onNodeWithTag("rename").performClick()
        compose.waitForIdle()
    }

    @Test
    fun `a long press on a file offers Rename, which opens a field filled with its name with its stem selected, and Back closes it`() {
        renaming()
        compose.onNodeWithTag("name-field").assertTextEquals("ideas.md")
        compose.onNodeWithTag("name-field").assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, 5)))
        subtitle("Rename ideas.md")
        compose.onNodeWithTag("new-file").assertDoesNotExist()

        back()
        title("Notes")
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        compose.onNodeWithTag("new-file").assertTextEquals("New file here")
    }

    @Test
    fun `Rename renames the file, and the folder's listing, the recent file, and its open document take the new name`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        back()
        compose.onNodeWithTag("open").performClick()
        title("Notes")
        compose.onNodeWithText("ideas.md").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithTag("menu-rename").performClick()
        compose.waitForIdle()

        renameTo("Ideas 2.md")
        assertEquals("fail", patches().single().query["@microsoft.graph.conflictBehavior"])
        assertTrue(fake.childNames(notes).toString(), "Ideas 2.md" in fake.childNames(notes))
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        subtitle("OneDrive › Notes")
        assertEquals(listOf("Old", "Ideas 2.md", "Log.md"), rows().map { it.substringBefore(" | ") })
        assertEquals("Ideas 2.md", documents.open.single().name)
        assertEquals("Ideas 2.md", documents.recents.files.single().name)
    }

    @Test
    fun `a name the folder holds, whatever its case, is refused, whether its listing holds it or Graph's does`() {
        renaming()
        renameTo("LOG.md")
        subtitle("LOG.md is already in Notes, so choose another name")
        assertTrue(patches().isEmpty())
        compose.onNodeWithTag("name-field").performTextReplacement("Plan.md")
        subtitle("Rename ideas.md")

        fake.addFile(notes, "Plan.md", ByteArray(10))
        renameTo("Plan.md")
        subtitle("Plan.md is already in Notes, so choose another name")
        assertTrue(patches().isEmpty())

        fake.fail(FakeGraph.Fault.Status(409, code = "nameAlreadyExists")) { it.method == "PATCH" }
        renameTo("Other.md")
        subtitle("Other.md is already in Notes, so choose another name")
        assertEquals(listOf("Log.md", "ideas.md", "Old", "Plan.md"), fake.childNames(notes))
    }

    @Test
    fun `an empty name, or one with a character OneDrive refuses, is refused, and changing only the case renames`() {
        renaming()
        renameTo("  ")
        subtitle(Picker.NO_NAME)
        renameTo("a:b.md")
        subtitle(Picker.FORBIDDEN_CHARACTERS)
        assertTrue(patches().isEmpty())
        renameTo("Ideas.md")
        assertTrue(fake.childNames(notes).toString(), "Ideas.md" in fake.childNames(notes))
    }

    @Test
    fun `a file OneDrive will not rename says so, and offline, says it can't be renamed`() {
        renaming()
        fake.fail(FakeGraph.Fault.Status(500, code = "generalException")) { it.method == "PATCH" }
        renameTo("Plan.md")
        subtitle("OneDrive couldn't rename ideas.md")
        compose.onNodeWithTag("name-field").assertTextEquals("Plan.md")

        fake.close()
        renameTo("Plan.md")
        subtitle("ideas.md can't be renamed while offline")
    }

    @Test
    fun `a file slow to rename says so, after a second with Cancel, which stops waiting for it`() {
        val calls = QueuedExecutor()
        renaming(calls = calls)
        renameTo("Plan.md")
        subtitle("Renaming…")
        waitFor(2)
        compose.onNodeWithTag("opening").assertTextEquals("Renaming ideas.md… 2 s")
        compose.onNodeWithTag("cancel-opening").performClick()
        subtitle("Stopped renaming ideas.md after 2 s")
        onUi(calls::runAll)
        assertTrue(patches().isEmpty())
    }

    @Test
    fun `the editor's menu renames a file in OneDrive, in a field in place of the bar, saying why a name is refused`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-rename").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("name-field").assertTextEquals("ideas.md")
        compose.onNodeWithTag("bar").assertDoesNotExist()

        renameTo("log.md")
        compose.onNodeWithTag("subtitle").assert(hasText("log.md is already in Notes, so choose another name · ", substring = true))
        assertTrue(patches().isEmpty())

        renameTo("Plan.md")
        title("Plan.md")
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        compose.onNodeWithTag("bar").assertExists()
        assertTrue(fake.childNames(notes).toString(), "Plan.md" in fake.childNames(notes))
        assertEquals("Plan.md", documents.recents.files.single().name)
        waitUntil("the folder's listing to hold the new name") {
            oneDrive.kept[FolderStep("Notes", fake.givenDriveId, notes)]?.items?.any { it.name == "Plan.md" } == true
        }

        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-rename").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("name-field").assertTextEquals("Plan.md")
        back()
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        assertTrue(navigation.current is Screen.Editor)
    }

    @Test
    fun `Home's New opens the picker at the last folder entered with the field open, or else at its top level, titled New file`() {
        show(signedIn())
        compose.onNodeWithTag("new").performClick()
        title("New file")
        compose.onNodeWithTag("picker-phone-new").assertDoesNotExist()
        compose.onNodeWithTag("picker-phone").performClick()
        assertEquals("This phone makes the file on the phone", 1, news)
        tap("OneDrive")
        title("OneDrive")
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        tap("Notes")
        repeat(3) { back() }
        assertEquals(listOf(Screen.Home), navigation.stack)

        compose.onNodeWithTag("new").performClick()
        title("Notes")
        compose.onNodeWithTag("name-field").assertTextEquals("Untitled.md")
        subtitle("New file in OneDrive › Notes")
        back()
        back()
        title("OneDrive")
        back()
        title("New file")
        back()

        compose.onNodeWithTag("open").performClick()
        title("Notes")
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        back()
        back()
        title("Open")
    }

    @Test
    fun `+ after the tabs opens the picker over the editor, where New file here makes a file that opens as another tab`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        val ideas = documents.open.single()
        val first = Screen.Editor(ideas.key)
        onUi {
            ideas.document.replace(0, 0, "x".toByteArray(), 0)
            ideas.onEdited(hasSelection = false)
        }

        // Back out of the picker, a level at a time, returns to the editor + was tapped in.
        plus()
        title("Notes")
        compose.onNodeWithTag("new-file").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("name-field").assertTextEquals("Untitled.md")
        subtitle("New file in OneDrive › Notes")
        repeat(4) { back() }
        assertEquals(listOf(Screen.Home, first), navigation.stack)
        title("ideas.md")
        assertTrue(ideas.dirty)

        plus()
        compose.onNodeWithTag("new-file").performClick()
        compose.waitForIdle()
        create("Plan.md")
        waitUntil("the new file to open") { navigation.current != first && navigation.current is Screen.Editor }
        val plan = documents.open.single { it.name == "Plan.md" }
        assertEquals(listOf(Screen.Home, Screen.Editor(plan.key)), navigation.stack)
        assertEquals("the new file's tab follows the others", listOf(ideas, plan), documents.tabs.toList())
        title("Plan.md")
        assertTrue("Plan.md" in fake.childNames(notes))
        assertTrue(ideas.dirty)

        back()
        assertEquals(listOf(Screen.Home), navigation.stack)
    }

    @Test
    fun `the close button returns from + to the editor it was tapped in, with its edits`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        val ideas = documents.open.single()
        onUi {
            ideas.document.replace(0, 0, "x".toByteArray(), 0)
            ideas.onEdited(hasSelection = false)
        }

        plus()
        title("Notes")
        compose.onNodeWithTag("new-file").performClick()
        compose.waitForIdle()
        close()
        assertEquals(listOf(Screen.Home, Screen.Editor(ideas.key)), navigation.stack)
        title("ideas.md")
        assertTrue(ideas.dirty)
        assertEquals(null, picker.naming)
    }

    /** The name Save as offers for [name] on this device. */
    private fun proposed(name: String) = SaveAs.proposedName(name, Build.MODEL)

    /** Opens ideas.md from Notes, edits it, and chooses Save as in its editor's menu, once the file has arrived. */
    private fun savingAs(account: OneDriveAccount = signedIn()): OpenDocument {
        show(account)
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        val ideas = documents.open.single()
        onUi {
            ideas.document.replace(0, 0, "x".toByteArray(), 0)
            ideas.onEdited(hasSelection = false)
        }
        waitUntil("the file to arrive") { ideas.canSaveAs }
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-save-as").assertIsEnabled().performClick()
        compose.waitForIdle()
        return ideas
    }

    private fun saveAs(name: String) {
        compose.onNodeWithTag("name-field").performTextReplacement(name)
        compose.onNodeWithTag("save-as").performClick()
        compose.waitForIdle()
    }

    @Test
    fun `Save as opens the picker at the file's folder, with a name of the device's, and Back closes the field to Save here`() {
        val ideas = savingAs()
        assertEquals(listOf(Screen.Home, Screen.Editor(ideas.key), Screen.Picker, Screen.Folder(listOf(FolderStep.ROOT)), navigation.current), navigation.stack)
        title("Notes")
        compose.onNodeWithTag("name-field").assertTextEquals(proposed("ideas.md"))
        val stem = proposed("ideas.md").length - ".md".length
        compose.onNodeWithTag("name-field").assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, stem)))
        compose.onNodeWithTag("save-as").assertTextEquals("Save")
        subtitle("Save as a new file in OneDrive › Notes")

        back()
        compose.onNodeWithTag("name-field").assertDoesNotExist()
        compose.onNodeWithTag("save-here").assertTextEquals("Save here")
        subtitle("OneDrive › Notes")

        // A file tapped fills the field with its name, rather than opening.
        compose.onNodeWithText("Log.md").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("name-field").assertTextEquals("Log.md")
        assertEquals(1, documents.open.size)
        compose.onNodeWithTag("save-as").performClick()
        compose.waitForIdle()
        subtitle("Log.md is already in Notes, so choose another name")

        back()
        compose.onNodeWithTag("save-here").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("name-field").assertTextEquals(proposed("ideas.md"))

        // Back from the top level returns to the editor, with its edits.
        repeat(4) { back() }
        assertEquals(listOf(Screen.Home, Screen.Editor(ideas.key)), navigation.stack)
        assertTrue(ideas.dirty)
        assertTrue(creations().isEmpty())
    }

    @Test
    fun `the close button returns from Save as to the editor, unsaved and under its name, and Open is Open again`() {
        val ideas = savingAs()
        compose.onNodeWithTag("name-field").assertTextEquals(proposed("ideas.md"))
        close()
        assertEquals(listOf(Screen.Home, Screen.Editor(ideas.key)), navigation.stack)
        title("ideas.md")
        assertEquals("ideas.md", ideas.name)
        assertTrue(ideas.dirty)
        assertEquals(null, picker.savingAs)
        assertTrue(creations().isEmpty())

        back()
        compose.onNodeWithTag("open").performClick()
        title("Notes")
        compose.onNodeWithTag("new-file").assertTextEquals("New file here")
        back()
        back()
        title("Open")
    }

    @Test
    fun `Save makes the file and saves the document to it, leaving the original as it was and among the recent files`() {
        val ideas = savingAs()
        val original = ideas.key
        saveAs("IDEAS.md")
        subtitle("IDEAS.md is already in Notes, so choose another name")

        saveAs("Plan.md")
        waitUntil("the document to be saved as the new file") { navigation.current is Screen.Editor && documents.open.single().name == "Plan.md" }
        val plan = documents.open.single()
        waitUntil("the save") { !plan.isSaving }
        assertEquals("fail", creations().single().query["@microsoft.graph.conflictBehavior"])
        assertEquals(listOf(Screen.Home, Screen.Editor(plan.key)), navigation.stack)
        title("Plan.md")
        compose.onNodeWithTag("subtitle").assert(hasText("Saved as a new file; ideas.md unchanged · ", substring = true))
        assertFalse(plan.dirty)
        assertTrue("the undo history came with it", plan.canUndo)
        val made = fake.itemAt("Notes/Plan.md")!!
        assertEquals("x" + String(ByteArray(2_458)), String(made.content))
        assertEquals("ideas.md is as it was", 2_458, fake.itemAt("Notes/ideas.md")!!.content.size)
        assertEquals(listOf(plan.key, original), documents.recents.files.map { it.key })
        assertEquals("OneDrive › Notes", documents.recents.files.first().location)
    }

    @Test
    fun `a file made for a document that could no longer be saved to it says so, and Save again saves to that file`() {
        val calls = QueuedExecutor()
        show(signedIn(calls))
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        onUi(calls::runAll)
        tap("Notes")
        onUi(calls::runAll)
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        val ideas = documents.open.single()
        onUi {
            ideas.document.replace(0, 0, "x".toByteArray(), 0)
            ideas.onEdited(hasSelection = false)
        }
        waitUntil("the file to arrive") { ideas.canSaveAs }
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-save-as").performClick()
        compose.waitForIdle()
        onUi(calls::runAll)

        saveAs("Plan.md")
        onUi(calls::runAll)
        // The document can no longer be saved as a new file by the time the file is made.
        onUi { assertTrue(ideas.beginRecreate {}) }
        onUi(calls::runAll)
        subtitle(SaveAs.madeNotSaved("Plan.md"))
        assertEquals("Plan.md was made but not saved. Edits kept.", SaveAs.madeNotSaved("Plan.md"))
        assertTrue("Plan.md" in fake.childNames(notes))
        assertEquals(listOf(ideas), documents.open.toList())

        onUi { ideas.endRecreate(null) }
        saveAs("Plan.md")
        onUi(calls::runAll)
        waitUntil("the document to be saved as the new file") { documents.open.single().name == "Plan.md" && !documents.open.single().isSaving }
        assertEquals("the empty file made before is saved to", 1, creations().size)
        assertEquals("x" + String(ByteArray(2_458)), String(fake.itemAt("Notes/Plan.md")!!.content))
    }

    @Test
    fun `a document no longer open, as after the process was killed, leaves the picker as Open shows it`() {
        show(signedIn())
        onUi { picker.restore(Picker.SavingAs("gone", "Log.md", "Log-Pixel.md")) }
        assertEquals(null, picker.savingAs)
        onUi { assertFalse(picker.saveToFile(PathFile(File(dir, "Log-Pixel.md").apply { writeText("") }))) }
        compose.onNodeWithTag("open").performClick()
        compose.waitForIdle()
        title("Open")
    }

    @Test
    fun `offline, Save says the file can't be saved and keeps the field, and Save here is disabled`() {
        savingAs()
        fake.close()
        saveAs("Plan.md")
        subtitle("Can't save Plan.md while offline. Edits kept.")
        compose.onNodeWithTag("name-field").assertTextEquals("Plan.md")
        assertTrue(navigation.current is Screen.Folder)

        back()
        onUi(picker::foreground)
        compose.onNodeWithTag("save-here").assertIsNotEnabled()
    }

    @Test
    fun `a file on the phone is saved as a new file through the system's picker, from the top level titled Save as`() {
        show(signedIn())
        val local = File(dir, "Log.md").apply { writeText("one\n") }
        var opened: OpenDocument? = null
        onUi { documents.open(PathFile(local)) { opened = it } }
        waitUntil("the file to open") { opened != null }
        val log = opened!!
        onUi { navigation.open(Screen.Editor(log.key)) }
        onUi {
            log.document.replace(0, 0, "x".toByteArray(), 0)
            log.onEdited(hasSelection = false)
        }
        waitUntil("the copy") { log.canSaveAs }
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-save-as").performClick()
        compose.waitForIdle()
        title("Save as")
        compose.onNodeWithTag("picker-phone").performClick()
        compose.waitForIdle()
        assertEquals(listOf(proposed("Log.md")), savedOnPhone)

        val made = File(dir, proposed("Log.md")).apply { writeText("") }
        onUi { assertTrue(picker.saveToFile(PathFile(made))) }
        waitUntil("the document to be saved as the new file") { documents.open.single().key == made.path && !documents.open.single().isSaving }
        assertEquals(listOf(Screen.Home, Screen.Editor(made.path)), navigation.stack)
        assertEquals("xone\n", made.readText())
        assertEquals("one\n", local.readText())
        title(made.name)
    }

    @Test
    fun `Sign out deletes the listings and the last folder, so that Open shows the top level`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        repeat(3) { back() }
        assertTrue(File(dir, "onedrive/listings").list()!!.isNotEmpty())

        onUi(oneDrive::signOut)
        assertFalse(File(dir, "onedrive/listings").exists())
        assertFalse(File(dir, "onedrive/picker.json").exists())
        compose.onNodeWithTag("open").performClick()
        title("Open")
        compose.onNodeWithTag("picker-onedrive").assertTextEquals("OneDrive", "Not signed in")
    }

    /** Opens [file] as a document, and shows it in the editor. */
    private fun showInEditor(file: DocumentFile): OpenDocument {
        var opened: OpenDocument? = null
        onUi { documents.open(file) { opened = it } }
        waitUntil("the file to open") { opened != null }
        onUi { navigation.showEditor(Screen.Editor(opened!!.key)) }
        return opened!!
    }

    /** Taps the + after the editor's tabs. */
    private fun plus() {
        compose.onNodeWithTag("tabs-plus").performClick()
        compose.waitForIdle()
    }

    @Test
    fun `+ after the tabs starts at the folder of the file in OneDrive, which becomes the last folder entered`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        compose.onNodeWithText("ideas.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        val editor = navigation.current
        // Another folder entered, so that the last folder entered is not the file's.
        plus()
        back()
        tap("Projects")
        tap("Rune")
        repeat(4) { back() }
        assertEquals(listOf(Screen.Home, editor), navigation.stack)

        plus()
        title("Notes")
        subtitle("OneDrive › Notes")
        assertEquals(
            listOf("Home", "Editor", "Picker", "OneDrive", "Notes"),
            navigation.stack.map {
                (it as? Screen.Folder)?.folder?.name
                    ?: it.javaClass.simpleName
            },
        )
        assertTrue(openedOnPhoneIn.isEmpty())

        // Back to the editor and on to Home, whose Open starts at the file's folder too.
        repeat(4) { back() }
        assertEquals(listOf(Screen.Home), navigation.stack)
        compose.onNodeWithTag("open").performClick()
        compose.waitForIdle()
        title("Notes")
    }

    @Test
    fun `+ after the tabs shows the top level, whose phone rows start in the folder of a file in the phone's shared storage`() {
        Robolectric.setupContentProvider(PhoneFiles::class.java, PhoneFiles.SHARED_STORAGE)
        PhoneFiles.root = folder.newFolder()
        File(PhoneFiles.root, "Download").mkdirs()
        File(PhoneFiles.root, "Download/log.txt").writeText("one\n")
        show(signedIn())
        val uri = DocumentsContract.buildDocumentUri(PhoneFiles.SHARED_STORAGE, "primary:Download/log.txt")
        val log = showInEditor(SafFile(RuntimeEnvironment.getApplication(), uri))

        plus()
        assertEquals(listOf(Screen.Home, Screen.Editor(log.key), Screen.Picker), navigation.stack)
        title("Open")
        compose.onNodeWithTag("picker-phone").assertTextEquals("This phone", "Opens Android's picker in Download")
        compose.onNodeWithTag("picker-phone-new").assertTextEquals("New file on this phone", "Makes a file in Download with Android's picker")
        val download = DocumentsContract.buildDocumentUri(PhoneFiles.SHARED_STORAGE, "primary:Download").toString()
        compose.onNodeWithTag("picker-phone").performClick()
        assertEquals(listOf(download), openedOnPhoneIn)
        compose.onNodeWithTag("picker-phone-new").performClick()
        assertEquals("New file on this phone offers the file's type", listOf(download to "Untitled.txt"), newOnPhoneIn)
        assertEquals(0, phone)
        assertEquals(0, news)

        // Kept as the activity is made again, as when the theme changes while the top level is up.
        val start = picker.phoneStart
        assertEquals(
            start,
            ObjectInputStream(
                ByteArrayInputStream(
                    ByteArrayOutputStream().also {
                        ObjectOutputStream(it).writeObject(start)
                    }.toByteArray(),
                ),
            ).readObject(),
        )
        onUi { picker.restore(null, null) }
        compose.onNodeWithTag("picker-phone").assertTextEquals("This phone", THIS_PHONE_DETAIL)
        onUi { picker.restore(null, start) }
        compose.onNodeWithTag("picker-phone").assertTextEquals("This phone", "Opens Android's picker in Download")

        // Shown otherwise, as by Home's Open, the top level's phone rows start where Android's pickers last were.
        back()
        compose.onNodeWithTag("menu").assertExists()
        compose.onNodeWithTag("tabs-plus").assertExists()
        onUi { navigation.back() }
        compose.onNodeWithTag("open").performClick()
        compose.waitForIdle()
        title("Open")
        compose.onNodeWithTag("picker-phone").assertTextEquals("This phone", THIS_PHONE_DETAIL)
        compose.onNodeWithTag("picker-phone-new").assertTextEquals("New file on this phone", NEW_ON_PHONE_DETAIL)
        compose.onNodeWithTag("picker-phone").performClick()
        assertEquals(listOf(download), openedOnPhoneIn)
        assertEquals(1, phone)
    }

    @Test
    fun `+ after the tabs starts at the last folder entered for a file whose folder Rune can't tell`() {
        Robolectric.setupContentProvider(PhoneFiles::class.java, PhoneFiles.DOWNLOADS)
        PhoneFiles.root = folder.newFolder()
        File(PhoneFiles.root, "31").writeText("one\n")
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Projects")
        repeat(3) { back() }

        val downloaded = showInEditor(SafFile(RuntimeEnvironment.getApplication(), DocumentsContract.buildDocumentUri(PhoneFiles.DOWNLOADS, "msf:31")))
        plus()
        title("Projects")
        assertTrue(openedOnPhoneIn.isEmpty())
        repeat(3) { back() }
        assertEquals(listOf(Screen.Home, Screen.Editor(downloaded.key)), navigation.stack)

        val local = showInEditor(PathFile(File(dir, "Log.md").apply { writeText("one\n") }))
        plus()
        title("Projects")
        assertTrue(openedOnPhoneIn.isEmpty())
        repeat(3) { back() }
        assertEquals(listOf(Screen.Home, Screen.Editor(local.key)), navigation.stack)
    }

    /** A file in OneDrive in the folder [parent], as Rune makes one again for a tab after Android killed it: without the way there. */
    private fun restored(ref: ItemRef, name: String, location: String, parent: ItemRef?, knownLocation: Boolean = true) =
        OneDriveFile(ref, name, location, { oneDrive.graph }, host::journalDirectory, lastParent = parent, knownLocation = knownLocation)

    @Test
    fun `+ after the tabs finds the folder of a restored file by its recent folder, whose listings were never read`() {
        val docs = fake.addFolder(projects, "Docs")
        fake.addFile(docs, "a.md", ByteArray(10))
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Projects")
        tap("Docs")
        compose.onNodeWithText("a.md").performClick()
        waitUntil("the file to open") { navigation.current is Screen.Editor }
        val opened = documents.open.single()
        val file = opened.file as OneDriveFile
        // Notes becomes the last folder entered, and the document is closed, as if Android had killed Rune.
        plus()
        repeat(2) { back() }
        tap("Notes")
        repeat(4) { back() }
        onUi {
            documents.close(opened)
            documents.finishClose(opened)
        }
        oneDrive = signedIn()

        showInEditor(restored(file.ref, "a.md", "OneDrive › Projects › Docs", file.parent))
        plus()
        title("Docs")
        subtitle("OneDrive › Projects › Docs")
    }

    @Test
    fun `+ after the tabs never shows a folder by a name that may be out of date`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("Notes")
        repeat(3) { back() }
        // A folder Rune has never listed, which the file's stand-in location calls by another name.
        val renamed = fake.addFolder(fake.rootId, "New name")
        val log = fake.addFile(renamed, "Log.md", ByteArray(10))

        showInEditor(restored(ItemRef(fake.driveId, log), "Log.md", "OneDrive › Old name", ItemRef(fake.driveId, renamed), knownLocation = false))
        plus()
        title("Notes")
    }

    @Test
    fun `an Open still finding its folder leaves the picker to Save as chosen after it`() {
        val files = QueuedExecutor()
        show(signedIn(files = files))
        val plan = fake.addFile(notes, "Plan.md", ByteArray(10))
        val document = showInEditor(restored(ItemRef(fake.driveId, plan), "Plan.md", "OneDrive › Notes", ItemRef(fake.driveId, notes)))
        onUi {
            document.document.replace(0, 0, "x".toByteArray(), 0)
            document.onEdited(hasSelection = false)
        }
        waitUntil("the file to arrive") { document.canSaveAs }

        plus()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("menu-save-as").performClick()
        compose.waitForIdle()
        repeat(4) { onUi(files::runAll) }
        assertEquals(proposed("Plan.md"), picker.savingAs?.proposed)
        assertTrue(navigation.current.inPicker)
    }
}

/**
 * Files on the phone, as a provider gives them: the file a document ID names, by the part after its colon, under [root], with its
 * name, size, and when it was last changed.
 */
class PhoneFiles : ContentProvider() {
    override fun onCreate() = true

    private fun fileOf(uri: Uri) = File(root, DocumentsContract.getDocumentId(uri).substringAfter(':'))

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = fileOf(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME)
        val values = columns.map {
            when (it) {
                OpenableColumns.DISPLAY_NAME -> file.name
                DocumentsContract.Document.COLUMN_SIZE -> file.length()
                DocumentsContract.Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                else -> null
            }
        }
        return MatrixCursor(columns).apply { addRow(values) }
    }

    override fun getType(uri: Uri) = "text/markdown"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        const val SHARED_STORAGE = "com.android.externalstorage.documents"
        const val DOWNLOADS = "com.android.providers.downloads.documents"

        lateinit var root: File
    }
}
