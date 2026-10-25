package com.rkeelan.rune.core.graph

import java.net.URI
import java.net.URISyntaxException

/**
 * Where Graph and the sign-in's token endpoint are: Microsoft's, or a fake Graph server, which serves both at the same paths
 * as Microsoft's from an origin of its own.
 */
class GraphEndpoints(val graph: String = "https://graph.microsoft.com", val login: String = "https://login.microsoftonline.com") {
    internal val api: String get() = "$graph/v1.0"
    internal val token: String get() = "$login/consumers/oauth2/v2.0/token"
}

/**
 * Microsoft Graph's calls for a personal OneDrive, made on the calling thread, each ended by its [Cancellation]. Each call
 * carries an access token from [tokens]; an access token Graph refuses with 401 is refreshed and the call sent once more. A 429
 * or a 503 is sent again once the wait its `Retry-After` asks for has passed.
 */
class GraphClient(private val tokens: AccessTokens, private val endpoints: GraphEndpoints = GraphEndpoints(), timeouts: GraphTimeouts = GraphTimeouts()) {
    private val http = Http(timeouts)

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
        GraphResult.Success(decode<WireItem>(call("PUT", url, cancel, ByteArray(0), "text/plain").body).toItem(folder.driveId))
    }

    private fun itemUrl(ref: ItemRef) = "${endpoints.api}/drives/${encodeSegment(ref.driveId)}/items/${encodeSegment(ref.itemId)}"

    /**
     * Sends a request to Graph with an access token, and returns its answer if it is a success. A 401 refreshes the token and
     * sends the request once more; another throws [SignInNeededException]. Any other failure throws [StatusException].
     */
    private fun call(method: String, url: String, cancel: Cancellation, body: ByteArray? = null, contentType: String? = null): HttpResponse {
        var token = tokens.token(cancel)
        var refreshed = false
        while (true) {
            val headers = buildMap {
                put("Authorization", "Bearer $token")
                put("Accept", "application/json")
                contentType?.let { put("Content-Type", it) }
            }
            val response = http.sendThrottled(method, url, headers, body, cancel)
            if (response.status != 401) {
                if (!response.isSuccess) throw StatusException(response.status, errorCode(response.body))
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

    private companion object {
        const val ITEM_FIELDS = "id,name,size,lastModifiedDateTime,cTag,folder,file,parentReference"
        const val PAGE_SIZE = 200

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
