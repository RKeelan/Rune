package com.rkeelan.rune.onedrive

import android.app.Activity
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Handler
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import com.rkeelan.rune.core.graph.AccessTokens
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.EncryptedTokenFile
import com.rkeelan.rune.core.graph.GraphClient
import com.rkeelan.rune.core.graph.GraphEndpoints
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.core.graph.SignIn
import com.rkeelan.rune.core.graph.SignInAnswer
import com.rkeelan.rune.core.graph.TokenKey
import com.rkeelan.rune.runeLog
import java.io.File
import java.util.concurrent.Executor

/**
 * Rune's sign-in to OneDrive: the tokens Graph's calls carry, with the refresh token kept in [tokenFile] encrypted under [key],
 * and the sign-in in progress, if any. Its state is read on the main thread, and Settings shows it.
 *
 * A sign-in opens Microsoft's page in a Custom Tab, never a WebView, so that the password is typed into the browser rather than
 * into Rune. It ends when the browser is sent to [redirectUri], which the activity hands to [finishSignIn], and the code it
 * brings is redeemed on [background]. The sign-in in progress is held only in memory, so a redirect that reaches a process
 * Android started afresh finds none, and Settings asks to sign in again.
 *
 * Nothing here logs a token, a code, the sign-in's `state` or verifier, or the redirect.
 */
@Stable
class OneDriveAccount(
    tokenFile: File,
    key: TokenKey,
    private val redirectUri: String,
    private val endpoints: GraphEndpoints,
    private val background: Executor,
    private val main: Handler,
    /** What Settings calls it: "OneDrive", or a fake Graph server's name. */
    val name: String = "OneDrive",
) {
    private val store: EncryptedTokenFile = EncryptedTokenFile(tokenFile, key) { held -> main.post { signedIn = held } }

    val tokens = AccessTokens(CLIENT_ID, store, endpoints)
    val graph = GraphClient(tokens, endpoints)

    /** Whether a refresh token is kept. It stops being kept when Microsoft refuses it or it cannot be decrypted, as well as on Sign out. */
    var signedIn: Boolean by mutableStateOf(store.exists)
        private set

    /** Whether the code a sign-in brought is being redeemed. */
    var signingIn: Boolean by mutableStateOf(false)
        private set

    /** Why the last sign-in failed, if it did, for Settings to show. */
    var problem: String? by mutableStateOf(null)
        private set

    // The sign-in whose Custom Tab is open, if any.
    private var pending: SignIn? = null

    /** Opens Microsoft's sign-in page in a Custom Tab over [activity], in its task, so that the redirect closes the tab. */
    fun signIn(activity: Activity) {
        if (signingIn) return
        val signIn = SignIn.start(CLIENT_ID, redirectUri, endpoints)
        problem = null
        try {
            CustomTabsIntent.Builder().setShareState(CustomTabsIntent.SHARE_STATE_OFF).build().launchUrl(activity, signIn.authorizeUrl.toUri())
        } catch (_: ActivityNotFoundException) {
            problem = NO_BROWSER
            runeLog("sign-in found no browser")
            return
        }
        pending = signIn
        runeLog("sign-in started")
    }

    /** Whether [uri] is to the redirect's scheme, and so is for [finishSignIn] rather than a file to open. */
    fun isRedirect(uri: Uri): Boolean = uri.scheme.equals(redirectUri.substringBefore(':'), ignoreCase = true)

    /** Ends the sign-in in progress with [redirect], and redeems its code if it brings one for that sign-in. */
    fun finishSignIn(redirect: Uri) {
        val signIn = pending
        pending = null
        if (signIn == null) {
            runeLog("sign-in redirect with no sign-in in progress")
            if (!signedIn) problem = INTERRUPTED
            return
        }
        when (val answer = signIn.answer(redirect.toString())) {
            is SignInAnswer.Code -> redeem(signIn, answer)

            SignInAnswer.Declined -> {
                runeLog("sign-in declined")
                problem = DECLINED
            }

            is SignInAnswer.Refused -> {
                runeLog("sign-in refused (${answer.error ?: "no code"})")
                problem = REFUSED
            }

            SignInAnswer.NotThisSignIn -> {
                runeLog("sign-in redirect does not answer the sign-in in progress")
                problem = INTERRUPTED
            }
        }
    }

    /** Ends the sign-in in progress without a redirect, as when Back closes the Custom Tab, so that no later redirect answers it. */
    fun abandonSignIn() {
        if (pending == null) return
        pending = null
        runeLog("sign-in abandoned")
    }

    /** Forgets the tokens. Microsoft cannot revoke a refresh token on its own, so this deletes only Rune's copy. */
    fun signOut() {
        problem = null
        signedIn = false
        background.execute(tokens::signOut)
        runeLog("signed out")
    }

    private fun redeem(signIn: SignIn, code: SignInAnswer.Code) {
        signingIn = true
        background.execute {
            val result = signIn.redeem(code, tokens, Cancellation())
            main.post {
                signingIn = false
                problem = when (result) {
                    is GraphResult.Success -> null
                    GraphResult.SignInNeeded -> REFUSED
                    is GraphResult.Failed -> if (result.offline) OFFLINE else FAILED
                    else -> FAILED
                }
                // A failure's reason never holds a token (see GraphResult.Failed), and the other results hold nothing.
                runeLog(
                    when (result) {
                        is GraphResult.Success -> "signed in"
                        is GraphResult.Failed -> "sign-in failed: ${result.reason}"
                        else -> "sign-in failed: $result"
                    },
                )
            }
        }
    }

    companion object {
        /** Rune's app registration in Microsoft Entra: personal accounts only, as a public client, with no secret. */
        const val CLIENT_ID = "62b2198d-8960-4afc-8e1b-52bad14e2a5d"

        const val INTERRUPTED = "Sign-in was interrupted. Sign in again."
        const val DECLINED = "Sign-in was cancelled, so Rune is not signed in."
        const val REFUSED = "Microsoft did not accept the sign-in. Sign in again."
        const val OFFLINE = "Could not reach Microsoft, so Rune is not signed in."
        const val FAILED = "Sign-in failed, so Rune is not signed in."
        const val NO_BROWSER = "Signing in needs a browser, and none is installed."
    }
}
