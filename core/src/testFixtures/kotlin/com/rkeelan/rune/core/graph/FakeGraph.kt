package com.rkeelan.rune.core.graph

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A fake of Microsoft Graph and of the `consumers` authority's sign-in, serving one personal drive held in memory at the same
 * paths as Microsoft's, from [origin]. It listens on [address], by default the loopback address and a free port, and accepts the
 * app registered as [clientId], with the redirect URIs in [redirectUris]. It gives its own address as its origin, in the URLs it
 * hands out, unless given [advertisedOrigin], since the emulator reaches the PC's loopback address at 10.0.2.2 (see
 * `FakeGraphServer.kt`).
 *
 * Its authorise endpoint serves a page with Sign in and Decline, rather than redirecting at once, because a browser may refuse
 * to hand a redirect to an app unless a tap led to it. Sign in issues a code bound to the request's S256 challenge, which the
 * token endpoint exchanges only with the verifier whose challenge it is.
 *
 * It answers as Graph's documentation says Graph does, and stricter where that catches more: a refresh token it has accepted
 * once is refused, so a client that keeps an old one fails. Its drive gives IDs as Graph has: item IDs start with the drive's ID
 * in upper case, and items name their drive by [givenDriveId], with its leading zero dropped (see [OneDriveKey]). It accepts a
 * drive ID in any of these forms.
 *
 * A file downloads from a pre-authenticated URL, which serves the file as it is when asked rather than the version the URL was
 * given for, the worst Graph's documentation allows, with an `ETag` for the version it serves, and at [downloadRate], as over a
 * slow network, if that is set. A `POST` to `/fake/download-rate?bytesPerSecond=<n>` sets it, so that a fake the emulator reaches
 * can be slowed from the PC. An item gives the URL, as `@microsoft.graph.downloadUrl`, only when asked for without `$select`, as
 * Graph does for a personal OneDrive even when the selection names it, and only while [itemGivesDownloadUrl]; the item's
 * `/content` redirects to one either way. A file uploads through a session, which commits it whole once the last fragment
 * arrives, and answers it [answerDelayMillis] later. Neither URL accepts an access token, as Graph warns an upload's may not. As a
 * personal OneDrive does, it refuses a session whose item gives `fileSize`, with 400 `invalidRequest` and no inner code, though
 * Graph's documentation offers `fileSize` for personal accounts alone, and it answers an `If-Match` that no longer matches with
 * 412 `notAllowed`. A `PATCH` of an item that gives its `name` renames it, which changes its `eTag`, and its `cTag` only
 * if [renameChangesCTag]. A `PUT` of a file's content by its folder's ID and its name creates it, or with `conflictBehavior=fail`
 * answers 409 `nameAlreadyExists` for a name the folder holds, whatever its case, and 404 `itemNotFound` for a folder deleted
 * ([delete]), as Graph's documentation says. A `POST` to a folder's `children` with a `folder` facet creates a folder, or answers
 * 409 `nameAlreadyExists` for a name the folder holds, whatever its case.
 *
 * So that a fake the emulator reaches can be changed from the PC, as another device might change the drive, a `POST` to
 * `/fake/write?path=<path>` replaces the content of the file at that path from the root, such as `Notes/Log.md`, with the
 * request's body, `/fake/delete?path=<path>` deletes it, or a folder with what it holds, and `/fake/answer-delay?millis=<n>` sets
 * [answerDelayMillis].
 *
 * A test can make the next requests that match fail, stall, or lose their answer (see [Fault] and [fail]), and reads what was
 * asked of it in [requests]. Its tokens are labels such as `access-1`, not credentials.
 */
class FakeGraph(
    address: InetSocketAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
    val clientId: String = "fake-client",
    private val advertisedOrigin: String? = null,
) : Closeable {
    /** The redirect URIs registered for the app, as they are for Rune's: each flavour's application ID as the scheme. */
    val redirectUris = setOf("com.rkeelan.rune://auth", "com.rkeelan.rune.dev://auth")

    /** The drive's ID as its item IDs start with it, and its 16 digits in lower case, as the key holds it. */
    val driveId = "0ABCDEF123456789"
    val normalDriveId = "0abcdef123456789"

    /** The drive's ID as Graph names it in an item's parent reference and in the drive's own ID. */
    val givenDriveId = "ABCDEF123456789"

    private val server: HttpServer = HttpServer.create(address, 0)

    val origin: String get() = advertisedOrigin ?: "http://${server.address.address.hostAddress}:${server.address.port}"
    val endpoints: GraphEndpoints get() = GraphEndpoints(origin, origin)

    /** The most items a page of a listing holds, whatever the client asks for. */
    @Volatile
    var pageSize = 200

    /** The origin the next page of a listing is said to be at, if not the fake's own. */
    @Volatile
    var nextLinkOrigin: String? = null

    /** The error each refresh is refused with, such as `invalid_grant`, or null to grant it. */
    @Volatile
    var refusal: String? = null

    /** How long an access token lasts, in seconds, as the token endpoint says. */
    @Volatile
    var expiresIn = 3599L

    /** Whether a download ignores `Range` and sends the whole file, as Graph's documentation allows. */
    @Volatile
    var ignoreRange = false

    /** Whether a file's item, asked for without `$select`, gives its download URL, as Graph's documentation says it does. */
    @Volatile
    var itemGivesDownloadUrl = true

    /** Whether each download URL gives an `ETag` of its own, rather than one for the version it serves. */
    @Volatile
    var etagPerUrl = false

    /** Whether a session checks its `If-Match` again when the last fragment commits it, as well as when it is created. */
    @Volatile
    var recheckIfMatchAtCommit = false

    /** How many bytes a second a download sends, as over a slow network, or 0 for as many as it can. */
    @Volatile
    var downloadRate = 0L

    /** How long the answer to an upload's last fragment is held once the file has been committed, as a slow answer might be. */
    @Volatile
    var answerDelayMillis = 0L

    /** Whether a file's item gives its `quickXorHash`, as Graph's documentation says every file in a personal OneDrive does. */
    @Volatile
    var givesHashes = true

    /** Whether a rename changes a file's `cTag`, as well as its `eTag`, which Graph's documentation leaves open. */
    @Volatile
    var renameChangesCTag = false

    /** Whether a file's item gives its `cTag`. */
    @Volatile
    var givesCTags = true

    class Recorded(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: ByteArray) {
        val form: Map<String, String> get() = parseQuery(body.decodeToString())

        fun header(name: String): String? = headers[name.lowercase()]
    }

    /** What has been asked of the fake, in order, while [recording]. */
    val requests: MutableList<Recorded> = Collections.synchronizedList(ArrayList())

    /** Whether [requests] records what is asked, which a fake that runs for long turns off, since it would keep every upload. */
    @Volatile
    var recording = true

    /** Told of each request as it arrives. */
    @Volatile
    var onRequest: (Recorded) -> Unit = {}

    val tokenRequests: List<Recorded> get() = synchronized(requests) { requests.filter { it.path == TOKEN_PATH } }
    val graphRequests: List<Recorded> get() = synchronized(requests) { requests.filter { it.path.startsWith("/v1.0/") } }

    sealed interface Fault {
        /** Answers [status], with [retryAfter] in `Retry-After` if given, and Graph's error with [code]. */
        class Status(val status: Int, val retryAfter: String? = null, val code: String = "fault") : Fault

        /** Answers only once [release] is counted down. */
        class Stall(val release: CountDownLatch) : Fault

        /** Answers its status and half its body, waits until [release] is counted down, and drops the connection. */
        class StallBody(val release: CountDownLatch) : Fault

        /** Does what the request asks and drops the connection without answering, so that the answer is lost. */
        data object LoseAnswer : Fault

        /** Does what the request asks, and answers [status] in place of its own answer, as a server in trouble might. */
        class StatusAfter(val status: Int) : Fault

        /** Drops the connection without doing what the request asks. */
        data object Drop : Fault

        /** Does [action], as another device might meanwhile, and drops the connection without doing what the request asks. */
        class DropAfter(val action: () -> Unit) : Fault

        /** Answers its status and the first [bytes] of its body, and drops the connection, at once or once [release] is counted down. */
        class Cut(val bytes: Int, val release: CountDownLatch? = null) : Fault

        /**
         * Answers its status and its body followed by [extra] more bytes, without giving the body's length, as an answer for a file
         * that grew while it was sent might.
         */
        class Overrun(val extra: Int) : Fault
    }

    private class Pending(val matches: (Recorded) -> Boolean, var times: Int, val fault: Fault)

    private val faults = ArrayList<Pending>()
    private val stalledLatch = CountDownLatch(1)

    /** Makes the next [times] requests that [matches] meet [fault]. */
    fun fail(fault: Fault, times: Int = 1, matches: (Recorded) -> Boolean = { true }) {
        synchronized(faults) { faults += Pending(matches, times, fault) }
    }

    /** Waits for a request to stall, and fails if none does. */
    fun awaitStall() = check(stalledLatch.await(5, TimeUnit.SECONDS)) { "No request stalled" }

    // The drive and the tokens, guarded by lock.
    private val lock = Any()

    class Item(
        val id: String,
        var name: String,
        var parentId: String?,
        val isFolder: Boolean,
        var content: ByteArray,
        var version: Int,
        var modified: Instant,
    ) {
        /** How many times it has been renamed, which changes its `eTag` but not its `cTag`. */
        var renames = 0
    }

    private val items = LinkedHashMap<String, Item>()
    private var nextId = 0
    private var clock = Instant.parse("2026-10-25T12:00:00Z")
    private val accessTokens = HashSet<String>()
    private val refreshTokens = HashSet<String>()

    // Each code's S256 challenge and redirect URI.
    private val codes = HashMap<String, Pair<String, String>>()
    private var issued = 0
    private val downloads = HashMap<String, String>()

    private class Session(val itemId: String, val ifMatch: String?) {
        val received = ByteArrayOutputStream()
        var total = -1L
    }

    private val sessions = HashMap<String, Session>()

    val rootId: String

    init {
        rootId = add(null, "root", isFolder = true, content = ByteArray(0)).id
        server.executor = Executors.newCachedThreadPool { runnable -> Thread(runnable, "fake-graph").apply { isDaemon = true } }
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    private val closed = AtomicBoolean()

    override fun close() {
        if (closed.compareAndSet(false, true)) server.stop(0)
    }

    val root: ItemRef get() = ItemRef(givenDriveId, rootId)

    fun addFolder(parent: String, name: String): String = add(parent, name, isFolder = true, content = ByteArray(0)).id

    fun addFile(parent: String, name: String, content: ByteArray): String = add(parent, name, isFolder = false, content = content).id

    fun item(id: String): Item? = synchronized(lock) { items[id] }

    fun childNames(folder: String): List<String> = synchronized(lock) { items.values.filter { it.parentId == folder }.map { it.name } }

    /** A refresh token the token endpoint accepts, as a sign-in leaves. */
    fun signIn(): String = synchronized(lock) { "refresh-${++issued}".also(refreshTokens::add) }

    /** An authorisation code, as sign-in's redirect brings, that the token endpoint exchanges with [verifier] and [redirectUri]. */
    fun authorisationCode(verifier: String, redirectUri: String): String = authorisationCodeFor(s256(verifier), redirectUri)

    /**
     * An authorisation code issued for a sign-in that gave [challenge] as its S256 code challenge, as Microsoft's authorise endpoint
     * issues one, which the token endpoint exchanges with the verifier whose challenge it is and with [redirectUri].
     */
    fun authorisationCodeFor(challenge: String, redirectUri: String): String =
        synchronized(lock) { "code-${++issued}".also { codes[it] = challenge to redirectUri } }

    fun isRefreshTokenValid(token: String): Boolean = synchronized(lock) { token in refreshTokens }

    /** Makes every access token issued so far expire, so that Graph answers 401 to each. */
    fun expireAccessTokens() = synchronized(lock) { accessTokens.clear() }

    /** Replaces the file's content, as another device might, which gives it a new `cTag`. */
    fun write(id: String, content: ByteArray) {
        synchronized(lock) {
            items.getValue(id).apply {
                this.content = content
                version++
                modified = tick()
            }
        }
    }

    /** Moves the item into the folder [to], as another device might, which keeps its ID and its `cTag`. */
    fun move(id: String, to: String) {
        synchronized(lock) {
            items.getValue(id).apply {
                parentId = to
                modified = tick()
            }
        }
    }

    /**
     * Deletes the item, and for a folder everything in it, as deleting it in OneDrive moves it to the recycle bin, after which
     * Graph answers 404 `itemNotFound` to any request that names it or anything in it by ID: a fetch, a listing, an upload
     * session, or a file created in it.
     */
    fun delete(id: String) {
        synchronized(lock) {
            val doomed = ArrayDeque(listOf(id))
            while (doomed.isNotEmpty()) {
                val next = doomed.removeFirst()
                items.remove(next)
                items.values.filter { it.parentId == next }.mapTo(doomed) { it.id }
            }
        }
    }

    /** The item at [path], its names from the root separated by `/`, such as `Notes/Log.md`, or the root for an empty path. */
    fun itemAt(path: String): Item? = synchronized(lock) {
        path.split('/').filter { it.isNotEmpty() }.fold(items[rootId]) { folder, name ->
            folder?.let { parent -> items.values.firstOrNull { it.parentId == parent.id && it.name == name } }
        }
    }

    /** Makes every upload session expire, discarding what each received. */
    fun expireSessions() = synchronized(lock) { sessions.clear() }

    /** The upload sessions that are neither committed, deleted, nor expired. */
    val openSessions: Int get() = synchronized(lock) { sessions.size }

    /** The file's `cTag` as it is now. */
    fun cTagOf(id: String): String = synchronized(lock) { "\"c:{$id},${items.getValue(id).version}\"" }

    /** The quickXorHash of what the file holds. */
    fun hashOf(id: String): String = QuickXorHash().apply { update(item(id)!!.content) }.base64()

    private fun add(parent: String?, name: String, isFolder: Boolean, content: ByteArray): Item = synchronized(lock) {
        val id = "$driveId!s${(nextId++).toString(16).padStart(32, '0')}"
        Item(id, name, parent, isFolder, content, version = 1, modified = tick()).also { items[id] = it }
    }

    private fun tick(): Instant = clock.also { clock = clock.plusSeconds(1) }

    /** An answer to send, whose body is sent at [downloadRate] if it is [paced], as a download's is. */
    private class Answer(
        val status: Int,
        val body: ByteArray = ByteArray(0),
        val headers: Map<String, String> = emptyMap(),
        val contentType: String = "application/json",
        val paced: Boolean = false,
    )

    private fun handle(exchange: HttpExchange) {
        try {
            val recorded = Recorded(
                exchange.requestMethod,
                exchange.requestURI.rawPath,
                parseQuery(exchange.requestURI.rawQuery.orEmpty()),
                exchange.requestHeaders.entries.associate { (name, values) -> name.lowercase() to values.first() },
                exchange.requestBody.readAllBytes(),
            )
            if (recording) requests += recorded
            onRequest(recorded)
            val fault = takeFault(recorded)
            when (fault) {
                is Fault.Drop -> return exchange.close()

                is Fault.DropAfter -> {
                    fault.action()
                    return exchange.close()
                }

                is Fault.Status -> return respond(exchange, statusAnswer(fault))

                is Fault.Stall -> {
                    stalledLatch.countDown()
                    fault.release.await()
                }

                else -> Unit
            }
            val answer = route(recorded)
            when (fault) {
                is Fault.LoseAnswer -> exchange.close()

                is Fault.StatusAfter -> respond(exchange, Answer(fault.status, graphError("fault")))

                is Fault.StallBody -> {
                    exchange.sendResponseHeaders(answer.status, answer.body.size.toLong())
                    exchange.responseBody.write(answer.body, 0, answer.body.size / 2)
                    exchange.responseBody.flush()
                    stalledLatch.countDown()
                    fault.release.await()
                    exchange.close()
                }

                is Fault.Cut -> {
                    answer.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
                    exchange.sendResponseHeaders(answer.status, answer.body.size.toLong())
                    exchange.responseBody.write(answer.body, 0, minOf(fault.bytes, answer.body.size))
                    exchange.responseBody.flush()
                    fault.release?.let {
                        stalledLatch.countDown()
                        it.await()
                    }
                    exchange.close()
                }

                is Fault.Overrun -> {
                    answer.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
                    // A length of 0 sends the body in chunks, without Content-Length.
                    exchange.sendResponseHeaders(answer.status, 0)
                    exchange.responseBody.use { out ->
                        out.write(answer.body)
                        out.write(ByteArray(fault.extra) { 'x'.code.toByte() })
                    }
                }

                else -> respond(exchange, answer)
            }
        } catch (_: Exception) {
            exchange.close()
        }
    }

    private fun takeFault(recorded: Recorded): Fault? = synchronized(faults) {
        val pending = faults.firstOrNull { it.times > 0 && it.matches(recorded) } ?: return null
        pending.times--
        pending.fault
    }

    private fun respond(exchange: HttpExchange, answer: Answer) {
        answer.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
        if (answer.body.isNotEmpty()) exchange.responseHeaders.add("Content-Type", answer.contentType)
        exchange.sendResponseHeaders(answer.status, if (answer.body.isEmpty()) -1 else answer.body.size.toLong())
        exchange.responseBody.use { out ->
            if (!answer.paced) return@use out.write(answer.body)
            // A tenth of a second's bytes at a time, at the rate as it is then, so that a change to it takes effect at once.
            var sent = 0
            while (sent < answer.body.size) {
                val rate = downloadRate
                val n = if (rate > 0) minOf(answer.body.size - sent, maxOf(1L, rate / 10).toInt()) else answer.body.size - sent
                if (rate > 0) Thread.sleep(n * 1000L / rate)
                out.write(answer.body, sent, n)
                out.flush()
                sent += n
            }
        }
    }

    private fun statusAnswer(fault: Fault.Status): Answer =
        Answer(fault.status, graphError(fault.code), fault.retryAfter?.let { mapOf("Retry-After" to it) } ?: emptyMap())

    private fun route(request: Recorded): Answer {
        if (request.path == TOKEN_PATH && request.method == "POST") return token(request.form)
        if (request.path.startsWith("/fake/") && request.method == "POST") return control(request)
        if (request.method == "GET") {
            when (request.path) {
                AUTHORIZE_PATH -> return authorize(request.query)
                "$AUTHORIZE_PATH/approve" -> return approve(request.query)
                "$AUTHORIZE_PATH/decline" -> return decline(request.query)
            }
        }
        // A pre-authenticated URL takes no access token.
        if (request.path.startsWith("/download/") || request.path.startsWith("/upload/")) {
            if (request.header("Authorization") != null) return Answer(401, graphError("unauthenticated"))
            if (request.path.startsWith("/download/")) return download(request)
            return uploadSession(request).also { if (answerDelayMillis > 0 && isLastFragment(request)) Thread.sleep(answerDelayMillis) }
        }
        if (!request.path.startsWith("/v1.0/")) return Answer(404, graphError("itemNotFound"))
        val token = request.header("Authorization")?.removePrefix("Bearer ")
        if (synchronized(lock) { token !in accessTokens }) return Answer(401, graphError("InvalidAuthenticationToken"), mapOf("WWW-Authenticate" to "Bearer"))
        val path = request.path.removePrefix("/v1.0")
        CREATE.matchEntire(path)?.let { match ->
            val (drive, parent, name) = match.destructured
            if (request.method != "PUT") return Answer(405)
            return create(drive, decode(parent), decode(name), request)
        }
        SESSION.matchEntire(path)?.let { match ->
            val (drive, id) = match.destructured
            if (request.method != "POST") return Answer(405)
            return createSession(drive, decode(id), request)
        }
        CONTENT.matchEntire(path)?.let { match ->
            val (drive, id) = match.destructured
            return when (request.method) {
                "GET" -> contentRedirect(drive, decode(id))
                "PUT" -> replace(drive, decode(id), request)
                else -> Answer(405)
            }
        }
        CHILDREN.matchEntire(path)?.let { match ->
            val (drive, id) = match.destructured
            return when (request.method) {
                "GET" -> children(drive, decode(id), request.query)
                "POST" -> createFolder(drive, decode(id), request)
                else -> Answer(405)
            }
        }
        ITEM.matchEntire(path)?.let { match ->
            val (drive, id) = match.destructured
            if (request.method == "PATCH") return rename(drive, decode(id), request)
            val item = itemIn(drive, decode(id)) ?: return Answer(404, graphError("itemNotFound"))
            return json(200, itemJson(item, withDownloadUrl = "\$select" !in request.query))
        }
        return when (path) {
            "/me/drive" -> json(200, buildJsonObject { put("id", givenDriveId) })
            "/me/drive/root" -> json(200, itemJson(item(rootId)!!))
            else -> Answer(404, graphError("itemNotFound"))
        }
    }

    /** What the PC asks of a fake the emulator reaches, at `/fake/` (see the class's description). */
    private fun control(request: Recorded): Answer {
        val bad = Answer(400, graphError("invalidRequest"))
        when (request.path) {
            "/fake/download-rate" -> downloadRate = request.query["bytesPerSecond"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return bad

            "/fake/answer-delay" -> answerDelayMillis = request.query["millis"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return bad

            "/fake/write" -> {
                val item = request.query["path"]?.let(::itemAt)?.takeIf { !it.isFolder } ?: return Answer(404, graphError("itemNotFound"))
                write(item.id, request.body)
            }

            "/fake/delete" -> {
                val item = request.query["path"]?.let(::itemAt)?.takeIf { it.id != rootId } ?: return Answer(404, graphError("itemNotFound"))
                delete(item.id)
            }

            else -> return Answer(404, graphError("itemNotFound"))
        }
        return Answer(204)
    }

    /** Whether [request] is a fragment that completes its file, which commits it. */
    private fun isLastFragment(request: Recorded): Boolean {
        if (request.method != "PUT") return false
        val range = FRAGMENT_RANGE.matchEntire(request.header("Content-Range").orEmpty()) ?: return false
        val (_, last, total) = range.destructured.toList().map(String::toLong)
        return last + 1 == total
    }

    /** The redirect a file's `/content` answers a download with, to a pre-authenticated URL. */
    private fun contentRedirect(drive: String, id: String): Answer {
        val item = itemIn(drive, id) ?: return Answer(404, graphError("itemNotFound"))
        if (item.isFolder) return Answer(400, graphError("invalidRequest"))
        return Answer(302, headers = mapOf("Location" to downloadUrlOf(item)))
    }

    /** A fresh pre-authenticated URL for [item]'s content. */
    private fun downloadUrlOf(item: Item): String = synchronized(lock) { "$origin/download/" + "d${++issued}".also { downloads[it] = item.id } }

    private fun itemIn(drive: String, id: String): Item? = if (OneDriveKey.driveId(decode(drive)) != normalDriveId) null else item(id)

    private fun children(drive: String, id: String, query: Map<String, String>): Answer {
        val folder = itemIn(drive, id) ?: return Answer(404, graphError("itemNotFound"))
        val all = synchronized(lock) { items.values.filter { it.parentId == folder.id } }
        val size = minOf(query["\$top"]?.toIntOrNull() ?: 200, pageSize)
        val start = query["\$skiptoken"]?.toIntOrNull() ?: 0
        val page = all.drop(start).take(size)
        return json(
            200,
            buildJsonObject {
                put("value", JsonArray(page.map { itemJson(it, withDownloadUrl = "\$select" !in query) }))
                if (start + size < all.size) {
                    val rest = query.filterKeys { it != "\$skiptoken" }.entries.joinToString("&") { (k, v) -> "$k=$v" }
                    put("@odata.nextLink", "${nextLinkOrigin ?: origin}/v1.0/drives/$drive/items/$id/children?$rest&\$skiptoken=${start + size}")
                }
            },
        )
    }

    private fun create(drive: String, parentId: String, name: String, request: Recorded): Answer {
        val parent = itemIn(drive, parentId) ?: return Answer(404, graphError("itemNotFound"))
        // Graph's default for a PUT is to replace an item of the same name.
        val behaviour = request.query["@microsoft.graph.conflictBehavior"] ?: "replace"
        val item = synchronized(lock) {
            val existing = items.values.firstOrNull { it.parentId == parent.id && it.name.equals(name, ignoreCase = true) }
            when {
                existing == null -> add(parent.id, name, isFolder = false, content = request.body)

                behaviour == "fail" -> return Answer(409, graphError("nameAlreadyExists"))

                behaviour == "replace" && !existing.isFolder -> existing.apply {
                    content = request.body
                    version++
                    modified = tick()
                }

                else -> return Answer(409, graphError("nameAlreadyExists"))
            }
        }
        return json(201, itemJson(item))
    }

    /**
     * Creates a folder, as a `POST` to a folder's `children` whose body gives a `name` and a `folder` facet does, unless the folder
     * holds an item of that name, whatever its case, which with `conflictBehavior` `fail`, which it takes as the default, Graph
     * refuses with 409 `nameAlreadyExists`. A name that is empty or holds a character OneDrive refuses is refused with 400
     * `invalidRequest`, and a folder deleted ([delete]) gives 404 `itemNotFound`.
     */
    private fun createFolder(drive: String, parentId: String, request: Recorded): Answer {
        val body =
            try {
                Json.parseToJsonElement(request.body.decodeToString()) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: return Answer(400, graphError("invalidRequest"))
        val name = (body["name"] as? JsonPrimitive)?.content
        if (name.isNullOrEmpty() || name.any { it in FORBIDDEN } || body["folder"] !is JsonObject) return Answer(400, graphError("invalidRequest"))
        val behaviour = (body["@microsoft.graph.conflictBehavior"] as? JsonPrimitive)?.content ?: "fail"
        val item = synchronized(lock) {
            val parent = itemIn(drive, parentId)?.takeIf { it.isFolder } ?: return Answer(404, graphError("itemNotFound"))
            val taken = items.values.any { it.parentId == parent.id && it.name.equals(name, ignoreCase = true) }
            if (taken && behaviour == "fail") return Answer(409, graphError("nameAlreadyExists"))
            if (taken) return Answer(400, graphError("invalidRequest"))
            add(parent.id, name, isFolder = true, content = ByteArray(0))
        }
        return json(201, itemJson(item))
    }

    /** Whether [ifMatch], if given, is the item's `cTag` or its `eTag`, either of which `If-Match` takes. */
    private fun matches(item: Item, ifMatch: String?) = ifMatch == null || ifMatch == cTagOf(item.id) || ifMatch == eTagOf(item)

    private fun eTagOf(item: Item) = "\"{${item.id}},${item.version}.${item.renames}\""

    /**
     * Renames an item, as a `PATCH` whose body gives only `name` does, unless its folder holds another item of that name, whatever
     * its case, which Graph refuses with 409 `nameAlreadyExists`. Renaming changes the item's `eTag` and last-modified time, and
     * leaves its `cTag`, which follows its content, unless [renameChangesCTag].
     */
    private fun rename(drive: String, id: String, request: Recorded): Answer {
        val name =
            try {
                ((Json.parseToJsonElement(request.body.decodeToString()) as? JsonObject)?.get("name") as? JsonPrimitive)?.content
            } catch (_: SerializationException) {
                null
            }
        if (name.isNullOrEmpty() || name.any { it in FORBIDDEN }) return Answer(400, graphError("invalidRequest"))
        val item = synchronized(lock) {
            val item = itemIn(drive, id) ?: return Answer(404, graphError("itemNotFound"))
            if (!matches(item, request.header("If-Match"))) return preconditionFailed()
            if (items.values.any { it.parentId == item.parentId && it.id != item.id && it.name.equals(name, ignoreCase = true) }) {
                return Answer(409, graphError("nameAlreadyExists"))
            }
            item.apply {
                this.name = name
                renames++
                if (renameChangesCTag) version++
                modified = tick()
            }
        }
        return json(200, itemJson(item))
    }

    /** Graph's answer to an `If-Match` that no longer matches the item. */
    private fun preconditionFailed() = Answer(412, graphError("notAllowed", "ETag does not match current item's value"))

    /** Whether [request] creates a session whose item gives a `fileSize`. */
    private fun givesFileSize(request: Recorded): Boolean = try {
        ((Json.parseToJsonElement(request.body.decodeToString()) as? JsonObject)?.get("item") as? JsonObject)?.containsKey("fileSize") == true
    } catch (_: SerializationException) {
        false
    }

    /** A simple upload of an existing file's content, as an empty file is saved. */
    private fun replace(drive: String, id: String, request: Recorded): Answer {
        val item = synchronized(lock) {
            val item = itemIn(drive, id) ?: return Answer(404, graphError("itemNotFound"))
            if (!matches(item, request.header("If-Match"))) return preconditionFailed()
            item.apply {
                content = request.body
                version++
                modified = tick()
            }
        }
        return json(200, itemJson(item))
    }

    private fun createSession(drive: String, id: String, request: Recorded): Answer = synchronized(lock) {
        val item = itemIn(drive, id) ?: return Answer(404, graphError("itemNotFound"))
        if (givesFileSize(request)) return Answer(400, graphError("invalidRequest", "Invalid request"))
        val ifMatch = request.header("If-Match")
        if (!matches(item, ifMatch)) return preconditionFailed()
        val session = "s${++issued}"
        sessions[session] = Session(item.id, ifMatch)
        json(
            200,
            buildJsonObject {
                put("uploadUrl", "$origin/upload/$session")
                put("expirationDateTime", clock.plusSeconds(3600).toString())
                put("nextExpectedRanges", JsonArray(listOf(JsonPrimitive("0-"))))
            },
        )
    }

    private fun expecting(session: Session) = buildJsonObject {
        put("expirationDateTime", clock.plusSeconds(3600).toString())
        put("nextExpectedRanges", JsonArray(listOf(JsonPrimitive("${session.received.size()}-"))))
    }

    private fun uploadSession(request: Recorded): Answer = synchronized(lock) {
        val id = request.path.removePrefix("/upload/")
        val session = sessions[id] ?: return Answer(404, graphError("itemNotFound"))
        when (request.method) {
            "GET" -> return json(200, expecting(session))

            "DELETE" -> {
                sessions.remove(id)
                return Answer(204)
            }

            "PUT" -> Unit

            else -> return Answer(405)
        }
        val range = FRAGMENT_RANGE.matchEntire(request.header("Content-Range").orEmpty()) ?: return Answer(400, graphError("invalidRange"))
        val (first, last, total) = range.destructured.toList().map(String::toLong)
        val received = session.received.size().toLong()
        if (session.total >= 0 && session.total != total) return Answer(400, graphError("invalidRange"))
        if (first < received) return Answer(416, graphError("rangeAlreadyReceived"))
        if (first > received || last - first + 1 != request.body.size.toLong()) return Answer(400, graphError("invalidRange"))
        if (last + 1 < total && request.body.size % (320 * 1024) != 0) return Answer(400, graphError("fragmentSizeNotMultiple"))
        session.total = total
        session.received.write(request.body)
        if (session.received.size() < total) return json(202, expecting(session))
        sessions.remove(id)
        val item = items[session.itemId] ?: return Answer(404, graphError("itemNotFound"))
        if (recheckIfMatchAtCommit && !matches(item, session.ifMatch)) return preconditionFailed()
        item.content = session.received.toByteArray()
        item.version++
        item.modified = tick()
        json(201, itemJson(item))
    }

    private fun download(request: Recorded): Answer {
        val token = request.path.removePrefix("/download/")
        val item = synchronized(lock) { downloads[token]?.let { items[it] } } ?: return Answer(401, graphError("unauthenticated"))
        val (content, etag) = synchronized(lock) { item.content to "\"${if (etagPerUrl) token else item.id}.${item.version}\"" }
        val start = request.header("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toLongOrNull()
        if (start == null || ignoreRange) return Answer(200, content, mapOf("ETag" to etag), "application/octet-stream", paced = true)
        if (start >= content.size) return Answer(416)
        val headers = mapOf("Content-Range" to "bytes $start-${content.size - 1}/${content.size}", "ETag" to etag)
        return Answer(206, content.copyOfRange(start.toInt(), content.size), headers, "application/octet-stream", paced = true)
    }

    /**
     * The sign-in page for an authorise request, or an error. As at Microsoft's, a request whose app or redirect URI is not
     * registered gets an error page, since its redirect URI cannot be trusted, and any other mistake is sent to the redirect URI
     * as an error.
     */
    private fun authorize(query: Map<String, String>): Answer {
        refusal(query)?.let { return it }
        // Each button sends the request on again, from fields that hold its parameters.
        val fields = query.entries.joinToString("") { (name, value) -> "<input type='hidden' name='${html(name)}' value='${html(value)}'>" }
        val page = """
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Fake OneDrive</title>
            <style>body{font:18px sans-serif;margin:2em}button{font-size:1.2em;padding:.8em;margin:.5em 0;width:100%}</style>
            </head><body>
            <h1>Fake OneDrive</h1>
            <p>Signs in to the fake drive. Nothing here is Microsoft's.</p>
            <form action="$AUTHORIZE_PATH/approve" method="get">$fields<button>Sign in</button></form>
            <form action="$AUTHORIZE_PATH/decline" method="get">$fields<button>Decline</button></form>
            </body></html>
        """.trimIndent()
        return Answer(200, page.toByteArray(), contentType = "text/html; charset=utf-8")
    }

    /** Sign in on the page: a code bound to the request's challenge and redirect URI, sent to the redirect URI. */
    private fun approve(query: Map<String, String>): Answer {
        refusal(query)?.let { return it }
        val redirectUri = query.getValue("redirect_uri")
        return redirect(redirectUri, query, "code" to authorisationCodeFor(query.getValue("code_challenge"), redirectUri))
    }

    /** Decline on the page, which Microsoft answers with `access_denied`. */
    private fun decline(query: Map<String, String>): Answer {
        refusal(query)?.let { return it }
        return redirect(query.getValue("redirect_uri"), query, "error" to "access_denied")
    }

    /** Why the fake will not sign in for [query], as an error page or a redirect with an error, or null if it will. */
    private fun refusal(query: Map<String, String>): Answer? {
        if (query["client_id"] != clientId) return errorPage("unauthorized_client: the app is not registered")
        val redirectUri = query["redirect_uri"]
        if (redirectUri == null || redirectUri !in redirectUris) return errorPage("invalid_request: the redirect_uri is not registered for the app")
        val scope = query["scope"].orEmpty().split(' ')
        val valid = query["response_type"] == "code" && query["code_challenge_method"] == "S256" &&
            query["code_challenge"].orEmpty().matches(CHALLENGE) && "Files.ReadWrite" in scope && "offline_access" in scope
        return if (valid) null else redirect(redirectUri, query, "error" to "invalid_request")
    }

    /** Sends the browser to [redirectUri] with [parameters] and the request's `state`. */
    private fun redirect(redirectUri: String, query: Map<String, String>, vararg parameters: Pair<String, String>): Answer {
        val all = parameters.toList() + listOfNotNull(query["state"]?.let { "state" to it })
        // Microsoft adds a '/' after the redirect URI's host, as in com.rkeelan.rune.dev://auth/?code=…, and so does the fake.
        val location = "$redirectUri/?" + all.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        return Answer(302, headers = mapOf("Location" to location))
    }

    private fun errorPage(message: String) =
        Answer(400, "<!doctype html><title>Sign-in error</title><p>${html(message)}</p>".toByteArray(), contentType = "text/html; charset=utf-8")

    private fun token(form: Map<String, String>): Answer = synchronized(lock) {
        if (form["client_id"] != clientId) return tokenError(401, "invalid_client")
        when (form["grant_type"]) {
            "refresh_token" -> {
                val presented = form["refresh_token"]
                refusal?.let { return tokenError(400, it) }
                if (presented == null || !refreshTokens.remove(presented)) return tokenError(400, "invalid_grant")
            }

            "authorization_code" -> {
                val expected = codes.remove(form["code"]) ?: return tokenError(400, "invalid_grant")
                val verifier = form["code_verifier"] ?: return tokenError(400, "invalid_grant")
                if (expected != (s256(verifier) to form["redirect_uri"])) return tokenError(400, "invalid_grant")
            }

            else -> return tokenError(400, "unsupported_grant_type")
        }
        val access = "access-${++issued}".also(accessTokens::add)
        val offline = form["scope"].orEmpty().split(' ').contains("offline_access")
        json(
            200,
            buildJsonObject {
                put("token_type", "Bearer")
                put("expires_in", expiresIn)
                put("scope", form["scope"].orEmpty())
                put("access_token", access)
                if (offline) put("refresh_token", "refresh-${++issued}".also(refreshTokens::add))
            },
        )
    }

    /** The item as Graph gives it, with its download URL if it is a file and [withDownloadUrl], unless [itemGivesDownloadUrl] is off. */
    private fun itemJson(item: Item, withDownloadUrl: Boolean = true): JsonObject = buildJsonObject {
        put("id", item.id)
        put("name", item.name)
        put("size", item.content.size)
        put("lastModifiedDateTime", item.modified.toString())
        put("eTag", eTagOf(item))
        if (!item.isFolder && givesCTags) put("cTag", "\"c:{${item.id}},${item.version}\"")
        putJsonObject("parentReference") {
            put("driveId", givenDriveId)
            put("driveType", "personal")
            item.parentId?.let { put("id", it) }
        }
        if (item.isFolder) {
            putJsonObject("folder") { put("childCount", synchronized(lock) { items.values.count { it.parentId == item.id } }) }
        } else {
            putJsonObject("file") {
                put("mimeType", "text/plain")
                if (givesHashes) putJsonObject("hashes") { put("quickXorHash", QuickXorHash().apply { update(item.content) }.base64()) }
            }
            if (withDownloadUrl && itemGivesDownloadUrl) put("@microsoft.graph.downloadUrl", downloadUrlOf(item))
        }
    }

    private fun json(status: Int, body: JsonObject) = Answer(status, body.toString().toByteArray())

    private fun tokenError(status: Int, error: String) = json(status, buildJsonObject { put("error", error) })

    private companion object {
        const val TOKEN_PATH = "/consumers/oauth2/v2.0/token"
        const val AUTHORIZE_PATH = "/consumers/oauth2/v2.0/authorize"

        /** An S256 challenge: a SHA-256 in base64url, without padding. */
        val CHALLENGE = Regex("[A-Za-z0-9_-]{43}")

        /** The characters OneDrive refuses in a name. */
        const val FORBIDDEN = "\\/:*?\"<>|"

        val CREATE = Regex("/drives/([^/]+)/items/([^/:]+):/([^/]+):/content")
        val SESSION = Regex("/drives/([^/]+)/items/([^/:]+)/createUploadSession")
        val CONTENT = Regex("/drives/([^/]+)/items/([^/:]+)/content")
        val FRAGMENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
        val CHILDREN = Regex("/drives/([^/]+)/items/([^/:]+)/children")
        val ITEM = Regex("/drives/([^/]+)/items/([^/:]+)")

        fun graphError(code: String, message: String = "The fake says $code"): ByteArray = buildJsonObject {
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }.toString().toByteArray()

        /** RFC 7636's S256 challenge for [verifier], worked out here rather than by the code under test. */
        fun s256(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        /** [text] escaped for HTML, in text or in an attribute in either kind of quotes. */
        fun html(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

        /** Percent-decodes [s], in which `+` is a plus, as it is in a path. */
        fun decode(s: String): String = URLDecoder.decode(s.replace("+", "%2B"), Charsets.UTF_8)

        fun parseQuery(query: String): Map<String, String> = query.split('&').filter { it.isNotEmpty() }.associate { pair ->
            val name = pair.substringBefore('=')
            URLDecoder.decode(name, Charsets.UTF_8) to URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8)
        }
    }
}
