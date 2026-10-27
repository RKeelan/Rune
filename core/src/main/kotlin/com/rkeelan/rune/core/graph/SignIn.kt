package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.graph.SignInAnswer.NotThisSignIn
import com.rkeelan.rune.core.graph.SignInAnswer.NotThisSignIn.Reason
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One sign-in to a personal Microsoft account, by OAuth's authorisation-code flow with PKCE (RFC 7636). The browser opens
 * [authorizeUrl], Microsoft's sign-in page, which ends by sending the browser to [redirectUri] with a code. [answer] checks that
 * redirect, and [redeem] exchanges its code for the first tokens.
 *
 * The sign-in's `state` and PKCE verifier are random, from [SecureRandom], and are held only by this object. The `state` goes out
 * in the authorise URL and must come back in the redirect, which shows that the redirect answers this sign-in rather than one
 * that another app made up. Only the verifier's challenge goes out with the authorise URL; the verifier itself goes only to the
 * token endpoint, with the code, so a code that another app intercepts is of no use to it. Nothing here logs the `state`, the
 * verifier, or the code.
 */
class SignIn private constructor(
    private val clientId: String,
    val redirectUri: String,
    private val endpoints: GraphEndpoints,
    private val state: String,
    private val verifier: String,
) {
    // Set once a redirect has answered this sign-in, so that the same redirect sent again is refused.
    private val answered = AtomicBoolean()

    /** Microsoft's sign-in page for this sign-in, which asks for Rune's scope and gives the verifier's S256 challenge. */
    val authorizeUrl: String
        get() {
            val query = query(
                "client_id" to clientId,
                "response_type" to "code",
                "redirect_uri" to redirectUri,
                "response_mode" to "query",
                "scope" to SCOPE,
                "state" to state,
                "code_challenge" to challenge(verifier),
                "code_challenge_method" to "S256",
            )
            return "${endpoints.authorize}?$query"
        }

    /**
     * What [redirect], the URI the browser was sent to, says of this sign-in. It answers this sign-in only if it is [redirectUri],
     * exactly or with a single `/` after it, as Microsoft sends it, followed by a query that holds this sign-in's `state` once and
     * no fragment, and only the first time it does. Otherwise it names the first check the redirect failed.
     */
    fun answer(redirect: String): SignInAnswer {
        val target = redirect.substringBefore('?')
        if (target != redirectUri && target != "$redirectUri/") return NotThisSignIn(Reason.NOT_THE_REDIRECT_URI)
        if ('#' in redirect) return NotThisSignIn(Reason.FRAGMENT)
        val parameters = HashMap<String, String>()
        for (pair in redirect.substringAfter('?', "").split('&')) {
            if (pair.isEmpty()) continue
            val name = decoded(pair.substringBefore('=')) ?: return NotThisSignIn(Reason.UNDECODABLE)
            val value = decoded(pair.substringAfter('=', "")) ?: return NotThisSignIn(Reason.UNDECODABLE)
            // A parameter named twice makes the query ambiguous.
            if (parameters.put(name, value) != null) return NotThisSignIn(Reason.NAMED_TWICE)
        }
        val returned = parameters["state"] ?: return NotThisSignIn(Reason.NO_STATE)
        if (!MessageDigest.isEqual(returned.toByteArray(), state.toByteArray())) return NotThisSignIn(Reason.STATE_DIFFERS)
        if (!answered.compareAndSet(false, true)) return NotThisSignIn(Reason.ALREADY_ANSWERED)
        val error = parameters["error"]
        val code = parameters["code"]
        return when {
            error == "access_denied" -> SignInAnswer.Declined
            error != null -> SignInAnswer.Refused(error.takeIf(ERROR_CODE::matches))
            code.isNullOrEmpty() -> SignInAnswer.Refused(null)
            else -> SignInAnswer.Code(code)
        }
    }

    /** Exchanges [code], from this sign-in's redirect, for the first tokens, which [tokens] keeps. */
    fun redeem(code: SignInAnswer.Code, tokens: AccessTokens, cancel: Cancellation): GraphResult<Unit> = tokens.redeem(code.code, verifier, redirectUri, cancel)

    companion object {
        // 32 bytes make a verifier of 43 characters, the fewest RFC 7636 allows; 16 bytes make a state no one can guess.
        private const val VERIFIER_BYTES = 32
        private const val STATE_BYTES = 16

        // The form of the error codes OAuth defines, such as invalid_request. Anything else in a redirect is not logged.
        private val ERROR_CODE = Regex("[a-z_]{1,64}")

        private val random = SecureRandom()

        /** A new sign-in for the app registered as [clientId], whose redirect URI is [redirectUri]. */
        fun start(clientId: String, redirectUri: String, endpoints: GraphEndpoints = GraphEndpoints()): SignIn =
            SignIn(clientId, redirectUri, endpoints, state = randomString(STATE_BYTES), verifier = randomString(VERIFIER_BYTES))

        /** RFC 7636's S256 challenge for [verifier]: the SHA-256 of its ASCII, in base64url without padding. */
        internal fun challenge(verifier: String): String = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        private fun randomString(bytes: Int): String = base64Url(ByteArray(bytes).also(random::nextBytes))

        private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        // URLEncoder writes a space as '+', which only a form reads as a space; %20 is one anywhere in a URL.
        private fun query(vararg parameters: Pair<String, String>): String =
            parameters.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")}" }

        private fun decoded(text: String): String? = try {
            URLDecoder.decode(text, Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** What a redirect says of a [SignIn]. */
sealed interface SignInAnswer {
    /** An authorisation code for the sign-in, which [SignIn.redeem] exchanges for tokens. It is a credential, so it never shows it. */
    class Code internal constructor(internal val code: String) : SignInAnswer {
        override fun toString() = "Code"
    }

    /** The user declined to sign in, or to let Rune reach their files (`access_denied`). */
    data object Declined : SignInAnswer

    /**
     * Microsoft ended the sign-in without an authorisation code. [error] is its error's code, or null if it gave none, or gave
     * one not in OAuth's form, which is not to be logged.
     */
    data class Refused(val error: String?) : SignInAnswer

    /**
     * The redirect does not answer the sign-in, for [reason]. Another app may have sent it, or it may answer an earlier sign-in.
     */
    data class NotThisSignIn(val reason: Reason) : SignInAnswer {
        /** The check the redirect failed, with [description] saying so for the log, in words that hold none of its values. */
        enum class Reason(val description: String) {
            NOT_THE_REDIRECT_URI("it is not to the redirect URI"),
            FRAGMENT("it has a fragment"),
            UNDECODABLE("its query cannot be decoded"),
            NAMED_TWICE("it names a parameter twice"),
            NO_STATE("it has no state"),
            STATE_DIFFERS("its state differs"),
            ALREADY_ANSWERED("the sign-in was already answered"),
        }
    }
}
