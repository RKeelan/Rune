package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.eventually
import com.rkeelan.rune.core.returnsAtOnce
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Saving to OneDrive through an upload session: replacing the file only while its tag is the one recorded, resuming a dropped
 * fragment, asking before the bytes that complete the file go, learning from the file's hash whether a save whose last answer was
 * lost took effect, and deleting the session on Cancel and on failure, so that the file is left as it was.
 */
class UploadTest {
    private val fake = FakeGraph()
    private val tokens = AccessTokens(fake.clientId, MemoryStore(fake.signIn()), fake.endpoints)
    private val client = GraphClient(tokens, fake.endpoints)
    private val directory = Files.createTempDirectory("upload-test")
    private val from = directory.resolve("saved")
    private val releases = ArrayList<CountDownLatch>()

    private val fragment = 320 * 1024
    private val old = "The file as it was\n".toByteArray()
    private val file = fake.addFile(fake.rootId, "Log.md", old)
    private val ref = ItemRef(fake.givenDriveId, file)
    private val recorded = fake.cTagOf(file)

    // Three whole fragments and part of a fourth.
    private val bytes = Random(3).nextBytes(3 * fragment + 1000)
    private val lastStart = 3L * fragment

    @After
    fun tearDown() {
        releases.forEach { it.countDown() }
        fake.close()
        directory.toFile().deleteRecursively()
    }

    private fun release() = CountDownLatch(1).also(releases::add)

    private fun upload(
        content: ByteArray = bytes,
        ifMatch: String? = recorded,
        cancel: Cancellation = Cancellation(),
        progress: (Long, Long) -> Unit = { _, _ -> },
        committing: (String) -> Boolean = { true },
    ): GraphResult<GraphItem> {
        Files.write(from, content)
        return Upload(client, ref, from, ifMatch, cancel, progress, committing, fragmentSize = fragment, firstWaitMillis = 10).run()
    }

    private fun isFragment(request: FakeGraph.Recorded) = request.method == "PUT" && request.path.startsWith("/upload/")

    private fun isFragmentFrom(start: Long) = { request: FakeGraph.Recorded ->
        isFragment(request) &&
            request.header("Content-Range")!!.startsWith("bytes $start-")
    }

    private fun isSession(request: FakeGraph.Recorded) = request.path.startsWith("/upload/")

    private fun isCreate(request: FakeGraph.Recorded) = request.path.endsWith("/createUploadSession")

    private val fragments get() = fake.requests.filter(::isFragment)

    private fun content() = fake.item(file)!!.content

    private fun <T> success(result: GraphResult<T>): T {
        assertTrue("Expected success, got $result", result is GraphResult.Success)
        return (result as GraphResult.Success).value
    }

    @Test
    fun `uploads a file in fragments, only while its tag is the one recorded, and gives its new stamp`() {
        val saved = success(upload())
        assertArrayEquals(bytes, content())
        assertEquals(fake.cTagOf(file), saved.stamp.tag)
        assertNotEquals(recorded, saved.stamp.tag)
        assertEquals(bytes.size.toLong(), saved.stamp.size)
        assertEquals(recorded, fake.requests.single(::isCreate).header("If-Match"))
        val total = bytes.size
        assertEquals(
            listOf("bytes 0-327679/$total", "bytes 327680-655359/$total", "bytes 655360-983039/$total", "bytes 983040-${total - 1}/$total"),
            fragments.map { it.header("Content-Range") },
        )
        assertTrue(fake.requests.filter(::isSession).none { it.header("Authorization") != null })
        assertEquals(0, fake.openSessions)
    }

    @Test
    fun `creates the session with no fileSize, which a personal OneDrive refuses`() {
        success(upload())
        val expected = buildJsonObject { putJsonObject("item") { put("@microsoft.graph.conflictBehavior", "replace") } }
        assertEquals(expected, Json.parseToJsonElement(fake.requests.single(::isCreate).body.decodeToString()))
    }

    @Test
    fun `the fake refuses a session whose item gives fileSize, as a personal OneDrive does`() {
        val body = """{"item":{"@microsoft.graph.conflictBehavior":"replace","fileSize":${bytes.size}}}""".toByteArray()
        val refused = assertThrows(StatusException::class.java) {
            client.call("POST", "${client.itemUrl(ref)}/createUploadSession", Cancellation(), RequestBody.of(body), "application/json")
        }
        assertEquals(400, refused.status)
        assertEquals("invalidRequest", refused.code)
        assertEquals(0, fake.openSessions)
    }

    @Test
    fun `the client's own fragments are 10 MiB, a multiple of 320 KiB`() {
        assertEquals(10 * 1024 * 1024, Upload.FRAGMENT_SIZE)
        assertEquals(0, Upload.FRAGMENT_SIZE % (320 * 1024))
        Files.write(from, bytes)
        assertTrue(client.upload(ref, from, recorded, Cancellation()) is GraphResult.Success)
        assertArrayEquals(bytes, content())
    }

    @Test
    fun `tells how much Graph has received as it goes`() {
        val told = ArrayList<Pair<Long, Long>>()
        success(upload(progress = { done, total -> told += done to total }))
        val total = bytes.size.toLong()
        assertEquals(listOf(fragment.toLong(), 2L * fragment, lastStart, total).map { it to total }, told)
    }

    @Test
    fun `asks once, with the file's hash, before the bytes that complete the file, and not before`() {
        val asked = ArrayList<String>()
        var received = 0
        success(
            upload(committing = { hash ->
                asked += hash
                received = fragments.size
                assertArrayEquals("the file is not yet committed", old, content())
                true
            }),
        )
        assertEquals(listOf(fake.hashOf(file)), asked)
        assertEquals("the fragments before the last had been received", 3, received)
    }

    @Test
    fun `told not to go on, it leaves the last fragment unfinished, and the file as it was`() {
        assertEquals(GraphResult.Cancelled, upload(committing = { false }))
        assertArrayEquals(old, content())
        eventually("the session's deletion") { fake.openSessions == 0 }
    }

    @Test
    fun `an empty document asks before its PUT, and told not to go on, sends none`() {
        val asked = ArrayList<String>()
        assertEquals(
            GraphResult.Cancelled,
            upload(ByteArray(0), committing = {
                asked += it
                false
            }),
        )
        assertEquals(listOf(QuickXorHash().base64()), asked)
        assertTrue(fake.requests.none { it.method == "PUT" })
        assertArrayEquals(old, content())
    }

    @Test
    fun `a file changed since its tag was recorded is not replaced`() {
        fake.write(file, "Changed elsewhere\n".toByteArray())
        assertEquals(GraphResult.PreconditionFailed, upload())
        assertArrayEquals("Changed elsewhere\n".toByteArray(), content())
        assertTrue(fragments.isEmpty())
    }

    @Test
    fun `Overwrite replaces the file whatever its tag`() {
        fake.write(file, "Changed elsewhere\n".toByteArray())
        success(upload(ifMatch = null))
        assertArrayEquals(bytes, content())
        assertEquals(null, fake.requests.single(::isCreate).header("If-Match"))
    }

    @Test
    fun `a file deleted from OneDrive is not found`() {
        fake.delete(file)
        assertEquals(GraphResult.NotFound, upload())
    }

    @Test
    fun `a dropped fragment resumes from where the session expects the next byte`() {
        fake.fail(FakeGraph.Fault.Drop, matches = isFragmentFrom(fragment.toLong()))
        success(upload())
        assertArrayEquals(bytes, content())
        assertTrue(fake.requests.any { it.method == "GET" && isSession(it) })
        assertEquals(2, fragments.count(isFragmentFrom(fragment.toLong())))
    }

    @Test
    fun `a 503 for a fragment waits as Graph asks, then resumes`() {
        fake.fail(FakeGraph.Fault.Status(503, retryAfter = "0", code = "serviceNotAvailable"), matches = isFragmentFrom(fragment.toLong()))
        success(upload())
        assertArrayEquals(bytes, content())
    }

    @Test
    fun `a lost answer to the last fragment is confirmed by the file's hash`() {
        fake.fail(FakeGraph.Fault.LoseAnswer, matches = isFragmentFrom(lastStart))
        val saved = success(upload())
        assertArrayEquals(bytes, content())
        assertEquals(fake.cTagOf(file), saved.stamp.tag)
        assertEquals(fake.hashOf(file), saved.quickXorHash)
    }

    @Test
    fun `a last fragment that never arrived is sent again, since the session still expects it`() {
        fake.fail(FakeGraph.Fault.Drop, matches = isFragmentFrom(lastStart))
        success(upload())
        assertArrayEquals(bytes, content())
        assertEquals(2, fragments.count(isFragmentFrom(lastStart)))
    }

    @Test
    fun `after a lost answer, a change from another device is told from the save`() {
        val elsewhere = "Changed elsewhere\n".toByteArray()
        fake.fail(
            FakeGraph.Fault.DropAfter {
                fake.write(file, elsewhere)
                fake.expireSessions()
            },
            matches = isFragmentFrom(lastStart),
        )
        assertEquals(GraphResult.PreconditionFailed, upload())
        assertArrayEquals(elsewhere, content())
    }

    @Test
    fun `after a lost answer, a save that did not take effect leaves the file as it was`() {
        fake.fail(FakeGraph.Fault.DropAfter { fake.expireSessions() }, matches = isFragmentFrom(lastStart))
        assertTrue(upload() is GraphResult.Failed)
        assertArrayEquals(old, content())
    }

    @Test
    fun `a session gone once the last fragment was sent is confirmed by the file's hash`() {
        fake.fail(FakeGraph.Fault.StatusAfter(500), matches = isFragmentFrom(lastStart))
        val saved = success(upload())
        assertArrayEquals(bytes, content())
        assertEquals(fake.cTagOf(file), saved.stamp.tag)
    }

    @Test
    fun `after a lost answer, a file Graph gives no hash for is unconfirmed`() {
        fake.givesHashes = false
        fake.fail(FakeGraph.Fault.LoseAnswer, matches = isFragmentFrom(lastStart))
        assertEquals(GraphResult.Unconfirmed, upload())
    }

    @Test
    fun `after a lost answer, a file that still has the recorded tag did not take the upload, even without a hash`() {
        fake.givesHashes = false
        fake.fail(FakeGraph.Fault.DropAfter { fake.expireSessions() }, matches = isFragmentFrom(lastStart))
        assertTrue(upload() is GraphResult.Failed)
        assertArrayEquals(old, content())
    }

    @Test
    fun `after a lost answer, a sign-in Graph refuses leaves the upload unconfirmed`() {
        fake.fail(FakeGraph.Fault.LoseAnswer, matches = isFragmentFrom(lastStart))
        fake.fail(FakeGraph.Fault.Status(401, code = "InvalidAuthenticationToken"), times = 2, matches = { it.method == "GET" && it.path.startsWith("/v1.0/") })
        assertEquals(GraphResult.Unconfirmed, upload())
    }

    @Test
    fun `a lost answer that Graph cannot be asked about is unconfirmed`() {
        fake.fail(FakeGraph.Fault.LoseAnswer, matches = isFragmentFrom(lastStart))
        fake.fail(FakeGraph.Fault.Drop, times = 10, matches = { it.method == "GET" && it.path.startsWith("/v1.0/") })
        assertEquals(GraphResult.Unconfirmed, upload())
    }

    @Test
    fun `if OneDrive checks the tag again as the last fragment commits, a change made during the upload is reported`() {
        fake.recheckIfMatchAtCommit = true
        fake.fail(FakeGraph.Fault.DropAfter { fake.write(file, "Changed elsewhere\n".toByteArray()) }, matches = isFragmentFrom(fragment.toLong()))
        assertEquals(GraphResult.PreconditionFailed, upload())
        assertArrayEquals("Changed elsewhere\n".toByteArray(), content())
    }

    @Test
    fun `Cancel during a stalled fragment returns at once, and deletes the session`() {
        fake.fail(FakeGraph.Fault.Stall(release()), matches = isFragmentFrom(fragment.toLong()))
        val cancel = Cancellation()
        var result: GraphResult<GraphItem>? = null
        val uploading = thread(isDaemon = true) { result = upload(cancel = cancel) }
        fake.awaitStall()
        returnsAtOnce("Cancel") { cancel.cancel() }
        uploading.join(5_000)
        assertEquals(GraphResult.Cancelled, result)
        eventually("the session's deletion") { fake.requests.any { it.method == "DELETE" && isSession(it) } }
        assertEquals(0, fake.openSessions)
        assertArrayEquals(old, content())
    }

    @Test
    fun `a fragment Graph refuses fails the upload, and deletes the session`() {
        fake.fail(FakeGraph.Fault.Status(400, code = "invalidRequest"), matches = isFragmentFrom(fragment.toLong()))
        val result = upload()
        assertTrue(result is GraphResult.Failed && result.status == 400)
        assertEquals(0, fake.openSessions)
        assertArrayEquals(old, content())
    }

    @Test
    fun `an upload that makes no progress gives up, and deletes the session`() {
        fake.fail(FakeGraph.Fault.Drop, times = 100, matches = isFragmentFrom(fragment.toLong()))
        assertTrue(upload() is GraphResult.Failed)
        assertEquals(0, fake.openSessions)
        assertArrayEquals(old, content())
    }

    @Test
    fun `an empty document is saved with a single PUT, only while the file's tag is the one recorded`() {
        val saved = success(upload(ByteArray(0)))
        assertEquals(0, content().size)
        assertEquals(fake.cTagOf(file), saved.stamp.tag)
        val put = fake.requests.single { it.method == "PUT" }
        assertTrue(put.path.endsWith("/content"))
        assertEquals(recorded, put.header("If-Match"))
        assertTrue(fake.requests.none(::isCreate))
    }

    @Test
    fun `an empty document is not saved over a file changed since its tag was recorded`() {
        fake.write(file, "Changed elsewhere\n".toByteArray())
        assertEquals(GraphResult.PreconditionFailed, upload(ByteArray(0)))
        assertArrayEquals("Changed elsewhere\n".toByteArray(), content())
    }
}
