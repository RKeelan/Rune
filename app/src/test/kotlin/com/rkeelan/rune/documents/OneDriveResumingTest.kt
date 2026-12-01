package com.rkeelan.rune.documents

import com.rkeelan.rune.core.graph.FakeGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/**
 * Resuming a file in OneDrive that stopped arriving once the editor showed it, against the fake Graph: the file arriving whole,
 * with the document's edits, once the file is found unchanged; a file changed meanwhile never stitched from two versions; and a
 * resume asked for twice, or cut short by closing the document, downloading nothing twice and leaving nothing behind.
 */
@RunWith(RobolectricTestRunner::class)
class OneDriveResumingTest : OneDriveTesting() {
    /** A fetch of the whole item, as a download makes for its URL, once a download has begun. */
    private fun isRefetch(request: FakeGraph.Recorded) =
        request.method == "GET" && request.path.startsWith("/v1.0/drives/") && !request.path.endsWith("/content") &&
            "\$select" !in request.query && fake.requests.any(::isDownload)

    private val downloadRequests get() = fake.requests.filter(::isDownload)

    /**
     * Log.md, opened and edited, whose download stopped 100,000 bytes in because Graph asked for a sign-in, as when the sign-in
     * expires while it arrives.
     */
    private fun stopped(): OpenDocument {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        // Graph refuses the token, and then the refreshed one, as it does a sign-in that has expired.
        fake.fail(FakeGraph.Fault.Status(401, code = "InvalidAuthenticationToken"), times = 2, matches = ::isRefetch)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        release.countDown()
        waitFor("the download to stop") { document.arrivalStopped != null }
        assertEquals("Sign-in expired; only part arrived. Edits kept.", document.arrivalStopped)
        assertTrue(document.changedOnDisk)
        return document
    }

    @Test
    fun `a file that stopped arriving arrives whole once resumed, from where it stopped, with its edits`() {
        val document = stopped()
        documents.resumeArrivals()

        waitFor("the download to become the original") { !document.readsFile }
        assertNull(document.arrivalStopped)
        assertFalse(document.changedOnDisk)
        assertFalse(document.fileChanged)
        assertEquals("# Today\n$text", text(document))
        assertTrue(document.dirty)
        assertEquals(2, downloadRequests.size)
        assertEquals("bytes=100000-", downloadRequests.last().header("Range"))
        assertEquals(emptyList<String>(), downloads(document.key))
        assertEquals(1, files(document.key).count { it.startsWith("original-copy-") })
        waitFor("the line index") { document.indexed == 1f }
        // The line typed, the lines of the file, and the empty line after its last line break.
        assertEquals(10_002L, document.lineCount)
    }

    @Test
    fun `a Markdown file whose highlighting stopped with its download is highlighted again once resumed, past where it stopped`() {
        val document = stopped()
        // Typing set the highlighter lexing on through the document, which reached where the download stopped.
        waitFor("highlighting to stop") { ShadowLog.getLogs().any { "highlighting Log.md stopped" in it.msg } }
        documents.resumeArrivals()
        waitFor("the download to become the original") { !document.readsFile }

        val tree = document.document.tree
        val lastLine = tree.length - "a line of a log kept in OneDrive\n".length
        document.requestHighlighting(lastLine, 1) {}
        // Exact only once lexing on through the document has passed where the download stopped.
        waitFor("the last line's exact highlighting") { document.highlights()?.let { it.version === tree && it.exact } == true }
    }

    @Test
    fun `a file that stopped arriving cannot be renamed until it has arrived whole, since a rename may change the tag a resume checks`() {
        val document = stopped()
        assertTrue(document.isPartial)
        assertFalse(document.canRename)

        documents.resumeArrivals()
        waitFor("the download to become the original") { !document.readsFile }
        assertFalse(document.isPartial)
        assertTrue(document.canRename)
    }

    @Test
    fun `a file changed on OneDrive since it stopped arriving is not resumed, and says it changed`() {
        val document = stopped()
        fake.write(logId, "changed elsewhere\n".toByteArray())
        documents.resumeArrivals()

        waitFor("the resume to end") { document.arrivalStopped != "Sign-in expired; only part arrived. Edits kept." }
        assertEquals("Changed on OneDrive; only part arrived. Edits kept.", document.arrivalStopped)
        assertEquals("no bytes of the new version were asked for", 1, downloadRequests.size)
        assertTrue(document.changedOnDisk)
        assertTrue(document.readsFile)
        assertEquals("# Today\na line", String(document.document.tree.bytes(0, 14)))

        // A file that changed is not resumed again.
        documents.resumeArrivals()
        Thread.sleep(200)
        main.idle()
        assertEquals(1, downloadRequests.size)
    }

    @Test
    fun `a resume asked for twice downloads the rest once`() {
        val document = stopped()
        val release = release()
        fake.fail(FakeGraph.Fault.Stall(release), matches = ::isRefetch)
        val fetches = fake.requests.count(::isRefetch)
        documents.resumeArrivals()
        waitFor("the resume to fetch the item") { fake.requests.count(::isRefetch) > fetches }
        documents.resumeArrivals()
        main.idle()
        documents.resumeArrivals()
        release.countDown()

        waitFor("the download to become the original") { !document.readsFile }
        assertEquals("# Today\n$text", text(document))
        assertEquals(2, downloadRequests.size)
        // The resume's fetch of the item, and none for a second resume.
        assertEquals(fetches + 1, fake.requests.count(::isRefetch))
        Thread.sleep(200)
        main.idle()
        documents.resumeArrivals()
        assertEquals(2, downloadRequests.size)
    }

    @Test
    fun `closing a document while its download resumes stops the resume and deletes the download`() {
        val document = stopped()
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(10_000, release), matches = ::isDownload)
        documents.resumeArrivals()
        waitFor("the resume to begin") { downloadRequests.size == 2 && document.isArriving }
        documents.close(document)
        documents.finishClose(document)
        release.countDown()

        val directory = host.journalDirectory(document.key)
        waitFor("the journal and the download to be deleted") { directory.listFiles().isNullOrEmpty() }
        val requests = downloadRequests.size
        Thread.sleep(700)
        assertEquals("the download is not resumed again", requests, downloadRequests.size)
    }
}
