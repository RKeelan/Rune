package com.rkeelan.rune.core.graph

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** How long a call waits to connect, and for each read of its answer, before it fails. */
class GraphTimeouts(val connectMillis: Int = 15_000, val readMillis: Int = 30_000)

/** A request's body: [length] bytes, which [writeTo] writes each time the request is sent. */
internal class RequestBody(val length: Long, val writeTo: (OutputStream) -> Unit) {
    companion object {
        fun of(bytes: ByteArray) = RequestBody(bytes.size.toLong()) { it.write(bytes) }
    }
}

/** An answer read whole, or as much of its body as the request asked to read. */
internal class HttpResponse(val status: Int, private val headers: Map<String?, List<String>>, val body: ByteArray) {
    fun header(name: String): String? = headerOf(headers, name)

    val isSuccess: Boolean get() = status in 200..299

    val isRedirect: Boolean get() = status in 300..399
}

/** An answer whose [body] is read as it arrives, while its connection is open. */
internal class HttpAnswer(val status: Int, val headers: Map<String?, List<String>>, val body: InputStream) {
    fun header(name: String): String? = headerOf(headers, name)
}

private fun headerOf(headers: Map<String?, List<String>>, name: String): String? =
    headers.entries.firstOrNull { it.key?.equals(name, ignoreCase = true) == true }?.value?.firstOrNull()

/**
 * Requests made with `HttpURLConnection`. Nothing here records a header or a URL, since both can carry credentials: a bearer
 * token, or a pre-authenticated URL.
 */
internal class Http(private val timeouts: GraphTimeouts, private val clock: () -> Long = System::currentTimeMillis) {
    /**
     * Sends a request and reads its answer (see [exchange]): the whole of its body, or at most [bodyLimit] bytes of it, for an
     * answer that may bring a whole file where only its status and headers are wanted.
     */
    fun send(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: RequestBody?,
        cancel: Cancellation,
        bodyLimit: Int = Int.MAX_VALUE,
    ): HttpResponse = exchange(method, url, headers, body, cancel) { HttpResponse(it.status, it.headers, it.body.readNBytes(bodyLimit)) }

    /**
     * Sends a request and gives its answer to [read], which reads the body as it arrives and returns what [exchange] returns. It
     * never follows a redirect, so that no header reaches a host it was not meant for. [cancel] ends it, at once while it writes
     * or waits for the answer (see [Cancellation]).
     */
    fun <T> exchange(method: String, url: String, headers: Map<String, String>, body: RequestBody?, cancel: Cancellation, read: (HttpAnswer) -> T): T {
        cancel.check()
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        cancel.attach(connection)
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeouts.connectMillis
            connection.readTimeout = timeouts.readMillis
            setMethod(connection, method)
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            if (body != null) {
                // Streaming the body also keeps HttpURLConnection from sending the request again by itself when its connection
                // drops, as it does a GET, which for a request whose answer was lost would do what it asks twice.
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.length)
            }
            // Disconnecting a connection not yet connected does nothing, so a Cancel that came before the connection did is caught
            // here, and one after it disconnects a connection that is connected.
            connection.connect()
            cancel.check()
            if (body != null) connection.outputStream.use(body.writeTo)
            val status = connection.responseCode
            val stream = (if (status >= 400) connection.errorStream else connection.inputStream) ?: InputStream.nullInputStream()
            return stream.use { read(HttpAnswer(status, connection.headerFields, it)) }
        } catch (e: IOException) {
            // Cancel may be disconnecting it on another thread, and HttpURLConnection is not made to be disconnected twice at once.
            val _ = runCatching { connection.disconnect() }
            if (cancel.isCancelled) throw CancelledException()
            throw e
        } finally {
            cancel.detach(connection)
        }
    }

    /**
     * [send], sent again after a 429 or a 503 once the wait the answer asks for in `Retry-After` has passed, or a growing wait if
     * it asks for none, at most [MAX_WAITS] times. The last answer is returned, whatever its status.
     */
    fun sendThrottled(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: RequestBody?,
        cancel: Cancellation,
        bodyLimit: Int = Int.MAX_VALUE,
    ): HttpResponse {
        var waits = 0
        while (true) {
            val response = send(method, url, headers, body, cancel, bodyLimit)
            if ((response.status != 429 && response.status != 503) || waits == MAX_WAITS) return response
            cancel.sleep(retryDelay(response.header("Retry-After"), waits))
            waits++
        }
    }

    /**
     * The wait `Retry-After` asks for, in seconds or as a date, or a doubling wait from a second if it asks for none, and never
     * more than [MAX_RETRY_DELAY_MILLIS].
     */
    internal fun retryDelay(retryAfter: String?, waits: Int): Long {
        val value = retryAfter?.trim()
        // Seconds, which may be too many for a Long.
        val seconds = value?.toLongOrNull() ?: if (!value.isNullOrEmpty() && value.all { it in '0'..'9' }) Long.MAX_VALUE else null
        if (seconds != null) return seconds.coerceIn(0, MAX_RETRY_DELAY_MILLIS / 1000) * 1000
        if (value != null) {
            try {
                val until = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                return (until - clock()).coerceIn(0, MAX_RETRY_DELAY_MILLIS)
            } catch (_: DateTimeParseException) {
                // Not a date either; wait as for no Retry-After.
            }
        }
        return minOf(1000L shl waits, MAX_RETRY_DELAY_MILLIS)
    }

    companion object {
        /** How many times a call waits for throttling to end before it gives up. */
        const val MAX_WAITS = 5

        /**
         * The longest wait for throttling to end, whatever `Retry-After` asks for. The token endpoint's answers are waited for
         * too, by a refresh that every call needing a new access token shares and that no call's Cancel ends.
         */
        const val MAX_RETRY_DELAY_MILLIS = 5 * 60 * 1000L

        /**
         * Sets [connection]'s method to [method]. Android's `HttpURLConnection`, which is OkHttp's, accepts `PATCH`, which Graph
         * renames an item with, but the JDK's refuses it, though it sends whatever method its `method` field holds. On the JDK,
         * where the tests run against a fake Graph over plain HTTP, `PATCH` is therefore set in that field directly, which needs
         * `--add-opens java.base/java.net=ALL-UNNAMED`. That would not reach the connection an `https` URL gives on the JDK,
         * which hands the request to another inside it, but Android never takes this way.
         */
        internal fun setMethod(connection: HttpURLConnection, method: String) {
            try {
                connection.requestMethod = method
            } catch (e: ProtocolException) {
                if (method != "PATCH") throw e
                HttpURLConnection::class.java.getDeclaredField("method").apply { isAccessible = true }.set(connection, method)
            }
        }
    }
}
