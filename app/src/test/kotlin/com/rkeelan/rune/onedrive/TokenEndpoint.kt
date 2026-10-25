package com.rkeelan.rune.onedrive

import com.rkeelan.rune.REDIRECT
import com.rkeelan.rune.core.graph.GraphEndpoints
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The `consumers` token endpoint, faked on the loopback address, with Graph refusing every access token, so that a call to Graph
 * makes the client refresh. It issues tokens labelled `access-1`, `refresh-2`, and so on, and records each request's form in
 * [forms] and each token it issues in [issued], for a test to look for in the log.
 */
class TokenEndpoint : Closeable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    val endpoints: GraphEndpoints get() = "http://127.0.0.1:${server.address.port}".let { GraphEndpoints(it, it) }

    /** Each authorisation code the endpoint accepts, with the S256 challenge of the verifier that must come with it. */
    private val codes = ConcurrentHashMap<String, String>()
    private val codesIssued = AtomicInteger()

    /** Whether each refresh is refused with `invalid_grant`, as for a sign-in that has expired or been revoked. */
    @Volatile
    var refuseRefresh = false

    val forms = CopyOnWriteArrayList<Map<String, String>>()
    val issued = CopyOnWriteArrayList<String>()

    init {
        server.createContext("/") { exchange -> exchange.use { answer(it) } }
        server.start()
    }

    override fun close() = server.stop(0)

    /**
     * An authorisation code that the endpoint exchanges for tokens with the verifier whose S256 challenge is [challenge], and with
     * the dev flavour's redirect URI.
     */
    fun issueCode(challenge: String): String = "code-${codesIssued.incrementAndGet()}".also { codes[it] = challenge }

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        if (path.startsWith("/v1.0/")) return respond(exchange, 401, """{"error":{"code":"InvalidAuthenticationToken"}}""")
        if (path != "/consumers/oauth2/v2.0/token") return respond(exchange, 404, "{}")
        val form = exchange.requestBody.readAllBytes().decodeToString().split('&').associate { pair ->
            URLDecoder.decode(pair.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(pair.substringAfter('='), Charsets.UTF_8)
        }
        forms += form
        val granted = when (form["grant_type"]) {
            "authorization_code" -> codes.remove(form["code"]) == s256(form["code_verifier"].orEmpty()) && form["redirect_uri"] == REDIRECT
            "refresh_token" -> !refuseRefresh && form["refresh_token"] in issued
            else -> false
        }
        if (!granted) return respond(exchange, 400, """{"error":"invalid_grant"}""")
        val access = "access-${issued.size + 1}".also(issued::add)
        val refresh = "refresh-${issued.size + 1}".also(issued::add)
        respond(exchange, 200, """{"token_type":"Bearer","expires_in":3599,"access_token":"$access","refresh_token":"$refresh"}""")
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    companion object {
        /** RFC 7636's S256 challenge for [verifier]. */
        fun s256(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    }
}
