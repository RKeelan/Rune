package com.rkeelan.rune.core.graph

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/**
 * The fake's sign-in page, which the dev flavour signs in through on the emulator: Sign in redirects with a code bound to the
 * challenge, Decline with `access_denied`, and a request it cannot trust with a redirect gets an error page instead.
 */
class FakeAuthorizeTest {
    private val fake = FakeGraph()
    private val tokens = AccessTokens(fake.clientId, MemoryStore(), fake.endpoints)

    @After
    fun tearDown() = fake.close()

    private class Answer(val status: Int, val location: String?, val body: String)

    private fun get(url: String): Answer {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        val status = connection.responseCode
        val body = (if (status >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes().decodeToString() }
        return Answer(status, connection.getHeaderField("Location"), body.orEmpty())
    }

    /** Submits the page's form whose button says [button], as a browser does, from the fields the page gave it. */
    private fun submit(page: String, button: String): Answer {
        val form = Regex("<form action=\"([^\"]+)\" method=\"get\">(.*?)<button>$button</button></form>").find(page)!!
        val fields = Regex("<input type='hidden' name='([^']*)' value='([^']*)'>").findAll(form.groupValues[2]).map { field ->
            val (name, value) = field.destructured
            "${encode(unescape(name))}=${encode(unescape(value))}"
        }
        return get("${fake.origin}${form.groupValues[1]}?${fields.joinToString("&")}")
    }

    private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8)

    private fun unescape(text: String) = text.replace("&#39;", "'").replace("&quot;", "\"").replace("&gt;", ">").replace("&lt;", "<").replace("&amp;", "&")

    @Test
    fun `Sign in on the page redirects with a code that redeems with the sign-in's verifier`() {
        val signIn = SignIn.start(fake.clientId, REDIRECT, fake.endpoints)
        val page = get(signIn.authorizeUrl)
        assertEquals(200, page.status)
        val signedIn = submit(page.body, "Sign in")
        assertEquals(302, signedIn.status)
        assertTrue(signedIn.location!!.startsWith("$REDIRECT/?code="))

        val answer = signIn.answer(signedIn.location)
        assertTrue(answer is SignInAnswer.Code)
        assertEquals(GraphResult.Success(Unit), signIn.redeem(answer as SignInAnswer.Code, tokens, Cancellation()))
        assertTrue(GraphClient(tokens, fake.endpoints).root(Cancellation()) is GraphResult.Success)
    }

    @Test
    fun `a code from the page redeems with no other verifier`() {
        val signIn = SignIn.start(fake.clientId, REDIRECT, fake.endpoints)
        val location = submit(get(signIn.authorizeUrl).body, "Sign in").location!!
        val code = location.substringAfter("code=").substringBefore('&')
        assertEquals(GraphResult.SignInNeeded, tokens.redeem(code, "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk", REDIRECT, Cancellation()))
    }

    @Test
    fun `Decline on the page redirects with access_denied`() {
        val signIn = SignIn.start(fake.clientId, REDIRECT, fake.endpoints)
        val declined = submit(get(signIn.authorizeUrl).body, "Decline")
        assertEquals(302, declined.status)
        assertEquals(SignInAnswer.Declined, signIn.answer(declined.location!!))
    }

    @Test
    fun `an unregistered app or redirect URI gets an error page, and no redirect`() {
        for (signIn in listOf(
            SignIn.start("another-app", REDIRECT, fake.endpoints),
            SignIn.start(fake.clientId, "com.rkeelan.rune.other://auth", fake.endpoints),
        )) {
            val answer = get(signIn.authorizeUrl)
            assertEquals(400, answer.status)
            assertNull(answer.location)
        }
    }

    @Test
    fun `a request without an S256 challenge is sent back with invalid_request`() {
        val signIn = SignIn.start(fake.clientId, REDIRECT, fake.endpoints)
        val answer = get(signIn.authorizeUrl.replace("code_challenge_method=S256", "code_challenge_method=plain"))
        assertEquals(302, answer.status)
        assertEquals(SignInAnswer.Refused("invalid_request"), signIn.answer(answer.location!!))
    }

    private companion object {
        const val REDIRECT = "com.rkeelan.rune.dev://auth"
    }
}
