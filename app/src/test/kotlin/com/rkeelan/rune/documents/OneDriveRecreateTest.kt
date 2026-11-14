package com.rkeelan.rune.documents

import com.rkeelan.rune.CountingPool
import com.rkeelan.rune.Recreator
import com.rkeelan.rune.SoftwareKey
import com.rkeelan.rune.canSave
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.EncryptedTokenFile
import com.rkeelan.rune.core.graph.FakeGraph
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.core.graph.OneDriveKey
import com.rkeelan.rune.editorStatus
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.Listing
import com.rkeelan.rune.onedrive.OneDriveAccount
import com.rkeelan.rune.testOneDrive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Saving a document whose file was deleted from OneDrive in the folder the file was in, against the fake Graph: an empty file made
 * there, the document moved to its key before anything is uploaded, and the save matched to the new file's tag; a name taken, an
 * empty file an earlier attempt left, a folder deleted too, and Cancel; and the app killed after the move, before the upload.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric puts Conscrypt first among the security providers, and the JDK refuses to load a cipher from it.
@ConscryptMode(ConscryptMode.Mode.OFF)
class OneDriveRecreateTest : OneDriveTesting() {
    init {
        // As for saving, a longer read timeout than opening's, since nothing here waits on an answer that stops arriving.
        client = clientAt(fake.endpoints, readMillis = 5_000)
    }

    private val notesId = fake.addFolder(fake.rootId, "Notes")
    private val noteId = fake.addFile(notesId, "Log.md", text.toByteArray())
    private val tagged = "# Today\n"

    private val account: OneDriveAccount by lazy {
        val key = SoftwareKey()
        EncryptedTokenFile(File(dir, "onedrive/refresh-token"), key).save(fake.signIn())
        testOneDrive(dir, fake.endpoints, key, calls = CountingPool.cached(threads).also { pools += it })
    }

    /** Notes/Log.md, as the picker gives it before Graph has said which folder it is in. */
    private fun note(host: DocumentHost = this.host) =
        OneDriveFile(ItemRef(fake.givenDriveId, noteId), "Log.md", "OneDrive › Notes", { client }, host::journalDirectory) { free }

    /** The file [id] in Notes, as a restored document's recent file gives it. */
    private fun inNotes(id: String) = OneDriveFile(ItemRef(fake.givenDriveId, id), "Log.md", "OneDrive › Notes", { client }, host::journalDirectory) { free }

    private fun item(id: String) = (client.item(ItemRef(fake.givenDriveId, id), Cancellation()) as GraphResult.Success).value

    private fun isCreate(request: FakeGraph.Recorded) = request.method == "PUT" && request.path.endsWith(":/content")

    private fun isSession(request: FakeGraph.Recorded) = request.path.endsWith("/createUploadSession")

    /** The item a request for an upload session names. */
    private fun sessionItem(request: FakeGraph.Recorded) = request.path.substringAfter("/items/").substringBefore("/")

    /** Notes/Log.md, opened and wholly arrived, with [tagged] typed at its start, and then deleted from OneDrive. */
    private fun deleted(): OpenDocument {
        val document = openAndWait(documents, note())
        waitFor("the download to become the original") { !document.readsFile }
        type(document, 0, tagged)
        fake.delete(noteId)
        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Deleted, document.saveState)
        return document
    }

    /** Saves [document] as [name] in its folder, as the bar and the field do, and returns what came of it once it is known. */
    private fun saveIn(document: OpenDocument, name: String = document.name): Recreator.Outcome {
        var outcome: Recreator.Outcome? = null
        Recreator(documents) { account }.saveIn(document, name) { outcome = it }
        waitFor("saving in the folder to end") { outcome != null }
        return outcome!!
    }

    /** The document that took [document]'s place, once its save has ended. */
    private fun savedAfterMove(document: OpenDocument): OpenDocument {
        val moved = documents.open.single()
        assertNotEquals(document.key, moved.key)
        waitFor("the moved document's save to end") { moved.saveState !is SaveState.Saving }
        return moved
    }

    @Test
    fun `the recent file keeps the folder the file is in, which a document opened from it knows`() {
        val document = openAndWait(documents, note())
        assertEquals(notesId, documents.recents.files.single().parentId)
        val again = OneDriveFile.of(document.key, documents.recents.files.single(), { client }, host::journalDirectory)
        assertEquals(ItemRef(fake.givenDriveId, notesId), again.parent)
    }

    @Test
    fun `Save in makes the file in its folder, moves the journal to it before uploading, and saves with the new file's tag`() {
        val document = deleted()
        val journals = Collections.synchronizedList(ArrayList<Pair<Boolean, Boolean>>())
        fake.onRequest = { request ->
            if (isSession(request)) {
                val made = host.journalDirectory(OneDriveKey.of(fake.givenDriveId, sessionItem(request))).toPath()
                journals += Journal.exists(host.journalDirectory(document.key).toPath()) to Journal.exists(made)
            }
        }
        assertEquals(Recreator.Outcome.Saving, saveIn(document))
        val moved = savedAfterMove(document)
        assertEquals(SaveState.Idle, moved.saveState)
        assertFalse(moved.dirty)
        assertEquals(listOf(false to true), journals.toList())

        val made = fake.itemAt("Notes/Log.md")!!
        assertEquals(tagged + text, String(made.content))
        assertEquals("fail", fake.requests.single(::isCreate).query["@microsoft.graph.conflictBehavior"])
        val session = fake.requests.last(::isSession)
        assertEquals("the tag the new file had when it was made", "\"c:{${made.id}},1\"", session.header("If-Match"))
        assertEquals(OneDriveKey.of(fake.givenDriveId, made.id), moved.key)
        assertEquals("Log.md", moved.name)
        assertEquals(listOf(moved.key), documents.recents.files.map { it.key })
        assertEquals(notesId, documents.recents.files.single().parentId)
        assertEquals(documents.currentKey(document.key), moved.key)

        // Undo history came with it.
        assertTrue(moved.canUndo)
        type(moved, 0, "x")
        moved.save()
        waitFor("the next save to end") { moved.saveState !is SaveState.Saving }
        assertEquals(SaveState.Idle, moved.saveState)
        assertEquals("x$tagged$text", String(fake.itemAt("Notes/Log.md")!!.content))
    }

    @Test
    fun `a name taken in the folder says so, leaves the document where it was, and another name saves it`() {
        val document = deleted()
        fake.addFile(notesId, "log.md", "someone else's\n".toByteArray())
        val outcome = saveIn(document)
        assertEquals(Recreator.Outcome.NameTaken("Log.md is already in Notes, so not saved. Edits kept."), outcome)
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals(listOf(document), documents.open.toList())
        assertTrue(document.dirty)
        assertEquals("only the save that found the file deleted asked to upload", 1, fake.requests.count(::isSession))
        assertEquals("someone else's\n", String(fake.itemAt("Notes/log.md")!!.content))

        assertEquals(Recreator.Outcome.Saving, saveIn(document, " Log 2.md "))
        val moved = savedAfterMove(document)
        assertEquals(SaveState.Idle, moved.saveState)
        assertEquals("Log 2.md", moved.name)
        assertEquals(tagged + text, String(fake.itemAt("Notes/Log 2.md")!!.content))
    }

    @Test
    fun `a name the field gives that OneDrive refuses is refused before anything is asked of it`() {
        val document = deleted()
        val before = fake.requests.size
        assertEquals(Recreator.Outcome.Refused("A name can't hold \\ / : * ? \" < > or |"), saveIn(document, "a:b.md"))
        assertEquals(before, fake.requests.size)
        assertEquals(SaveState.Deleted, document.saveState)
    }

    @Test
    fun `an empty file of the name, left by an attempt that ended before the move, is saved to`() {
        val document = deleted()
        val left = fake.addFile(notesId, "Log.md", ByteArray(0))
        assertEquals(Recreator.Outcome.Saving, saveIn(document))
        val moved = savedAfterMove(document)
        assertEquals(SaveState.Idle, moved.saveState)
        assertEquals(OneDriveKey.of(fake.givenDriveId, left), moved.key)
        assertEquals(tagged + text, String(fake.item(left)!!.content))
    }

    @Test
    fun `a folder deleted too says so, and leaves the document where it was with its edits`() {
        val document = deleted()
        fake.delete(notesId)
        assertEquals(Recreator.Outcome.NotSaved, saveIn(document))
        assertEquals(listOf(document), documents.open.toList())
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals("Notes is no longer in OneDrive, so not saved. Edits kept.", editorStatus(document))
        assertTrue(document.dirty)
        assertTrue(Journal.exists(host.journalDirectory(document.key).toPath()))
        assertNull("nothing was made at the root instead", fake.itemAt("Log.md")?.takeIf { it.id != logId })
    }

    @Test
    fun `offline or without a sign-in, Save in says so, and leaves the document where it was`() {
        val document = deleted()
        val signedOut = testOneDrive(folder.newFolder(), fake.endpoints, SoftwareKey())
        var outcome: Recreator.Outcome? = null
        Recreator(documents) { signedOut }.saveIn(document, "Log.md") { outcome = it }
        assertEquals(Recreator.Outcome.NotSaved, outcome)
        assertEquals(SaveState.Failed("Sign in again to save. Edits kept."), document.saveState)

        document.cancelSave()
        fake.fail(FakeGraph.Fault.Status(403, code = "accessDenied"), matches = ::isCreate)
        assertEquals(Recreator.Outcome.NotSaved, saveIn(document))
        assertEquals(SaveState.Failed("Couldn't save to OneDrive. Edits kept."), document.saveState)
        assertEquals(listOf(document), documents.open.toList())
    }

    @Test
    fun `while the file is made, the document takes no second save and cannot be closed, and Cancel stops it with the edits kept`() {
        val document = deleted()
        val release = release()
        fake.fail(FakeGraph.Fault.Stall(release), matches = ::isCreate)
        var outcome: Recreator.Outcome? = null
        Recreator(documents) { account }.saveIn(document, document.name) { outcome = it }
        fake.awaitStall()
        main.idle()
        assertTrue(document.saveState is SaveState.Recreating)
        assertTrue(document.isSaving)
        assertFalse(canSave(document))
        document.save()
        assertTrue(document.saveState is SaveState.Recreating)
        assertEquals(-1, documents.close(document))
        assertFalse(document.canRename)

        document.cancelSave()
        val cancelled = (document.saveState as SaveState.Failed).message
        assertTrue(cancelled, cancelled.matches(Regex("Save cancelled after \\d+ s\\. Edits kept\\.")))
        release.countDown()
        waitFor("the call to end") { outcome != null }
        assertEquals(Recreator.Outcome.NotSaved, outcome)
        assertEquals(listOf(document), documents.open.toList())
        assertTrue(document.dirty)

        // The file made after Cancel is empty, and the next attempt saves to it.
        assertEquals(0, fake.itemAt("Notes/Log.md")!!.content.size)
        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Deleted, document.saveState)
        assertEquals(Recreator.Outcome.Saving, saveIn(document))
        assertEquals(SaveState.Idle, savedAfterMove(document).saveState)
        assertEquals(tagged + text, String(fake.itemAt("Notes/Log.md")!!.content))
    }

    @Test
    fun `a document moved to the file made, and killed before the upload, saves to it afterwards with no change to ask about`() {
        val document = deleted()
        val made = fake.addFile(notesId, "Log.md", ByteArray(0))
        val item = item(made)
        var moved: OpenDocument? = null
        document.beginRecreate {}
        document.commitRecreate()
        document.cancelSave()
        assertEquals(
            "Cancel no longer stops it",
            SaveState.Recreating((document.saveState as SaveState.Recreating).since, cancellable = false),
            document.saveState,
        )
        assertTrue(documents.move(document, (document.file as OneDriveFile).madeAs(item), item.stamp) { moved = it })
        waitFor("the move to end") { moved != null }

        val again = threaded(afterKill())
        again.awaitRestored(5_000)
        assertEquals(listOf(OneDriveKey.of(fake.givenDriveId, made)), again.restored.map { it.key })
        val restored = openAndWait(again, inNotes(made))
        assertEquals(tagged + text, text(restored))
        restored.save()
        waitFor("the save to end") { restored.saveState !is SaveState.Saving }
        assertEquals(SaveState.Idle, restored.saveState)
        assertEquals(tagged + text, String(fake.item(made)!!.content))
    }

    @Test
    fun `a document moved to the file made, which then changes on OneDrive, cannot resolve, since the file holds none of its versions`() {
        val document = deleted()
        val made = fake.addFile(notesId, "Log.md", ByteArray(0))
        val item = item(made)
        var moved: OpenDocument? = null
        document.beginRecreate {}
        document.commitRecreate()
        assertTrue(documents.move(document, (document.file as OneDriveFile).madeAs(item), item.stamp) { moved = it })
        waitFor("the move to end") { moved != null }
        val after = moved!!
        assertFalse(after.canMerge)

        fake.write(made, "written elsewhere\n".toByteArray())
        after.save()
        waitFor("the save to end") { after.saveState !is SaveState.Saving }
        assertEquals(SaveState.Conflict, after.saveState)
        assertFalse(after.canResolve)
    }

    @Test
    fun `killed as the upload begins, the moved document saves to the file made afterwards`() {
        val document = deleted()
        val release = release()
        val asked = AtomicBoolean()
        fake.onRequest = { if (isSession(it)) asked.set(true) }
        fake.fail(FakeGraph.Fault.Stall(release), matches = ::isSession)
        var outcome: Recreator.Outcome? = null
        Recreator(documents) { account }.saveIn(document, document.name) { outcome = it }
        waitFor("the upload to be asked for") { asked.get() }
        assertEquals(Recreator.Outcome.Saving, outcome)
        val killed = afterKill()
        val made = fake.itemAt("Notes/Log.md")!!.id

        val again = threaded(killed)
        again.awaitRestored(5_000)
        assertEquals(listOf(OneDriveKey.of(fake.givenDriveId, made)), again.restored.map { it.key })
        val restored = openAndWait(again, inNotes(made))
        restored.save()
        waitFor("the save to end") { restored.saveState !is SaveState.Saving }
        assertEquals(SaveState.Idle, restored.saveState)
        assertEquals(tagged + text, String(fake.item(made)!!.content))
        // The process killed would have found the file changed by then.
        release.countDown()
        waitFor("the killed process's save to end") { documents.open.single().saveState !is SaveState.Saving }
    }

    @Test
    fun `without a folder from Graph or the recent files, the folder whose kept listing holds the file is used`() {
        val document = openAndWait(documents, note())
        val recreator = Recreator(documents) { account }
        val folder = FolderStep("Notes", fake.givenDriveId, notesId)
        for ((step, id) in listOf(FolderStep.ROOT to fake.rootId, folder to notesId)) {
            val listed = (client.children(ItemRef(fake.givenDriveId, id), Cancellation()) as GraphResult.Success).value
            account.kept.keep(step, Listing.of(listed, 0))
        }
        val unknown = OneDriveFile(ItemRef(fake.givenDriveId, noteId), "Log.md", "OneDrive › Notes", { client }, host::journalDirectory)
        assertNull(unknown.parent)
        assertEquals(folder, account.kept.folderHolding(unknown.key))
        assertEquals(ItemRef(fake.givenDriveId, notesId), recreator.folderOf(document)?.step?.ref)
        assertEquals("Notes", recreator.folderOf(document)?.name)
    }

    @Test
    fun `a folder whose IDs only its own listing's key holds is not guessed from the key`() {
        val folder = FolderStep("Notes", fake.givenDriveId, notesId)
        val listed = (client.children(ItemRef(fake.givenDriveId, notesId), Cancellation()) as GraphResult.Success).value
        account.kept.keep(folder, Listing.of(listed, 0))
        assertNull(account.kept.folderHolding(OneDriveKey.of(fake.givenDriveId, noteId)))
    }

    @Test
    fun `a file whose folder is not known says so, and nothing is made, not even at the root`() {
        val document = openAndWait(documents, note())
        waitFor("the download to become the original") { !document.readsFile }
        type(document, 0, tagged)
        document.document.journal!!.flush()
        // Restored after a kill whose recent files were lost, and deleted before Graph says which folder the file was in.
        val restored = threaded(afterKill())
        restored.awaitRestored(5_000)
        fake.delete(noteId)
        val unknown = OneDriveFile.of(document.key, null, { client }, host::journalDirectory)
        assertNull(unknown.parent)
        assertFalse(unknown.locationIsCurrent)
        val again = openAndWait(restored, unknown)
        again.save()
        waitFor("the save to end") { again.saveState !is SaveState.Saving }
        assertEquals(SaveState.Deleted, again.saveState)
        var outcome: Recreator.Outcome? = null
        Recreator(restored) { account }.saveIn(again, again.name) { outcome = it }
        waitFor("saving in the folder to end") { outcome != null }
        assertEquals(Recreator.Outcome.NotSaved, outcome)
        assertTrue(editorStatus(again).startsWith("Couldn't find where "))
        assertTrue(editorStatus(again).endsWith(" was in OneDrive, so not saved. Edits kept."))
        assertEquals(0, fake.requests.count(::isCreate))
        assertTrue(again.dirty)
    }

    @Test
    fun `a file moved to another folder elsewhere and then deleted is made in that folder, which Save in names`() {
        val archiveId = fake.addFolder(fake.rootId, "Archive")
        val document = openAndWait(documents, note())
        waitFor("the download to become the original") { !document.readsFile }
        type(document, 0, tagged)
        fake.move(noteId, archiveId)
        documents.checkForChanges()
        waitFor("the recent file to follow the folder") { documents.recents.files.single().parentId == archiveId }
        val file = document.file as OneDriveFile
        assertFalse("the way it shows is to Notes", file.locationIsCurrent)

        fake.delete(noteId)
        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Deleted, document.saveState)
        assertEquals("Archive", Recreator(documents) { account }.folderOf(document)?.name)
        assertEquals(Recreator.Outcome.Saving, saveIn(document))
        val moved = savedAfterMove(document)
        assertEquals(SaveState.Idle, moved.saveState)
        assertEquals(tagged + text, String(fake.itemAt("Archive/Log.md")!!.content))
        assertNull(fake.itemAt("Notes/Log.md"))
        assertEquals("OneDrive › … › Archive", moved.location)
    }

    @Test
    fun `undone to the version last saved, then moved to the file made, the document counts as unsaved until it is saved there`() {
        val document = openAndWait(documents, note())
        waitFor("the download to become the original") { !document.readsFile }
        type(document, 0, tagged)
        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Idle, document.saveState)
        // An edit whose save fails offline, and is then undone, back to the version last saved.
        type(document, 0, "x")
        val live = client
        client = clientAt(com.rkeelan.rune.NOWHERE)
        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Failed("Can't save while offline. Edits kept."), document.saveState)
        client = live
        document.document.undo(0)
        document.onEdited(hasSelection = false)
        assertFalse(document.dirty)
        assertTrue(canSave(document))

        fake.delete(noteId)
        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Deleted, document.saveState)
        fake.fail(FakeGraph.Fault.Status(403, code = "accessDenied"), matches = ::isSession)
        assertEquals(Recreator.Outcome.Saving, saveIn(document))
        val moved = savedAfterMove(document)
        assertEquals(SaveState.Failed("Couldn't save to OneDrive. Edits kept."), moved.saveState)
        moved.cancelSave()
        assertTrue("the file made holds none of it", moved.dirty)
        assertTrue(canSave(moved))
        assertEquals(0, fake.itemAt("Notes/Log.md")!!.content.size)

        assertTrue(Journal.isModified(host.journalDirectory(moved.key).toPath()))
        val again = threaded(afterKill())
        again.awaitRestored(5_000)
        val restored = openAndWait(again, inNotes(fake.itemAt("Notes/Log.md")!!.id))
        assertTrue(restored.dirty)
        restored.save()
        waitFor("the save to end") { restored.saveState !is SaveState.Saving }
        assertEquals(SaveState.Idle, restored.saveState)
        assertEquals(tagged + text, String(fake.itemAt("Notes/Log.md")!!.content))
    }
}
