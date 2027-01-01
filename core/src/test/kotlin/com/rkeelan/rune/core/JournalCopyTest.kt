package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * A copy of the file a document was opened from, which becomes its original before its first save, so that replaying its journal
 * never reads the file: the edits recorded before the copy as well as after it, a record of the copy cut short, a copy missing or
 * the wrong size, and the first save, after which the copy is no longer needed.
 */
class JournalCopyTest {
    private val root: Path = Files.createTempDirectory("journal-copy-test")
    private val file: Path = root.resolve("user.txt")
    private val directory: Path = root.resolve("journal")
    private val documents = ArrayList<Document>()
    private val sources = ArrayList<ByteSource>()
    private var clock = 0L

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.abandon() } }
        sources.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private val pageSize = 64
    private val maxPages = 4

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun text(document: Document) = String(document.tree.bytes(0, document.length.toInt()), Charsets.ISO_8859_1)

    private fun openSource(path: Path): ByteSource = FileChannelByteSource.open(path).also { sources.add(it) }

    private fun identity(path: Path) = OriginalIdentity(path.toUri().toString(), Files.size(path), Files.getLastModifiedTime(path).toMillis())

    /** Opens [file], holding [initial], with a journal, as the app does. */
    private fun open(initial: String): Document {
        Files.write(file, bytes(initial))
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        return Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), { clock }, journal).also(documents::add)
    }

    /** Edits [document] as typing does, after a pause long enough that each edit is an undo step of its own. */
    private fun edit(document: Document, offset: Long, length: Long, insert: String) {
        clock += 5000
        document.replace(offset, length, bytes(insert), offset, clock)
    }

    /** Copies [file] into the journal's directory, as the app does on opening, and makes the copy the original. */
    private fun adoptCopy(document: Document): Path {
        val copy = document.journal!!.newCopyFile()
        Files.copy(file, copy)
        document.adoptCopy(copy)
        return copy
    }

    /** Recovers the journal in [from], failing if replaying it reads the file. */
    private fun recoverWithoutFile(from: Path = directory): Document = Journal.recover(from, PagePool(pageSize, maxPages)) {
        fail("The file was read")
        error("")
    }.also(documents::add)

    /** Undoes [document] to the start, checking each version against [versions], newest first. */
    private fun checkUndo(document: Document, versions: List<String>) {
        for (version in versions.dropLast(1)) {
            assertEquals(version, text(document))
            assertTrue(document.undo(0) != null)
        }
        assertEquals(versions.last(), text(document))
        assertFalse(document.canUndo)
    }

    private fun copies(): List<Path> = Files.list(directory).use { files -> files.toList() }.filter { it.fileName.toString().startsWith("original-copy-") }

    @Test
    fun editsRecordedBeforeAndAfterTheCopyReplayAgainstItWhateverHappensToTheFile() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        edit(document, 0, 1, "")
        document.journal!!.flush()
        adoptCopy(document)
        // The copy replaces the file at once, and the file is closed on a thread of its own, so that adopting the copy waits for no
        // read of the file in flight.
        eventually("the file to be closed") { runCatching { sources.first().read(0, ByteArray(1), 0, 1) }.isFailure }
        edit(document, 14, 0, "!")
        edit(document, 0, 0, "H")
        document.journal!!.flush()
        Files.write(file, bytes("shorter"))

        assertTrue(Journal.isModified(directory))
        val recovered = recoverWithoutFile()
        assertTrue(recovered.isModified)
        // The deletion of "h" before the copy is undone from the copy's bytes.
        checkUndo(recovered, listOf("Hello big world!\n", "ello big world!\n", "ello big world\n", "hello big world\n", "hello world\n"))
    }

    @Test
    fun aCopyRecordCutShortLeavesTheJournalReadingTheFile() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        document.journal!!.flush()
        val before = Files.size(directory.resolve("log"))
        adoptCopy(document)
        document.journal!!.flush()
        val after = Files.size(directory.resolve("log"))
        assertTrue(after > before)

        for (cut in before + 1 until after) {
            val copy = Files.createTempDirectory(root, "cut")
            Files.list(directory).use { it.toList() }.forEach { Files.copy(it, copy.resolve(it.fileName)) }
            FileChannel.open(copy.resolve("log"), StandardOpenOption.WRITE).use { it.truncate(cut) }
            assertTrue("cut at $cut", Journal.readsFile(copy))
            val recovered = Journal.recover(copy, PagePool(pageSize, maxPages)) { openSource(file) }.also(documents::add)
            assertEquals("cut at $cut", "hello big world\n", text(recovered))
            val left = Files.list(copy).use { files -> files.toList() }.filter { it.fileName.toString().startsWith("original-") }
            assertEquals("the copy no record names is deleted", emptyList<Path>(), left)
            recovered.abandon()
        }
    }

    @Test
    fun replayingReadsTheFileUntilTheJournalRecordsACopyOrASave() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        document.journal!!.flush()
        assertTrue(Journal.readsFile(directory))
        adoptCopy(document)
        document.journal!!.flush()
        assertFalse(Journal.readsFile(directory))
        assertEquals("hello big world\n", text(recoverWithoutFile()))

        val saved = root.resolve("saved")
        Files.write(file, bytes("hello\n"))
        val journal = Journal.create(saved, identity(file), PagePool(pageSize, maxPages))
        val unsaved = Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), { clock }, journal).also(documents::add)
        edit(unsaved, 5, 0, " world")
        val save = unsaved.beginSave()
        assertTrue(save.write())
        unsaved.finishSave(save)
        journal.flush()
        assertFalse(Journal.readsFile(saved))
        assertEquals("hello world\n", text(recoverWithoutFile(saved)))
    }

    @Test
    fun aCopyMissingOrTheWrongSizeIsNotReplayedAndTheJournalIsLeftWhole() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        val copy = adoptCopy(document)
        document.journal!!.flush()
        val saved = Files.readAllBytes(copy)
        document.abandon()

        Files.delete(copy)
        assertThrows(JournalException::class.java) { recoverWithoutFile() }
        assertTrue(Journal.exists(directory))

        Files.write(copy, saved.copyOf(saved.size - 1))
        assertThrows(JournalException::class.java) { recoverWithoutFile() }
        assertTrue(Journal.exists(directory))

        Files.write(copy, saved)
        assertEquals("hello big world\n", text(recoverWithoutFile()))
    }

    @Test
    fun aCopyOfTheWrongSizeIsRefusedAndTheDocumentGoesOnReadingTheFile() {
        val document = open("hello world\n")
        val copy = document.journal!!.newCopyFile()
        Files.write(copy, bytes("hello world!\n"))
        assertThrows(IOException::class.java) { document.adoptCopy(copy) }
        edit(document, 5, 0, " big")
        document.journal!!.flush()
        val recovered = Journal.recover(directory, PagePool(pageSize, maxPages)) { openSource(file) }.also(documents::add)
        assertEquals("hello big world\n", text(recovered))
    }

    @Test
    fun theFirstSaveDeletesTheCopyOnceTheJournalRecordsIt() {
        val document = open("hello world\n")
        val copy = adoptCopy(document)
        edit(document, 5, 0, " big")
        val save = document.beginSave()
        assertTrue(save.write())
        document.finishSave(save)
        assertTrue("still needed until the journal records the save", Files.exists(copy))
        document.journal!!.flush()
        assertFalse(Files.exists(copy))
        assertThrows(IllegalStateException::class.java) { document.adoptCopy(copy) }
        document.markSaved(save, identity(file))
        edit(document, 0, 0, "Oh, ")
        document.journal!!.flush()

        val recovered = recoverWithoutFile()
        checkUndo(recovered, listOf("Oh, hello big world\n", "hello big world\n", "hello world\n"))
        assertEquals(emptyList<Path>(), copies())
    }
}
