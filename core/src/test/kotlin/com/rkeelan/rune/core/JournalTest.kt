package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Random edits, undos, redos, and saves against a model that keeps every version as a string, checking that the journal replays
 * the document and its whole history, and that saving keeps every version readable after the file it was opened from changes.
 */
class JournalTest {
    private val root: Path = Files.createTempDirectory("journal-test")
    private val documents = ArrayList<Document>()
    private val sources = ArrayList<ByteSource>()

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.close() } }
        sources.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private val pageSize = 64
    private val maxPages = 4

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun text(tree: PieceTree) = String(tree.bytes(0, tree.length.toInt()), Charsets.ISO_8859_1)

    private fun randomText(random: Random, length: Int): String {
        val alphabet = "abcdefghij \n\n"
        return String(CharArray(length) { alphabet[random.nextInt(alphabet.length)] })
    }

    private fun openSource(path: Path): ByteSource = FileChannelByteSource.open(path).also { sources.add(it) }

    private fun identity(path: Path) = OriginalIdentity(path.toUri().toString(), Files.size(path), Files.getLastModifiedTime(path).toMillis())

    /** The document's versions in undo order, in [undo], [current], and [redo], mirroring its undo and redo stacks. */
    private class Model(initial: String) {
        val undo = ArrayList<String>()
        val redo = ArrayList<String>()
        var current = initial
    }

    private fun undoDepth(document: Document): Int {
        val field = Document::class.java.getDeclaredField("undoStack")
        field.isAccessible = true
        return (field.get(document) as List<*>).size
    }

    private fun randomEdit(random: Random, document: Document, model: Model, now: Long) {
        val offset = random.nextLong(model.current.length + 1L)
        val length = minOf(random.nextLong(6), model.current.length - offset)
        val insert = if (random.nextInt(3) == 0) "" else randomText(random, random.nextInt(1, 8))
        val before = model.current
        val depth = undoDepth(document)
        document.replace(offset, length, bytes(insert), offset, now)
        model.current = before.substring(0, offset.toInt()) + insert + before.substring((offset + length).toInt())
        if (undoDepth(document) > depth) model.undo.add(before)
        model.redo.clear()
    }

    private fun randomStep(random: Random, document: Document, model: Model, now: Long) {
        when (random.nextInt(10)) {
            in 0..6 -> randomEdit(random, document, model, now)

            in 7..8 -> if (document.undo(0) != null) {
                model.redo.add(model.current)
                model.current = model.undo.removeAt(model.undo.size - 1)
            }

            else -> if (document.redo(0) != null) {
                model.undo.add(model.current)
                model.current = model.redo.removeAt(model.redo.size - 1)
            }
        }
    }

    /** Steps [document] through every version, checking each against [model], and returns it to the current version. */
    private fun checkHistory(document: Document, model: Model) {
        val versions = model.undo + model.current + model.redo.reversed()
        val position = model.undo.size
        assertEquals(model.current, text(document.tree))
        for (i in position - 1 downTo 0) {
            assertTrue(document.undo(0) != null)
            assertEquals("version $i", versions[i], text(document.tree))
        }
        assertFalse(document.canUndo)
        for (i in 1 until versions.size) {
            assertTrue(document.redo(0) != null)
            assertEquals("version $i", versions[i], text(document.tree))
            document.tree.checkInvariants()
        }
        assertFalse(document.canRedo)
        repeat(versions.size - 1 - position) { document.undo(0) }
        assertEquals(model.current, text(document.tree))
    }

    /** Recovers a copy of [directory], so that recovery cannot disturb the journal still in use. */
    private fun recoverCopy(directory: Path, file: Path, expectOriginalRead: Boolean): Document {
        val copy = Files.createTempDirectory(root, "copy")
        Files.list(directory).use { it.toList() }.forEach { Files.copy(it, copy.resolve(it.fileName)) }
        val document =
            Journal.recover(copy, PagePool(pageSize, maxPages)) {
                assertTrue("The original was read after a save", expectOriginalRead)
                openSource(file)
            }
        documents.add(document)
        return document
    }

    @Test
    fun replacementsMadeTogetherAreOneUndoStepThatReplayRebuilds() {
        val file = root.resolve("merged.txt")
        Files.write(file, bytes("one\ntwo\nthree\n"))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replaceAll(listOf(Replacement(0, 3, bytes("ONE")), Replacement(8, 0, bytes("new\n"))), 0)
        assertEquals("ONE\ntwo\nnew\nthree\n", text(document.tree))
        assertEquals(Document.Change(0, 8, 12), document.lastChange)
        journal.flush()

        val replayed = recoverCopy(directory, file, expectOriginalRead = true)
        assertEquals("ONE\ntwo\nnew\nthree\n", text(replayed.tree))
        assertTrue(replayed.isModified)
        replayed.undo(0)
        assertEquals("one\ntwo\nthree\n", text(replayed.tree))
        assertFalse(replayed.canUndo)
    }

    @Test
    fun undoRedoAndReplaySurviveChainedSaves() {
        val random = Random(99)
        val initial = randomText(random, 3000)
        val file = root.resolve("user.txt")
        Files.write(file, bytes(initial))
        val original = OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        var clock = 0L
        val document = Document(Buffers(original), { clock }, journal)
        documents.add(document)
        val model = Model(initial)
        var saves = 0

        for (step in 0 until 1500) {
            clock += random.nextLong(1500)
            if (step == 300) {
                document.buffers.originals.forEach { it.buildIndex() }
                document.onLineIndexReady()
            }
            when (random.nextInt(100)) {
                in 0..2 -> {
                    val save = document.beginSave()
                    val saved = model.current
                    assertEquals(saved.length + 0L, save.version.length)
                    // Editing carries on while the save writes.
                    repeat(random.nextInt(4)) { randomStep(random, document, model, clock++) }
                    if (random.nextInt(6) == 0) {
                        assertFalse(save.write(cancelled = { true }))
                        document.cancelSave(save)
                        assertFalse(Files.exists(save.file))
                    } else {
                        var progressed = 0L
                        assertTrue(save.write(progress = { done, total -> progressed = done.also { assertTrue(done <= total) } }))
                        assertEquals(save.bytesNeeded, progressed)
                        document.finishSave(save)
                        journal.flush()
                        assertArrayEquals(bytes(saved), Files.readAllBytes(save.file))
                        // The app copies the saved file over the one it was opened from, which nothing reads any longer.
                        Files.copy(save.file, file, StandardCopyOption.REPLACE_EXISTING)
                        Files.write(file, bytes(saved.reversed() + "changed"))
                        document.markSaved(save, identity(file))
                        assertEquals(identity(file), journal.identity)
                        saves++
                    }
                }

                in 3..6 -> journal.flush()

                else -> randomStep(random, document, model, clock)
            }
            if (step % 50 == 0) assertEquals(model.current, text(document.tree))
            if (step % 250 == 249) {
                journal.flush()
                assertEquals(file.toUri().toString(), Journal.peek(directory).uri)
                assertEquals(document.isModified, Journal.isModified(directory))
                val recovered = recoverCopy(directory, file, expectOriginalRead = saves == 0)
                assertEquals(document.isModified, recovered.isModified)
                checkHistory(recovered, model)
                recovered.close()
            }
        }
        assertTrue("Expected several chained saves, not $saves", saves >= 3)
        // Fewer originals remain on disk than saves were made: only the newest is a whole copy.
        journal.flush()
        val originals = Files.list(directory).use { it.toList() }.count { it.fileName.toString().startsWith("original-") }
        assertEquals(1, originals)
        checkHistory(document, model)
        document.buffers.originals.forEach { it.buildIndex() }
        document.onLineIndexReady()
        assertEquals(model.current.count { it == '\n' } + 1L, document.tree.lineCount)

        document.close()
        assertFalse(Files.exists(directory))
    }

    @Test
    fun replayRebuildsTheDocumentBeforeAnySave() {
        val random = Random(5)
        val initial = randomText(random, 500)
        val file = root.resolve("user.txt")
        Files.write(file, bytes(initial))
        val original = OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        var clock = 0L
        val document = Document(Buffers(original), { clock }, journal)
        documents.add(document)
        val model = Model(initial)
        repeat(400) {
            clock += random.nextLong(1500)
            randomStep(random, document, model, clock)
            if (random.nextInt(20) == 0) journal.flushInBackground().get()
        }
        journal.close()
        val recovered = recoverCopy(directory, file, expectOriginalRead = true)
        checkHistory(recovered, model)
        assertEquals(journal.identity, recovered.journal!!.identity)
    }

    @Test
    fun aTruncatedLogLosesOnlyItsTail() {
        val random = Random(17)
        val initial = randomText(random, 300)
        val file = root.resolve("user.txt")
        Files.write(file, bytes(initial))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        var clock = 0L
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), { clock }, journal)
        documents.add(document)
        val model = Model(initial)
        // The log's length after each flush, and the text it holds.
        val flushed = ArrayList<Pair<Long, String>>()
        journal.flush()
        flushed.add(Files.size(directory.resolve("log")) to initial)
        repeat(60) {
            clock += random.nextLong(1500)
            randomStep(random, document, model, clock)
            journal.flush()
            flushed.add(Files.size(directory.resolve("log")) to model.current)
        }
        val logLength = flushed.last().first
        repeat(40) {
            val cut = random.nextLong(flushed.first().first, logLength + 1)
            val copy = Files.createTempDirectory(root, "cut")
            Files.list(directory).use { it.toList() }.forEach { Files.copy(it, copy.resolve(it.fileName)) }
            FileChannel.open(copy.resolve("log"), StandardOpenOption.WRITE).use { it.truncate(cut) }
            // A torn write can leave garbage after the cut as well as nothing.
            if (random.nextBoolean()) {
                Files.write(
                    copy.resolve("log"),
                    ByteArray(random.nextInt(1, 30)) {
                        random.nextInt().toByte()
                    },
                    StandardOpenOption.APPEND,
                )
            }
            val expected = flushed.last { it.first <= cut }.second
            assertEquals(identity(file), Journal.peek(copy))
            val modified = Journal.isModified(copy)
            val cutDocument = Journal.recover(copy, PagePool(pageSize, maxPages)) { openSource(file) }
            documents.add(cutDocument)
            assertEquals("cut at $cut", expected, text(cutDocument.tree))
            assertEquals("cut at $cut", cutDocument.isModified, modified)
            // The recovered journal carries on from where its valid records end.
            cutDocument.replace(0, 0, bytes("x"), 0)
            cutDocument.journal!!.flush()
            cutDocument.journal!!.close()
            val again = Journal.recover(copy, PagePool(pageSize, maxPages)) { openSource(file) }
            documents.add(again)
            assertEquals("x$expected", text(again.tree))
        }
    }

    @Test
    fun aTruncatedAddBufferDropsTheEditsThatNeedIt() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        var clock = 0L
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), { clock }, journal)
        documents.add(document)
        document.replace(5, 0, bytes(" one"), 5)
        clock += 5000
        document.replace(9, 0, bytes(" two"), 9)
        journal.flush()
        FileChannel.open(directory.resolve("add"), StandardOpenOption.WRITE).use { it.truncate(6) }
        val recovered = Journal.recover(directory, PagePool(pageSize, maxPages)) { openSource(file) }
        documents.add(recovered)
        assertEquals("start one", text(recovered.tree))
    }

    @Test
    fun recoveryRefusesAnOriginalOfTheWrongSize() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replace(5, 0, bytes("!"), 5)
        journal.close()
        sources.forEach { it.close() }
        Files.write(file, bytes("longer start"))
        assertTrue(journal.identity.differsFrom(identity(file)))
        try {
            Journal.recover(directory, PagePool(pageSize, maxPages)) { openSource(file) }
            fail("Expected a SourceChangedException")
        } catch (e: SourceChangedException) {
            assertEquals(12L, e.source!!.size)
        }
    }

    @Test
    fun aNewDocumentSaves() {
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, OriginalIdentity("content://new", 0, 0), PagePool(pageSize, maxPages))
        val document = Document(Buffers(null), journal = journal)
        documents.add(document)
        document.replace(0, 0, bytes("hello\nworld"), 0)
        val save = document.beginSave()
        assertEquals(11L, save.bytesNeeded)
        assertTrue(save.hasSpace())
        assertTrue(save.write())
        document.finishSave(save)
        assertEquals(2L, document.tree.lineCount)
        assertEquals(1, document.tree.pieceCount)
        document.markSaved(save, OriginalIdentity("content://new", 11, 1))
        assertFalse(document.isModified)
        journal.close()
        val recovered = Journal.recover(directory, PagePool(pageSize, maxPages)) { error("Not needed") }
        documents.add(recovered)
        assertEquals("hello\nworld", text(recovered.tree))
        assertFalse(recovered.isModified)
        recovered.undo(0)
        assertEquals("", text(recovered.tree))
    }

    @Test
    fun savedOriginalsOpenThroughTheAppsOpener() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val opened = ArrayList<Path>()
        val openSaved = { path: Path ->
            opened.add(path)
            openSource(path)
        }
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages), openSaved)
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replace(5, 0, bytes(" one"), 5)
        val save = document.beginSave()
        assertTrue(save.write())
        document.finishSave(save)
        assertEquals(listOf(save.file), opened)
        assertSame(sources.last(), document.buffers.original!!.cache.source)
        journal.close()

        opened.clear()
        val recovered = Journal.recover(directory, PagePool(pageSize, maxPages), openSaved = openSaved) { error("Not needed") }
        documents.add(recovered)
        assertEquals(listOf(save.file), opened)
        assertEquals("start one", text(recovered.tree))
    }

    @Test
    fun aCopyThatStoppedPartWayLeavesEveryVersionModifiedThroughReplay() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        var clock = 0L
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), { clock }, journal)
        documents.add(document)
        fun write(document: Document): Save {
            val save = document.beginSave()
            assertTrue(save.write())
            document.finishSave(save)
            document.journal!!.flush()
            return save
        }
        document.replace(5, 0, bytes(" one"), 5)
        val first = write(document)
        Files.copy(first.file, file, StandardCopyOption.REPLACE_EXISTING)
        document.markSaved(first, identity(file))
        clock += 5000
        document.replace(9, 0, bytes(" two"), 9)
        write(document)
        // The app's copy to the file stops part way.
        Files.write(file, bytes("sta"))
        document.markUnsaved()
        assertTrue(document.isModified)
        document.undo(0)
        assertEquals("start one", text(document.tree))
        assertTrue("the version last saved is no longer in the file", document.isModified)
        journal.flush()

        val recovered = recoverCopy(directory, file, expectOriginalRead = false)
        assertEquals("start one", text(recovered.tree))
        assertTrue(recovered.isModified)
        recovered.redo(0)
        assertTrue(recovered.isModified)
        // A save that reaches the file makes its version the saved one again.
        val again = write(recovered)
        Files.copy(again.file, file, StandardCopyOption.REPLACE_EXISTING)
        recovered.markSaved(again, identity(file))
        assertFalse(recovered.isModified)
        recovered.undo(0)
        assertTrue(recovered.isModified)
    }

    @Test
    fun aDiscardedWriteStillReadingTheOriginalLeavesALaterSavesArchiveAlone() {
        // Four pages, of which the third is replaced, so that only writing the archive reads it.
        val initial = "abcd".map { it.toString().repeat(pageSize) }.joinToString("")
        val file = root.resolve("user.txt")
        Files.write(file, bytes(initial))
        val source = openSource(file)
        val stalled = CountDownLatch(1)
        val answered = CountDownLatch(1)
        val firstRead = AtomicBoolean(true)
        // Its first read of the replaced page waits, as a read from a provider that has stopped answering does.
        val stalling =
            object : ByteSource {
                override val size = source.size

                override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
                    if (position == 2L * pageSize && firstRead.getAndSet(false)) {
                        stalled.countDown()
                        answered.await()
                    }
                    return source.read(position, dst, offset, length)
                }

                override fun close() = source.close()
            }
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        val document = Document(Buffers(OriginalBuffer(PageCache(stalling, pageSize, maxPages))), journal = journal)
        documents.add(document)
        // A replacement, unlike a short deletion, reads none of the bytes it replaces.
        document.replace(2L * pageSize, pageSize.toLong(), bytes("x"), 2L * pageSize)

        val abandoned = document.beginSave()
        var abandonedWrote: Boolean? = null
        val writer = thread(isDaemon = true) { abandonedWrote = abandoned.write() }
        val later =
            try {
                assertTrue(stalled.await(5, TimeUnit.SECONDS))
                document.cancelSave(abandoned)
                document.beginSave().also { assertTrue(it.write()) }
            } finally {
                // The abandoned write's read returns only once the later save has written the archive.
                answered.countDown()
            }
        writer.join(5_000)
        assertEquals(false, abandonedWrote)
        assertEquals("the archive holds the later save's bytes and nothing else", pageSize.toLong(), journal.archive.size)
        document.finishSave(later)
        journal.flush()

        // Replaying reads the replaced page from the archive, where no page cache holds it.
        val recovered = recoverCopy(directory, file, expectOriginalRead = false)
        recovered.undo(0)
        assertEquals(initial, text(recovered.tree))
    }

    @Test
    fun aFileWithAContentTagIsComparedByItsSizeAndTagRatherThanItsTime() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val tagged = OriginalIdentity("onedrive:drive/item", 5, 1, "c:1")
        assertFalse("a new time with the same tag", tagged.differsFrom(tagged.copy(lastModified = 2)))
        assertTrue("a new tag with the same time", tagged.differsFrom(tagged.copy(tag = "c:2")))
        assertTrue("a new size", tagged.differsFrom(tagged.copy(size = 6)))
        assertTrue("an untagged file's time", tagged.copy(tag = null).differsFrom(tagged.copy(tag = null, lastModified = 2)))
        assertFalse("an unknown time", tagged.copy(tag = null).differsFrom(tagged.copy(tag = null, lastModified = null)))

        val directory = root.resolve("journal")
        val journal = Journal.create(directory, tagged, PagePool(pageSize, maxPages))
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replace(5, 0, bytes(" one"), 5)
        journal.close()
        assertEquals(tagged, Journal.peek(directory))

        val touched = Journal.recover(directory, PagePool(pageSize, maxPages), current = tagged.copy(lastModified = 2)) { openSource(file) }
        documents.add(touched)
        assertFalse("only the time changed", touched.suspect)
        assertEquals(tagged, touched.journal!!.identity)
        touched.abandon()
        val changed = Journal.recover(directory, PagePool(pageSize, maxPages), current = tagged.copy(tag = "c:2")) { openSource(file) }
        documents.add(changed)
        assertTrue("the tag changed", changed.suspect)
        assertEquals(tagged.copy(tag = "c:2"), changed.journal!!.identity)
    }

    @Test
    fun theRecordOfAnIdentityWithoutATagEndsAtItsTime() {
        val uri = "content://docs/Log.md"
        for ((identity, length) in listOf(
            OriginalIdentity(uri, 5, null) to 1 + 4 + uri.length + 16,
            OriginalIdentity(uri, 5, 1, "c:1") to 1 + 4 + uri.length + 16 + 4 + 3,
        )) {
            val directory = Files.createTempDirectory(root, "journal")
            Journal.create(directory, identity, PagePool(pageSize, maxPages)).close()
            val log = Files.readAllBytes(directory.resolve("log"))
            assertEquals("$identity", length, ByteBuffer.wrap(log).getInt(8))
            assertEquals(identity, Journal.peek(directory))
        }
    }

    @Test
    fun startingAJournalReplacesTheOneThereAndLeavesOtherFiles() {
        val directory = Files.createTempDirectory(root, "journal")
        for (name in listOf("log", "add", "archive", "original-3", "original-copy-2")) Files.write(directory.resolve(name), bytes("stale"))
        // As a file in OneDrive downloads into its journal's directory before the journal is started.
        val download = Files.write(directory.resolve("download-1"), bytes("arriving"))
        val identity = OriginalIdentity("onedrive:a/b", 8, null, "c:1")
        Journal.create(directory, identity, PagePool(pageSize, maxPages)).close()
        assertEquals(listOf("add", "archive", "download-1", "log"), Files.list(directory).use { it.toList() }.map { it.fileName.toString() }.sorted())
        assertEquals(0L, Files.size(directory.resolve("add")))
        assertEquals(identity, Journal.peek(directory))
        assertEquals("arriving", String(Files.readAllBytes(download), Charsets.ISO_8859_1))
    }

    @Test
    fun peekReadsTheFileFromTheHeadOfTheLogAlone() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val started = OriginalIdentity("content://docs/Log.md", 5, 1)
        val journal = Journal.create(directory, started, PagePool(pageSize, maxPages))
        journal.flush()
        val head = Files.readAllBytes(directory.resolve("log"))
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replace(5, 0, bytes(" one"), 5)
        val save = document.beginSave()
        assertTrue(save.write())
        document.finishSave(save)
        document.markSaved(save, OriginalIdentity("content://docs/Log.md", 9, 2))
        journal.flush()
        assertEquals("the identity it was started with", started, Journal.peek(directory))

        // A log cut short within its first record, or with that record damaged, names no file.
        val cut = root.resolve("cut")
        Files.createDirectories(cut)
        for (length in 0 until head.size) {
            Files.write(cut.resolve("log"), head.copyOf(length))
            assertThrows("cut at $length", JournalException::class.java) { Journal.peek(cut) }
        }
        for (at in head.indices) {
            Files.write(cut.resolve("log"), head.copyOf().also { it[at] = (it[at] + 1).toByte() })
            assertThrows("damaged at $at", JournalException::class.java) { Journal.peek(cut) }
        }
        // Garbage after a whole first record does not matter.
        Files.write(cut.resolve("log"), head + ByteArray(7) { -1 })
        assertEquals(started, Journal.peek(cut))
    }

    @Test
    fun isModifiedAgreesWithTheDocumentThroughSavesUndosAndACopyThatStoppedPartWay() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        var clock = 0L
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), { clock }, journal)
        documents.add(document)
        fun check(what: String, modified: Boolean) {
            journal.flush()
            assertEquals(what, modified, document.isModified)
            assertEquals(what, modified, Journal.isModified(directory))
        }
        fun save(): Save {
            val save = document.beginSave()
            assertTrue(save.write())
            document.finishSave(save)
            return save
        }
        check("a journal with no edits", false)
        document.replace(5, 0, bytes(" one"), 5)
        check("edited", true)
        document.undo(0)
        check("every edit undone", false)
        document.redo(0)
        clock += 5000
        document.replace(9, 0, bytes(" two"), 9)
        val first = save()
        check("written but not yet copied to the file", true)
        document.markSaved(first, identity(file))
        check("saved", false)
        document.undo(0)
        check("undone past the save", true)
        document.redo(0)
        check("redone to the version saved", false)
        val cancelled = document.beginSave()
        document.cancelSave(cancelled)
        check("a save cancelled", false)
        clock += 5000
        document.replace(0, 0, bytes("x"), 0)
        save()
        document.markUnsaved()
        check("a copy to the file that stopped part way", true)
        document.undo(0)
        check("the version last saved, which the file no longer holds", true)
    }

    @Test
    fun aJournalNeverFlushedHoldsNothingToRecover() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replace(5, 0, bytes("!"), 5)
        assertFalse(Journal.exists(directory))
        journal.flush()
        assertTrue(Journal.exists(directory))
    }

    @Test
    fun anAbandonedDocumentLeavesItsJournalAsItWasLastFlushed() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        val source = FileChannelByteSource.open(file)
        val document = Document(Buffers(OriginalBuffer(PageCache(source, pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replace(5, 0, bytes(" one"), 5)
        journal.flush()
        document.replace(9, 0, bytes(" two"), 9)
        document.abandon()
        assertThrows(IOException::class.java) { source.read(0, ByteArray(1), 0, 1) }
        val recovered = Journal.recover(directory, PagePool(pageSize, maxPages)) { openSource(file) }
        documents.add(recovered)
        assertEquals("start one", text(recovered.tree))
    }

    @Test
    fun anAbandonedDocumentNeverFlushedLeavesNothingToRecover() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val directory = root.resolve("journal")
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replace(5, 0, bytes("!"), 5)
        document.abandon()
        assertFalse(Journal.exists(directory))
    }

    @Test
    fun aFailedBackgroundFlushIsReported() {
        val file = root.resolve("user.txt")
        Files.write(file, bytes("start"))
        val journal = Journal.create(root.resolve("journal"), identity(file), PagePool(pageSize, maxPages))
        val document = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), journal = journal)
        documents.add(document)
        document.replace(5, 0, bytes("!"), 5)
        // A log that can no longer be written, as on failing storage.
        val log = Journal::class.java.getDeclaredField("log")
        log.isAccessible = true
        (log.get(journal) as FileChannel).close()
        val failures = ArrayList<IOException>()
        val flushed = journal.flushInBackground { failures.add(it) }
        assertThrows(ExecutionException::class.java) { flushed.get() }
        assertEquals(1, failures.size)
    }
}
