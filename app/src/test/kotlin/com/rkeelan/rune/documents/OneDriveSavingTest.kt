package com.rkeelan.rune.documents

import com.rkeelan.rune.canSave
import com.rkeelan.rune.changedMessage
import com.rkeelan.rune.core.graph.FakeGraph
import com.rkeelan.rune.core.graph.GraphEndpoints
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.editorStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Saving a file in OneDrive, against the fake Graph: an upload with `If-Match` on the tag recorded, and only Keep mine without it;
 * a file changed, deleted, offline, or needing a sign-in, each saying so with the edits kept; a save whose outcome is unknown, after
 * a lost answer or a Cancel once everything was sent, counting as unsaved until the file's hash shows it took effect; a save asked
 * for while the file arrives waiting for it; and a file that stopped arriving not saved at all.
 */
@RunWith(RobolectricTestRunner::class)
class OneDriveSavingTest : OneDriveTesting() {
    init {
        // A longer read timeout than opening's, since no save here waits on an answer that stops arriving for good, and a busy
        // machine can take more than half a second to answer.
        client = clientAt(fake.endpoints, readMillis = 5_000)
    }

    private val tagged = "# Today\n"

    private fun isCreate(request: FakeGraph.Recorded) = request.path.endsWith("/createUploadSession")

    private fun isFragment(request: FakeGraph.Recorded) = request.method == "PUT" && request.path.startsWith("/upload/")

    private fun isItemFetch(request: FakeGraph.Recorded) = request.method == "GET" && request.path.startsWith("/v1.0/drives/")

    /** The `If-Match` each upload session was created with. */
    private fun sessionTags(): List<String?> = fake.requests.filter(::isCreate).map { it.header("If-Match") }

    private fun content() = String(fake.item(logId)!!.content)

    /** Log.md, opened and wholly arrived, so that its download is its original, with [tagged] typed at its start. */
    private fun edited(file: OneDriveFile = log()): OpenDocument {
        val document = openAndWait(documents, file)
        waitFor("the download to become the original") { !document.readsFile }
        type(document, 0, tagged)
        return document
    }

    /** Saves [document], as Save or [overwrite] does, and waits for the save to end. */
    private fun save(document: OpenDocument, overwrite: Boolean = false) {
        document.save(overwrite)
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
    }

    @Test
    fun `a save uploads the document only while the file has the tag recorded, and the next save matches the tag it left`() {
        val opened = fake.cTagOf(logId)
        val document = edited()
        val fetches = fake.requests.count(::isItemFetch)
        save(document)
        assertEquals("the file's stamp is not asked for first", fetches, fake.requests.count(::isItemFetch))
        assertEquals(SaveState.Idle, document.saveState)
        assertFalse(document.dirty)
        assertEquals(tagged + text, content())
        val first = fake.cTagOf(logId)

        type(document, 0, "x")
        save(document)
        assertEquals("x$tagged$text", content())
        assertEquals(listOf(opened, first), sessionTags())
    }

    @Test
    fun `a file changed on OneDrive since it was opened asks before overwriting the change, and Keep mine does`() {
        val document = edited()
        fake.write(logId, "changed elsewhere\n".toByteArray())
        save(document)
        assertEquals(SaveState.Conflict, document.saveState)
        assertEquals("Changed on OneDrive since opened", changedMessage(document))
        assertEquals("changed elsewhere\n", content())
        assertTrue(document.dirty)

        save(document, overwrite = true)
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals(tagged + text, content())
        assertEquals(null, sessionTags().last())
        assertFalse(document.dirty)
    }

    @Test
    fun `a file deleted from OneDrive asks whether to save it in its folder, with its edits kept, and Cancel leaves it`() {
        val document = edited()
        fake.delete(logId)
        save(document)
        assertEquals(SaveState.Deleted, document.saveState)
        assertTrue(document.dirty)
        assertTrue(canSave(document))

        document.cancelSave()
        assertEquals(SaveState.Idle, document.saveState)
        assertTrue(editorStatus(document).startsWith("Unsaved edits · "))
    }

    @Test
    fun `offline, without a sign-in, or refused, a save says so, and leaves the file and the edits as they were`() {
        val document = edited()
        val live = client
        client = clientAt(GraphEndpoints("http://127.0.0.1:9", "http://127.0.0.1:9"))
        save(document)
        assertEquals(SaveState.Failed("Can't save while offline. Edits kept."), document.saveState)

        refreshTokens.token = null
        client = clientAt(fake.endpoints)
        save(document)
        assertEquals(SaveState.Failed("Sign in again to save. Edits kept."), document.saveState)

        refreshTokens.token = fake.signIn()
        client = live
        fake.fail(FakeGraph.Fault.Status(403, code = "accessDenied"), matches = ::isCreate)
        save(document)
        assertEquals(SaveState.Failed("Couldn't save to OneDrive. Edits kept."), document.saveState)
        assertTrue(document.dirty)
        assertEquals(text, content())
    }

    @Test
    fun `a lost answer that cannot be checked leaves every version unsaved, until returning to the foreground finds the save took effect`() {
        val document = edited()
        var blocked = true
        fake.fail(FakeGraph.Fault.LoseAnswer, matches = ::isFragment)
        fake.fail(FakeGraph.Fault.Drop, times = 100, matches = { blocked && isItemFetch(it) })
        save(document)
        assertEquals(SaveState.Failed("OneDrive didn't confirm the save. Edits kept."), document.saveState)
        assertEquals(tagged + text, content())
        assertTrue(document.dirty)
        // Even the version the file held before.
        document.document.undo(0)
        document.onEdited(hasSelection = false)
        assertTrue(document.dirty)
        document.document.redo(0)
        document.onEdited(hasSelection = false)

        blocked = false
        documents.checkForChanges()
        waitFor("the save to be found") { document.saveState == SaveState.Idle }
        assertFalse(document.dirty)
        assertFalse(document.fileChanged)

        type(document, 0, "x")
        val committed = fake.cTagOf(logId)
        save(document)
        assertEquals("x$tagged$text", content())
        assertEquals(committed, sessionTags().last())
    }

    @Test
    fun `after a save that took effect unconfirmed, the next save goes ahead rather than reporting a change`() {
        val document = edited()
        var blocked = true
        fake.fail(FakeGraph.Fault.LoseAnswer, matches = ::isFragment)
        fake.fail(FakeGraph.Fault.Drop, times = 100, matches = { blocked && isItemFetch(it) })
        save(document)
        assertEquals(SaveState.Failed("OneDrive didn't confirm the save. Edits kept."), document.saveState)

        blocked = false
        val committed = fake.cTagOf(logId)
        type(document, 0, "x")
        save(document)
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals("x$tagged$text", content())
        assertEquals(committed, sessionTags().last())
        assertFalse(document.dirty)
    }

    @Test
    fun `after a save that did not take effect unconfirmed, the next save matches the tag recorded`() {
        val opened = fake.cTagOf(logId)
        val document = edited()
        var blocked = true
        fake.fail(FakeGraph.Fault.Drop, matches = ::isFragment)
        fake.fail(FakeGraph.Fault.Drop, times = 100, matches = { blocked && isItemFetch(it) })
        save(document)
        assertEquals(SaveState.Failed("OneDrive didn't confirm the save. Edits kept."), document.saveState)
        assertEquals(text, content())

        blocked = false
        save(document)
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals(tagged + text, content())
        assertEquals(listOf(opened, opened), sessionTags())
    }

    @Test
    fun `Cancel once the save has sent everything says it may have saved, until returning to the foreground finds it did`() {
        val document = edited()
        val release = release()
        // The fake commits the file, and then its answer stalls.
        fake.fail(FakeGraph.Fault.StallBody(release), matches = ::isFragment)
        document.save()
        waitFor("the file to take the save") { content() == tagged + text }
        document.cancelSave()
        assertEquals(SaveState.Failed("Cancelled at the end; may have saved. Edits kept."), document.saveState)
        assertTrue(document.dirty)

        release.countDown()
        documents.checkForChanges()
        waitFor("the save to be found") { document.saveState == SaveState.Idle }
        assertFalse(document.dirty)
    }

    @Test
    fun `Cancel before the save has sent everything leaves the file as it was`() {
        val document = edited()
        val release = release()
        fake.fail(FakeGraph.Fault.Stall(release), matches = ::isCreate)
        document.save()
        waitFor("the session to be asked for") { fake.requests.any(::isCreate) }
        document.cancelSave()
        assertEquals(SaveState.Failed("Save cancelled after 0 s; Log.md is unchanged"), document.saveState)
        release.countDown()
        Thread.sleep(300)
        main.idle()
        assertEquals(text, content())
        assertTrue(fake.requests.none(::isFragment))
    }

    @Test
    fun `a save asked for while the file arrives waits for it, then saves`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, tagged)
        document.save()
        Thread.sleep(200)
        main.idle()
        assertTrue(document.saveState is SaveState.Saving)
        assertTrue(fake.requests.none(::isCreate))

        release.countDown()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Idle, document.saveState)
        assertFalse(document.readsFile)
        assertEquals(tagged + text, content())
    }

    @Test
    fun `a file that stopped arriving cannot be saved`() {
        val release = release()
        fake.fail(FakeGraph.Fault.Cut(100_000, release), matches = ::isDownload)
        val document = openAndWait(documents, log())
        type(document, 0, tagged)
        fake.delete(logId)
        release.countDown()
        waitFor("the download to stop") { document.arrivalStopped != null }
        assertFalse(canSave(document))
        document.save()
        assertEquals(SaveState.Idle, document.saveState)
        assertTrue(fake.requests.none(::isCreate))
    }

    @Test
    fun `a stamp without a tag takes the file's, while its size and time are those recorded, and no save uploads without If-Match`() {
        fake.givesCTags = false
        val document = edited()
        save(document)
        assertEquals("Graph gave no tag to match", SaveState.Failed("Couldn't save to OneDrive. Edits kept."), document.saveState)

        fake.givesCTags = true
        save(document)
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals(tagged + text, content())
        assertTrue(sessionTags().all { it != null })
    }

    @Test
    fun `a stamp without a tag, of a file changed since, asks before overwriting the change`() {
        fake.givesCTags = false
        val document = edited()
        fake.write(logId, "changed elsewhere\n".toByteArray())
        fake.givesCTags = true
        save(document)
        assertEquals(SaveState.Conflict, document.saveState)
        assertEquals("changed elsewhere\n", content())
        assertTrue(fake.requests.none(::isCreate))
    }

    @Test
    fun `an empty document is saved with a single PUT, with If-Match`() {
        val opened = fake.cTagOf(logId)
        val document = edited()
        document.document.replace(0, document.document.length, ByteArray(0), 0)
        document.onEdited(hasSelection = false)
        save(document)
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals("", content())
        assertEquals(opened, fake.requests.single { it.method == "PUT" && it.path.endsWith("/content") }.header("If-Match"))
    }

    @Test
    fun `nothing a save throws escapes its thread`() {
        var broken = false
        val file = OneDriveFile(ItemRef(fake.givenDriveId, logId), "Log.md", "OneDrive", { if (broken) error("no Graph") else client }, host::journalDirectory)
        val document = edited(file)
        broken = true
        save(document)
        assertEquals(SaveState.Failed("Couldn't save to OneDrive. Edits kept."), document.saveState)
    }

    @Test
    fun `each new message fits the line under the name with a line count after it`() {
        val messages =
            listOf(
                OneDriveFile.SAVE_OFFLINE,
                OneDriveFile.SAVE_SIGN_IN,
                OneDriveFile.SAVE_FAILED,
                OneDriveFile.SAVE_UNCONFIRMED,
                OpenDocument.CANCELLED_AT_END,
            )
        for (message in messages) assertTrue(message, "$message · 12,345 lines".length <= 65)
    }
}
