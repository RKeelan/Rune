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
import com.rkeelan.rune.core.graph.GraphItem
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.core.graph.SignIn
import com.rkeelan.rune.core.graph.SignInAnswer
import com.rkeelan.rune.core.graph.TokenKey
import com.rkeelan.rune.runeLog
import java.io.File
import java.util.concurrent.Executor

/**
 * Rune's sign-in to OneDrive: the tokens Graph's calls carry, with the refresh token kept in [tokenFile] encrypted under [key],
 * and the sign-in in progress, if any, and the folder listings the picker keeps, in [kept], beside the token. Its state is read on
 * the main thread, and Settings and the picker show it.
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
    /** The single thread that reads and writes the kept listings. */
    files: Executor = background,
    /** Where folders are listed, which may wait on the network for as long as the call's timeouts allow. */
    private val calls: Executor = background,
) {
    private val store: EncryptedTokenFile = EncryptedTokenFile(tokenFile, key) { held -> main.post { signedIn = held } }

    val tokens = AccessTokens(CLIENT_ID, store, endpoints)
    val graph = GraphClient(tokens, endpoints)

    /** The folder listings the picker keeps, and the last folder entered, in the directory that holds the refresh token. */
    val kept = KeptListings(checkNotNull(tokenFile.parentFile), files, main)

    /** Whether a refresh token is kept. It stops being kept when Microsoft refuses it or it cannot be decrypted, as well as on Sign out. */
    var signedIn: Boolean by mutableStateOf(store.exists)
        private set

    /**
     * Whether the sign-in has gone other than by Sign out, as when Microsoft refused it, so that the picker still shows the listings
     * it kept and asks to sign in again.
     */
    val expired: Boolean get() = !signedIn && kept.holdsListings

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

            is SignInAnswer.NotThisSignIn -> {
                // The reason's words hold none of the redirect's values.
                runeLog("sign-in redirect does not answer the sign-in in progress: ${answer.reason.description}")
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

    /**
     * Forgets the tokens, and deletes the listings the picker kept. Microsoft cannot revoke a refresh token on its own, so this
     * deletes only Rune's copy.
     */
    fun signOut() {
        problem = null
        signedIn = false
        background.execute(tokens::signOut)
        kept.clear()
        runeLog("signed out")
    }

    /**
     * Lists [folder] on the listing threads, and tells [done], on the main thread, what came of it: what the folder holds, in the
     * order Graph gave it. The root is found first, since its ID is not known until Graph gives it. Whatever the call throws is
     * caught there and reported as a failure, so that nothing escapes the thread.
     */
    fun list(folder: FolderStep, cancel: Cancellation, done: (GraphResult<List<GraphItem>>) -> Unit) {
        calls.execute {
            val started = System.nanoTime()
            val result = try {
                listNow(folder, cancel)
            } catch (e: Exception) {
                // Only the class: a message could quote a URL.
                GraphResult.Failed(e.javaClass.simpleName)
            }
            val millis = (System.nanoTime() - started) / 1_000_000
            // A failure's reason never holds a token or a pre-authenticated URL (see GraphResult.Failed).
            runeLog(
                when (result) {
                    is GraphResult.Success -> "listed ${folder.name}: ${result.value.size} items in $millis ms"
                    is GraphResult.Failed -> "listing ${folder.name} failed after $millis ms: ${result.reason}${if (result.offline) " (offline)" else ""}"
                    else -> "listing ${folder.name} after $millis ms: $result"
                },
            )
            main.post { done(result) }
        }
    }

    /**
     * Creates an empty file called [name] in [folder] on the listing threads, unless the folder holds an item of that name, and
     * tells [done], on the main thread, what came of it: the file, or [GraphResult.Conflict] for a name taken. Whatever the call
     * throws is caught there and reported as a failure, as for [list].
     */
    fun create(folder: FolderStep, name: String, cancel: Cancellation, done: (GraphResult<GraphItem>) -> Unit) {
        calls.execute {
            val started = System.nanoTime()
            val result = try {
                createNow(folder, name, cancel)
            } catch (e: Exception) {
                // Only the class: a message could quote a URL.
                GraphResult.Failed(e.javaClass.simpleName)
            }
            val millis = (System.nanoTime() - started) / 1_000_000
            // A failure's reason never holds a token or a pre-authenticated URL (see GraphResult.Failed).
            runeLog(
                when (result) {
                    is GraphResult.Success -> "created $name in ${folder.name} in $millis ms"

                    is GraphResult.Failed -> {
                        val offline = if (result.offline) " (offline)" else ""
                        "creating $name in ${folder.name} failed after $millis ms: ${result.reason}$offline"
                    }

                    else -> "creating $name in ${folder.name} after $millis ms: $result"
                },
            )
            main.post { done(result) }
        }
    }

    private fun createNow(folder: FolderStep, name: String, cancel: Cancellation): GraphResult<GraphItem> {
        folder.ref?.let { return graph.createEmptyFile(it, name, cancel) }
        val root = graph.root(cancel)
        return if (root is GraphResult.Success) graph.createEmptyFile(root.value.ref, name, cancel) else root
    }

    // Every result but Success holds no value, so any other the root call gives is the listing's.
    @Suppress("UNCHECKED_CAST")
    private fun listNow(folder: FolderStep, cancel: Cancellation): GraphResult<List<GraphItem>> {
        folder.ref?.let { return graph.children(it, cancel) }
        val root = graph.root(cancel)
        return if (root is GraphResult.Success) graph.children(root.value.ref, cancel) else root as GraphResult<List<GraphItem>>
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
