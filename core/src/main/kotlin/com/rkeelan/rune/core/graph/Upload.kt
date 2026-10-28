package com.rkeelan.rune.core.graph

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * An upload of [from] over the file [ref] names, through an upload session, which OneDrive commits whole or not at all.
 *
 * The session is created with `If-Match` on [ifMatch], the file's recorded `cTag`, or without it for Overwrite, and the file is
 * sent in fragments of 10 MiB, a multiple of the 320 KiB Graph asks for, to the session's pre-authenticated URL, which is sent no
 * access token and never recorded. The last fragment commits the file, and Graph answers it with the file as it then is.
 *
 * A fragment that drops or stalls is resumed from where the session says it expects the next byte (`nextExpectedRanges`), as
 * long as Graph answers; a save that cannot reach Graph at all fails, as does one that makes no progress in five resumes. After
 * a lost answer to the last fragment, or a session gone once the last fragment was sent, the file's `quickXorHash`, computed as
 * the fragments went out, is compared with the one Graph gives for the file: the same hash shows the save took effect, and
 * another shows a change from elsewhere if the file's tag has changed too. Where Graph cannot then be asked, or gives no hash for
 * a file whose tag has changed, whether the save took effect is unknown, and the upload is [GraphResult.Unconfirmed].
 *
 * OneDrive may commit the file as soon as the bytes that complete it arrive, whatever becomes of the answer. So before it sends
 * them, the upload asks [committing], with the file's `quickXorHash`, whether to go on, and stops if not; once it has gone on,
 * whether the file holds the upload can be known only from Graph. Until then, Cancel and every failure delete the session, so
 * that the file is left as it was.
 *
 * An empty file, which no fragment can carry, is written with a single `PUT` of its content, with the same `If-Match`, which
 * asks [committing] before it is sent.
 */
internal class Upload(
    private val client: GraphClient,
    private val ref: ItemRef,
    private val from: Path,
    private val ifMatch: String?,
    private val cancel: Cancellation,
    private val progress: (Long, Long) -> Unit,
    private val committing: (String) -> Boolean = { true },
    private val fragmentSize: Int = FRAGMENT_SIZE,
    private val firstWaitMillis: Long = 1000,
) {
    private val http = client.http
    private val hash = QuickXorHash()

    // How many of the file's bytes, from its start, the hash has been fed.
    private var hashed = 0L

    private var session: String? = null

    private sealed interface Step {
        class Committed(val item: WireItem) : Step

        class Next(val offset: Long) : Step
    }

    fun run(): GraphResult<GraphItem> = graphResult {
        val file = try {
            FileChannel.open(from, StandardOpenOption.READ)
        } catch (e: IOException) {
            throw UploadSourceException(e)
        }
        file.use {
            try {
                val size = file.size()
                val item = if (size == 0L) putEmpty(file) else upload(file, size)
                // Committed: there is no session left to delete, whatever follows.
                session = null
                progress(size, size)
                GraphResult.Success(stamped(item).toItem(ref.driveId))
            } catch (e: IOException) {
                session?.let(::deleteSession)
                throw e
            }
        }
    }

    private fun upload(file: FileChannel, size: Long): WireItem {
        // No fileSize, though Graph's documentation offers it for personal accounts alone: a personal OneDrive refuses a session
        // whose item gives one, with 400 invalidRequest.
        val body = buildJsonObject {
            putJsonObject("item") { put("@microsoft.graph.conflictBehavior", "replace") }
        }.toString().toByteArray()
        val created = client.call("POST", "${client.itemUrl(ref)}/createUploadSession", cancel, RequestBody.of(body), "application/json", ifMatchHeader())
        val url = decode<WireSession>(created.body).uploadUrl ?: throw UnreadableAnswerException("Graph gave no upload URL")
        session = url
        var next = 0L
        var idle = 0
        while (true) {
            val step = send(url, file, next, size)
            if (step is Step.Committed) return step.item
            val offset = (step as Step.Next).offset
            if (offset > next) {
                idle = 0
                progress(offset, size)
            } else {
                if (++idle > MAX_RESUMES_WITHOUT_PROGRESS) throw IOException("The upload made no progress in $MAX_RESUMES_WITHOUT_PROGRESS resumes")
                cancel.sleep(firstWaitMillis shl (idle - 1))
            }
            next = offset
        }
    }

    /** Sends the fragment from [start], and says what comes next: the file committed, or where the session expects the next byte. */
    private fun send(url: String, file: FileChannel, start: Long, size: Long): Step {
        val end = minOf(start + fragmentSize, size)
        val last = end == size
        val headers = mapOf("Content-Range" to "bytes $start-${end - 1}/$size")
        val response = try {
            http.send("PUT", url, headers, fragment(file, start, end, last), cancel)
        } catch (e: IOException) {
            if (e is CancelledException || e is UploadSourceException || isOffline(e)) throw e
            // Dropped or stalled. After the last fragment, the answer may be all that was lost.
            return if (last) verify(file, size) else resume(url, file, size, last)
        }
        return when (response.status) {
            200, 201 -> Step.Committed(decode(response.body))

            202 -> decode<WireSession>(response.body).nextExpectedRanges.firstOrNull()?.let { Step.Next(rangeStart(it)) } ?: Step.Next(end)

            // Already received, or Graph's own trouble: ask the session where to go on from.
            416 -> resume(url, file, size, last)

            429, 503 -> {
                cancel.sleep(http.retryDelay(response.header("Retry-After"), 0))
                resume(url, file, size, last)
            }

            404 -> if (last) verify(file, size) else throw IOException("The upload session has expired")

            in 500..599 -> resume(url, file, size, last)

            else -> throw StatusException(response.status, errorCode(response.body))
        }
    }

    /**
     * Where the session expects the next byte. A session that has gone, as one does once it expires, fails the upload, unless the
     * [last] fragment had been sent, which may have committed the file and so ended the session, when the file's hash decides.
     */
    private fun resume(url: String, file: FileChannel, size: Long, last: Boolean): Step = when (val offset = expected(url)) {
        null -> if (last) verify(file, size) else throw IOException("The upload session has expired")
        else -> Step.Next(offset)
    }

    /** Where the session expects the next byte, or null if it expects none, or has gone. */
    private fun expected(url: String): Long? {
        val response = http.send("GET", url, emptyMap(), null, cancel)
        if (response.status == 404) return null
        if (!response.isSuccess) throw StatusException(response.status, errorCode(response.body))
        return decode<WireSession>(response.body).nextExpectedRanges.firstOrNull()?.let(::rangeStart)
    }

    /**
     * Learns whether the upload took effect once the answer to its last fragment was lost: by the file's hash, and failing that,
     * by whether the session still expects bytes, in which case it is resumed. A file whose tag is still [ifMatch] did not take
     * the upload, whose commit would have changed it. Where Graph cannot be asked, or gives no hash for a file whose tag has
     * changed, whether it took the upload is unknown ([UnconfirmedException]); only Cancel, and a file that is gone, say otherwise.
     */
    private fun verify(file: FileChannel, size: Long): Step {
        hashUpTo(file, size)
        val item = try {
            client.fetch(ref, cancel)
        } catch (e: IOException) {
            if (e is CancelledException || (e is StatusException && e.status == 404)) throw e
            throw UnconfirmedException(e)
        }
        val theirs = item.file?.hashes?.quickXorHash
        if (theirs != null && item.size == size && theirs == hash.base64()) return Step.Committed(item)
        val offset = session?.let { url -> runCatching { expected(url) }.getOrNull() }
        if (offset != null) return Step.Next(offset)
        val unchanged = ifMatch != null && item.cTag == ifMatch
        if (theirs == null && !unchanged) throw UnconfirmedException(UnreadableAnswerException("Graph gave no hash for the file"))
        if (ifMatch != null && item.cTag != null && !unchanged) throw StatusException(412, "changedSinceRecorded")
        throw IOException("The upload did not take effect")
    }

    /**
     * An empty file, written with a single PUT, since a fragment carries at least a byte. The request is the whole of the file, so
     * [committing] is asked before it is sent.
     */
    private fun putEmpty(file: FileChannel): WireItem = try {
        if (!committing(hash.base64())) throw CancelledException()
        decode(client.call("PUT", "${client.itemUrl(ref)}/content", cancel, RequestBody.of(ByteArray(0)), "text/plain", ifMatchHeader()).body)
    } catch (e: IOException) {
        if (e is CancelledException || e is SignInNeededException || e is StatusException || isOffline(e)) throw e
        when (val step = verify(file, 0)) {
            is Step.Committed -> step.item
            is Step.Next -> throw UnconfirmedException(e)
        }
    }

    /**
     * [item], fetched again if the answer that gave it had no `cTag`, since the stamp needs it. The save has taken effect, so a fetch
     * that fails gives [item] as it is, whose stamp then has no tag.
     */
    private fun stamped(item: WireItem): WireItem {
        if (item.cTag != null) return item
        return try {
            client.fetch(ref, cancel)
        } catch (_: IOException) {
            item
        }
    }

    /**
     * The bytes from [start] until [end], read from [file] as they are sent, and fed to the hash. In the [last] fragment, the
     * bytes that complete the file are sent only if [committing] says to go on; otherwise the fragment stops short, which leaves
     * its request unfinished, so that OneDrive cannot commit it.
     */
    private fun fragment(file: FileChannel, start: Long, end: Long, last: Boolean) = RequestBody(end - start) { out ->
        val buffer = ByteArray(BUFFER_SIZE)
        var position = start
        while (position < end) {
            val n = readAt(file, buffer, position, minOf(buffer.size.toLong(), end - position).toInt())
            hashChunk(file, buffer, position, n)
            if (last && position + n == end && !committing(hash.base64())) throw CancelledException()
            out.write(buffer, 0, n)
            position += n
        }
    }

    private fun hashChunk(file: FileChannel, buffer: ByteArray, position: Long, n: Int) {
        if (position > hashed) hashUpTo(file, position)
        val skip = hashed - position
        if (skip < n) {
            hash.update(buffer, skip.toInt(), (n - skip).toInt())
            hashed = position + n
        }
    }

    private fun hashUpTo(file: FileChannel, position: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        while (hashed < position) {
            val n = readAt(file, buffer, hashed, minOf(buffer.size.toLong(), position - hashed).toInt())
            hash.update(buffer, 0, n)
            hashed += n
        }
    }

    private fun readAt(file: FileChannel, buffer: ByteArray, position: Long, length: Int): Int {
        val bytes = ByteBuffer.wrap(buffer, 0, length)
        try {
            while (bytes.hasRemaining()) {
                if (file.read(bytes, position + bytes.position()) < 0) throw IOException("The file to upload ended early")
            }
        } catch (e: IOException) {
            throw UploadSourceException(e)
        }
        return length
    }

    private fun ifMatchHeader(): Map<String, String> = ifMatch?.let { mapOf("If-Match" to it) } ?: emptyMap()

    /** Deletes the session, so that what it holds is discarded, whatever became of the call that used it. */
    private fun deleteSession(url: String) {
        runCatching { http.send("DELETE", url, emptyMap(), null, Cancellation()) }
    }

    companion object {
        /** 10 MiB, which is 32 times the 320 KiB that Graph asks each fragment but the last to be a multiple of. */
        const val FRAGMENT_SIZE = 32 * 320 * 1024
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_RESUMES_WITHOUT_PROGRESS = 5

        private fun rangeStart(range: String): Long = range.substringBefore('-').trim().toLongOrNull()
            ?: throw UnreadableAnswerException("Graph gave an unreadable range")
    }
}

@Serializable
internal class WireSession(val uploadUrl: String? = null, val nextExpectedRanges: List<String> = emptyList())

/** The file to upload could not be read. */
private class UploadSourceException(cause: IOException) : IOException("Could not read the file to upload: ${cause.javaClass.simpleName}")
