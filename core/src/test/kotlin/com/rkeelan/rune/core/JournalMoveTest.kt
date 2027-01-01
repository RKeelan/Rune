package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Moving a journal to the directory of another key: the head names the new key with the stamp it had, every other record is kept,
 * and the journal replays as it did, versions, undo history, and whether each version is saved included, after each step as well
 * as after the whole move.
 */
class JournalMoveTest {
    private val root: Path = Files.createTempDirectory("journal-move-test")
    private val file: Path = root.resolve("user.txt")
    private val directory: Path = root.resolve("journal")
    private val moved: Path = root.resolve("moved")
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

    private fun identity(path: Path) = OriginalIdentity("content://old/user.txt", Files.size(path), Files.getLastModifiedTime(path).toMillis(), "tag-1")

    private fun open(initial: String): Document {
        Files.write(file, bytes(initial))
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        return Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), { clock }, journal).also(documents::add)
    }

    private fun edit(document: Document, offset: Long, length: Long, insert: String) {
        clock += 5000
        document.replace(offset, length, bytes(insert), offset, clock)
    }

    private fun adoptCopy(document: Document) {
        val copy = document.journal!!.newCopyFile()
        Files.copy(file, copy)
        document.adoptCopy(copy)
    }

    /** Flushes [document]'s journal and closes it, as the app does before it moves the journal. */
    private fun close(document: Document) {
        document.journal!!.flush()
        document.abandon()
        documents.remove(document)
    }

    private fun recoverWithoutFile(from: Path): Document = Journal.recover(from, PagePool(pageSize, maxPages)) {
        fail("The file was read")
        error("")
    }.also(documents::add)

    /** Undoes [document] to the start, checking each version against [versions], newest first, and whether it counts as modified. */
    private fun checkUndo(document: Document, versions: List<Pair<String, Boolean>>) {
        for ((i, version) in versions.withIndex()) {
            assertEquals(version.first, text(document))
            assertEquals("whether \"${version.first}\" is modified", version.second, document.isModified)
            if (i < versions.lastIndex) assertTrue(document.undo(0) != null)
        }
        assertFalse(document.canUndo)
    }

    @Test
    fun aMovedJournalNamesTheNewKeyAndReplaysWithItsVersionsUndoHistoryAndSaves() {
        val document = open("hello world\n")
        adoptCopy(document)
        edit(document, 5, 0, " big")
        val save = document.beginSave()
        assertTrue(save.write())
        document.finishSave(save)
        document.journal!!.flush()
        document.markSaved(save, identity(file).copy(size = 15, tag = "tag-2"))
        edit(document, 0, 0, "Oh, ")
        close(document)

        Journal.move(directory, moved, "onedrive:drive/new")
        assertFalse(Files.exists(directory))
        assertEquals(identity(file).copy(uri = "onedrive:drive/new"), Journal.peek(moved))
        assertTrue(Journal.isModified(moved))

        val recovered = recoverWithoutFile(moved)
        assertEquals(
            "the stamp the save recorded, under the new key",
            OriginalIdentity("onedrive:drive/new", 15, identity(file).lastModified, "tag-2"),
            recovered.journal!!.identity,
        )
        checkUndo(recovered, listOf("Oh, hello big world\n" to true, "hello big world\n" to false, "hello world\n" to true))
    }

    @Test
    fun aMoveWithAStampRecordsItAfterTheLastWholeRecordAndChangesNothingElse() {
        val document = open("hello world\n")
        adoptCopy(document)
        edit(document, 5, 0, " big")
        close(document)
        // A record cut short, as a crash part way through a flush leaves, which the stamp must not follow.
        Files.write(directory.resolve("log"), byteArrayOf(0, 0, 0, 40, 2, 1), java.nio.file.StandardOpenOption.APPEND)

        Journal.move(directory, moved, "onedrive:drive/made", FileStamp(0, 1_000, "made-tag"))
        assertEquals("the head keeps the stamp the document was opened with", identity(file).copy(uri = "onedrive:drive/made"), Journal.peek(moved))
        assertTrue(Journal.isModified(moved))
        assertFalse(Journal.readsFile(moved))
        val recovered = recoverWithoutFile(moved)
        assertEquals(OriginalIdentity("onedrive:drive/made", 0, 1_000, "made-tag"), recovered.journal!!.identity)
        assertFalse(recovered.suspect)
        // The file made holds none of the versions, not even the one the old file held.
        checkUndo(recovered, listOf("hello big world\n" to true, "hello world\n" to true))
    }

    @Test
    fun aJournalWithAStampCountsAsModifiedEvenAtTheVersionLastSaved() {
        val document = open("hello world\n")
        adoptCopy(document)
        edit(document, 5, 0, " big")
        val save = document.beginSave()
        assertTrue(save.write())
        document.finishSave(save)
        document.journal!!.flush()
        document.markSaved(save, identity(file).copy(size = 16, tag = "tag-2"))
        edit(document, 0, 0, "Oh, ")
        assertTrue(document.undo(0) != null)
        assertFalse(document.isModified)
        close(document)

        Journal.move(directory, moved, "onedrive:drive/made", FileStamp(0, 1_000, "made-tag"))
        assertTrue(Journal.isModified(moved))
        val recovered = recoverWithoutFile(moved)
        assertEquals("hello big world\n", text(recovered))
        assertTrue(recovered.isModified)
    }

    @Test
    fun aMovePutBackWithoutItsStampLeavesTheStampTheJournalHad() {
        val document = open("hello world\n")
        adoptCopy(document)
        edit(document, 5, 0, " big")
        close(document)
        Journal.writeMoved(directory, "onedrive:drive/made", FileStamp(0, 1_000, "made-tag"))
        Journal.replaceWithMoved(directory)

        Journal.writeMoved(directory, "content://old/user.txt", unstamp = true)
        Journal.replaceWithMoved(directory)
        val recovered = recoverWithoutFile(directory)
        assertEquals(identity(file), recovered.journal!!.identity)
        checkUndo(recovered, listOf("hello big world\n" to true, "hello world\n" to false))
    }

    @Test
    fun aMovedJournalThatReadsItsFileReplaysOntoItAndKeepsRecordingUnderTheNewKey() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        close(document)

        Journal.move(directory, moved, "content://new/user.txt")
        assertTrue(Journal.readsFile(moved))
        val recovered = Journal.recover(moved, PagePool(pageSize, maxPages)) { recorded ->
            assertEquals("content://new/user.txt", recorded.uri)
            openSource(file)
        }.also(documents::add)
        edit(recovered, 0, 0, "Oh, ")
        close(recovered)

        val again = Journal.recover(moved, PagePool(pageSize, maxPages)) { openSource(file) }.also(documents::add)
        checkUndo(again, listOf("Oh, hello big world\n" to true, "hello big world\n" to true, "hello world\n" to false))
    }

    @Test
    fun aCopyIsStillTheOriginalOnceMoved() {
        val document = open("hello world\n")
        adoptCopy(document)
        edit(document, 0, 1, "H")
        close(document)

        Journal.move(directory, moved, "content://new/user.txt")
        Files.write(file, bytes("changed"))
        checkUndo(recoverWithoutFile(moved), listOf("Hello world\n" to true, "hello world\n" to false))
    }

    @Test
    fun eachStepLeavesOneJournalThatReplays() {
        val document = open("hello world\n")
        adoptCopy(document)
        edit(document, 5, 0, " big")
        close(document)

        Journal.writeMoved(directory, "content://new/user.txt")
        assertEquals("the log is as it was", "content://old/user.txt", Journal.peek(directory).uri)
        assertTrue(Files.exists(directory.resolve(Journal.MOVED_LOG)))
        recoverWithoutFile(directory).let {
            assertEquals("hello big world\n", text(it))
            it.abandon()
        }

        Journal.replaceWithMoved(directory)
        assertEquals("content://new/user.txt", Journal.peek(directory).uri)
        assertFalse(Files.exists(directory.resolve(Journal.MOVED_LOG)))
        recoverWithoutFile(directory).let {
            assertEquals("hello big world\n", text(it))
            it.abandon()
        }

        Journal.moveDirectory(directory, moved)
        checkUndo(recoverWithoutFile(moved), listOf("hello big world\n" to true, "hello world\n" to false))
    }

    @Test
    fun aMoveIntoADirectoryThatExistsIsRefusedBeforeAnythingIsTouched() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        close(document)
        Files.createDirectory(moved)

        assertThrows(IOException::class.java) { Journal.move(directory, moved, "content://new/user.txt") }
        assertEquals("content://old/user.txt", Journal.peek(directory).uri)
        assertFalse(Files.exists(directory.resolve(Journal.MOVED_LOG)))
    }

    @Test
    fun discardingAJournalDeletesALogBeingMoved() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        close(document)
        Journal.writeMoved(directory, "content://new/user.txt")

        Journal.discard(directory)
        assertFalse(Files.exists(directory.resolve(Journal.MOVED_LOG)))
    }
}
