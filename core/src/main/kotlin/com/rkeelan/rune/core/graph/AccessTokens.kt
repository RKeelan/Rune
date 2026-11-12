package com.rkeelan.rune.core.graph

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Where the refresh token is kept between runs of the app. It is a credential: nothing may log it or send it anywhere else. */
interface RefreshTokenStore {
    fun load(): String?

    fun save(token: String)

    fun wipe()
}

/**
 * The access token Graph's calls carry, held only in memory, and the refresh token in [store] that renews it, from the
 * `consumers` authority's token endpoint. A refresh replaces the refresh token, since the endpoint issues a new one each time
 * and the old one should be discarded. A refresh refused with `invalid_grant` or `interaction_required`, because the sign-in
 * has expired or been revoked, wipes the refresh token, and the call that needed it returns [GraphResult.SignInNeeded].
 *
 * Calls that need a new access token at once share one refresh. It runs on a thread of its own, so that cancelling the call
 * that started it neither ends it nor waits for it.
 */
class AccessTokens(
    private val clientId: String,
    private val store: RefreshTokenStore,
    private val endpoints: GraphEndpoints = GraphEndpoints(),
    timeouts: GraphTimeouts = GraphTimeouts(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val http = Http(timeouts, clock)

    // Guards the fields below. Held only briefly, and never across a request or a read or write of the store.
    private val lock = Any()
    private var access: String? = null
    private var expiresAt = 0L
    private var refreshing: Refresh? = null

    // Counts sign-ins and sign-outs, so that a refresh that finishes after one of them keeps nothing it was given.
    private var generation = 0

    // Orders writes to the store, and a refresh's read of it, so that a refresh that finishes after a sign-in or a sign-out
    // cannot undo it, and one that begins while a sign-in saves sends nothing.
    private val storeLock = Any()

    private class Refresh(val generation: Int) {
        val cancel = Cancellation()
        val done = CountDownLatch(1)

        // Set before done is counted down: the new access token, or why there is none. Neither means start again.
        @Volatile
        var token: String? = null

        @Volatile
        var failure: IOException? = null
    }

    /**
     * Exchanges the authorisation [code] from sign-in's redirect, with the PKCE [codeVerifier] and the [redirectUri] that asked
     * for it, for the first tokens, and keeps them. It forgets the access token it held, and keeps the new one only once the
     * store has saved the refresh token, so a store that fails leaves no access token in memory, and the next call goes by what
     * the store holds.
     */
    fun redeem(code: String, codeVerifier: String, redirectUri: String, cancel: Cancellation): GraphResult<Unit> = graphResult {
        val form = mapOf(
            "client_id" to clientId,
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "code_verifier" to codeVerifier,
            "scope" to SCOPE,
        )
        val granted = request(form, cancel)
        val refreshToken = granted.refreshToken ?: throw UnreadableAnswerException("The sign-in gave no refresh token")
        synchronized(storeLock) {
            forget()
            try {
                store.save(refreshToken)
            } catch (e: Exception) {
                throw asIOException(e, "Could not keep the sign-in")
            }
            // A call that found no access token while the store saved may have begun a refresh, which must keep nothing over this.
            synchronized(lock) {
                supersede()
                access = granted.accessToken
                expiresAt = expiry(granted)
            }
        }
        GraphResult.Success(Unit)
    }

    /** Forgets the access token and wipes the refresh token. */
    fun signOut() {
        synchronized(storeLock) {
            forget()
            store.wipe()
        }
    }

    /** Forgets the access token, and ends any refresh in flight, which then keeps nothing it is given. */
    private fun forget() {
        synchronized(lock) {
            supersede()
            access = null
        }
    }

    /** Ends any refresh in flight, which then keeps nothing it is given. Called holding [lock]. */
    private fun supersede() {
        generation++
        refreshing?.cancel?.cancel()
        refreshing = null
    }

    /**
     * An access token that has not expired and is not [stale], the one Graph has just refused. It refreshes it first if need be,
     * and throws [SignInNeededException] if the sign-in has expired or been revoked, or there is none.
     */
    internal fun token(cancel: Cancellation, stale: String? = null): String {
        cancel.check()
        while (true) {
            val refresh: Refresh
            synchronized(lock) {
                val current = access
                if (current != null && current != stale && clock() < expiresAt) return current
                refresh = refreshing ?: Refresh(generation).also { started ->
                    refreshing = started
                    thread(name = "graph-refresh", isDaemon = true) { runRefresh(started) }
                }
            }
            cancel.await(refresh.done)
            refresh.token?.let { return it }
            refresh.failure?.let { throw it }
        }
    }

    private fun runRefresh(refresh: Refresh) {
        try {
            refresh.token = refreshed(refresh)
        } catch (e: Exception) {
            if (!superseded(refresh)) refresh.failure = asIOException(e, "Could not refresh the sign-in")
        } finally {
            synchronized(lock) {
                if (refreshing === refresh) refreshing = null
            }
            refresh.done.countDown()
        }
    }

    /** A new access token, kept with the refresh token that came with it, or null if a sign-in or sign-out overtook the refresh. */
    private fun refreshed(refresh: Refresh): String? {
        val refreshToken = synchronized(storeLock) {
            if (superseded(refresh)) return null
            store.load()
        } ?: throw SignInNeededException()
        val form = mapOf("client_id" to clientId, "grant_type" to "refresh_token", "refresh_token" to refreshToken, "scope" to SCOPE)
        val granted = try {
            request(form, refresh.cancel)
        } catch (e: SignInNeededException) {
            synchronized(storeLock) {
                if (!superseded(refresh)) {
                    synchronized(lock) { access = null }
                    store.wipe()
                }
            }
            throw e
        }
        synchronized(storeLock) {
            if (superseded(refresh)) return null
            granted.refreshToken?.let(store::save)
            synchronized(lock) {
                access = granted.accessToken
                expiresAt = expiry(granted)
            }
        }
        return granted.accessToken
    }

    /**
     * [e] as an IOException, which [graphResult] reports. The store can throw anything, such as the Keystore's
     * GeneralSecurityException, and its message could quote what it was given, so of anything else only the class is kept.
     */
    private fun asIOException(e: Exception, what: String): IOException = e as? IOException ?: IOException("$what: ${e.javaClass.simpleName}")

    private fun superseded(refresh: Refresh): Boolean = synchronized(lock) { generation != refresh.generation }

    /** When to refresh an access token, a few minutes before it expires, so that a call seldom meets a 401. */
    private fun expiry(granted: WireTokens): Long = clock() + granted.expiresIn * 1000 - EXPIRY_MARGIN_MILLIS

    /** Asks the token endpoint for tokens with [form]. */
    private fun request(form: Map<String, String>, cancel: Cancellation): WireTokens {
        val body = form.entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }.toByteArray()
        val headers = mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json")
        val response = http.sendThrottled("POST", endpoints.token, headers, RequestBody.of(body), cancel)
        if (response.isSuccess) return decode<WireTokens>(response.body)
        val error = errorCode(response.body)
        if (response.status in 400..401 && (error == "invalid_grant" || error == "interaction_required")) throw SignInNeededException()
        throw StatusException(response.status, error)
    }

    private companion object {
        const val EXPIRY_MARGIN_MILLIS = 5 * 60 * 1000L
    }
}

/** What Rune asks for: its user's files, to read and write, and a refresh token, to keep reaching them. */
internal const val SCOPE = "Files.ReadWrite offline_access"

@Serializable
internal class WireTokens(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long = 3600,
)
