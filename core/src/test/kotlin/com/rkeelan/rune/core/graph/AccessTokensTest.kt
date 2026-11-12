package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.eventually
import com.rkeelan.rune.core.returnsAtOnce
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A refresh token kept in memory, as the app keeps it in an encrypted file. */
open class MemoryStore(@Volatile var token: String? = null) : RefreshTokenStore {
    override fun load(): String? = token

    override fun save(token: String) {
        this.token = token
    }

    override fun wipe() {
        token = null
    }
}

/**
 * The access token renewed from the refresh token: each refresh keeps the refresh token that replaces it, a refusal wipes it,
 * calls that need a new token at once share one refresh, and sign-in's code is exchanged for the first tokens.
 */
class AccessTokensTest {
    private val fake = FakeGraph()
    private var now = 0L
    private val store = MemoryStore(fake.signIn())
    private val tokens = AccessTokens(fake.clientId, store, fake.endpoints, clock = { now })
    private val client = GraphClient(tokens, fake.endpoints)
    private val releases = ArrayList<CountDownLatch>()

    @After
    fun tearDown() {
        releases.forEach { it.countDown() }
        fake.close()
    }

    private fun release() = CountDownLatch(1).also(releases::add)

    private fun isToken(request: FakeGraph.Recorded) = request.path.endsWith("/token")

    @Test
    fun `a refresh keeps the refresh token that replaces the old one`() {
        val first = store.token!!
        assertTrue(client.root(Cancellation()) is GraphResult.Success)
        val second = store.token!!
        assertNotEquals(first, second)
        assertTrue(fake.isRefreshTokenValid(second))

        // The fake refuses a refresh token it has accepted once, so the next refresh works only with the one kept.
        fake.expireAccessTokens()
        assertTrue(client.root(Cancellation()) is GraphResult.Success)
        assertEquals(2, fake.tokenRequests.size)
        assertTrue(fake.isRefreshTokenValid(store.token!!))
    }

    @Test
    fun `the refresh asks for Rune's scope as Rune's app`() {
        client.root(Cancellation())
        val form = fake.tokenRequests.single().form
        assertEquals("refresh_token", form["grant_type"])
        assertEquals(fake.clientId, form["client_id"])
        assertEquals("Files.ReadWrite offline_access", form["scope"])
    }

    @Test
    fun `an access token serves until a few minutes before it expires`() {
        client.root(Cancellation())
        now += 50 * 60 * 1000L
        client.root(Cancellation())
        assertEquals(1, fake.tokenRequests.size)

        // Past 55 minutes of the hour it lasts, the next call refreshes it first, so Graph refuses none and no call is sent twice.
        now += 6 * 60 * 1000L
        client.root(Cancellation())
        assertEquals(2, fake.tokenRequests.size)
        assertEquals(3, fake.graphRequests.size)
    }

    @Test
    fun `a refresh refused with invalid_grant wipes the refresh token and needs sign-in`() {
        fake.refusal = "invalid_grant"
        assertEquals(GraphResult.SignInNeeded, client.root(Cancellation()))
        assertNull(store.token)

        // With no refresh token, the next call needs sign-in without asking the token endpoint.
        assertEquals(GraphResult.SignInNeeded, client.root(Cancellation()))
        assertEquals(1, fake.tokenRequests.size)
        assertTrue(fake.graphRequests.isEmpty())
    }

    @Test
    fun `a refresh refused with interaction_required is treated as invalid_grant`() {
        fake.refusal = "interaction_required"
        assertEquals(GraphResult.SignInNeeded, client.root(Cancellation()))
        assertNull(store.token)
    }

    @Test
    fun `a refresh that fails for another reason keeps the refresh token`() {
        val kept = store.token
        fake.fail(FakeGraph.Fault.Drop, matches = ::isToken)
        assertTrue(client.root(Cancellation()) is GraphResult.Failed)
        assertEquals(kept, store.token)

        fake.refusal = "invalid_request"
        val failed = client.root(Cancellation())
        assertTrue(failed is GraphResult.Failed && failed.status == 400)
        assertEquals(kept, store.token)
    }

    @Test
    fun `a refresh token that cannot be read fails the call, with one refresh and nothing of what the store said`() {
        val loads = AtomicInteger()
        val unreadable = object : RefreshTokenStore {
            override fun load(): String? {
                loads.incrementAndGet()
                throw IllegalStateException("Could not decrypt refresh-1")
            }

            override fun save(token: String) = Unit

            override fun wipe() = Unit
        }
        val client = GraphClient(AccessTokens(fake.clientId, unreadable, fake.endpoints), fake.endpoints)
        val result = returnsAtOnce("The call") { client.root(Cancellation()) }
        assertTrue(result is GraphResult.Failed)
        val reason = (result as GraphResult.Failed).reason
        assertTrue(reason.contains("IllegalStateException"))
        assertFalse(reason.contains("decrypt") || reason.contains("refresh-1"))
        assertEquals(1, loads.get())
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `calls that need a token at once share one refresh`() {
        val answer = release()
        fake.fail(FakeGraph.Fault.Stall(answer), matches = ::isToken)
        val results = arrayOfNulls<GraphResult<GraphItem>>(3)
        val callers = (0 until 3).map { i -> thread(isDaemon = true) { results[i] = client.root(Cancellation()) } }
        fake.awaitStall()
        answer.countDown()
        callers.forEach { it.join(5_000) }
        assertTrue(results.all { it is GraphResult.Success })
        assertEquals(1, fake.tokenRequests.size)
    }

    @Test
    fun `cancelling a call that waits for a refresh returns at once, and the refresh serves the next call`() {
        val answer = release()
        fake.fail(FakeGraph.Fault.Stall(answer), matches = ::isToken)
        val signedIn = store.token
        val cancel = Cancellation()
        var result: GraphResult<GraphItem>? = null
        val caller = thread(isDaemon = true) { result = client.root(cancel) }
        fake.awaitStall()
        returnsAtOnce("Cancel") { cancel.cancel() }
        caller.join(5_000)
        assertEquals(GraphResult.Cancelled, result)

        answer.countDown()
        eventually("the refresh to keep its token") { store.token != signedIn }
        assertTrue(fake.isRefreshTokenValid(store.token!!))
        assertTrue(client.root(Cancellation()) is GraphResult.Success)
        assertEquals(1, fake.tokenRequests.size)
    }

    @Test
    fun `signing out during a refresh keeps nothing the refresh brings`() {
        val answer = release()
        fake.fail(FakeGraph.Fault.Stall(answer), matches = ::isToken)
        var result: GraphResult<GraphItem>? = null
        val caller = thread(isDaemon = true) { result = client.root(Cancellation()) }
        fake.awaitStall()
        tokens.signOut()
        answer.countDown()
        caller.join(5_000)
        assertEquals(GraphResult.SignInNeeded, result)
        assertNull(store.token)
    }

    @Test
    fun `sign-in's code is exchanged with its verifier and redirect for tokens that are kept`() {
        store.token = null
        val code = fake.authorisationCode("verifier-1", "com.rkeelan.rune.dev://auth")
        assertEquals(GraphResult.Success(Unit), tokens.redeem(code, "verifier-1", "com.rkeelan.rune.dev://auth", Cancellation()))
        val form = fake.tokenRequests.single().form
        assertEquals("authorization_code", form["grant_type"])
        assertEquals(code, form["code"])
        assertEquals("verifier-1", form["code_verifier"])
        assertEquals("com.rkeelan.rune.dev://auth", form["redirect_uri"])
        assertEquals(fake.clientId, form["client_id"])
        assertTrue(fake.isRefreshTokenValid(store.token!!))

        // The access token it brought serves the next call, with no refresh.
        assertTrue(client.root(Cancellation()) is GraphResult.Success)
        assertEquals(1, fake.tokenRequests.size)
    }

    @Test
    fun `a code with the wrong verifier is refused, and nothing is kept`() {
        store.token = null
        val code = fake.authorisationCode("verifier-1", "com.rkeelan.rune.dev://auth")
        assertEquals(GraphResult.SignInNeeded, tokens.redeem(code, "verifier-2", "com.rkeelan.rune.dev://auth", Cancellation()))
        assertNull(store.token)
    }

    @Test
    fun `a sign-in whose refresh token cannot be kept fails, and leaves no access token in memory`() {
        val failing = object : RefreshTokenStore {
            @Volatile
            var token: String? = fake.signIn()

            @Volatile
            var failSaves = false

            override fun load(): String? = token

            override fun save(token: String) {
                if (failSaves) throw IllegalStateException("Could not encrypt $token")
                this.token = token
            }

            override fun wipe() {
                token = null
            }
        }
        val tokens = AccessTokens(fake.clientId, failing, fake.endpoints)
        val client = GraphClient(tokens, fake.endpoints)
        assertTrue(client.root(Cancellation()) is GraphResult.Success)
        val kept = failing.token

        failing.failSaves = true
        val code = fake.authorisationCode("v", "com.rkeelan.rune://auth")
        val result = tokens.redeem(code, "v", "com.rkeelan.rune://auth", Cancellation())
        assertTrue(result is GraphResult.Failed)
        val reason = (result as GraphResult.Failed).reason
        assertTrue(reason.contains("IllegalStateException"))
        assertFalse(reason.contains("encrypt") || reason.contains("refresh-"))
        assertEquals(kept, failing.token)

        // Neither the access token the sign-in brought nor the one held before it serves the next call, which refreshes with the
        // refresh token the store still holds.
        failing.failSaves = false
        assertTrue(client.root(Cancellation()) is GraphResult.Success)
        assertEquals(3, fake.tokenRequests.size)
        assertEquals("refresh_token", fake.tokenRequests.last().form["grant_type"])
        assertEquals(kept, fake.tokenRequests.last().form["refresh_token"])
    }

    @Test
    fun `a sign-in replaces the tokens a refresh in flight would have kept`() {
        // Saving takes a while, as the Keystore's encryption does, so the call whose refresh the sign-in ends tries again meanwhile.
        val store = object : MemoryStore(store.token) {
            override fun save(token: String) {
                Thread.sleep(50)
                super.save(token)
            }
        }
        val tokens = AccessTokens(fake.clientId, store, fake.endpoints)
        val client = GraphClient(tokens, fake.endpoints)
        val answer = release()
        fake.fail(FakeGraph.Fault.Stall(answer), matches = { isToken(it) && it.form["grant_type"] == "refresh_token" })
        var result: GraphResult<GraphItem>? = null
        val caller = thread(isDaemon = true) { result = client.root(Cancellation()) }
        fake.awaitStall()
        val code = fake.authorisationCode("v", "com.rkeelan.rune://auth")
        assertEquals(GraphResult.Success(Unit), tokens.redeem(code, "v", "com.rkeelan.rune://auth", Cancellation()))
        val signedIn = store.token
        answer.countDown()
        caller.join(5_000)
        assertTrue(result is GraphResult.Success)
        assertEquals(signedIn, store.token)
    }

    @Test
    fun `signing out wipes the refresh token and forgets the access token`() {
        client.root(Cancellation())
        tokens.signOut()
        assertNull(store.token)
        assertEquals(GraphResult.SignInNeeded, client.root(Cancellation()))
        assertEquals(1, fake.graphRequests.size)
    }
}
