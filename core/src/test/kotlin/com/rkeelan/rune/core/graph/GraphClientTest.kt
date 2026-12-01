package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.eventually
import com.rkeelan.rune.core.returnsAtOnce
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * Graph's calls against the fake: listing a folder across pages, fetching items, creating an empty file or folder without ever
 * replacing an item, and what becomes of a call Graph refuses, throttles, stalls, or drops, or whose answer is lost.
 */
class GraphClientTest {
    private val fake = FakeGraph()
    private val store = MemoryStore(fake.signIn())
    private val tokens = AccessTokens(fake.clientId, store, fake.endpoints)
    private val client = GraphClient(tokens, fake.endpoints)
    private val releases = ArrayList<CountDownLatch>()
    private val others = ArrayList<FakeGraph>()

    @After
    fun tearDown() {
        releases.forEach { it.countDown() }
        fake.close()
        others.forEach { it.close() }
    }

    private fun release() = CountDownLatch(1).also(releases::add)

    private fun <T> success(result: GraphResult<T>): T {
        assertTrue("Expected success, got $result", result is GraphResult.Success)
        return (result as GraphResult.Success).value
    }

    private fun isCreate(request: FakeGraph.Recorded) = request.method == "PUT"

    private fun isRoot(request: FakeGraph.Recorded) = request.path == "/v1.0/me/drive/root"

    @Test
    fun `lists a folder across every page of Graph's listing`() {
        val folder = fake.addFolder(fake.rootId, "Notes")
        val names = (1..5).map { "note $it.md" }
        names.forEach { fake.addFile(folder, it, it.toByteArray()) }
        fake.pageSize = 2

        val items = success(client.children(ItemRef(fake.givenDriveId, folder), Cancellation()))
        assertEquals(names, items.map { it.name })
        val pages = fake.graphRequests.filter { it.path.endsWith("/children") }
        assertEquals(3, pages.size)
        assertTrue(pages.all { it.header("Authorization") != null })
        assertTrue(pages.all { it.query["\$select"] != null })
    }

    @Test
    fun `an item gives what the picker shows and what stamps a file`() {
        val folder = fake.addFolder(fake.rootId, "Notes")
        val file = fake.addFile(folder, "Log.md", ByteArray(1234))
        val items = success(client.children(ItemRef(fake.givenDriveId, fake.rootId), Cancellation()))
        val notes = items.single()
        assertTrue(notes.isFolder)
        assertNull(notes.stamp.tag)
        assertEquals(1, notes.childCount)

        val log = success(client.children(notes.ref, Cancellation())).single()
        assertFalse(log.isFolder)
        assertNull(log.childCount)
        assertEquals("Log.md", log.name)
        assertEquals(FileStamp(1234L, fake.item(file)!!.modified.toEpochMilli(), "\"c:{$file},1\""), log.stamp)
        assertEquals(ItemRef(fake.givenDriveId, file), log.ref)
        assertEquals(ItemRef(fake.givenDriveId, folder), log.parent)
    }

    @Test
    fun `an item's key is the same whether it comes from a listing or a fetch`() {
        val file = fake.addFile(fake.rootId, "Log.md", ByteArray(3))
        val listed = success(client.children(success(client.root(Cancellation())).ref, Cancellation())).single()
        // The same file, named by its drive's ID with the leading zero Graph's listing drops.
        val fetched = success(client.item(ItemRef(fake.driveId, file), Cancellation()))
        assertEquals("onedrive:${fake.normalDriveId}/${file.lowercase()}", listed.ref.key)
        assertEquals(listed.ref.key, fetched.ref.key)
    }

    @Test
    fun `the root is the drive's root folder`() {
        val root = success(client.root(Cancellation()))
        assertTrue(root.isFolder)
        assertEquals(fake.root, root.ref)
    }

    @Test
    fun `an item that is not there is not found`() {
        assertEquals(GraphResult.NotFound, client.item(ItemRef(fake.givenDriveId, "${fake.driveId}!sgone"), Cancellation()))
        assertEquals(GraphResult.NotFound, client.children(ItemRef(fake.givenDriveId, "${fake.driveId}!sgone"), Cancellation()))
    }

    @Test
    fun `a next page that Graph says is elsewhere is not fetched, and no token goes there`() {
        val elsewhere = FakeGraph().also(others::add)
        fake.addFile(fake.rootId, "a.md", ByteArray(0))
        fake.addFile(fake.rootId, "b.md", ByteArray(0))
        fake.pageSize = 1
        fake.nextLinkOrigin = elsewhere.origin

        assertTrue(client.children(fake.root, Cancellation()) is GraphResult.Failed)
        assertTrue(elsewhere.requests.isEmpty())
    }

    @Test
    fun `an access token Graph refuses is refreshed and the call sent once more`() {
        success(client.root(Cancellation()))
        fake.expireAccessTokens()
        success(client.root(Cancellation()))
        assertEquals(2, fake.tokenRequests.size)
        assertEquals(3, fake.graphRequests.size)
    }

    @Test
    fun `a fresh access token Graph also refuses needs sign-in, and keeps the refresh token`() {
        success(client.root(Cancellation()))
        fake.fail(FakeGraph.Fault.Status(401, code = "InvalidAuthenticationToken"), times = 2, matches = ::isRoot)
        assertEquals(GraphResult.SignInNeeded, client.root(Cancellation()))
        assertTrue(fake.isRefreshTokenValid(store.token!!))
    }

    @Test
    fun `New file creates an empty file`() {
        val created = success(client.createEmptyFile(fake.root, "New.md", Cancellation()))
        assertEquals("New.md", created.name)
        assertEquals(0L, created.stamp.size)
        assertEquals(listOf("New.md"), fake.childNames(fake.rootId))
        assertEquals("fail", fake.graphRequests.single(::isCreate).query["@microsoft.graph.conflictBehavior"])
    }

    @Test
    fun `New file never replaces a file of the same name`() {
        val existing = fake.addFile(fake.rootId, "Log.md", "kept".toByteArray())
        assertEquals(GraphResult.Conflict("nameAlreadyExists"), client.createEmptyFile(fake.root, "Log.md", Cancellation()))
        assertArrayEquals("kept".toByteArray(), fake.item(existing)!!.content)
        assertEquals(1, fake.item(existing)!!.version)
    }

    @Test
    fun `a name with spaces, colons, and slashes is sent whole`() {
        val name = "A b: c/d #1 + é.md"
        assertEquals(name, success(client.createEmptyFile(fake.root, name, Cancellation())).name)
        assertEquals(listOf(name), fake.childNames(fake.rootId))
    }

    @Test
    fun `a lost answer to New file leaves the file made, and asking again finds it`() {
        fake.fail(FakeGraph.Fault.LoseAnswer, matches = ::isCreate)
        assertTrue(client.createEmptyFile(fake.root, "New.md", Cancellation()) is GraphResult.Failed)
        assertEquals(listOf("New.md"), fake.childNames(fake.rootId))
        assertEquals(GraphResult.Conflict("nameAlreadyExists"), client.createEmptyFile(fake.root, "New.md", Cancellation()))
    }

    @Test
    fun `New folder creates a folder with a POST that names it and asks to fail on a name taken`() {
        val created = success(client.createFolder(fake.root, "Archive", Cancellation()))
        assertEquals("Archive", created.name)
        assertTrue(created.isFolder)
        assertEquals(fake.rootId, created.parent?.itemId)
        assertTrue(fake.item(created.ref.itemId)!!.isFolder)
        val post = fake.graphRequests.single { it.method == "POST" }
        assertTrue(post.path, post.path.endsWith("/items/${fake.rootId}/children"))
        val body = buildJsonObject {
            put("name", "Archive")
            putJsonObject("folder") {}
            put("@microsoft.graph.conflictBehavior", "fail")
        }
        assertEquals(body, Json.parseToJsonElement(post.body.decodeToString()))
    }

    @Test
    fun `New folder never replaces an item of the same name, whatever its case`() {
        val existing = fake.addFile(fake.rootId, "Archive", "kept".toByteArray())
        assertEquals(GraphResult.Conflict("nameAlreadyExists"), client.createFolder(fake.root, "archive", Cancellation()))
        assertArrayEquals("kept".toByteArray(), fake.item(existing)!!.content)
        assertEquals(listOf("Archive"), fake.childNames(fake.rootId))
    }

    @Test
    fun `Rename renames the item with a PATCH, keeping its cTag`() {
        val id = fake.addFile(fake.rootId, "Log.md", "kept".toByteArray())
        val tag = fake.cTagOf(id)
        val renamed = success(client.rename(ItemRef(fake.givenDriveId, id), "Journal.md", ifMatch = null, Cancellation()))
        assertEquals("Journal.md", renamed.name)
        assertEquals(tag, renamed.stamp.tag)
        assertEquals(listOf("Journal.md"), fake.childNames(fake.rootId))
        val patch = fake.graphRequests.single { it.method == "PATCH" }
        assertEquals("fail", patch.query["@microsoft.graph.conflictBehavior"])
        assertEquals("{\"name\":\"Journal.md\"}", patch.body.decodeToString())
    }

    @Test
    fun `Rename with If-Match renames only an item unchanged since its eTag was given`() {
        val id = fake.addFile(fake.rootId, "Log.md", "kept".toByteArray())
        val ref = ItemRef(fake.givenDriveId, id)
        val eTag = success(client.item(ref, Cancellation())).eTag!!
        fake.write(id, "changed elsewhere".toByteArray())
        assertEquals(GraphResult.PreconditionFailed, client.rename(ref, "Journal.md", eTag, Cancellation()))
        assertEquals(listOf("Log.md"), fake.childNames(fake.rootId))

        val now = success(client.item(ref, Cancellation())).eTag!!
        assertEquals("Journal.md", success(client.rename(ref, "Journal.md", now, Cancellation())).name)
        assertEquals(now, fake.graphRequests.last { it.method == "PATCH" }.header("If-Match"))
    }

    @Test
    fun `Rename never takes a name already in the folder, whatever its case`() {
        val id = fake.addFile(fake.rootId, "Log.md", "kept".toByteArray())
        fake.addFile(fake.rootId, "Ideas.md", ByteArray(0))
        assertEquals(GraphResult.Conflict("nameAlreadyExists"), client.rename(ItemRef(fake.givenDriveId, id), "ideas.MD", ifMatch = null, Cancellation()))
        assertEquals(listOf("Log.md", "Ideas.md"), fake.childNames(fake.rootId))
    }

    @Test
    fun `Rename can change only the case of a name`() {
        val id = fake.addFile(fake.rootId, "log.md", ByteArray(0))
        assertEquals("Log.md", success(client.rename(ItemRef(fake.givenDriveId, id), "Log.md", ifMatch = null, Cancellation())).name)
    }

    @Test
    fun `Rename of a file that is gone is not found`() {
        val id = fake.addFile(fake.rootId, "Log.md", ByteArray(0))
        fake.delete(id)
        assertEquals(GraphResult.NotFound, client.rename(ItemRef(fake.givenDriveId, id), "Journal.md", ifMatch = null, Cancellation()))
    }

    @Test
    fun `Rename without a server is offline`() {
        val id = fake.addFile(fake.rootId, "Log.md", ByteArray(0))
        success(client.root(Cancellation()))
        fake.close()
        val result = client.rename(ItemRef(fake.givenDriveId, id), "Journal.md", ifMatch = null, Cancellation())
        assertTrue("Expected offline, got $result", result is GraphResult.Failed && result.offline)
    }

    @Test
    fun `a dropped connection fails the call`() {
        // HttpURLConnection sends a GET whose connection drops once more by itself, so every attempt is dropped.
        fake.fail(FakeGraph.Fault.Drop, times = 10, matches = ::isRoot)
        val result = client.root(Cancellation())
        assertTrue("Expected a failure, got $result", result is GraphResult.Failed && !result.offline)
    }

    @Test
    fun `a server that cannot be reached is offline`() {
        success(client.root(Cancellation()))
        fake.close()
        val result = client.root(Cancellation())
        assertTrue("Expected offline, got $result", result is GraphResult.Failed && result.offline)
    }

    @Test
    fun `a 429 waits as long as Retry-After asks, then sends the call again`() {
        fake.fail(FakeGraph.Fault.Status(429, retryAfter = "1", code = "TooManyRequests"), matches = ::isRoot)
        val started = System.nanoTime()
        success(client.root(Cancellation()))
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 950)
        assertEquals(2, fake.graphRequests.count(::isRoot))
    }

    @Test
    fun `a 503 is sent again too`() {
        fake.fail(FakeGraph.Fault.Status(503, retryAfter = "0", code = "serviceNotAvailable"), times = 2, matches = ::isRoot)
        success(client.root(Cancellation()))
        assertEquals(3, fake.graphRequests.count(::isRoot))
    }

    @Test
    fun `throttling that goes on gives up after five waits`() {
        fake.fail(FakeGraph.Fault.Status(429, retryAfter = "0", code = "TooManyRequests"), times = 10, matches = ::isRoot)
        val result = client.root(Cancellation())
        assertTrue(result is GraphResult.Failed && result.status == 429)
        assertEquals(Http.MAX_WAITS + 1, fake.graphRequests.count(::isRoot))
    }

    @Test
    fun `the waits for Retry-After are its seconds, its date, or a doubling second`() {
        val http = Http(GraphTimeouts()) { 1_000_000L }
        assertEquals(7_000L, http.retryDelay(" 7 ", 0))
        assertEquals(5_000L, http.retryDelay("Thu, 01 Jan 1970 00:16:45 GMT", 0))
        assertEquals(1_000L, http.retryDelay(null, 0))
        assertEquals(8_000L, http.retryDelay("soon", 3))
    }

    @Test
    fun `no wait for Retry-After is longer than five minutes`() {
        val http = Http(GraphTimeouts()) { 1_000_000L }
        val ceiling = Http.MAX_RETRY_DELAY_MILLIS
        assertEquals(300_000L, ceiling)
        assertEquals(ceiling, http.retryDelay("301", 0))
        assertEquals(ceiling, http.retryDelay("86400", 0))
        assertEquals(ceiling, http.retryDelay(Long.MAX_VALUE.toString(), 0))
        assertEquals(ceiling, http.retryDelay("9".repeat(30), 0))
        assertEquals(ceiling, http.retryDelay("Fri, 02 Jan 1970 00:00:00 GMT", 0))
        assertEquals(299_000L, http.retryDelay("299", 0))
    }

    @Test
    fun `Cancel during a wait for Retry-After returns at once`() {
        fake.fail(FakeGraph.Fault.Status(429, retryAfter = "60", code = "TooManyRequests"), matches = ::isRoot)
        val cancel = Cancellation()
        var result: GraphResult<GraphItem>? = null
        val caller = thread(isDaemon = true) { result = client.root(cancel) }
        eventually("the throttled call") { fake.graphRequests.any(::isRoot) }
        returnsAtOnce("Cancel") { cancel.cancel() }
        caller.join(5_000)
        assertEquals(GraphResult.Cancelled, result)
    }

    @Test
    fun `Cancel while Graph has not answered ends the call at once`() {
        success(client.root(Cancellation()))
        fake.fail(FakeGraph.Fault.Stall(release()), matches = ::isRoot)
        val cancel = Cancellation()
        var result: GraphResult<GraphItem>? = null
        val caller = thread(isDaemon = true) { result = client.root(cancel) }
        fake.awaitStall()
        returnsAtOnce("Cancel") { cancel.cancel() }
        caller.join(5_000)
        assertFalse("The call waited", caller.isAlive)
        assertEquals(GraphResult.Cancelled, result)
    }

    @Test
    fun `Cancel while an answer has stopped arriving returns at once, and the call ends by its read timeout`() {
        // The JDK's HttpURLConnection, unlike Android's, cannot disconnect while another thread reads the body.
        val client = GraphClient(tokens, fake.endpoints, GraphTimeouts(readMillis = 500))
        success(client.root(Cancellation()))
        fake.fail(FakeGraph.Fault.StallBody(release()), matches = ::isRoot)
        val cancel = Cancellation()
        var result: GraphResult<GraphItem>? = null
        val caller = thread(isDaemon = true) { result = client.root(cancel) }
        fake.awaitStall()
        returnsAtOnce("Cancel") { cancel.cancel() }
        caller.join(5_000)
        assertEquals(GraphResult.Cancelled, result)
    }

    @Test
    fun `an answer that stops arriving fails the call once its read timeout passes`() {
        val client = GraphClient(tokens, fake.endpoints, GraphTimeouts(readMillis = 300))
        success(client.root(Cancellation()))
        fake.fail(FakeGraph.Fault.StallBody(release()), matches = ::isRoot)
        val result = returnsAtOnce("The stalled call") { client.root(Cancellation()) }
        assertTrue(result is GraphResult.Failed)
    }

    @Test
    fun `a call made once cancelled sends nothing`() {
        val cancel = Cancellation().apply { cancel() }
        assertEquals(GraphResult.Cancelled, client.root(cancel))
        assertTrue(fake.requests.isEmpty())
    }
}
