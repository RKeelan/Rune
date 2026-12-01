package com.rkeelan.rune.documents

import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.canSave
import com.rkeelan.rune.core.graph.DownloadStoppedException
import com.rkeelan.rune.core.graph.FakeGraph
import com.rkeelan.rune.core.graph.GraphEndpoints
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.core.graph.OneDriveKey
import com.rkeelan.rune.editorStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Opening a file in OneDrive, against the fake Graph: the editor showing once the file's first page has arrived, the download
 * becoming the document's original once whole, and replaying without the network; a file changed on OneDrive meanwhile, or after a
 * whole download that could not become the original, or during a download whose answer runs past the file's size; a file that
 * stops arriving, or cannot be opened at all, saying why; Cancel and closing the document stopping the download; and a journal
 * made before the file had arrived replaying onto it again.
 */
@RunWith(RobolectricTestRunner::class)
class OneDriveOpeningTest : OneDriveTesting() {
    @Test
    fun `a file opens once its first page has arrived, and once whole becomes its original, which replays offline`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        val file = log()
        val document = openAndWait(documents, file)
        assertTrue("it opened before the rest arrived", document.readsFile)
        assertEquals(1, downloads(file.key).size)
        assertEquals("OneDrive", document.location)
        type(document, 0, "# Today\n")

        release.countDown()
        waitFor("the download to become the original") { !document.readsFile }
        assertEquals(emptyList<String>(), downloads(file.key))
        assertEquals(1, files(file.key).count { it.startsWith("original-copy-") })
        assertFalse(document.fileChanged)
        assertEquals("# Today\n$text", text(document))
        document.document.journal!!.flush()

        // Another process, offline, replays the journal from the download alone.
        val root = afterKill()
        fake.close()
        val again = threaded(root)
        val reopened = openAndWait(again, log())
        assertFalse(reopened.readsFile)
        assertEquals("# Today\n$text", text(reopened))
        assertTrue(reopened.dirty)
    }

    @Test
    fun `a file changed on OneDrive by the time it has arrived shows the version it opened, and says it has changed`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Stall(release), matches = { isStampFetch(it) && fake.requests.any(::isDownload) })
        val document = openAndWait(documents, log())
        fake.awaitStall()
        fake.write(logId, "changed elsewhere\n".toByteArray())
        release.countDown()

        waitFor("the download to become the original") { !document.readsFile }
        assertTrue(document.fileChanged)
        assertFalse(document.changedOnDisk)
        assertEquals(text, text(document))
        assertEquals("on OneDrive", document.file.changedWhere)
    }

    @Test
    fun `a whole download that could not become the original is still read when the file changes, and a save asks before overwriting it`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Stall(release), matches = { isStampFetch(it) && fake.requests.any(::isDownload) })
        val file = log()
        val document = openAndWait(documents, file)
        type(document, 0, "# Today\n")
        fake.awaitStall()
        // Every byte has arrived, and the download cannot be moved to become the original.
        val download = downloads(file.key).single()
        assertTrue(File(host.journalDirectory(file.key), download).delete())
        release.countDown()
        waitFor("the download to end") { !document.isArriving }
        assertTrue("the download is not the original", document.readsFile)

        fake.write(logId, "changed elsewhere\n".toByteArray())
        documents.checkForChanges()
        waitFor("the change to be found") { document.fileChanged }
        assertFalse("the download holds the file as it was opened", document.changedOnDisk)
        assertEquals("# Today\n$text", text(document))
        assertTrue(canSave(document))

        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Conflict, document.saveState)
        assertEquals("changed elsewhere\n", String(fake.item(logId)!!.content))
        assertTrue(document.dirty)
    }

    @Test
    fun `a download whose answer runs past the file's size stops being read, since it may hold two versions`() {
        fake.fail(FakeGraph.Fault.Overrun(10), matches = ::isDownload)
        val document = openAndWait(documents, log())
        waitFor("the download to end") { !document.isArriving }
        assertTrue(document.changedOnDisk)
        assertTrue("the download is not the original", document.readsFile)
        assertNull("every byte arrived", document.arrivalStopped)
        assertTrue(editorStatus(document).startsWith("Changed on OneDrive; Rune has stopped reading it"))
    }

    @Test
    fun `a file that stops arriving once the editor shows it keeps what arrived, and says why, with its edits kept`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        fake.delete(logId)
        release.countDown()

        waitFor("the download to stop") { document.arrivalStopped != null }
        assertEquals("Deleted from OneDrive; only part arrived. Edits kept.", document.arrivalStopped)
        // Without the line count, which never reaches the end of a file that stopped arriving.
        assertEquals("Deleted from OneDrive; only part arrived. Edits kept.", editorStatus(document))
        assertTrue(document.changedOnDisk)
        assertTrue(document.readsFile)
        assertTrue(document.dirty)
        assertEquals("# Today\na line", String(document.document.tree.bytes(0, 14)))
        assertTrue(files(document.key).none { it.startsWith("original-copy-") })
    }

    @Test
    fun `the line under the name gives the lines after its state while the file arrives`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val document = openAndWait(documents, log())
        assertEquals("OneDrive · Counting lines, 0%", editorStatus(document))
    }

    @Test
    fun `a change on OneDrive found while the file arrives is left to its download to find`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        val document = openAndWait(documents, log())
        fake.write(logId, "changed elsewhere\n".toByteArray())
        documents.checkForChanges()
        Thread.sleep(200)
        main.idle()
        assertFalse("returning to the foreground does not stop the download", document.changedOnDisk)

        release.countDown()
        waitFor("the download to stop") { document.arrivalStopped != null }
        assertEquals("Changed on OneDrive; only part arrived. Edits kept.", document.arrivalStopped)
    }

    @Test
    fun `each reason a file stops arriving has words of its own, and a cancelled one has none`() {
        val expected =
            mapOf(
                DownloadStoppedException.Reason.CHANGED to "Changed on OneDrive; only part arrived. Edits kept.",
                DownloadStoppedException.Reason.DELETED to "Deleted from OneDrive; only part arrived. Edits kept.",
                DownloadStoppedException.Reason.SIGN_IN_NEEDED to "Sign-in expired; only part arrived. Edits kept.",
                DownloadStoppedException.Reason.STORAGE_FAILED to "Phone full; only part arrived. Edits kept.",
                DownloadStoppedException.Reason.FAILED to "OneDrive refused the rest. Edits kept.",
            )
        for ((reason, message) in expected) assertEquals(message, OneDriveFile.stoppedMessage(reason))
        assertNull(OneDriveFile.stoppedMessage(DownloadStoppedException.Reason.CANCELLED))
    }

    @Test
    fun `Cancel before the first page has arrived stops the download and deletes what arrived`() {
        fake.fail(FakeGraph.Fault.Cut(10_000, release()), matches = ::isDownload)
        val file = log()
        val outcome = open(documents, file)
        fake.awaitStall()
        assertEquals(1, downloads(file.key).size)
        documents.cancelOpening(file.key)

        waitFor("what arrived to be deleted") { downloads(file.key).isEmpty() }
        Thread.sleep(200)
        main.idle()
        assertNull(outcome.document)
        assertNull("whoever cancelled says so", outcome.failure)
        assertNull(documents.error)
        assertTrue(documents.open.isEmpty())
    }

    @Test
    fun `closing a document while its file arrives stops the download and deletes it with the journal`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        documents.close(document)
        documents.finishClose(document)
        val directory = host.journalDirectory(document.key)
        // On Windows, which the tests may run on, a directory cannot be deleted while the download holds a file in it open.
        waitFor("the journal and the download to be deleted") { directory.listFiles().isNullOrEmpty() }
        val downloads = fake.requests.count(::isDownload)
        Thread.sleep(700)
        assertEquals("the download is not resumed", downloads, fake.requests.count(::isDownload))
    }

    @Test
    fun `a file with no room for it does not open, and leaves nothing behind`() {
        free = 1000
        val file = log()
        assertEquals("Not enough space to open Log.md: it needs 322.3 KB free", failureOf(documents, file))
        assertFalse(host.journalDirectory(file.key).exists())
        assertTrue(fake.requests.none(::isDownload))
    }

    @Test
    fun `a file that cannot be reached, is gone, needs a sign-in, or is refused says so`() {
        client = clientAt(GraphEndpoints("http://127.0.0.1:9", "http://127.0.0.1:9"))
        assertEquals("Log.md can't be opened while offline", failureOf(documents, log()))

        client = clientAt(fake.endpoints)
        fake.fail(FakeGraph.Fault.Status(403)) { it.path.startsWith("/v1.0/") }
        assertEquals("OneDrive couldn't open Log.md", failureOf(documents, log()))

        refreshTokens.token = null
        client = clientAt(fake.endpoints)
        assertEquals("Sign in again to open Log.md", failureOf(documents, log()))

        refreshTokens.token = fake.signIn()
        client = clientAt(fake.endpoints)
        fake.delete(logId)
        assertEquals("Log.md is no longer in OneDrive", failureOf(documents, log()))
        assertEquals(emptyList<String>(), files(log().key))
    }

    @Test
    fun `nothing the download throws escapes its thread`() {
        val file = OneDriveFile(ItemRef(fake.givenDriveId, logId), "Log.md", "OneDrive", { error("no Graph") }, host::journalDirectory)
        assertEquals("OneDrive couldn't open Log.md", failureOf(documents, file))
    }

    @Test
    fun `a journal made before the file had arrived downloads it again, and replays onto it as it now is if it has changed`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        document.document.journal!!.flush()
        val unchanged = afterKill()
        val changed = afterKill()

        val again = threaded(unchanged)
        again.awaitRestored(5_000)
        assertEquals(listOf(document.key), again.restored.map { it.key })
        assertEquals("an unfinished download is deleted as the app starts", emptyList<String>(), downloads(document.key))
        val replayed = openAndWait(again, log())
        assertEquals("# Today\n$text", text(replayed))
        assertFalse(replayed.suspect)

        fake.write(logId, "changed elsewhere\n".toByteArray())
        val onto = openAndWait(threaded(changed), log())
        assertEquals("# Today\nchanged elsewhere\n", text(onto))
        assertTrue(onto.suspect)
    }

    @Test
    fun `a restored document whose file cannot be opened says that its edits are kept`() {
        fake.fail(FakeGraph.Fault.Cut(100_000, release()), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, "# Today\n")
        document.document.journal!!.flush()
        val root = afterKill()
        fake.delete(logId)

        val again = threaded(root)
        again.awaitRestored(5_000)
        assertEquals(listOf(document.key), again.restored.map { it.key })
        // A journal made before the download was recorded needs the file. From Home, which shows what failed.
        var shown: OpenDocument? = null
        again.open(log()) { shown = it }
        waitFor("the open to fail") { again.error != null }
        assertNull(shown)
        assertEquals("Log.md is no longer in OneDrive. Its edits are kept.", again.error)
    }

    @Test
    fun `the recent files keep Graph's own IDs, by which the file reopens from Home`() {
        val recents = Recents(File(dir, "recents.json"), InlineExecutor())
        recents.opened(OneDriveFile(ItemRef(fake.givenDriveId, logId), "Log.md", "OneDrive › Notes", { client }, host::journalDirectory))
        val recent = Recents(File(dir, "recents.json"), InlineExecutor()).files.single()
        assertEquals(ItemRef(fake.givenDriveId, logId), recent.ref)

        val file = OneDriveFile.of(recent.key, recent, { client }, host::journalDirectory)
        assertEquals(ItemRef(fake.givenDriveId, logId), file.ref)
        assertEquals("Log.md", file.name)
        assertEquals("OneDrive › Notes", file.location)

        // A key no recent file remembers is reached by the IDs it holds.
        val bare = OneDriveFile.of(recent.key, null, { client }, host::journalDirectory)
        assertEquals(OneDriveKey.refOf(recent.key), bare.ref)
        assertEquals(OneDriveFile.STAND_IN_NAME, bare.name)
        assertEquals("OneDrive", bare.location)
    }
}
