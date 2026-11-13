package com.rkeelan.rune.documents

import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.core.graph.FakeGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Reloading a file in OneDrive, against the fake Graph: a save refused with 412 offers Keep theirs, which downloads the file again and
 * sets the edits aside; a reload while the file is still arriving checks the file's tag, and leaves the download be if it has not
 * changed; and a reload whose download stalls can be cancelled.
 */
@RunWith(RobolectricTestRunner::class)
class OneDriveReloadTest : OneDriveTesting() {
    init {
        client = clientAt(fake.endpoints, readMillis = 5_000)
    }

    private fun content() = String(fake.item(logId)!!.content)

    /** Log.md, opened and wholly arrived, with [typed] typed at its start. */
    private fun edited(typed: String = "# Today\n"): OpenDocument {
        val document = openAndWait(documents, log())
        waitFor("the download to become the original") { !document.readsFile }
        type(document, 0, typed)
        return document
    }

    private fun reloaded(document: OpenDocument): OpenDocument {
        waitFor("the reload") { documents.find(document.key).let { it != null && it !== document } }
        return documents.find(document.key)!!
    }

    @Test
    fun `a save refused because the file changed on OneDrive offers Keep theirs, which downloads it again and sets the edits aside`() {
        val document = edited()
        fake.write(logId, "changed elsewhere\n".toByteArray())
        document.save()
        waitFor("the save to end") { document.saveState !is SaveState.Saving }
        assertEquals(SaveState.Conflict, document.saveState)

        documents.reloadSettingAside(document)
        val reloaded = reloaded(document)
        waitFor("the new download to become the original") { !reloaded.readsFile }
        assertEquals("changed elsewhere\n", text(reloaded))
        assertFalse(reloaded.dirty)
        assertEquals("changed elsewhere\n", content())
        assertEquals(Documents.RELOADED_SETTING_ASIDE, reloaded.notice)
        val kept = documents.kept.single()
        assertEquals("Log.md", kept.name)
        assertTrue(text(openAndWait(documents, RecoveredFile(kept))).contains("# Today"))
        assertEquals("one download, the new version's, now its original", emptyList<String>(), downloads(document.key))
    }

    @Test
    fun `a reload of a file changed on OneDrive away from the edits downloads it again with the edits put back`() {
        val document = edited()
        fake.write(logId, (text + "appended elsewhere\n").toByteArray())

        documents.reload(document)
        val reloaded = reloaded(document)
        waitFor("the new download to become the original") { !reloaded.readsFile }
        assertEquals("# Today\n" + text + "appended elsewhere\n", text(reloaded))
        assertTrue(reloaded.dirty)
        assertEquals("Reloaded Log.md with your edits", reloaded.notice)
        assertTrue(documents.kept.isEmpty())
    }

    @Test
    fun `a reload while the file arrives, of a file unchanged on OneDrive, leaves the download to finish`() {
        fake.downloadRate = 20_000
        val document = openAndWait(documents, log())
        assertTrue(document.readsFile)

        documents.reload(document)
        waitFor("the check") { document.notice != null }
        assertEquals("Log.md hasn't changed", document.notice)
        assertSame(document, documents.find(document.key))
        fake.downloadRate = 0
        waitFor("the download to become the original") { !document.readsFile }
        assertEquals(text, text(document))
    }

    @Test
    fun `a reload while the file arrives, of a file changed on OneDrive, downloads the new version in place`() {
        fake.downloadRate = 20_000
        val document = openAndWait(documents, log())
        fake.write(logId, "changed elsewhere\n".toByteArray())
        fake.downloadRate = 0

        documents.reload(document)
        val reloaded = reloaded(document)
        waitFor("the new download to become the original") { !reloaded.readsFile }
        assertEquals("changed elsewhere\n", text(reloaded))
        assertEquals("Reloaded Log.md", reloaded.notice)
        assertTrue(documents.kept.isEmpty())
        assertNotSame(document, reloaded)
    }

    @Test
    fun `a reload whose download stalls can be cancelled, leaving the document and its edits as they were`() {
        val document = edited()
        fake.write(logId, "changed elsewhere\n".toByteArray())
        val stalled = release()
        fake.fail(FakeGraph.Fault.Stall(stalled), matches = ::isDownload)

        documents.reloadSettingAside(document)
        fake.awaitStall()
        main.idle()
        assertTrue(document.isReloading)
        documents.cancelReload(document)
        assertFalse(document.isReloading)
        assertTrue(document.notice!!.startsWith("Stopped reloading after "))
        stalled.countDown()
        waitFor("the cancelled download to go") { downloads(document.key).isEmpty() }
        assertSame(document, documents.find(document.key))
        assertTrue(document.dirty)
        assertTrue(text(document).startsWith("# Today\n"))
        assertTrue(documents.kept.isEmpty())
        document.flushJournal()
        document.document.journal!!.flush()
        assertTrue(Journal.exists(host.journalDirectory(document.key).toPath()))
    }
}
