package com.rkeelan.rune.documents

import com.rkeelan.rune.Renamer
import com.rkeelan.rune.SoftwareKey
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.EncryptedTokenFile
import com.rkeelan.rune.core.graph.FakeGraph
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.onedrive.OneDriveAccount
import com.rkeelan.rune.testOneDrive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * A file in OneDrive that Rune renamed, against the fake Graph: the open document, the recent file, and a restored document take
 * the new name, and the next save sees no change in a tag the rename changed, but still sees one made elsewhere before it, even
 * in the moment between the file's fetch and the rename. A rename whose answer was lost counts as made if the file has the name.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric puts Conscrypt first among the security providers, and the JDK refuses to load a cipher from it.
@ConscryptMode(ConscryptMode.Mode.OFF)
class OneDriveRenameTest : OneDriveTesting() {
    init {
        // As for saving, a longer read timeout than opening's, since nothing here waits on an answer that stops arriving.
        client = clientAt(fake.endpoints, readMillis = 5_000)
    }

    private val ref get() = ItemRef(fake.givenDriveId, logId)

    private val account: OneDriveAccount by lazy {
        val key = SoftwareKey()
        EncryptedTokenFile(File(dir, "onedrive/refresh-token"), key).save(fake.signIn())
        testOneDrive(dir, fake.endpoints, key)
    }

    /** Renames Log.md to [name] as the picker and the editor do, telling [documents], and returns what came of it. */
    private fun rename(name: String, documents: Documents = this.documents): Renamer.Outcome {
        var outcome: Renamer.Outcome? = null
        Renamer(documents) { account }.rename(ref, "Log.md", "OneDrive", null, name, Cancellation()) { outcome = it }
        waitFor("the rename to end") { outcome != null }
        return outcome!!
    }

    private fun saveAndWait(document: OpenDocument) {
        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
    }

    private fun opened(): OpenDocument {
        val document = openAndWait(documents, log())
        waitFor("the download to become the original") { !document.readsFile }
        type(document, 0, "# Today\n")
        return document
    }

    private fun patches() = fake.requests.count { it.method == "PATCH" }

    @Test
    fun `a rename gives the open document and the recent file the new name`() {
        val document = opened()
        assertEquals("Log.md", documents.recents.files.single().name)
        assertEquals(Renamer.Outcome.Renamed, rename("Journal.md"))
        assertEquals("Journal.md", document.name)
        assertEquals("Journal.md", document.file.name)
        assertEquals("Journal.md", documents.recents.files.single().name)
    }

    @Test
    fun `a rename that changes the file's tag leaves the next save without a change to ask about`() {
        fake.renameChangesCTag = true
        val document = opened()
        rename("Journal.md")
        saveAndWait(document)
        assertEquals(SaveState.Idle, document.saveState)
        assertFalse(document.dirty)
        assertEquals("Journal.md", fake.item(logId)!!.name)
    }

    @Test
    fun `a file changed elsewhere before the rename still asks before the next save overwrites the change`() {
        fake.renameChangesCTag = true
        val document = opened()
        fake.write(logId, "changed elsewhere\n".toByteArray())
        rename("Journal.md")
        saveAndWait(document)
        assertEquals(SaveState.Conflict, document.saveState)
    }

    @Test
    fun `a save from elsewhere between the file's fetch and the rename is renamed again, and still asked about`() {
        fake.renameChangesCTag = true
        val document = opened()
        val sent = AtomicInteger()
        fake.onRequest = { if (it.method == "PATCH" && sent.getAndIncrement() == 0) fake.write(logId, "changed elsewhere\n".toByteArray()) }
        assertEquals(Renamer.Outcome.Renamed, rename("Journal.md"))
        assertEquals(2, patches())
        assertEquals("Journal.md", document.name)
        saveAndWait(document)
        assertEquals(SaveState.Conflict, document.saveState)
    }

    @Test
    fun `a file that changes before each rename is not renamed`() {
        opened()
        fake.onRequest = { if (it.method == "PATCH") fake.write(logId, "changed elsewhere\n".toByteArray()) }
        assertEquals(Renamer.Outcome.Refused("OneDrive couldn't rename Log.md"), rename("Journal.md"))
        assertEquals("Log.md", fake.item(logId)!!.name)
    }

    @Test
    fun `a rename whose answer was lost counts as made once the file is found with the new name`() {
        val document = opened()
        fake.fail(FakeGraph.Fault.LoseAnswer) { it.method == "PATCH" }
        assertEquals(Renamer.Outcome.Renamed, rename("Journal.md"))
        assertEquals("Journal.md", document.name)
        assertEquals("Journal.md", documents.recents.files.single().name)
    }

    @Test
    fun `a rename without a sign-in says to sign in again`() {
        val signedOut = testOneDrive(folder.newFolder(), fake.endpoints, SoftwareKey())
        var outcome: Renamer.Outcome? = null
        Renamer(documents) { signedOut }.rename(ref, "Log.md", "OneDrive", null, "Journal.md", Cancellation()) { outcome = it }
        assertEquals(Renamer.Outcome.Refused("Sign in again to rename Log.md"), outcome)
        assertEquals(0, patches())
    }

    @Test
    fun `a restored document takes the new name`() {
        val document = opened()
        document.document.journal!!.flush()
        val again = threaded(afterKill())
        again.awaitRestored(5_000)
        assertEquals(listOf(document.key), again.restored.map { it.key })
        rename("Journal.md", again)
        assertEquals("Journal.md", again.restored.single().name)
    }
}
