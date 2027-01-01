package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.eventually
import com.rkeelan.rune.core.returnsAtOnce
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * A file downloaded from OneDrive, read as it arrives: resumed after a drop, a stall, or a lost network; ended by a change to the
 * file, its deletion, or Cancel; and never sending its pre-authenticated URL an access token.
 */
class DownloadTest {
    private val fake = FakeGraph()
    private val tokens = AccessTokens(fake.clientId, MemoryStore(fake.signIn()), fake.endpoints)
    private val client = GraphClient(tokens, fake.endpoints)
    private val directory = Files.createTempDirectory("download-test")
    private val into = directory.resolve("download")
    private val sources: MutableList<DownloadSource> = Collections.synchronizedList(ArrayList())
    private val releases = ArrayList<CountDownLatch>()

    private val bytes = Random(1).nextBytes(300_000)
    private val file = fake.addFile(fake.rootId, "Log.md", bytes)
    private val ref = ItemRef(fake.givenDriveId, file)

    @After
    fun tearDown() {
        releases.forEach { it.countDown() }
        sources.forEach { val _ = runCatching { it.close() } }
        fake.close()
        directory.toFile().deleteRecursively()
    }

    private fun release() = CountDownLatch(1).also(releases::add)

    private fun download(cancel: Cancellation = Cancellation(), client: GraphClient = this.client): GraphResult<Downloaded> =
        Download(client, ref, into, cancel, firstWaitMillis = 10).run { sources += it }

    private fun isDownload(request: FakeGraph.Recorded) = request.path.startsWith("/download/")

    /** A fetch of the item for its download URL: the whole item, without `$select`. */
    private fun isFetch(request: FakeGraph.Recorded) = request.method == "GET" && ITEM_PATH.matches(request.path) && "\$select" !in request.query

    /** A request for the download URL that the item's `/content` redirects to. */
    private fun isContent(request: FakeGraph.Recorded) = request.method == "GET" && request.path.endsWith("/content")

    /** A fetch of the item once the download has begun, to resume it. */
    private fun isRefetch(request: FakeGraph.Recorded) = isFetch(request) && fake.requests.any(::isDownload)

    private val downloads get() = fake.requests.filter(::isDownload)

    private fun read(source: DownloadSource, position: Long, length: Int): ByteArray {
        val read = ByteArray(length)
        var done = 0
        while (done < length) done += source.read(position + done, read, done, length - done)
        return read
    }

    private fun slice(from: Int, length: Int) = bytes.copyOfRange(from, from + length)

    @Test
    fun `downloads a file whole, read through its source as it arrives`() {
        var source: DownloadSource? = null
        val result = client.download(ref, into, Cancellation()) { source = it.also(sources::add) }
        assertTrue("Expected success, got $result", result is GraphResult.Success)
        val downloaded = (result as GraphResult.Success).value
        assertEquals(fake.cTagOf(file), downloaded.opened.tag)
        assertEquals(bytes.size.toLong(), downloaded.opened.size)
        assertEquals(downloaded.opened, downloaded.now)
        // So that a document can record the stamp before any of the file's bytes arrive.
        assertEquals(downloaded.opened, source!!.opened)
        assertEquals("Log.md", source.name)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        assertArrayEquals(bytes, read(source, 0, bytes.size))
        assertEquals(1, downloads.size)
        assertTrue(downloads.none { it.header("Authorization") != null })
    }

    @Test
    fun `the download URL comes from the whole item, since a selection drops it even when it names it`() {
        // As Graph does for a personal OneDrive.
        val selected = decode<WireItem>(client.call("GET", "${client.itemUrl(ref)}?\$select=id,size,@microsoft.graph.downloadUrl", Cancellation()).body)
        assertNull(selected.downloadUrl)

        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        assertEquals(1, fake.requests.count(::isFetch))
        assertTrue(fake.requests.none(::isContent))
    }

    @Test
    fun `when even the whole item gives no download URL, it comes from the redirect of the item's content, sent no access token`() {
        fake.itemGivesDownloadUrl = false
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        assertEquals(1, fake.requests.count(::isContent))
        assertEquals(1, downloads.size)
        assertTrue(downloads.none { it.header("Authorization") != null })
    }

    @Test
    fun `a download that drops resumes where it stopped, from a fresh URL`() {
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        val (first, second) = downloads
        assertEquals(null, first.header("Range"))
        assertEquals("bytes=100000-", second.header("Range"))
        assertNotEquals(first.path, second.path)
        assertEquals(2, fake.requests.count(::isFetch))
        assertTrue(fake.requests.none(::isContent))
    }

    @Test
    fun `a resume takes its fresh URL from the content's redirect when the item gives none`() {
        fake.itemGivesDownloadUrl = false
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        val (first, second) = downloads
        assertEquals("bytes=100000-", second.header("Range"))
        assertNotEquals(first.path, second.path)
        assertEquals(2, fake.requests.count(::isFetch))
        assertEquals(2, fake.requests.count(::isContent))
        assertTrue(downloads.none { it.header("Authorization") != null })
    }

    @Test
    fun `a refusal of the content's redirect ends the download as the item's fetch would`() {
        fake.itemGivesDownloadUrl = false
        fake.fail(FakeGraph.Fault.Status(404, code = "itemNotFound"), matches = ::isContent)
        assertEquals(GraphResult.NotFound, download())
        fake.fail(FakeGraph.Fault.Status(403, code = "accessDenied"), matches = ::isContent)
        assertEquals(403, (download() as GraphResult.Failed).status)
        assertTrue(sources.isEmpty())
        assertTrue(downloads.isEmpty())
    }

    @Test
    fun `a download that stalls resumes once it has gone its read timeout without a byte`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val client = GraphClient(tokens, fake.endpoints, GraphTimeouts(readMillis = 300))
        assertTrue(returnsAtOnce("The stalled download") { download(client = client) } is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        assertEquals("bytes=100000-", downloads[1].header("Range"))
    }

    @Test
    fun `a server that ignores Range sends the whole file, and the bytes already written are skipped`() {
        fake.ignoreRange = true
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        assertEquals("bytes=100000-", downloads[1].header("Range"))
    }

    @Test
    fun `a file that changes during the download ends it, and the bytes that arrived stay readable`() {
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.DropAfter { fake.write(file, Random(2).nextBytes(300_000)) }, matches = ::isRefetch)
        assertEquals(GraphResult.ChangedDuringDownload, download())
        val source = sources.single()
        assertEquals(DownloadStoppedException.Reason.CHANGED, source.stoppedBecause)
        assertArrayEquals(slice(0, 100_000), read(source, 0, 100_000))
        try {
            read(source, 200_000, 1000)
            fail("A read past the download did not fail")
        } catch (e: DownloadStoppedException) {
            assertEquals(DownloadStoppedException.Reason.CHANGED, e.reason)
        }
    }

    @Test
    fun `a download that HttpURLConnection sends again by itself, and that meets a newer version, ends as changed`() {
        // A GET whose connection drops before its answer is sent again by HttpURLConnection, before the download can fetch the
        // item again, so only the answers' ETags tell the versions apart.
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.DropAfter { fake.write(file, Random(2).nextBytes(300_000)) }, matches = ::isDownload)
        assertEquals(GraphResult.ChangedDuringDownload, download())
    }

    @Test
    fun `a fresh URL whose answers have an ETag of their own does not end a download of an unchanged file`() {
        fake.etagPerUrl = true
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
    }

    @Test
    fun `a download URL that keeps refusing while Graph answers ends the download as refused`() {
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.Status(403, code = "accessDenied"), times = 10, matches = ::isDownload)
        assertTrue(download() is GraphResult.Failed)
        assertEquals(DownloadStoppedException.Reason.FAILED, sources.single().stoppedBecause)
        assertEquals(1 + 5, downloads.size)
    }

    @Test
    fun `each failure the download tries again after is logged, without the URL`() {
        val logged = Collections.synchronizedList(ArrayList<String>())
        val logging = GraphClient(tokens, fake.endpoints, log = logged::add)
        fake.fail(FakeGraph.Fault.Status(401, code = "unauthenticated"), times = 10, matches = ::isDownload)
        assertTrue(download(client = logging) is GraphResult.Failed)
        assertEquals(4, logged.size)
        assertTrue(logged.toString(), logged.all { "401" in it && "://" !in it && "/download/" !in it })
    }

    @Test
    fun `refusals that bytes come between do not end the download`() {
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.Status(410, code = "gone"), times = 4, matches = ::isDownload)
        fake.fail(FakeGraph.Fault.Cut(50_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.Status(410, code = "gone"), times = 4, matches = ::isDownload)
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
    }

    @Test
    fun `Graph's own trouble with the download is not a refusal`() {
        fake.fail(FakeGraph.Fault.Status(500, code = "generalException"), times = 6, matches = ::isDownload)
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
    }

    @Test
    fun `a file deleted during the download ends it`() {
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.DropAfter { fake.delete(file) }, matches = ::isRefetch)
        assertEquals(GraphResult.NotFound, download())
        assertEquals(DownloadStoppedException.Reason.DELETED, sources.single().stoppedBecause)
    }

    @Test
    fun `a read waits for bytes that have not arrived, and returns once they have`() {
        val answer = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, answer), matches = ::isDownload)
        var result: GraphResult<Downloaded>? = null
        val downloading = thread(isDaemon = true) { result = download() }
        eventually("the first bytes") { sources.isNotEmpty() && sources.single().downloaded == 100_000L }
        var read: ByteArray? = null
        val reader = thread(isDaemon = true) { read = read(sources.single(), 250_000, 1000) }
        reader.join(200)
        assertTrue("The read did not wait", reader.isAlive)

        answer.countDown()
        reader.join(5_000)
        assertArrayEquals(slice(250_000, 1000), read)
        downloading.join(5_000)
        assertTrue(result is GraphResult.Success)
    }

    @Test
    fun `Cancel during a stalled download returns at once, ends it, and fails a read waiting for bytes`() {
        // The JDK's HttpURLConnection cannot disconnect while another thread reads, so the download ends at its read timeout.
        val client = GraphClient(tokens, fake.endpoints, GraphTimeouts(readMillis = 500))
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val cancel = Cancellation()
        var result: GraphResult<Downloaded>? = null
        val downloading = thread(isDaemon = true) { result = download(cancel, client) }
        eventually("the first bytes") { sources.isNotEmpty() && sources.single().downloaded == 100_000L }
        var failure: Exception? = null
        val reader = thread(isDaemon = true) { failure = runCatching { read(sources.single(), 250_000, 1000) }.exceptionOrNull() as Exception? }

        returnsAtOnce("Cancel") { cancel.cancel() }
        downloading.join(5_000)
        assertEquals(GraphResult.Cancelled, result)
        reader.join(5_000)
        assertEquals(DownloadStoppedException.Reason.CANCELLED, (failure as DownloadStoppedException).reason)
        // Cancel closed nothing: the bytes that arrived still read.
        assertArrayEquals(slice(1000, 1000), read(sources.single(), 1000, 1000))
    }

    @Test
    fun `closing the source wakes a read waiting for bytes, which fails`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val cancel = Cancellation()
        val downloading = thread(isDaemon = true) { download(cancel) }
        eventually("the first bytes") { sources.isNotEmpty() && sources.single().downloaded == 100_000L }
        var failure: Throwable? = null
        val reader = thread(isDaemon = true) { failure = runCatching { read(sources.single(), 250_000, 1000) }.exceptionOrNull() }
        reader.join(100)
        sources.single().close()
        reader.join(5_000)
        assertTrue("Expected the read to fail, got $failure", failure is com.rkeelan.rune.core.SourceChangedException)
        // A download keeps trying until it is cancelled, so it is, rather than left running into the tests after this one.
        cancel.cancel()
        downloading.join(5_000)
    }

    @Test
    fun `a download that loses the network keeps trying until it comes back`() {
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.Drop, times = 6, matches = ::isRefetch)
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        assertTrue(fake.requests.count(::isFetch) >= 4)
    }

    @Test
    fun `a download Graph throttles waits as it asks, then resumes`() {
        fake.fail(FakeGraph.Fault.Status(503, retryAfter = "0", code = "serviceNotAvailable"), matches = ::isDownload)
        assertTrue(download() is GraphResult.Success)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        assertEquals(2, downloads.size)
    }

    @Test
    fun `a download URL that has expired is replaced by a fresh one`() {
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.Status(401, code = "unauthenticated"), matches = ::isDownload)
        assertTrue(download() is GraphResult.Success)
        assertEquals(3, downloads.size)
        assertArrayEquals(bytes, Files.readAllBytes(into))
    }

    @Test
    fun `an empty file downloads without asking for its bytes`() {
        val empty = fake.addFile(fake.rootId, "Empty.md", ByteArray(0))
        val result = Download(client, ItemRef(fake.givenDriveId, empty), into, Cancellation()).run { sources += it }
        assertTrue(result is GraphResult.Success)
        assertEquals(0L, Files.size(into))
        assertTrue(downloads.isEmpty())
    }

    @Test
    fun `the fake, slowed from outside, sends a download at the rate it is given`() {
        val control = URI("${fake.origin}/fake/download-rate?bytesPerSecond=1000000").toURL().openConnection() as HttpURLConnection
        control.requestMethod = "POST"
        assertEquals(204, control.responseCode)
        assertEquals(1_000_000L, fake.downloadRate)
        val started = System.nanoTime()
        assertTrue(download() is GraphResult.Success)
        val millis = (System.nanoTime() - started) / 1_000_000
        assertTrue("300 KB at 1 MB a second took $millis ms", millis >= 250)
        assertArrayEquals(bytes, Files.readAllBytes(into))
    }

    /** Downloads the file until the download URL refuses it, 100,000 bytes in, and returns the source, which stopped then. */
    private fun refused(): DownloadSource {
        fake.fail(FakeGraph.Fault.Cut(100_000), matches = ::isDownload)
        fake.fail(FakeGraph.Fault.Status(403, code = "accessDenied"), times = 5, matches = ::isDownload)
        assertTrue(download() is GraphResult.Failed)
        return sources.single().also { assertEquals(DownloadStoppedException.Reason.FAILED, it.stoppedBecause) }
    }

    private fun resume(source: DownloadSource, began: () -> Unit = {}) = client.resumeDownload(ref, source, into, Cancellation(), began)

    @Test
    fun `a download that stopped resumes from where it stopped, through the same source, once the file is found unchanged`() {
        val source = refused()
        val before = downloads.size
        var began = false
        val result = resume(source) { began = true }
        assertTrue("Expected success, got $result", result is GraphResult.Success)
        assertTrue(began)
        assertEquals(source.opened, (result as GraphResult.Success).value.opened)
        assertNull(source.stoppedBecause)
        assertArrayEquals(bytes, Files.readAllBytes(into))
        assertArrayEquals(bytes, read(source, 0, bytes.size))
        assertEquals(1, downloads.size - before)
        assertEquals("bytes=100000-", downloads.last().header("Range"))
    }

    @Test
    fun `a resume that finds the file changed asks for none of its bytes, and leaves the source stopped as changed`() {
        val source = refused()
        val before = downloads.size
        fake.write(file, Random(2).nextBytes(300_000))
        var began = false
        assertEquals(GraphResult.ChangedDuringDownload, resume(source) { began = true })
        assertFalse(began)
        assertEquals(before, downloads.size)
        assertEquals(DownloadStoppedException.Reason.CHANGED, source.stoppedBecause)
        assertArrayEquals(slice(0, 100_000), Files.readAllBytes(into).copyOf(100_000))
        try {
            read(source, 200_000, 1000)
            fail("A read past the download did not fail")
        } catch (e: DownloadStoppedException) {
            assertEquals(DownloadStoppedException.Reason.CHANGED, e.reason)
        }
    }

    @Test
    fun `a resume whose first answer is of a newer version, by its ETag, ends as changed rather than stitching the two`() {
        val source = refused()
        // The item is fetched and found unchanged, and the file changes before its bytes are asked for; HttpURLConnection sends the
        // request again by itself, whose answer's ETag differs from the stopped download's last.
        fake.fail(FakeGraph.Fault.DropAfter { fake.write(file, Random(2).nextBytes(300_000)) }, matches = ::isDownload)
        assertEquals(GraphResult.ChangedDuringDownload, resume(source))
        assertEquals(DownloadStoppedException.Reason.CHANGED, source.stoppedBecause)
        assertEquals(100_000L, source.downloaded)
    }

    @Test
    fun `a resume that cannot reach Graph leaves the source stopped as it was`() {
        val source = refused()
        val offline = GraphClient(tokens, GraphEndpoints("http://127.0.0.1:9", "http://127.0.0.1:9"))
        assertTrue(offline.resumeDownload(ref, source, into, Cancellation()) is GraphResult.Failed)
        assertEquals(DownloadStoppedException.Reason.FAILED, source.stoppedBecause)
    }

    @Test
    fun `a folder is not downloaded`() {
        val folder = fake.addFolder(fake.rootId, "Notes")
        assertTrue(Download(client, ItemRef(fake.givenDriveId, folder), into, Cancellation()).run { sources += it } is GraphResult.Failed)
        assertTrue(sources.isEmpty())
    }

    private companion object {
        val ITEM_PATH = Regex("/v1\\.0/drives/[^/]+/items/[^/:]+")
    }
}
