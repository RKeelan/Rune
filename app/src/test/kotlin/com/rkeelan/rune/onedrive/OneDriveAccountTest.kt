package com.rkeelan.rune.onedrive

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import com.rkeelan.rune.REDIRECT
import com.rkeelan.rune.SoftwareKey
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.EncryptedTokenFile
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.testOneDrive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLog
import java.io.File

/**
 * Signing in from the app's side: Microsoft's page in a Custom Tab, the redirect checked against the sign-in in progress, the
 * code redeemed and the refresh token kept encrypted, and the token deleted when Microsoft refuses it, it cannot be decrypted,
 * or Rune signs out. After every test, the log holds no token, code, `state`, verifier, challenge, or redirect.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric puts Conscrypt first among the security providers, and the JDK refuses to load a cipher from it.
@ConscryptMode(ConscryptMode.Mode.OFF)
class OneDriveAccountTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val endpoint = TokenEndpoint()
    private lateinit var dir: File
    private lateinit var tokenFile: File
    private lateinit var account: OneDriveAccount
    private lateinit var activity: Activity

    // The authorise URLs the Custom Tab opened, and the state and challenge each carried, which the log must not hold.
    private val seen = ArrayList<String>()

    @Before
    fun setUp() {
        dir = folder.newFolder()
        tokenFile = File(dir, "onedrive/refresh-token")
        account = testOneDrive(dir, endpoint.endpoints)
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    }

    @After
    fun tearDown() {
        endpoint.close()
        val logged = ShadowLog.getLogs().joinToString("\n") { it.msg }
        val credentials = seen + endpoint.issued + endpoint.forms.flatMap { listOfNotNull(it["code"], it["code_verifier"], it["refresh_token"]) }
        for (credential in credentials) assertFalse("The log holds $credential", logged.contains(credential))
        for (part in listOf("://", "code=", "state=")) assertFalse("The log holds a URL", logged.contains(part))
    }

    /** Taps Sign in with [account], and returns the query of the authorise URL that the Custom Tab opened. */
    private fun signIn(account: OneDriveAccount = this.account): Map<String, String> {
        account.signIn(activity)
        val started = shadowOf(activity).nextStartedActivity
        val uri = started.data!!
        val query = uri.queryParameterNames.associateWith { uri.getQueryParameter(it)!! }
        seen += listOf(started.dataString!!, query.getValue("state"), query.getValue("code_challenge"))
        return query
    }

    /** Signs in with a code the endpoint accepts. */
    private fun signedIn() {
        val query = signIn()
        redirect("code=${endpoint.issueCode(query.getValue("code_challenge"))}&state=${query["state"]}")
        assertTrue(account.signedIn)
    }

    /**
     * Sends the browser to the redirect URI with [query], with the `/` Microsoft adds after its host, and runs what that leaves the
     * main thread to do.
     */
    private fun redirect(query: String, account: OneDriveAccount = this.account) {
        account.finishSignIn(Uri.parse("$REDIRECT/?$query"))
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Whether the log says the redirect did not answer the sign-in in progress because [reason]. */
    private fun loggedNotThisSignIn(reason: String) =
        ShadowLog.getLogs().any { it.msg == "RUNE sign-in redirect does not answer the sign-in in progress: $reason" }

    @Test
    fun `Sign in opens Microsoft's page in a Custom Tab, never a WebView`() {
        account.signIn(activity)
        val started = shadowOf(activity).nextStartedActivity
        seen += started.dataString!!
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertTrue("a Custom Tab carries its session", started.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull("the browser, not an activity of Rune's", started.component)
        val uri = started.data!!
        assertEquals("${endpoint.endpoints.login}/consumers/oauth2/v2.0/authorize", uri.toString().substringBefore('?'))
        assertEquals(OneDriveAccount.CLIENT_ID, uri.getQueryParameter("client_id"))
        assertEquals(REDIRECT, uri.getQueryParameter("redirect_uri"))
        assertEquals("Files.ReadWrite offline_access", uri.getQueryParameter("scope"))
        assertEquals("S256", uri.getQueryParameter("code_challenge_method"))
        seen += listOf(uri.getQueryParameter("state")!!, uri.getQueryParameter("code_challenge")!!)
    }

    @Test
    fun `the redirect's code is redeemed with the verifier, and the refresh token kept encrypted`() {
        val query = signIn()
        val code = endpoint.issueCode(query.getValue("code_challenge"))
        account.finishSignIn(Uri.parse("$REDIRECT/?code=$code&state=${query["state"]}"))
        assertTrue(account.signingIn)
        idle()
        assertTrue(account.signedIn)
        assertFalse(account.signingIn)
        assertNull(account.problem)

        val form = endpoint.forms.single()
        assertEquals("authorization_code", form["grant_type"])
        assertEquals(TokenEndpoint.s256(form.getValue("code_verifier")), query["code_challenge"])
        val refreshToken = endpoint.issued.last()
        assertTrue(tokenFile.exists())
        assertFalse(tokenFile.readBytes().decodeToString().contains(refreshToken))
    }

    @Test
    fun `a redirect without the sign-in's state redeems nothing, says why in the log, and ends the sign-in`() {
        val query = signIn()
        val code = endpoint.issueCode(query.getValue("code_challenge"))
        redirect("code=$code&state=${query.getValue("state").reversed()}")
        assertEquals(OneDriveAccount.INTERRUPTED, account.problem)
        assertTrue(loggedNotThisSignIn("its state differs"))

        redirect("code=$code&state=${query["state"]}")
        assertTrue(endpoint.forms.isEmpty())
        assertFalse(account.signedIn)
        assertFalse(tokenFile.exists())
    }

    @Test
    fun `a redirect to another host redeems nothing`() {
        val query = signIn()
        val code = endpoint.issueCode(query.getValue("code_challenge"))
        account.finishSignIn(Uri.parse("${REDIRECT}2/?code=$code&state=${query["state"]}"))
        idle()
        assertEquals(OneDriveAccount.INTERRUPTED, account.problem)
        assertTrue(loggedNotThisSignIn("it is not to the redirect URI"))
        assertTrue(endpoint.forms.isEmpty())
    }

    @Test
    fun `Back from the Custom Tab ends the sign-in, so that a redirect after it redeems nothing`() {
        val query = signIn()
        account.abandonSignIn()
        redirect("code=${endpoint.issueCode(query.getValue("code_challenge"))}&state=${query["state"]}")
        assertEquals(OneDriveAccount.INTERRUPTED, account.problem)
        assertTrue(endpoint.forms.isEmpty())
    }

    @Test
    fun `a redirect that reaches a process with no sign-in in progress asks to sign in again`() {
        // As when Android killed Rune while the Custom Tab was open: the new process holds no state or verifier.
        val query = signIn()
        val restarted = testOneDrive(dir, endpoint.endpoints)
        redirect("code=${endpoint.issueCode(query.getValue("code_challenge"))}&state=${query["state"]}", restarted)
        assertEquals(OneDriveAccount.INTERRUPTED, restarted.problem)
        assertFalse(restarted.signedIn)
        assertTrue(endpoint.forms.isEmpty())
    }

    @Test
    fun `a stray redirect leaves a sign-in as it is`() {
        signedIn()
        redirect("code=code-9&state=forged")
        assertTrue(account.signedIn)
        assertNull(account.problem)
        assertEquals(1, endpoint.forms.size)
    }

    @Test
    fun `a decline, an error, and a code Microsoft refuses each say so, and keep nothing`() {
        var query = signIn()
        redirect("error=access_denied&state=${query["state"]}")
        assertEquals(OneDriveAccount.DECLINED, account.problem)

        query = signIn()
        assertNull(account.problem)
        redirect("error=server_error&state=${query["state"]}")
        assertEquals(OneDriveAccount.REFUSED, account.problem)

        query = signIn()
        redirect("code=code-unknown&state=${query["state"]}")
        assertEquals(OneDriveAccount.REFUSED, account.problem)
        assertFalse(account.signedIn)
        assertFalse(tokenFile.exists())
    }

    @Test
    fun `a sign-in that cannot reach Microsoft says so`() {
        val offline = testOneDrive(dir)
        val query = signIn(offline)
        redirect("code=code-1&state=${query["state"]}", offline)
        assertEquals(OneDriveAccount.OFFLINE, offline.problem)
        assertFalse(offline.signedIn)
        assertFalse(offline.signingIn)
    }

    @Test
    fun `with no browser, Sign in says so and leaves no sign-in in progress`() {
        shadowOf(activity.application).checkActivities(true)
        account.signIn(activity)
        assertEquals(OneDriveAccount.NO_BROWSER, account.problem)
        assertFalse(account.signingIn)

        // A redirect now finds no sign-in to answer.
        account.finishSignIn(Uri.parse("$REDIRECT/?code=code-1&state=any"))
        assertTrue(ShadowLog.getLogs().any { it.msg == "RUNE sign-in redirect with no sign-in in progress" })
    }

    @Test
    fun `a refresh refused with invalid_grant deletes the refresh token, and Rune is signed out`() {
        signedIn()
        endpoint.refuseRefresh = true
        assertEquals(GraphResult.SignInNeeded, account.graph.root(Cancellation()))
        idle()
        assertFalse(tokenFile.exists())
        assertFalse(account.signedIn)
    }

    @Test
    fun `a refresh token that cannot be decrypted is deleted, and Rune is signed out`() {
        signedIn()
        // Another key, as when the Keystore has lost the one the token was encrypted with.
        val lostKey = testOneDrive(dir, endpoint.endpoints, SoftwareKey())
        assertTrue(lostKey.signedIn)
        assertEquals(GraphResult.SignInNeeded, lostKey.graph.root(Cancellation()))
        idle()
        assertFalse(tokenFile.exists())
        assertFalse(lostKey.signedIn)
        assertEquals("the token endpoint was not asked", 1, endpoint.forms.size)
    }

    @Test
    fun `Sign out deletes the refresh token and forgets the access token`() {
        signedIn()
        account.signOut()
        assertFalse(account.signedIn)
        idle()
        assertFalse(account.signedIn)
        assertFalse(tokenFile.exists())
        assertEquals(GraphResult.SignInNeeded, account.graph.root(Cancellation()))
        assertEquals(1, endpoint.forms.size)
    }

    @Test
    fun `a token kept by an earlier process counts as signed in`() {
        val key = SoftwareKey()
        EncryptedTokenFile(tokenFile, key).save("refresh-earlier")
        assertTrue(testOneDrive(dir, endpoint.endpoints, key).signedIn)
        assertFalse(testOneDrive(folder.newFolder(), endpoint.endpoints, key).signedIn)
    }
}
