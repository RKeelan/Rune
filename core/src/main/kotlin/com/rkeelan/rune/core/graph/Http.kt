package com.rkeelan.rune.core.graph

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** How long a call waits to connect, and for each read of its answer, before it fails. */
class GraphTimeouts(val connectMillis: Int = 15_000, val readMillis: Int = 30_000)

internal class HttpResponse(val status: Int, private val headers: Map<String?, List<String>>, val body: ByteArray) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key?.equals(name, ignoreCase = true) == true }?.value?.firstOrNull()

    val isSuccess: Boolean get() = status in 200..299
}

/**
 * Requests made with `HttpURLConnection`, each answer read whole. Nothing here records a header or a URL, since both can carry
 * credentials: a bearer token, or a pre-authenticated URL.
 */
internal class Http(private val timeouts: GraphTimeouts, private val clock: () -> Long = System::currentTimeMillis) {
    /**
     * Sends a request and reads its answer. It never follows a redirect, so that no header reaches a host it was not meant for.
     * [cancel] ends it, at once while it writes or waits for the answer (see [Cancellation]).
     */
    fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, cancel: Cancellation): HttpResponse {
        cancel.check()
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        cancel.attach(connection)
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeouts.connectMillis
            connection.readTimeout = timeouts.readMillis
            connection.requestMethod = method
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            if (body != null) {
                // Streaming the body also keeps HttpURLConnection from sending the request again by itself when its connection
                // drops, as it does a GET, which for a request whose answer was lost would do what it asks twice.
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size.toLong())
            }
            // Disconnecting a connection not yet connected does nothing, so a Cancel that came before the connection did is caught
            // here, and one after it disconnects a connection that is connected.
            connection.connect()
            cancel.check()
            if (body != null) connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return HttpResponse(status, connection.headerFields, bytes)
        } catch (e: IOException) {
            // Cancel may be disconnecting it on another thread, and HttpURLConnection is not made to be disconnected twice at once.
            runCatching { connection.disconnect() }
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
    fun sendThrottled(method: String, url: String, headers: Map<String, String>, body: ByteArray?, cancel: Cancellation): HttpResponse {
        var waits = 0
        while (true) {
            val response = send(method, url, headers, body, cancel)
            if ((response.status != 429 && response.status != 503) || waits == MAX_WAITS) return response
            cancel.sleep(retryDelay(response.header("Retry-After"), waits))
            waits++
        }
    }

    /** The wait `Retry-After` asks for, in seconds or as a date, or a doubling wait from a second if it asks for none. */
    internal fun retryDelay(retryAfter: String?, waits: Int): Long {
        val value = retryAfter?.trim()
        value?.toLongOrNull()?.let { return maxOf(it, 0) * 1000 }
        if (value != null) {
            try {
                return maxOf(ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - clock(), 0)
            } catch (_: DateTimeParseException) {
                // Not a date either; wait as for no Retry-After.
            }
        }
        return 1000L shl waits
    }

    companion object {
        /** How many times a call waits for throttling to end before it gives up. */
        const val MAX_WAITS = 5
    }
}
