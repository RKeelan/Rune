package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.FileStamp
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * A finished download: the file's stamp as the download began, and [now], its stamp once the download was complete, or null if
 * Graph could not be asked. A [now] whose tag differs from [opened]'s shows the file changed on OneDrive while it downloaded.
 */
data class Downloaded(val opened: FileStamp, val now: FileStamp?)

/**
 * A download of the file [ref] names into [into], read as it arrives through a [DownloadSource].
 *
 * The bytes come from a pre-authenticated URL, which is sent no access token and never recorded: the one Graph gives in a fetch
 * of the whole item, or else the one the item's `/content` redirects to (see [GraphClient.fetchWhole]). A download that drops, or
 * goes a read timeout (30 seconds) without a byte, fetches the item again in the same way, for a fresh URL and the file's tag,
 * and resumes where it stopped with `Range`. If the tag or the size is no longer the one the download began with, the download
 * ends with [GraphResult.ChangedDuringDownload], since the rest of the version it began with is gone. A server that ignores
 * `Range` and sends the whole file has the bytes already written skipped.
 *
 * A download keeps trying through a lost network, with waits growing to 30 seconds, until it is cancelled. It ends on its own only
 * when the file has changed or been deleted, the sign-in is needed, Graph refuses it, or it cannot be written to storage. A
 * download URL that refuses five answers in a row, while Graph answers the fetches of the item, is a refusal too. Each failure
 * it tries again after goes to the client's log, without the URL, so that a download that keeps failing shows why. Once it is
 * complete, it is forced to storage, and the item is fetched once more for its tag.
 *
 * Given [resuming], the source of a download of the same file into [into] that stopped before it was whole, it goes on from
 * where that one stopped, into the same file and through the same source, rather than starting again. It first fetches the item,
 * and ends as changed, without touching the source, if the tag or the size is not the one the stopped download began with, so
 * that the file is never stitched from two versions. The first answer's `ETag` is compared with the last one the stopped
 * download had, as within a download. Only once the item matches does the source take reads of the missing bytes again, waiting
 * for them. A resume that ends before that leaves the source stopped, and gives it the new reason only where the reason shows the
 * download cannot go on as it is: the file changed or deleted, or the sign-in needed.
 */
internal class Download(
    private val client: GraphClient,
    private val ref: ItemRef,
    private val into: Path,
    private val cancel: Cancellation,
    private val firstWaitMillis: Long = 1000,
    private val resuming: DownloadSource? = null,
) {
    private val http = client.http

    // The bytes written so far, which only the download's thread changes.
    private var have = 0L
    private var source: DownloadSource? = null
    private var storageFailed = false

    // The ETag the download's last answer gave, if any.
    private var etag: String? = null

    fun run(began: (DownloadSource) -> Unit): GraphResult<Downloaded> {
        var result: GraphResult<Downloaded>? = null
        try {
            result = graphResult { GraphResult.Success(download(began)) }
            return result
        } finally {
            val reason = stopReason(result)
            val started = source
            if (started != null) {
                started.etag = etag
                started.stop(reason)
            } else if (reason in DECISIVE) {
                resuming?.stop(reason)
            }
        }
    }

    private fun download(began: (DownloadSource) -> Unit): Downloaded {
        val item = client.fetchWhole(ref, cancel)
        if (item.folder != null) throw UnreadableAnswerException("A folder cannot be downloaded")
        val described = item.toItem(ref.driveId)
        val stopped = resuming
        val opened = stopped?.opened ?: described.stamp
        val size = item.size ?: throw UnreadableAnswerException("Graph gave no size")
        // Without a tag, nothing shows that the file is still the version the stopped download began with.
        if (stopped != null && (opened.tag == null || item.cTag != opened.tag || size != stopped.size)) throw ChangedDuringDownloadException()
        var url = downloadUrl(item)
        // A resume writes on where the stopped download left off, and never creates the file, which closing its document deletes.
        val channel =
            storage {
                if (stopped != null) {
                    FileChannel.open(into, StandardOpenOption.WRITE)
                } else {
                    FileChannel.open(into, StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
                }
            }
        try {
            val source =
                if (stopped != null) {
                    have = stopped.downloaded
                    etag = stopped.etag
                    stopped.restart()
                    stopped
                } else {
                    storage { DownloadSource(into, size, opened, described.name, described.parent) }
                }
            this.source = source
            began(source)
            var idle = 0
            var refusals = 0
            while (have < size) {
                val before = have
                var asked: Long? = null
                try {
                    fetchRest(url, opened, size, channel, source)
                } catch (e: RetryLaterException) {
                    tryingAgain(e)
                    asked = e.millis
                } catch (e: RefusedAnswerException) {
                    if (++refusals == MAX_REFUSALS) throw DownloadRefusedException(e.status)
                    tryingAgain(e)
                } catch (e: IOException) {
                    if (isFatal(e)) throw e
                    // It dropped or stalled: resume.
                    tryingAgain(e)
                }
                if (have == size) break
                if (have > before) {
                    idle = 0
                    refusals = 0
                }
                cancel.sleep(asked ?: if (have > before) 0 else waitAfter(idle++))
                url = fetchAgain(opened, size)
            }
            storage { channel.force(false) }
        } finally {
            val _ = runCatching { channel.close() }
        }
        val now = (client.item(ref, cancel) as? GraphResult.Success)?.value?.stamp
        return Downloaded(opened, now)
    }

    /**
     * Fetches the bytes from [have] on of the file as it was [opened], [size] bytes, writing them to [channel] and telling [source],
     * until the file is whole or the answer ends.
     */
    private fun fetchRest(url: String, opened: FileStamp, size: Long, channel: FileChannel, source: DownloadSource) {
        val headers = if (have > 0) mapOf("Range" to "bytes=$have-") else emptyMap()
        http.exchange("GET", url, headers, null, cancel) { answer ->
            if (answer.status == 200 || answer.status == 206) checkVersion(answer.header("ETag"), opened, size)
            when (answer.status) {
                200 -> {
                    val length = answer.header("Content-Length")?.toLongOrNull()
                    if (length != null && length != size) throw ChangedDuringDownloadException()
                    // The whole file, as from a server that ignores Range: skip what is already written.
                    skip(answer.body, have)
                }

                206 -> {
                    val range = CONTENT_RANGE.matchEntire(answer.header("Content-Range").orEmpty().trim())
                        ?: throw IOException("The download's answer gave no range")
                    val (start, _, total) = range.destructured
                    if (total != "*" && total.toLong() != size) throw ChangedDuringDownloadException()
                    if (start.toLong() != have) throw IOException("The download's answer starts at $start, not $have")
                }

                429, 503 -> throw RetryLaterException(http.retryDelay(answer.header("Retry-After"), 0))

                // Graph's own trouble, which passes.
                in 500..599 -> throw IOException("The download answered ${answer.status}")

                // Among others, the URL may have expired, which a fresh one from the item mends.
                else -> throw RefusedAnswerException(answer.status)
            }
            receive(answer.body, size, channel, source)
        }
    }

    /**
     * Checks that an answer whose ETag differs from the last answer's is still of the version the download began with, by the
     * item's tag, before any of its bytes are read. HttpURLConnection sends a GET whose connection drops before its answer again
     * by itself, before the download can fetch the item again to check its tag, and a changed ETag is the only sign that the
     * answer it brings is of another version. A fresh URL may give an ETag of its own, and a rename may change it, so only the
     * item's tag says whether the file has changed.
     */
    private fun checkVersion(given: String?, opened: FileStamp, size: Long) {
        if (given == null) return
        val last = etag
        if (last == null || given == last) {
            etag = given
            return
        }
        val item = client.fetch(ref, cancel)
        if (item.cTag != opened.tag || item.size != size) throw ChangedDuringDownloadException()
        etag = given
    }

    private fun receive(body: InputStream, size: Long, channel: FileChannel, source: DownloadSource) {
        val buffer = ByteArray(BUFFER_SIZE)
        while (have < size) {
            val n = body.read(buffer, 0, minOf(buffer.size.toLong(), size - have).toInt())
            if (n < 0) throw IOException("The download ended at byte $have of $size")
            storage {
                val bytes = ByteBuffer.wrap(buffer, 0, n)
                var position = have
                while (bytes.hasRemaining()) position += channel.write(bytes, position)
            }
            have += n
            source.arrived(have)
        }
        // A file longer than it was said to be has changed.
        if (body.read() >= 0) throw ChangedDuringDownloadException()
    }

    private fun skip(body: InputStream, count: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var left = count
        while (left > 0) {
            val n = body.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) throw IOException("The download ended before byte $count")
            left -= n
        }
    }

    /** The download URL [item] gives, or else the one its `/content` redirects to. */
    private fun downloadUrl(item: WireItem): String = item.downloadUrl ?: client.contentUrl(ref, cancel)

    /**
     * A fresh download URL, from the item fetched again as at the start, which ends the download as changed if the file no longer
     * has the tag it was [opened] with or its [size]. A fetch that fails for want of the network, or for Graph's own trouble, is
     * tried again after a growing wait; one that shows the download cannot go on throws.
     */
    private fun fetchAgain(opened: FileStamp, size: Long): String {
        var waits = 0
        while (true) {
            try {
                val item = client.fetchWhole(ref, cancel)
                if (item.cTag != opened.tag || item.size != size) throw ChangedDuringDownloadException()
                return downloadUrl(item)
            } catch (e: IOException) {
                if (!isTransient(e)) throw e
                tryingAgain(e)
            }
            cancel.sleep(waitAfter(waits++))
        }
    }

    private fun tryingAgain(e: IOException) = client.log("download of ${ref.itemId} at byte $have of the file failed, trying again: ${describe(e)}")

    private fun isFatal(e: IOException) = e is CancelledException || e is StorageException || e is ChangedDuringDownloadException

    private fun isTransient(e: IOException): Boolean = when (e) {
        is StatusException -> e.status == 429 || e.status >= 500
        is CancelledException, is SignInNeededException, is UnreadableAnswerException, is ChangedDuringDownloadException -> false
        else -> true
    }

    /** A wait that doubles from a second, to at most 30 seconds. */
    private fun waitAfter(waits: Int): Long = minOf(firstWaitMillis shl minOf(waits, 5), MAX_WAIT_MILLIS)

    private inline fun <T> storage(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        storageFailed = true
        throw StorageException(e)
    }

    private fun stopReason(result: GraphResult<Downloaded>?): DownloadStoppedException.Reason = when (result) {
        is GraphResult.ChangedDuringDownload -> DownloadStoppedException.Reason.CHANGED
        is GraphResult.NotFound -> DownloadStoppedException.Reason.DELETED
        is GraphResult.SignInNeeded -> DownloadStoppedException.Reason.SIGN_IN_NEEDED
        is GraphResult.Cancelled -> DownloadStoppedException.Reason.CANCELLED
        else -> if (storageFailed) DownloadStoppedException.Reason.STORAGE_FAILED else DownloadStoppedException.Reason.FAILED
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
        const val MAX_WAIT_MILLIS = 30_000L
        const val MAX_REFUSALS = 5
        val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)")

        /** The reasons a resume that ends before it began gives the stopped source, since they show it cannot go on as it is. */
        val DECISIVE =
            setOf(
                DownloadStoppedException.Reason.CHANGED,
                DownloadStoppedException.Reason.DELETED,
                DownloadStoppedException.Reason.SIGN_IN_NEEDED,
            )
    }
}

/** The download URL answered [status], which is neither the file, a request to wait, nor Graph's own trouble. */
private class RefusedAnswerException(val status: Int) : IOException("The download answered $status")

/** The download URL refused five answers in a row, the last with [status], while Graph answered the fetches of the item. */
private class DownloadRefusedException(status: Int) : IOException("The download was refused, last with $status")

/** Graph asked, with a 429 or 503, for the download to wait [millis] before it asks again. */
private class RetryLaterException(val millis: Long) : IOException("Asked to wait $millis ms")

/** The download could not be written to storage. Its message keeps only the failure's class, as storage's can quote a path. */
private class StorageException(cause: IOException) : IOException("Could not write the download: ${cause.javaClass.simpleName}")
