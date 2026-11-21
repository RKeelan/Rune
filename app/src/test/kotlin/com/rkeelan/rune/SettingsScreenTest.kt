package com.rkeelan.rune

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.EncryptedTokenFile
import com.rkeelan.rune.onedrive.OneDriveAccount
import com.rkeelan.rune.onedrive.TokenEndpoint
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
import java.io.File

/**
 * Settings: the Line numbers switch, the Theme segments, and the OneDrive row, with Sign in or Sign out as the sign-in stands, and
 * why the last sign-in failed.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric puts Conscrypt first among the security providers, and the JDK refuses to load a cipher from it.
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(qualifiers = "w411dp-h891dp")
class SettingsScreenTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 2)
    val folder = TemporaryFolder()

    private val endpoint = TokenEndpoint()
    private val key = SoftwareKey()
    private lateinit var dir: File
    private lateinit var tokenFile: File
    private var signIns = 0

    @Before
    fun setUp() {
        dir = folder.newFolder()
        tokenFile = File(dir, "onedrive/refresh-token")
    }

    @After
    fun tearDown() = endpoint.close()

    private var checks = 0

    private fun show(oneDrive: OneDriveAccount, preferences: Preferences = testPreferences(dir)) {
        compose.setContent {
            MaterialTheme { SettingsScreen(oneDrive, preferences, onSignIn = { signIns++ }, onBack = {}, onCheckForUpdates = { checks++ }) }
        }
    }

    @Test
    fun `Updates' Check checks, and only the button takes the tap`() {
        show(testOneDrive(dir, endpoint.endpoints, key))
        compose.onNodeWithText("Updates").assertHasNoClickAction()
        compose.onNodeWithTag("check-for-updates").assertHasClickAction().performClick()
        assertEquals(1, checks)
    }

    @Test
    fun `the rows are Theme, OneDrive, Updates, Line numbers, then Snippets`() {
        show(testOneDrive(dir, endpoint.endpoints, key))
        val tops = listOf("theme-system", "sign-in", "check-for-updates", "line-numbers", "snippets").map { compose.onNodeWithTag(it).getBoundsInRoot().top }
        assertEquals(tops.sorted(), tops)
    }

    /** A sign-in that an earlier process kept, whose refresh token the endpoint never issued, and so refuses. */
    private fun keptSignIn(): OneDriveAccount {
        EncryptedTokenFile(tokenFile, key).save("refresh-kept")
        return testOneDrive(dir, endpoint.endpoints, key)
    }

    @Test
    fun `line numbers are on until the row turns them off, and the choice is kept`() {
        val preferences = testPreferences(dir)
        show(testOneDrive(dir, endpoint.endpoints, key), preferences)
        compose.onNodeWithTag("line-numbers").assertIsOn()
        compose.onNodeWithTag("line-numbers").performClick()
        compose.onNodeWithTag("line-numbers").assertIsOff()
        assertFalse(preferences.lineNumbers)
        assertFalse("read again as the app starts", testPreferences(dir).lineNumbers)
        compose.onNodeWithTag("line-numbers").performClick()
        compose.onNodeWithTag("line-numbers").assertIsOn()
        assertTrue(testPreferences(dir).lineNumbers)
    }

    @Test
    fun `the theme follows the phone until a segment chooses another, which is kept and handed to Android`() {
        val handed = mutableListOf<Theme>()
        val preferences = testPreferences(dir) { handed += it }
        show(testOneDrive(dir, endpoint.endpoints, key), preferences)
        compose.onNodeWithTag("theme-system").assertIsSelected()
        compose.onNodeWithTag("theme-dark").assertIsNotSelected().performClick()
        compose.onNodeWithTag("theme-dark").assertIsSelected()
        compose.onNodeWithTag("theme-system").assertIsNotSelected()
        assertEquals(Theme.Dark, preferences.theme)
        assertEquals("read again as the app starts", Theme.Dark, testPreferences(dir).theme)
        assertEquals(listOf(Theme.System, Theme.Dark), handed)
    }

    @Test
    fun `choosing a theme moves no label`() {
        show(testOneDrive(dir, endpoint.endpoints, key))
        fun labels() = Theme.entries.map { compose.onNodeWithText(it.name, useUnmergedTree = true).getBoundsInRoot() }
        val before = labels()
        compose.onNodeWithTag("theme-light").performClick()
        compose.onNodeWithTag("theme-light").assertIsSelected()
        assertEquals(before, labels())
    }

    @Test
    fun `signed out, the row offers Sign in`() {
        show(testOneDrive(dir, endpoint.endpoints, key))
        compose.onNodeWithTag("onedrive-status").assertTextEquals("Not signed in")
        compose.onNodeWithTag("sign-in").assertIsEnabled().performClick()
        assertEquals(1, signIns)
    }

    @Test
    fun `signed in, the row offers Sign out, which signs out at once`() {
        show(keptSignIn())
        compose.onNodeWithTag("onedrive-status").assertTextEquals("Signed in")
        compose.onNodeWithTag("sign-out").performClick()
        compose.onNodeWithTag("onedrive-status").assertTextEquals("Not signed in")
        compose.onNodeWithTag("sign-in").assertIsEnabled()
        assertFalse(tokenFile.exists())
    }

    @Test
    fun `a sign-in Microsoft refuses on refreshing turns the row back to Sign in`() {
        val oneDrive = keptSignIn()
        show(oneDrive)
        compose.onNodeWithTag("onedrive-status").assertTextEquals("Signed in")
        // The endpoint refuses the kept token with invalid_grant.
        oneDrive.graph.root(Cancellation())
        compose.onNodeWithTag("onedrive-status").assertTextEquals("Not signed in")
        compose.onNodeWithTag("sign-in").assertIsEnabled()
        assertFalse(tokenFile.exists())
    }

    @Test
    fun `the row names the Graph it signs in to`() {
        show(testOneDrive(dir, endpoint.endpoints, key, name = "Fake OneDrive at http://10.0.2.2:18787"))
        compose.onNodeWithTag("onedrive-name").assertTextEquals("Fake OneDrive at http://10.0.2.2:18787")
    }

    @Test
    fun `the row says why the last sign-in failed`() {
        val oneDrive = testOneDrive(dir, endpoint.endpoints, key)
        show(oneDrive)
        compose.onNodeWithTag("onedrive-problem").assertTextEquals("")
        oneDrive.finishSignIn(Uri.parse("$REDIRECT?code=code-1&state=forged"))
        compose.onNodeWithTag("onedrive-problem").assertTextEquals(OneDriveAccount.INTERRUPTED)
    }
}
