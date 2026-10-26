package com.rkeelan.rune

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.EncryptedTokenFile
import com.rkeelan.rune.core.graph.FakeGraph
import com.rkeelan.rune.documents.Documents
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import java.util.concurrent.Executor

/**
 * Rune's file picker against the fake Graph: its top level, folders listed and entered, the last folder entered, and a folder
 * that is slow to list, unreachable, deleted, or reached without a sign-in. After every test, the log holds no token and no URL.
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
    private var phone = 0
    private var signIns = 0

    private lateinit var notes: String
    private lateinit var projects: String

    @Before
    fun setUp() {
        dir = folder.newFolder()
        documents = testDocuments(dir)
        val root = fake.rootId
        fake.addFile(root, "README.md", ByteArray(86))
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
        fake.close()
        val logged = ShadowLog.getLogs().joinToString("\n") { it.msg }
        for (part in listOf("://", "access-", "refresh-", "Bearer")) assertFalse("The log holds $part", logged.contains(part))
    }

    /** The sign-in, signed in to the fake, which lists folders on [calls]. */
    private fun signedIn(calls: Executor = InlineExecutor()): OneDriveAccount {
        EncryptedTokenFile(File(dir, "onedrive/refresh-token"), key).save(fake.signIn())
        return signedOut(calls)
    }

    private fun signedOut(calls: Executor = InlineExecutor()) = testOneDrive(dir, fake.endpoints, key, calls = calls)

    private fun show(account: OneDriveAccount) {
        oneDrive = account
        picker = Picker(navigation) { oneDrive }
        val actions = ScreenActions(
            openOnPhone = { phone++ },
            new = {},
            reopen = {},
            createEditor = { EditorView(it) },
            signIn = { signIns++ },
        )
        compose.setContent { MaterialTheme { RuneScreens(navigation, documents, Closing(documents), picker, oneDrive, actions) } }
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

    private fun waitFor(seconds: Long) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
        compose.mainClock.advanceTimeBy(seconds * 1_000)
    }

    @Test
    fun `Open shows OneDrive and This phone, which hands off to the system's picker, and Back returns Home`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        title("Open")
        compose.onNodeWithTag("picker-onedrive").assertTextEquals("OneDrive", "Signed in")
        compose.onNodeWithTag("picker-phone").assertTextEquals("This phone", THIS_PHONE_DETAIL)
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
        subtitle("")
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
    fun `an empty folder says so, and a file says Rune can't open it yet`() {
        show(signedIn())
        compose.onNodeWithTag("open").performClick()
        tap("OneDrive")
        tap("README.md")
        subtitle(Picker.OPENS_LATER)
        tap("Archive")
        subtitle("OneDrive › Archive")
        compose.onNodeWithTag("note").assertTextEquals("Archive is empty.")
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
}
