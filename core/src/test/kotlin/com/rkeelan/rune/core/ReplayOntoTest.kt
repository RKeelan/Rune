package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/**
 * Replaying a journal onto its file after another device changed it: the edits put back at their offsets in the file as it now
 * is, the document suspect until checked or saved, a second change, a copy adopted afterwards, and edits that no longer fit.
 */
class ReplayOntoTest {
    private val root: Path = Files.createTempDirectory("replay-onto-test")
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

    /** Writes [text] to the file as another device would, with a last-modified time of its own. */
    private fun change(text: String) {
        val before = Files.getLastModifiedTime(file).toMillis()
        Files.write(file, bytes(text))
        Files.setLastModifiedTime(file, FileTime.fromMillis(before + 10_000))
    }

    private fun open(initial: String): Document {
        Files.write(file, bytes(initial))
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        return Document(Buffers(OriginalBuffer(PageCache(openSource(file), pageSize, maxPages))), { clock }, journal).also(documents::add)
    }

    private fun edit(document: Document, offset: Long, length: Long, insert: String) {
        clock += 5000
        document.replace(offset, length, bytes(insert), offset, clock)
    }

    /** Recovers the journal as the app does on opening the file, which passes the file's identity now. */
    private fun recover(): Document {
        documents.forEach { val _ = runCatching { it.abandon() } }
        return Journal.recover(directory, PagePool(pageSize, maxPages), current = identity(file)) { openSource(file) }.also(documents::add)
    }

    private fun undoAll(document: Document): String {
        while (document.canUndo) document.undo(0)
        return text(document)
    }

    @Test
    fun anUnchangedFileReplaysAsBeforeAndTheDocumentIsNotSuspect() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        document.journal!!.flush()

        val recovered = recover()
        assertEquals("hello big world\n", text(recovered))
        assertFalse(recovered.suspect)
        assertFalse(Journal.status(directory).suspect)
    }

    @Test
    fun editsArePutBackAtTheirOffsetsInTheChangedFileAndTheDocumentIsSuspectUntilChecked() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        edit(document, 0, 1, "J")
        document.journal!!.flush()
        change("HELLO WORLD, AND MORE\n")

        val recovered = recover()
        assertEquals("JELLO big WORLD, AND MORE\n", text(recovered))
        assertTrue(recovered.suspect)
        assertEquals("later recoveries compare with the file as it now is", identity(file), recovered.journal!!.identity)
        edit(recovered, recovered.length, 0, "!")
        recovered.journal!!.flush()
        assertTrue(Journal.status(directory).suspect)
        assertTrue(Journal.isModified(directory))

        // The file is unchanged since, so the journal replays onto it as recorded, and is still suspect.
        val again = recover()
        assertEquals("JELLO big WORLD, AND MORE\n!", text(again))
        assertTrue(again.suspect)
        assertEquals("the undo history reaches back to the file as it now is", "HELLO WORLD, AND MORE\n", undoAll(again))

        val checked = recover()
        checked.markReviewed()
        assertFalse(checked.suspect)
        checked.journal!!.flush()
        assertFalse(Journal.status(directory).suspect)
        assertFalse("checked survives recovery", recover().suspect)
    }

    @Test
    fun aSecondChangeReplaysEveryEditOntoTheNewestFile() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        document.journal!!.flush()
        change("HELLO WORLD\n")
        val first = recover()
        edit(first, 0, 0, "Oh, ")
        first.journal!!.flush()
        change("hey there, world\n")

        val second = recover()
        // Put back at their offsets, which the change has moved.
        assertEquals("Oh, hey t bighere, world\n", text(second))
        assertTrue(second.suspect)
        assertEquals(identity(file), second.journal!!.identity)
    }

    @Test
    fun aSaveEndsSuspicion() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        document.journal!!.flush()
        change("HELLO WORLD\n")
        val recovered = recover()
        assertTrue(recovered.suspect)

        val save = recovered.beginSave()
        assertTrue(save.write())
        recovered.finishSave(save)
        recovered.journal!!.flush()
        Files.copy(save.file, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        recovered.markSaved(save, identity(file))
        assertFalse(recovered.suspect)
        recovered.journal!!.flush()
        assertFalse(Journal.status(directory).suspect)
        assertFalse(recover().suspect)
    }

    @Test
    fun anEditPastTheEndOfTheChangedFileIsNotPutBackAndTheJournalIsLeftWhole() {
        val document = open("hello world\n")
        edit(document, 11, 0, " and more")
        document.journal!!.flush()
        change("hi\n")

        assertThrows(EditsDoNotFitException::class.java) { recover() }
        assertTrue(Journal.exists(directory))
        val text = Journal.recoverText(directory)
        assertEquals(listOf(RecoveredText.Insertion(11, 9)), text.insertions)
    }

    @Test
    fun aCopyAdoptedAfterTheEditsArePutBackReplaysWithoutTheFile() {
        val document = open("hello world\n")
        edit(document, 5, 0, " big")
        document.journal!!.flush()
        change("HELLO WORLD, AND MORE\n")
        val recovered = recover()
        // The copy that opening makes, of the file as it now is.
        val copy = recovered.journal!!.newCopyFile()
        Files.copy(file, copy)
        recovered.adoptCopy(copy)
        edit(recovered, 0, 0, ">")
        recovered.journal!!.flush()
        change("gone\n")

        val again = Journal.recover(directory, PagePool(pageSize, maxPages), current = identity(file)) {
            fail("The file was read")
            error("")
        }
        documents.add(again)
        assertEquals(">HELLO big WORLD, AND MORE\n", text(again))
        assertTrue("still unchecked", again.suspect)
    }

    @Test
    fun theTextRecoveredAfterAnOntoReadsTheEditsAgainstTheFileTheyWerePutBackOn() {
        val document = open("hi\n")
        edit(document, 0, 0, "A")
        document.journal!!.flush()
        change("a much longer file than before\n")
        val recovered = recover()
        edit(recovered, 20, 0, "B")
        recovered.journal!!.flush()

        val text = Journal.recoverText(directory)
        assertTrue(text.complete)
        assertEquals(31L, text.identity.size)
        assertEquals(listOf(RecoveredText.Insertion(0, 1), RecoveredText.Insertion(20, 1)), text.insertions)
    }

    @Test
    fun differencesAreInsertionsAndDeletionsInOrderWithADeletionBesideAnInsertionCountedOnce() {
        val document = open("0123456789abcdef")
        edit(document, 2, 0, "X")
        // Deleted alone: 5.
        edit(document, 6, 1, "")
        // Replaced: 8 and 9, by YY.
        edit(document, 8, 2, "YY")
        // Deleted at the end: f.
        edit(document, document.length - 1, 1, "")
        assertEquals("01X23467YYabcde", text(document))
        val original = document.buffers.original!!
        assertEquals(
            listOf(Difference(2, 1), Difference(6, 0), Difference(8, 2), Difference(15, 0)),
            document.tree.differencesFrom(original),
        )
        assertEquals(emptyList<Difference>(), PieceTree(document.buffers).differencesFrom(original))
    }
}
