package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.graph.SignInAnswer.NotThisSignIn
import com.rkeelan.rune.core.graph.SignInAnswer.NotThisSignIn.Reason
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

/**
 * A sign-in's authorise URL, the redirect that answers it, and the code it redeems: the `state` checked, the PKCE verifier sent
 * only as its challenge and then to the token endpoint, and the redirect matched exactly, or with the `/` Microsoft adds after its
 * host. A redirect refused names the check it failed.
 */
class SignInTest {
    private val fake = FakeGraph()
    private val tokens = AccessTokens(fake.clientId, MemoryStore(), fake.endpoints)
    private val signIn = SignIn.start(fake.clientId, REDIRECT, fake.endpoints)
    private val authorize = parseUrl(signIn.authorizeUrl)
    private val state = authorize.query.getValue("state")

    @After
    fun tearDown() = fake.close()

    private fun redirect(query: String) = "$REDIRECT?$query"

    @Test
    fun `the S256 challenge is RFC 7636's for its example verifier`() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", SignIn.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test
    fun `the authorise URL asks the consumers authority for a code for Rune's scope, with an S256 challenge`() {
        assertEquals("${fake.origin}/consumers/oauth2/v2.0/authorize", authorize.base)
        val query = authorize.query
        assertEquals(fake.clientId, query["client_id"])
        assertEquals("code", query["response_type"])
        assertEquals(REDIRECT, query["redirect_uri"])
        assertEquals("query", query["response_mode"])
        assertEquals("Files.ReadWrite offline_access", query["scope"])
        assertEquals("S256", query["code_challenge_method"])
        assertTrue(query.getValue("code_challenge").matches(BASE64URL_43))
        assertTrue(state.matches(Regex("[A-Za-z0-9_-]{22}")))
        assertEquals(8, query.size)
        assertFalse("a space is %20, which any part of a URL reads as one", signIn.authorizeUrl.contains('+'))
    }

    @Test
    fun `each sign-in has a state and a verifier of its own`() {
        val urls = (1..100).map { parseUrl(SignIn.start(fake.clientId, REDIRECT, fake.endpoints).authorizeUrl).query }
        assertEquals(100, urls.map { it["state"] }.toSet().size)
        assertEquals(100, urls.map { it["code_challenge"] }.toSet().size)
    }

    @Test
    fun `the redirect's code redeems with the verifier whose challenge the authorise URL gave, which it never held`() {
        val code = fake.authorisationCodeFor(authorize.query.getValue("code_challenge"), REDIRECT)
        val answer = signIn.answer(redirect("code=$code&state=$state"))
        assertTrue(answer is SignInAnswer.Code)
        assertEquals(GraphResult.Success(Unit), signIn.redeem(answer as SignInAnswer.Code, tokens, Cancellation()))

        val form = fake.tokenRequests.single().form
        val verifier = form.getValue("code_verifier")
        assertTrue(verifier.matches(BASE64URL_43))
        assertEquals(REDIRECT, form["redirect_uri"])
        assertEquals(code, form["code"])
        assertFalse(signIn.authorizeUrl.contains(verifier))
    }

    @Test
    fun `Microsoft's redirect, with a slash after the host, answers the sign-in, and its code redeems with the redirect URI`() {
        val code = fake.authorisationCodeFor(authorize.query.getValue("code_challenge"), REDIRECT)
        val answer = signIn.answer("$REDIRECT/?code=$code&state=$state")
        assertTrue(answer is SignInAnswer.Code)
        assertEquals(GraphResult.Success(Unit), signIn.redeem(answer as SignInAnswer.Code, tokens, Cancellation()))
        assertEquals(REDIRECT, fake.tokenRequests.single().form["redirect_uri"])
    }

    @Test
    fun `a redirect without the sign-in's state does not answer it, and leaves it to the one that does`() {
        val other = parseUrl(SignIn.start(fake.clientId, REDIRECT, fake.endpoints).authorizeUrl).query.getValue("state")
        val refused = mapOf(
            redirect("code=c&state=$other") to Reason.STATE_DIFFERS,
            redirect("code=c") to Reason.NO_STATE,
            redirect("code=c&state=") to Reason.STATE_DIFFERS,
            redirect("code=c&state=${state.dropLast(1)}") to Reason.STATE_DIFFERS,
            redirect("code=c&state=${state}x") to Reason.STATE_DIFFERS,
            redirect("code=c&state=$state&state=$state") to Reason.NAMED_TWICE,
            redirect("code=c&state=$other&state=$state") to Reason.NAMED_TWICE,
            redirect("code=c&code=d&state=$state") to Reason.NAMED_TWICE,
            redirect("error=access_denied&state=$other") to Reason.STATE_DIFFERS,
            "$REDIRECT/?code=c&state=$other" to Reason.STATE_DIFFERS,
            "$REDIRECT/?code=c" to Reason.NO_STATE,
            "$REDIRECT/?code=c&state=$state&state=$state" to Reason.NAMED_TWICE,
            REDIRECT to Reason.NO_STATE,
            "$REDIRECT/" to Reason.NO_STATE,
        )
        for ((uri, reason) in refused) assertEquals(uri, NotThisSignIn(reason), signIn.answer(uri))
        assertTrue(signIn.answer(redirect("code=c&state=$state")) is SignInAnswer.Code)
    }

    @Test
    fun `a redirect to any URI but the redirect URI, exactly or with a single slash after it, does not answer the sign-in`() {
        val query = "code=c&state=$state"
        val refused = listOf(
            "com.rkeelan.rune://auth?$query",
            "com.rkeelan.rune://auth/?$query",
            "com.rkeelan.rune.dev.evil://auth?$query",
            "COM.RKEELAN.RUNE.DEV://auth?$query",
            "COM.RKEELAN.RUNE.DEV://auth/?$query",
            "com.rkeelan.rune.dev://AUTH?$query",
            "com.rkeelan.rune.dev://AUTH/?$query",
            "com.rkeelan.rune.dev://auth2?$query",
            "com.rkeelan.rune.dev://authx?$query",
            "com.rkeelan.rune.dev://authx/?$query",
            "com.rkeelan.rune.dev://auth//?$query",
            "com.rkeelan.rune.dev://auth/x?$query",
            "com.rkeelan.rune.dev://auth/more?$query",
            "com.rkeelan.rune.dev://auth/.?$query",
            "com.rkeelan.rune.dev://auth%2F?$query",
            "com.rkeelan.rune.dev://auth:80?$query",
            "com.rkeelan.rune.dev://auth:80/?$query",
            "com.rkeelan.rune.dev://someone@auth?$query",
            "com.rkeelan.rune.dev://someone@auth/?$query",
            "com.rkeelan.rune.dev://%61uth?$query",
            "com.rkeelan.rune.dev:/auth/?$query",
            "https://auth?$query",
            "https://auth/?$query",
            "$REDIRECT#?$query",
            "$REDIRECT/#?$query",
            "",
        )
        for (uri in refused) assertEquals(uri, NotThisSignIn(Reason.NOT_THE_REDIRECT_URI), signIn.answer(uri))
        assertTrue(signIn.answer("$REDIRECT/?$query") is SignInAnswer.Code)
    }

    @Test
    fun `a redirect with a fragment does not answer the sign-in`() {
        val query = "code=c&state=$state"
        for (uri in listOf("$REDIRECT?$query#more", "$REDIRECT?$query#", "$REDIRECT/?$query#more", "$REDIRECT/?$query#")) {
            assertEquals(uri, NotThisSignIn(Reason.FRAGMENT), signIn.answer(uri))
        }
        assertTrue(signIn.answer(redirect(query)) is SignInAnswer.Code)
    }

    @Test
    fun `a query that cannot be decoded does not answer the sign-in`() {
        assertEquals(NotThisSignIn(Reason.UNDECODABLE), signIn.answer(redirect("code=%zz&state=$state")))
        assertEquals(NotThisSignIn(Reason.UNDECODABLE), signIn.answer(redirect("code=c&state=$state&%=x")))
    }

    @Test
    fun `the sign-in is answered once, so the same redirect sent again is refused, with or without the slash`() {
        val uri = redirect("code=c&state=$state")
        assertTrue(signIn.answer(uri) is SignInAnswer.Code)
        assertEquals(NotThisSignIn(Reason.ALREADY_ANSWERED), signIn.answer(uri))
        assertEquals(NotThisSignIn(Reason.ALREADY_ANSWERED), signIn.answer("$REDIRECT/?code=c&state=$state"))
    }

    @Test
    fun `access_denied is a decline, and any other error a refusal that names its code only if OAuth's form`() {
        assertEquals(SignInAnswer.Declined, SignIn.start(fake.clientId, REDIRECT).answerWith("error=access_denied&error_description=No"))
        assertEquals(SignInAnswer.Refused("invalid_request"), SignIn.start(fake.clientId, REDIRECT).answerWith("error=invalid_request"))
        assertEquals(SignInAnswer.Refused(null), SignIn.start(fake.clientId, REDIRECT).answerWith("error=%3Cb%3Ecode-1%3C%2Fb%3E"))
        assertEquals(SignInAnswer.Refused(null), SignIn.start(fake.clientId, REDIRECT).answerWith(""))
        assertEquals(SignInAnswer.Refused(null), SignIn.start(fake.clientId, REDIRECT).answerWith("code="))
        // An error with a code is still an error.
        assertEquals(SignInAnswer.Refused("server_error"), SignIn.start(fake.clientId, REDIRECT).answerWith("code=c&error=server_error"))
    }

    @Test
    fun `a code never shows itself`() {
        val answer = signIn.answer(redirect("code=code-secret&state=$state"))
        assertEquals("Code", answer.toString())
    }

    /** The answer to a redirect with this sign-in's state and [query]. */
    private fun SignIn.answerWith(query: String): SignInAnswer {
        val state = parseUrl(authorizeUrl).query.getValue("state")
        return answer(redirect(if (query.isEmpty()) "state=$state" else "$query&state=$state"))
    }

    private class ParsedUrl(val base: String, val query: Map<String, String>)

    private fun parseUrl(url: String): ParsedUrl {
        val query = url.substringAfter('?').split('&').associate { pair ->
            URLDecoder.decode(pair.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(pair.substringAfter('='), Charsets.UTF_8)
        }
        return ParsedUrl(url.substringBefore('?'), query)
    }

    private companion object {
        const val REDIRECT = "com.rkeelan.rune.dev://auth"
        val BASE64URL_43 = Regex("[A-Za-z0-9_-]{43}")
    }
}
