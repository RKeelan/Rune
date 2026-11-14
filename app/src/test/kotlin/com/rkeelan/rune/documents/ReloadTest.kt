package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.CountingPool
import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.QueuedExecutor
import com.rkeelan.rune.canSave
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.Choice
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.editorStatus
import com.rkeelan.rune.shutDownWhenDone
import com.rkeelan.rune.testDocuments
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reload: a file that has not changed is left as it is, edits and all; a changed file without edits opens again in place; and a
 * changed file with edits asks first, as a save does, with Keep theirs setting the edits aside as a kept journal, which a new process
 * lists and never replays. A reload that fails, or is cancelled, while it waits on the provider leaves the document as it was.
 */
@RunWith(RobolectricTestRunner::class)
class ReloadTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var notes: File
    private val main get() = shadowOf(Looper.getMainLooper())
    private val pools = CopyOnWriteArrayList<CountingPool>()
    private val gates = ArrayList<CountDownLatch>()
    private val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())
    private val threads = ThreadFactory { task ->
        Thread(task).apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, e -> uncaught += e }
        }
    }

    @Before
    fun setUp() {
        dir = folder.newFolder()
        notes = File(dir, "notes.md").apply { writeText("hello\n") }
    }

    @After
    fun tearDown() {
        gates.forEach { it.countDown() }
        shutDownWhenDone(pools)
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    /** Documents whose files are in [dir], each opened on a thread of its own, and each document's work on its file on another. */
    private fun threaded(): Documents {
        val host =
            DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), CountingPool.cached(threads).also { pools += it }) {
                CountingPool.single(threads).also { pools += it }
            }
        return Documents(host, Recents(File(dir, "recents.json"), CountingPool.single(threads).also { pools += it }))
    }

    private fun open(documents: Documents, file: DocumentFile): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(file) { opened = it }
        waitFor("${file.name} to open") { opened != null }
        return opened!!
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idle()
            Thread.sleep(5)
        }
        main.idle()
    }

    private fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    private fun type(document: OpenDocument, offset: Long, text: String) {
        document.document.replace(offset, 0, text.toByteArray(), offset)
        document.onEdited(hasSelection = false)
    }

    private fun journalDirectory(root: File, key: String) =
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), InlineExecutor()) { InlineExecutor() }.journalDirectory(key)

    /** A copy of the storage in [root] as the app being killed now would leave it. */
    private fun killed(root: File): File {
        val copy = folder.newFolder()
        File(root, "private").copyRecursively(File(copy, "private"))
        return copy
    }

    /** [file] as a provider gives it, whose opens after the first wait for [gate], if one is set, and whose reads can fail. */
    private class GatedFile(private val file: File) : DocumentFile by PathFile(file) {
        @Volatile
        var gate: CountDownLatch? = null

        /** Fails each read once this many reads of a source opened after it was set have been made, if it is set. */
        @Volatile
        var failReadsAfter: Int? = null

        /** Holds each read once this many reads of a source opened after it was set have been made, until [released]. */
        @Volatile
        var holdReadsAfter: Int? = null

        /** Counted down once a read is held. */
        val holding = CountDownLatch(1)

        val released = CountDownLatch(1)

        val opens = AtomicInteger()

        override fun open(cancel: CancellationSignal?): ByteSource {
            if (opens.getAndIncrement() > 0) gate?.await()
            val source = PathFile(file).open(cancel)
            val failAfter = failReadsAfter
            val holdAfter = holdReadsAfter
            if (failAfter == null && holdAfter == null) return source
            val reads = AtomicInteger()
            return object : ByteSource by source {
                override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
                    val read = reads.getAndIncrement()
                    if (failAfter != null && read >= failAfter) throw IOException("the provider failed")
                    if (holdAfter != null && read >= holdAfter) {
                        holding.countDown()
                        released.await()
                    }
                    return source.read(position, dst, offset, length)
                }
            }
        }
    }

    @Test
    fun `reloading a file that has not changed keeps the document as it is, edits and all, and says so`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " world")

        documents.reload(document)
        main.idle()
        assertSame(document, documents.find(notes.path))
        assertEquals("hello world\n", text(document))
        assertTrue(document.dirty)
        assertEquals("notes.md hasn't changed", document.notice)
        assertTrue(editorStatus(document).startsWith("notes.md hasn't changed · "))
        assertTrue(documents.kept.isEmpty())

        document.clearAnnouncement()
        assertNull(document.notice)
    }

    @Test
    fun `reloading a changed file without edits opens the new version in place, with nothing kept`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        notes.writeText("changed elsewhere\n")

        documents.reload(document)
        main.idle()
        val reloaded = documents.find(notes.path)!!
        assertNotSame(document, reloaded)
        assertEquals(listOf(reloaded), documents.open.toList())
        assertEquals("changed elsewhere\n", text(reloaded))
        assertFalse(reloaded.dirty)
        assertEquals("Reloaded notes.md", reloaded.notice)
        assertTrue(documents.kept.isEmpty())
        assertFalse(reloaded.isReloading)
    }

    @Test
    fun `reloading a changed file with edits asks first, and Keep theirs sets the edits aside for Home to list, recoverable as text`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")

        documents.reload(document)
        main.idle()
        assertEquals("it asks, as a save does", SaveState.Conflict, document.saveState)
        assertTrue(document.canKeepMine)
        assertSame(document, documents.find(notes.path))

        documents.reloadSettingAside(document)
        main.idle()
        val reloaded = documents.find(notes.path)!!
        assertNotSame(document, reloaded)
        assertEquals("changed elsewhere\n", text(reloaded))
        assertFalse(reloaded.dirty)
        assertEquals(SaveState.Idle, reloaded.saveState)
        assertEquals(Documents.RELOADED_SETTING_ASIDE, reloaded.notice)
        assertEquals(Documents.RELOADED_SETTING_ASIDE, editorStatus(reloaded))
        val kept = documents.kept.single()
        assertEquals("notes.md", kept.name)
        assertEquals("Edits not put back", kept.location)
        assertTrue(Journal.exists(kept.directory.toPath()))
        assertFalse("the old journal is gone", Journal.exists(journalDirectory(dir, notes.path).toPath()))

        val recovered = open(documents, RecoveredFile(kept))
        assertTrue(text(recovered), text(recovered).contains("\n## At byte 5\n\n```\n world\n```\n"))
    }

    @Test
    fun `reloading a changed file with edits that touch no line that changed puts them back on the new version, keeping nothing`() {
        notes.writeText("one\ntwo\nthree\n")
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        assertTrue(document.canMerge)
        type(document, 3, " 1")
        notes.writeText("zero\none\ntwo\nTHREE\n")

        documents.reload(document)
        main.idle()
        val reloaded = documents.find(notes.path)!!
        assertNotSame(document, reloaded)
        assertEquals("zero\none 1\ntwo\nTHREE\n", text(reloaded))
        assertTrue(reloaded.dirty)
        assertEquals(SaveState.Idle, reloaded.saveState)
        assertEquals("Reloaded notes.md with your edits", reloaded.notice)
        assertTrue(documents.kept.isEmpty())
        assertFalse("no kept journal is left on disk", File(dir, "private").list().orEmpty().any { DocumentHost.KEPT in it })

        // One undo takes the edits back out, leaving the new version.
        assertTrue(reloaded.document.undo(0) != null)
        assertEquals("zero\none\ntwo\nTHREE\n", text(reloaded))
        assertFalse(reloaded.document.canUndo)
        reloaded.document.redo(0)
        reloaded.onEdited(hasSelection = false)

        reloaded.save()
        main.idle()
        assertEquals("zero\none 1\ntwo\nTHREE\n", notes.readText())
    }

    @Test
    fun `edits put back by a reload survive a kill, in the new version's journal`() {
        notes.writeText("one\ntwo\nthree\n")
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 3, " 1")
        notes.writeText("one\ntwo\nTHREE\n")
        documents.reload(document)
        main.idle()
        assertEquals("Reloaded notes.md with your edits", documents.find(notes.path)!!.notice)

        val after = testDocuments(killed(dir))
        main.idle()
        assertEquals(listOf(notes.path), after.restored.map { it.key })
        assertTrue(after.kept.isEmpty())
        val again = open(after, PathFile(notes))
        assertEquals("one 1\ntwo\nTHREE\n", text(again))
        assertTrue(again.dirty)
    }

    @Test
    fun `Keep theirs after a save finds the change puts the edits back where they touch no line that changed`() {
        notes.writeText("one\ntwo\nthree\n")
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 3, " 1")
        notes.writeText("one\ntwo\nTHREE\n")
        document.save()
        main.idle()
        assertEquals(SaveState.Conflict, document.saveState)

        documents.reloadSettingAside(document)
        main.idle()
        val reloaded = documents.find(notes.path)!!
        assertEquals("one 1\ntwo\nTHREE\n", text(reloaded))
        assertEquals("Reloaded notes.md with your edits", reloaded.notice)
        assertTrue(documents.kept.isEmpty())
    }

    @Test
    fun `a reload that cancels while it fits the edits to the new version leaves the document as it was`() {
        notes.writeText("one\ntwo\nthree\n")
        val documents = threaded()
        val file = GatedFile(notes)
        val document = open(documents, file)
        waitFor("the copy") { document.canMerge }
        type(document, 3, " 1")
        notes.writeText("one\ntwo\nTHREE\n")
        // The reload reads the first screen once, and the merge's first read of the new version is held.
        file.holdReadsAfter = 1
        gates += file.released

        documents.reload(document)
        waitFor("the merge to read the new version") { file.holding.count == 0L }
        main.idle()
        assertTrue(document.isReloading)
        documents.cancelReload(document)
        assertFalse(document.isReloading)
        file.released.countDown()
        shutDownWhenDone(pools)
        main.idle()
        assertSame(document, documents.find(notes.path))
        assertEquals("one 1\ntwo\nthree\n", text(document))
        assertTrue(document.dirty)
        assertEquals(SaveState.Idle, document.saveState)
        assertTrue(documents.kept.isEmpty())
    }

    @Test
    fun `a file that changes again after the edits were fitted to it opens with them set aside`() {
        notes.writeText("one\ntwo\nthree\n")
        val documents = threaded()
        val document = open(documents, PathFile(notes))
        waitFor("the copy") { document.canMerge }
        type(document, 3, " 1")
        notes.writeText("one\ntwo\nTHREE\n")

        // The main thread runs only what the reload posts to it: the check of the stamp, then the first screen, then the merge.
        documents.reload(document)
        repeat(3) { step ->
            val deadline = System.nanoTime() + 5_000_000_000
            while (main.isIdle) {
                check(System.nanoTime() < deadline) { "Timed out waiting for step $step of the reload" }
                Thread.sleep(5)
            }
            if (step < 2) main.runOneTask()
        }
        // The merge has fitted the edits; the file changes, keeping its size, before the new version is opened on it.
        notes.writeText("ONE\ntwo\nTHREE\n")

        waitFor("the reload") { documents.find(notes.path) !== document }
        val reloaded = documents.find(notes.path)!!
        assertEquals("ONE\ntwo\nTHREE\n", text(reloaded))
        assertFalse(reloaded.dirty)
        assertEquals(Documents.RELOADED_SETTING_ASIDE, reloaded.notice)
        assertTrue(text(open(documents, RecoveredFile(documents.kept.single()))).contains(" 1"))
    }

    @Test
    fun `edits set aside by a reload come back after a kill as a kept journal only, and are never replayed onto the new version`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")
        documents.reloadSettingAside(document)
        main.idle()
        val reloaded = documents.find(notes.path)!!
        type(reloaded, 0, "new ")
        reloaded.flushJournal()
        reloaded.document.journal!!.flush()

        val after = testDocuments(killed(dir))
        main.idle()
        assertEquals(listOf(notes.path), after.restored.map { it.key })
        assertEquals(listOf("notes.md"), after.kept.map { it.name })
        val again = open(after, PathFile(notes))
        assertEquals("only the new version's own edits are replayed", "new changed elsewhere\n", text(again))
    }

    @Test
    fun `Keep mine in the bar that Reload brings up saves the edits over the change, and Cancel leaves everything as it was`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")
        documents.reload(document)
        main.idle()

        document.cancelSave()
        assertEquals(SaveState.Idle, document.saveState)
        assertSame(document, documents.find(notes.path))
        assertEquals("hello world\n", text(document))
        assertEquals("changed elsewhere\n", notes.readText())
        assertTrue(document.dirty)
        assertTrue(documents.kept.isEmpty())

        documents.reload(document)
        main.idle()
        document.save(overwrite = true)
        main.idle()
        assertEquals(SaveState.Idle, document.saveState)
        assertEquals("hello world\n", notes.readText())
        assertFalse(document.dirty)
        assertTrue(documents.kept.isEmpty())
    }

    @Test
    fun `a document that stopped reading its changed file cannot be saved, and asks with Keep theirs but not Keep mine`() {
        // Not copied on opening, so that the document reads its file.
        val documents = testDocuments(dir, copyLimit = 0)
        val document = open(documents, PathFile(notes))
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")
        document.checkForChanges()
        main.idle()
        assertTrue(document.changedOnDisk)

        assertTrue(canSave(document))
        document.save()
        main.idle()
        assertEquals(SaveState.Conflict, document.saveState)
        assertFalse(document.canKeepMine)
        assertEquals("changed elsewhere\n", notes.readText())

        // The menu's Reload asks without asking the file again.
        document.cancelSave()
        documents.reload(document)
        assertEquals(SaveState.Conflict, document.saveState)

        documents.reloadSettingAside(document)
        main.idle()
        val reloaded = documents.find(notes.path)!!
        assertEquals("changed elsewhere\n", text(reloaded))
        assertFalse(reloaded.changedOnDisk)
        val recovered = open(documents, RecoveredFile(documents.kept.single()))
        assertTrue(text(recovered).contains(" world"))
    }

    @Test
    fun `a reload that finds a change to the file the document still reads stops reading it, so that nothing saves over the change`() {
        // Not copied on opening, so that the document reads its file.
        val documents = testDocuments(dir, copyLimit = 0)
        val document = open(documents, PathFile(notes))
        type(document, 5, " world")
        // The same size, so that every read of the file still succeeds, though it gives the other app's bytes.
        notes.writeText("HELLO\n")
        notes.setLastModified(notes.lastModified() + 2_000)

        documents.reload(document)
        main.idle()
        assertTrue(document.changedOnDisk)
        assertEquals(SaveState.Conflict, document.saveState)
        assertFalse(document.canResolve)
        assertFalse(document.canKeepMine)

        document.save(overwrite = true)
        main.idle()
        assertEquals(SaveState.Conflict, document.saveState)
        assertEquals("HELLO\n", notes.readText())
    }

    @Test
    fun `a reload that fails to open the file leaves the document as it was, edits and all, and says why`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " world")
        notes.delete()

        documents.reload(document)
        main.idle()
        assertEquals("Couldn't check whether notes.md has changed", document.notice)

        documents.reloadSettingAside(document)
        main.idle()
        assertSame(document, documents.find(notes.path))
        assertFalse(document.isReloading)
        assertEquals("hello world\n", text(document))
        assertTrue(document.dirty)
        val notice = document.notice!!
        assertTrue(notice, notice.startsWith("Couldn't reload notes.md: ") && notice.endsWith(". Edits kept."))
        assertTrue(documents.kept.isEmpty())
        document.flushJournal()
        document.document.journal!!.flush()
        assertTrue(Journal.exists(journalDirectory(dir, notes.path).toPath()))

        // It goes on taking edits and saves.
        type(document, 0, "x")
        document.save()
        main.idle()
        assertEquals("xhello world\n", notes.readText())
    }

    @Test
    fun `a reload whose new version cannot be read once the document is closed lists the edits as kept, and says so on Home`() {
        val documents = testDocuments(dir)
        val file = GatedFile(notes)
        val document = open(documents, file)
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")
        // The reload reads the first screen once, and the new document's own read of it fails.
        file.failReadsAfter = 1

        documents.reloadSettingAside(document)
        main.idle()
        assertNull(documents.find(notes.path))
        val kept = documents.kept.single()
        assertEquals("notes.md", kept.name)
        val error = documents.error!!
        assertTrue(error, error.startsWith("Could not reload notes.md: ") && error.endsWith(". Its edits are kept, listed as Edits not put back."))
        assertTrue(text(open(documents, RecoveredFile(kept))).contains(" world"))
    }

    @Test
    fun `a reload waiting on the provider can be cancelled, which leaves the document as it was, and it cannot be closed meanwhile`() {
        val documents = threaded()
        val file = GatedFile(notes)
        val document = open(documents, file)
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")
        val gate = CountDownLatch(1).also(gates::add)
        file.gate = gate

        documents.reloadSettingAside(document)
        waitFor("the reload to open the file") { file.opens.get() == 2 }
        assertTrue(document.isReloading)
        assertTrue(document.canCancelReload)
        assertTrue(editorStatus(document).startsWith("Opening… · "))
        assertEquals("it cannot be closed", -1, documents.close(document))

        documents.cancelReload(document)
        assertFalse(document.isReloading)
        assertEquals("Stopped reloading after 0 s", document.notice)
        gate.countDown()
        shutDownWhenDone(pools)
        assertSame(document, documents.find(notes.path))
        assertEquals("hello world\n", text(document))
        assertTrue(document.dirty)
        assertTrue(documents.kept.isEmpty())
    }

    @Test
    fun `while a reload waits, the document takes no saves, and a second reload is not started`() {
        val documents = threaded()
        val file = GatedFile(notes)
        val document = open(documents, file)
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")
        val gate = CountDownLatch(1).also(gates::add)
        file.gate = gate

        documents.reloadSettingAside(document)
        waitFor("the reload to open the file") { file.opens.get() == 2 }
        document.save()
        assertEquals(SaveState.Idle, document.saveState)
        documents.reloadSettingAside(document)
        gate.countDown()
        waitFor("the reload") { documents.find(notes.path) !== document }
        assertEquals(2, file.opens.get())
        assertEquals("changed elsewhere\n", text(documents.find(notes.path)!!))
        assertEquals(1, documents.kept.size)
    }

    @Test
    fun `reloading recovered text keeps the row of its kept journal on the new version, which cannot be discarded while it saves`() {
        // Each document's work on its file waits for the test, so that a save stays in progress.
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { QueuedExecutor() }
        val documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        val document = open(documents, PathFile(notes))
        type(document, 5, " world")
        notes.writeText("changed elsewhere\n")
        documents.reloadSettingAside(document)
        main.idle()
        val kept = documents.kept.single()
        val recovered = open(documents, RecoveredFile(kept))
        assertSame(recovered, kept.document)

        documents.reloadSettingAside(recovered)
        main.idle()
        val fresh = documents.find(recovered.key)!!
        assertNotSame(recovered, fresh)
        assertSame("the row reads the new version", fresh, kept.document)
        assertEquals(listOf(kept), documents.kept.toList())

        type(fresh, 0, "x")
        assertTrue(kept.dirty)
        fresh.save()
        assertTrue(kept.isSaving)
        assertEquals("it cannot be discarded", -1, documents.close(kept))
        assertTrue(fresh in documents.open)
        assertTrue(kept.recovered.exists())
    }

    @Test
    fun `a reload asks how many edits overlap the changes, and Resolve opens the overlaps, which survive the app being killed`() {
        notes.writeText("one\ntwo\nthree\n")
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 7, "!") // two!
        notes.writeText("ONE\nTWO\nthree\n")

        documents.reload(document)
        main.idle()
        assertEquals(SaveState.Conflict, document.saveState)
        assertEquals(1, document.conflictOverlaps)
        assertTrue(document.canResolve)
        assertEquals("Changed on disk since opened; 1 edit overlaps", editorStatus(document))

        documents.resolve(document)
        main.idle()
        val resolved = documents.find(notes.path)!!
        assertNotSame(document, resolved)
        // The change to ONE is next to the overlap's line, so the merge takes it into the overlap.
        assertEquals("one\ntwo!\nthree\n", text(resolved))
        assertEquals(1, resolved.openOverlaps)
        assertTrue(resolved.overlapsOpen)
        assertFalse(canSave(resolved))
        resolved.save()
        assertEquals(SaveState.Idle, resolved.saveState)
        assertNull(resolved.notice)
        resolved.flushJournal()
        resolved.document.journal!!.flush()

        val after = testDocuments(killed(dir))
        main.idle()
        assertTrue(after.restored.single().overlapsOpen)
        val again = open(after, PathFile(notes))
        assertEquals("one\ntwo!\nthree\n", text(again))
        assertEquals(1, again.openOverlaps)
        assertEquals("ONE\nTWO\n", String(again.document.theirs(again.document.overlaps.open.single())))
    }

    @Test
    fun `Keep mine and Keep theirs after a reload settle every overlap, unsaved, and keep the changes that merged`() {
        for (settle in listOf(Choice.YOURS, Choice.THEIRS)) {
            notes.writeText("one\ntwo\nthree\nfour\n")
            val documents = testDocuments(folder.newFolder())
            val document = open(documents, PathFile(notes))
            type(document, 7, "!") // two!
            notes.writeText("one\nTWO\nthree\nFOUR\n")
            documents.reload(document)
            main.idle()
            assertEquals(SaveState.Conflict, document.saveState)

            documents.resolve(document, settle = settle)
            main.idle()
            val settled = documents.find(notes.path)!!
            assertEquals(if (settle == Choice.YOURS) "one\ntwo!\nthree\nFOUR\n" else "one\nTWO\nthree\nFOUR\n", text(settled))
            assertFalse(settled.overlapsOpen)
            assertTrue(settled.overlapsResolved)
            assertTrue(settled.dirty)
            assertTrue(canSave(settled))
            assertTrue(editorStatus(settled).startsWith("No overlaps left · "))
            // Undo returns to settling the overlap one at a time.
            settled.document.undo(0)
            settled.onEdited(hasSelection = false)
            assertEquals(1, settled.openOverlaps)
            assertEquals("one\ntwo!\nthree\nFOUR\n", text(settled))
            assertEquals("Merged 1 change from disk", editorStatus(settled))
            documents.close(settled)
        }
    }

    @Test
    fun `edits that cannot be put back leave Resolve out, and say so`() {
        notes.writeText("one\ntwo\nthree\n")
        val host = DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), InlineExecutor()) { InlineExecutor() }
        host.mergeLimits = com.rkeelan.rune.core.MergeLimits(maxInserted = 1)
        val documents = Documents(host, Recents(File(dir, "recents.json"), InlineExecutor()))
        val document = open(documents, PathFile(notes))
        type(document, 7, "!")
        notes.writeText("one\nTWO\nthree\n")

        documents.resolve(document)
        main.idle()
        assertSame(document, documents.find(notes.path))
        assertEquals(SaveState.Conflict, document.saveState)
        assertTrue(document.mergeRefused)
        assertFalse(document.canResolve)
        assertEquals("Too many changes to merge", editorStatus(document))
    }

    @Test
    fun `Keep mine and Keep theirs after a save finds the change settle every overlap and finish the save`() {
        for (settle in listOf(Choice.YOURS, Choice.THEIRS)) {
            notes.writeText("one\ntwo\nthree\nfour\n")
            val documents = testDocuments(folder.newFolder())
            val document = open(documents, PathFile(notes))
            type(document, 7, "!") // two!
            notes.writeText("one\nTWO\nthree\nFOUR\n")
            document.save()
            main.idle()
            assertEquals(SaveState.Conflict, document.saveState)
            assertNull("a save does not know how many overlap", document.conflictOverlaps)

            documents.resolve(document, settle = settle)
            main.idle()
            val saved = documents.find(notes.path)!!
            val want = if (settle == Choice.YOURS) "one\ntwo!\nthree\nFOUR\n" else "one\nTWO\nthree\nFOUR\n"
            assertEquals(want, notes.readText())
            assertFalse(saved.dirty)
            assertFalse(saved.overlapsResolved)
            documents.close(saved)
        }
    }

    @Test
    fun `Resolve after a save finds the change leaves the overlaps open and saves nothing`() {
        notes.writeText("one\ntwo\nthree\n")
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 7, "!")
        notes.writeText("one\nTWO\nthree\n")
        document.save()
        main.idle()

        documents.resolve(document)
        main.idle()
        val resolved = documents.find(notes.path)!!
        assertTrue(resolved.overlapsOpen)
        assertEquals("one\nTWO\nthree\n", notes.readText())
    }

    @Test
    fun `a read that fails while the edits are fitted keeps Resolve, says why, and leaves Keep mine as it was`() {
        notes.writeText("one\ntwo\nthree\n")
        val file = GatedFile(notes)
        val documents = testDocuments(dir)
        val document = open(documents, file)
        type(document, 7, "!")
        notes.writeText("one\nTWO\nthree\n")
        // The new version's first screen is read, and then the merge's first read fails.
        file.failReadsAfter = 1

        documents.resolve(document)
        main.idle()
        assertSame(document, documents.find(notes.path))
        assertEquals(SaveState.Conflict, document.saveState)
        assertFalse(document.mergeRefused)
        assertTrue(document.canResolve)
        assertEquals("Couldn't read notes.md. Edits kept; try again.", editorStatus(document))

        file.failReadsAfter = null
        documents.resolve(document)
        main.idle()
        assertTrue(documents.find(notes.path)!!.overlapsOpen)
    }

    /** [notes], whose writes are refused, before they change it, once [refusing], as a provider refuses a lapsed grant. */
    private class RefusingWrites(file: File) : DocumentFile by PathFile(file) {
        @Volatile
        var refusing = false
        private val path = PathFile(file)

        override fun write(from: Path, cancel: CancellationSignal, progress: WriteProgress, recorded: FileStamp?, overwrite: Boolean): FileStamp? {
            if (refusing) throw FileUnchangedException(SecurityException("no access"))
            return path.write(from, cancel, progress, recorded, overwrite)
        }
    }

    @Test
    fun `a save whose write failed leaves its edits to be put back on a file changed afterwards`() {
        notes.writeText("one\ntwo\nthree\n")
        val file = RefusingWrites(notes)
        val documents = testDocuments(dir)
        val document = open(documents, file)
        type(document, 0, "# Today\n")
        file.refusing = true
        document.save()
        main.idle()
        assertTrue(document.saveState is SaveState.Failed)
        assertTrue(document.dirty)
        assertEquals("one\ntwo\nthree\n", notes.readText())
        type(document, document.document.length, "after\n")
        notes.writeText("one\nTWO\nthree\n")

        documents.reload(document)
        main.idle()
        val reloaded = documents.find(notes.path)!!
        assertNotSame(document, reloaded)
        assertEquals("# Today\none\nTWO\nthree\nafter\n", text(reloaded))
        assertTrue(reloaded.dirty)
        assertTrue(documents.kept.isEmpty())
    }

    @Test
    fun `a document with unsaved edits whose merge finds none to put back keeps them set aside`() {
        notes.writeText("one\ntwo\n")
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 4, "x")
        document.document.replace(4, 1, ByteArray(0), 5)
        document.onEdited(hasSelection = false)
        assertTrue(document.dirty)
        notes.writeText("one\ntwo\nthree\n")

        documents.reload(document)
        main.idle()
        val reloaded = documents.find(notes.path)!!
        assertNotSame(document, reloaded)
        assertEquals("one\ntwo\nthree\n", text(reloaded))
        assertEquals("notes.md", documents.kept.single().name)
        assertEquals(Documents.RELOADED_SETTING_ASIDE, reloaded.notice)
    }
}
