package com.rkeelan.rune.core.graph

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Path

/**
 * Where Graph and the sign-in's authorise and token endpoints are: Microsoft's, or a fake Graph server, which uses the same
 * paths as Microsoft's from an origin of its own.
 */
class GraphEndpoints(val graph: String = "https://graph.microsoft.com", val login: String = "https://login.microsoftonline.com") {
    internal val api: String get() = "$graph/v1.0"
    internal val authorize: String get() = "$login/consumers/oauth2/v2.0/authorize"
    internal val token: String get() = "$login/consumers/oauth2/v2.0/token"
}

/**
 * Microsoft Graph's calls for a personal OneDrive, made on the calling thread, each ended by its [Cancellation]. Each call
 * carries an access token from [tokens]; an access token Graph refuses with 401 is refreshed and the call sent once more. A 429
 * or a 503 is sent again once the wait its `Retry-After` asks for has passed. [log] takes a line for the app's log about a
 * failure a call tries again after, which holds no token or pre-authenticated URL.
 */
class GraphClient(
    private val tokens: AccessTokens,
    private val endpoints: GraphEndpoints = GraphEndpoints(),
    timeouts: GraphTimeouts = GraphTimeouts(),
    internal val log: (String) -> Unit = {},
) {
    internal val http = Http(timeouts)

    /** The drive's root folder. */
    fun root(cancel: Cancellation): GraphResult<GraphItem> = graphResult {
        val root = decode<WireItem>(call("GET", "${endpoints.api}/me/drive/root?\$select=$ITEM_FIELDS", cancel).body)
        val driveId = root.parentReference?.driveId ?: decode<WireDrive>(call("GET", "${endpoints.api}/me/drive?\$select=id", cancel).body).id
        GraphResult.Success(root.toItem(driveId))
    }

    /** The item [ref] names, as it is now. */
    fun item(ref: ItemRef, cancel: Cancellation): GraphResult<GraphItem> = graphResult {
        GraphResult.Success(decode<WireItem>(call("GET", "${itemUrl(ref)}?\$select=$ITEM_FIELDS", cancel).body).toItem(ref.driveId))
    }

    /** What the folder [folder] holds, in the order Graph gives it, from every page of Graph's listing. */
    fun children(folder: ItemRef, cancel: Cancellation): GraphResult<List<GraphItem>> = graphResult {
        val items = ArrayList<GraphItem>()
        var url: String? = "${itemUrl(folder)}/children?\$select=$ITEM_FIELDS&\$top=$PAGE_SIZE"
        while (url != null) {
            val page = decode<WirePage>(call("GET", url, cancel).body)
            page.value.mapTo(items) { it.toItem(folder.driveId) }
            // The access token goes only to Graph, so a page Graph says is elsewhere is not fetched.
            url = page.nextLink?.also { if (!isOnGraph(it)) throw UnreadableAnswerException("Graph's next page is not on Graph") }
        }
        GraphResult.Success(items)
    }

    /**
     * Creates an empty file called [name] in [folder], or returns [GraphResult.Conflict] if the folder already holds an item of
     * that name, which it leaves as it is. `conflictBehavior` is in the URL, as the driveItem resource's documentation asks; the
     * default for this `PUT` is to replace the file.
     */
    fun createEmptyFile(folder: ItemRef, name: String, cancel: Cancellation): GraphResult<GraphItem> = graphResult {
        val url = "${itemUrl(folder)}:/${encodeSegment(name)}:/content?@microsoft.graph.conflictBehavior=fail"
        GraphResult.Success(decode<WireItem>(call("PUT", url, cancel, RequestBody.of(ByteArray(0)), "text/plain").body).toItem(folder.driveId))
    }

    /**
     * Creates an empty folder called [name] in [folder], or returns [GraphResult.Conflict] if the folder already holds an item of
     * that name, which it leaves as it is. `conflictBehavior` is in the body, as the documentation for creating a folder gives it.
     */
    fun createFolder(folder: ItemRef, name: String, cancel: Cancellation): GraphResult<GraphItem> = graphResult {
        val body =
            buildJsonObject {
                put("name", name)
                putJsonObject("folder") {}
                put("@microsoft.graph.conflictBehavior", "fail")
            }.toString().toByteArray()
        val answer = call("POST", "${itemUrl(folder)}/children", cancel, RequestBody.of(body), "application/json")
        GraphResult.Success(decode<WireItem>(answer.body).toItem(folder.driveId))
    }

    /**
     * Renames the item [ref] names to [name], or returns [GraphResult.Conflict] if its folder already holds another item of that
     * name, which it leaves as it is, and returns the item as it then is. With [ifMatch], the item's `eTag`, OneDrive renames it
     * only if it has not changed since, and otherwise the rename returns [GraphResult.PreconditionFailed]. `conflictBehavior` is
     * in the URL, as for [createEmptyFile]. Graph's documentation shows an answer that gives only some of the item's fields, so a
     * file whose answer gives no `cTag` is fetched afterwards, for its stamp; if that fetch fails, the stamp has no tag.
     */
    fun rename(ref: ItemRef, name: String, ifMatch: String?, cancel: Cancellation): GraphResult<GraphItem> = graphResult {
        val url = "${itemUrl(ref)}?@microsoft.graph.conflictBehavior=fail"
        val body = buildJsonObject { put("name", name) }.toString().toByteArray()
        val headers = if (ifMatch != null) mapOf("If-Match" to ifMatch) else emptyMap()
        val renamed = decode<WireItem>(call("PATCH", url, cancel, RequestBody.of(body), "application/json", headers).body)
        if (renamed.cTag != null || renamed.folder != null) return@graphResult GraphResult.Success(renamed.toItem(ref.driveId))
        val item =
            try {
                fetch(ref, cancel)
            } catch (_: Exception) {
                // The item has been renamed whatever becomes of the fetch, or of reading its answer, so the rename succeeded, without
                // a tag.
                renamed
            }
        GraphResult.Success(item.toItem(ref.driveId))
    }

    /**
     * Downloads the file [ref] names into [into], which it creates or empties, and returns its stamp as the download began and
     * once it was complete. Once Graph has given the file's size, and before any of its bytes arrive, it hands [began] the
     * [DownloadSource] that reads the download as it arrives (see [Download]).
     */
    fun download(ref: ItemRef, into: Path, cancel: Cancellation, began: (DownloadSource) -> Unit = {}): GraphResult<Downloaded> =
        Download(this, ref, into, cancel).run(began)

    /**
     * Resumes the download that [source] reads, of the file [ref] names into [into], which stopped before it was whole, from where
     * it stopped, with `Range`. It ends as [GraphResult.ChangedDuringDownload] if the file's tag or size is no longer the one the
     * download began with, or if the download had no tag. Once it has found the file unchanged, and before any more of its bytes
     * arrive, it calls [began], and [source] takes reads of the missing bytes again (see [Download]).
     */
    fun resumeDownload(ref: ItemRef, source: DownloadSource, into: Path, cancel: Cancellation, began: () -> Unit = {}): GraphResult<Downloaded> =
        Download(this, ref, into, cancel, resuming = source).run { began() }

    /**
     * Uploads [from] over the file [ref] names, replacing it whole or not at all, and returns the file as it then is. With [ifMatch],
     * the file's recorded `cTag`, OneDrive replaces it only if its tag is still that one, and otherwise the upload returns
     * [GraphResult.PreconditionFailed]; without it, as for Overwrite, it replaces the file whatever its tag. It tells [progress]
     * how many of the file's bytes Graph has received (see [Upload]). The file it returns has its new `cTag` in its stamp, unless
     * Graph's answer gave none and a fetch of the item then failed, when the stamp has no tag.
     *
     * Before it sends the bytes that complete the file, which OneDrive may commit as soon as they arrive, it asks [committing],
     * with the file's `quickXorHash`, whether to go on, and returns [GraphResult.Cancelled] if not. Once it has gone on, a
     * Cancel can no longer tell whether the file holds the upload, and neither can [GraphResult.Unconfirmed]; the hash can.
     */
    fun upload(
        ref: ItemRef,
        from: Path,
        ifMatch: String?,
        cancel: Cancellation,
        progress: (Long, Long) -> Unit = { _, _ -> },
        committing: (String) -> Boolean = { true },
    ): GraphResult<GraphItem> = Upload(this, ref, from, ifMatch, cancel, progress, committing).run()

    internal fun itemUrl(ref: ItemRef) = "${endpoints.api}/drives/${encodeSegment(ref.driveId)}/items/${encodeSegment(ref.itemId)}"

    /** The item [ref] names, with the fields an item gives. */
    internal fun fetch(ref: ItemRef, cancel: Cancellation): WireItem = decode(call("GET", "${itemUrl(ref)}?\$select=$ITEM_FIELDS", cancel).body)

    /**
     * The item [ref] names, with all its fields, among them a file's pre-authenticated download URL where Graph gives it. It is
     * fetched without `$select`, since on a personal OneDrive `$select` drops `@microsoft.graph.downloadUrl` even when it names it.
     */
    internal fun fetchWhole(ref: ItemRef, cancel: Cancellation): WireItem = decode(call("GET", itemUrl(ref), cancel).body)

    /**
     * The pre-authenticated download URL of the file [ref] names: the `Location` of the redirect its `/content` answers with,
     * which is not followed, so that the access token goes only to Graph. A refusal throws as a fetch of the item would.
     */
    internal fun contentUrl(ref: ItemRef, cancel: Cancellation): String {
        // What /content redirects to is the file's bytes, not JSON.
        val response = call("GET", "${itemUrl(ref)}/content", cancel, extraHeaders = mapOf("Accept" to "*/*"), redirect = true)
        return response.header("Location")?.takeIf { response.isRedirect && isWebUrl(it) } ?: throw UnreadableAnswerException("Graph gave no download URL")
    }

    /**
     * Sends a request to Graph with an access token, and returns its answer if it is a success, or with [redirect], a success or
     * a redirect. A 401 refreshes the token and sends the request once more; another throws [SignInNeededException]. Any other
     * failure throws [StatusException]. With [redirect], no more of an answer's body is read than an error needs, since a
     * success could be the whole file.
     */
    internal fun call(
        method: String,
        url: String,
        cancel: Cancellation,
        body: RequestBody? = null,
        contentType: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        redirect: Boolean = false,
    ): HttpResponse {
        var token = tokens.token(cancel)
        var refreshed = false
        while (true) {
            val headers = buildMap {
                put("Authorization", "Bearer $token")
                put("Accept", "application/json")
                contentType?.let { put("Content-Type", it) }
                putAll(extraHeaders)
            }
            val response = http.sendThrottled(method, url, headers, body, cancel, if (redirect) ERROR_BODY_LIMIT else Int.MAX_VALUE)
            if (response.status != 401) {
                if (!response.isSuccess && !(redirect && response.isRedirect)) throw StatusException(response.status, errorCode(response.body))
                return response
            }
            if (refreshed) throw SignInNeededException()
            token = tokens.token(cancel, stale = token)
            refreshed = true
        }
    }

    private fun isOnGraph(url: String): Boolean = try {
        val target = URI(url)
        val graph = URI(endpoints.graph)
        target.scheme.equals(graph.scheme, ignoreCase = true) && target.host.equals(graph.host, ignoreCase = true) &&
            portOf(target) == portOf(graph)
    } catch (_: URISyntaxException) {
        false
    }

    private fun portOf(uri: URI): Int = if (uri.port >= 0) uri.port else uri.toURL().defaultPort

    /** Whether [url] is an absolute `http` or `https` URL, which [Http] can send a request to. */
    private fun isWebUrl(url: String): Boolean = try {
        val uri = URI(url)
        (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) && uri.host != null
    } catch (_: URISyntaxException) {
        false
    }

    internal companion object {
        const val ITEM_FIELDS = "id,name,size,lastModifiedDateTime,cTag,eTag,folder,file,parentReference"
        const val PAGE_SIZE = 200

        /** The most of an answer's body read where only an error's is wanted, which is far less. */
        const val ERROR_BODY_LIMIT = 64 * 1024

        /** [segment] percent-encoded for a URL's path, where `:` and `/` delimit Graph's paths, leaving `!` as item IDs have it. */
        fun encodeSegment(segment: String): String = buildString {
            for (byte in segment.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xff
                if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in "-._~!$&'()*+,;=@")) {
                    append(c.toChar())
                } else {
                    append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 0xf])
                }
            }
        }
    }
}
