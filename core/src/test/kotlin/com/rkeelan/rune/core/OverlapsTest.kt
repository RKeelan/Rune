package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The overlaps a merge leaves: how edits move them, how Yours, Theirs, and Both settle them as undo steps, how the journal replays
 * them, a log cut short within the merge's step included, and that a version with overlaps open is never saved.
 */
class OverlapsTest {
    private val root: Path = Files.createTempDirectory("overlaps-test")
    private val documents = ArrayList<Document>()
    private val sources = ArrayList<ByteSource>()

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.close() } }
        sources.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun Document.text() = String(tree.bytes(0, length.toInt()), Charsets.ISO_8859_1)

    private fun openSource(path: Path): ByteSource = FileChannelByteSource.open(path).also { sources.add(it) }

    private fun identity(path: Path) = OriginalIdentity(path.toUri().toString(), Files.size(path), Files.getLastModifiedTime(path).toMillis())

    private val file: Path = root.resolve("cottage.md")
    private val directory: Path = root.resolve("journal")

    /** A document of the new version, "a\nb\nc\nd\n", with a journal if [journaled]. */
    private fun document(journaled: Boolean = true): Document {
        Files.write(file, bytes(THEIRS))
        val journal = if (journaled) Journal.create(directory, identity(file), PagePool(64, 4)) else null
        return Document(Buffers(OriginalBuffer(PageCache(openSource(file), 64, 4))), journal = journal).also { documents.add(it) }
    }

    /** Puts the user's lines in place of the new version's b and of its d, as a merge with two overlaps does, and brings in its a. */
    private fun Document.resolve() {
        replaceAll(
            listOf(Replacement(2, 2, bytes("b!\n")), Replacement(6, 2, bytes("d!\n"))),
            0,
            listOf(MergedOverlap(2, 5, bytes("B\n")), MergedOverlap(7, 10, bytes("D\nE\n"))),
            listOf(Span(0, 2)),
        )
    }

    private fun Document.open() = overlaps.open.map { text().substring(it.start.toInt(), it.end.toInt()) to String(theirs(it)) }

    private fun Document.resolvedMarks() = overlaps.marks.filter { it.kind == Mark.Kind.RESOLVED }.map { text().substring(it.start.toInt(), it.end.toInt()) }

    /** Recovers a copy of the journal, so that recovery cannot disturb the journal still in use. */
    private fun recoverCopy(): Document {
        val copy = Files.createTempDirectory(root, "copy")
        Files.list(directory).use { it.toList() }.forEach { Files.copy(it, copy.resolve(it.fileName)) }
        return Journal.recover(copy, PagePool(64, 4)) { openSource(file) }.also { documents.add(it) }
    }

    private fun logSize() = Files.size(directory.resolve("log"))

    private fun cutLog(at: Long) = FileChannel.open(directory.resolve("log"), StandardOpenOption.WRITE).use { it.truncate(at) }

    @Test
    fun `edits move overlaps as they move the text`() {
        val o = Overlaps(listOf(Overlap(1, 10, 20, 0, 0)), emptyList())
        fun after(offset: Long, removed: Long, inserted: Long) = o.mapped(Document.Change(offset, removed, inserted)).open.single().let { it.start to it.end }
        assertEquals(10L to 20L, after(30, 5, 0)) // after it
        assertEquals(13L to 23L, after(5, 0, 3)) // before it
        assertEquals(10L to 23L, after(10, 0, 3)) // at its start, which joins it
        assertEquals(10L to 20L, after(20, 0, 3)) // at its end, which does not
        assertEquals(10L to 18L, after(12, 4, 2)) // within it
        assertEquals(5L to 10L, after(5, 10, 0)) // over its start
        assertEquals(10L to 15L, after(15, 10, 0)) // over its end
        assertEquals(8L to 8L, after(8, 14, 0)) // over all of it, which leaves it empty where the deletion was
        assertEquals(10L to 14L, after(10, 10, 4)) // its lines replaced
        val empty = Overlaps(listOf(Overlap(1, 10, 10, 0, 0)), emptyList())
        assertEquals(10L to 13L, empty.mapped(Document.Change(10, 0, 3)).open.single().let { it.start to it.end })
    }

    @Test
    fun `inserted text joins one range only, so ranges never share bytes`() {
        fun ranges(vararg r: Pair<Long, Long>) = Overlaps(r.mapIndexed { i, (s, e) -> Overlap(i + 1, s, e, 0, 0) }, emptyList())
        fun Overlaps.spans() = open.map { it.start to it.end }
        // An edit across two overlaps side by side: its text goes to the one holding its start.
        assertEquals(listOf(7L to 17L, 17L to 21L), ranges(7L to 15L, 15L to 20L).mapped(Document.Change(14, 2, 3)).spans())
        // Text inserted where an empty overlap sits before one that starts there goes in the empty one alone.
        assertEquals(listOf(5L to 11L, 11L to 19L), ranges(5L to 5L, 5L to 13L).mapped(Document.Change(5, 0, 6)).spans())
        // Text inserted where one overlap ends and the next starts joins the next.
        assertEquals(listOf(7L to 15L, 15L to 22L), ranges(7L to 15L, 15L to 20L).mapped(Document.Change(15, 0, 2)).spans())
        // A deletion over the whole of one leaves it empty after the text that replaced its neighbour's end.
        assertEquals(listOf(7L to 15L, 15L to 15L), ranges(7L to 14L, 14L to 20L).mapped(Document.Change(13, 7, 2)).spans())
    }

    @Test
    fun `a merge opens its overlaps, which typing moves and Undo brings back`() {
        val document = document(journaled = false)
        document.resolve()
        assertEquals("a\nb!\nc\nd!\n", document.text())
        assertEquals(listOf("b!\n" to "B\n", "d!\n" to "D\nE\n"), document.open())
        assertEquals(listOf(Mark(Mark.Kind.MERGED, 0, 2)), document.overlaps.marks)
        assertTrue(document.hasOpenOverlaps)

        document.replace(3, 0, bytes("x"), 3)
        assertEquals(listOf("bx!\n" to "B\n", "d!\n" to "D\nE\n"), document.open())
        document.undo(0)
        assertEquals(listOf("b!\n" to "B\n", "d!\n" to "D\nE\n"), document.open())
        // Undoing the merge leaves the new version as it was, with nothing to settle.
        document.undo(0)
        assertEquals(THEIRS, document.text())
        assertEquals(Overlaps.NONE, document.overlaps)
        document.redo(0)
        assertEquals(listOf("b!\n" to "B\n", "d!\n" to "D\nE\n"), document.open())
    }

    @Test
    fun `Yours, Theirs, and Both each settle an overlap as an undo step`() {
        val document = document(journaled = false)
        document.resolve()

        document.settle(1, Choice.YOURS, 0)
        assertEquals("a\nb!\nc\nd!\n", document.text())
        assertEquals(listOf("d!\n" to "D\nE\n"), document.open())
        assertEquals(listOf("b!\n"), document.resolvedMarks())
        document.undo(0)
        assertEquals(2, document.overlaps.open.size)

        document.settle(2, Choice.THEIRS, 0)
        assertEquals("a\nb!\nc\nD\nE\n", document.text())
        assertEquals(listOf("D\nE\n"), document.resolvedMarks())
        document.undo(0)
        assertEquals("a\nb!\nc\nd!\n", document.text())
        assertEquals(2, document.overlaps.open.size)

        document.settle(1, Choice.BOTH, 0)
        assertEquals("a\nb!\nB\nc\nd!\n", document.text())
        assertEquals(listOf("b!\nB\n"), document.resolvedMarks())
        assertEquals(listOf("d!\n" to "D\nE\n"), document.open())
        document.undo(0)
        document.redo(0)
        assertEquals(listOf("b!\nB\n"), document.resolvedMarks())
    }

    @Test
    fun `an overlap whose lines are deleted stays open where they were, and Theirs fills it`() {
        val document = document(journaled = false)
        document.resolve()
        document.replace(2, 3, ByteArray(0), 2)
        assertEquals(listOf("" to "B\n", "d!\n" to "D\nE\n"), document.open())
        document.settle(1, Choice.THEIRS, 0)
        assertEquals("a\nB\nc\nd!\n", document.text())
        assertEquals(listOf("B\n"), document.resolvedMarks())
    }

    @Test
    fun `a version with overlaps open is never saved, and a save drops the marks of every version`() {
        val document = document()
        document.resolve()
        assertThrows(IllegalStateException::class.java) { document.beginSave() }
        document.settleEvery(Choice.YOURS)
        val save = document.beginSave()
        assertTrue(save.write())
        document.finishSave(save)
        document.journal!!.flush()
        document.markSaved(save, identity(file))
        assertTrue(document.overlaps.isEmpty)
        // Undo returns to the versions with overlaps open, which keep them but not their marks.
        document.undo(0)
        assertEquals(1, document.overlaps.open.size)
        document.undo(0)
        assertEquals(2, document.overlaps.open.size)
        assertTrue(document.overlaps.marks.isEmpty())
        assertThrows(IllegalStateException::class.java) { document.beginSave() }

        document.journal!!.flush()
        val replayed = recoverCopy()
        assertEquals(document.overlaps, replayed.overlaps)
        replayed.redo(0)
        replayed.redo(0)
        assertTrue(replayed.overlaps.isEmpty)
    }

    @Test
    fun `the journal replays overlaps, their settling, and their undo history`() {
        val document = document()
        document.resolve()
        document.journal!!.flush()
        assertTrue(Journal.status(directory).overlaps)

        document.replace(3, 0, bytes("x"), 3)
        document.settle(2, Choice.THEIRS, 0)
        document.settle(1, Choice.YOURS, 0)
        document.undo(0)
        document.journal!!.flush()
        assertTrue(Journal.status(directory).overlaps)
        val replayed = recoverCopy()
        assertEquals("a\nbx!\nc\nD\nE\n", replayed.text())
        assertEquals(document.overlaps, replayed.overlaps)
        assertEquals(listOf("bx!\n" to "B\n"), replayed.open())
        replayed.redo(0)
        assertFalse(replayed.hasOpenOverlaps)
        repeat(3) { replayed.undo(0) }
        assertEquals("a\nb!\nc\nd!\n", replayed.text())
        assertEquals(2, replayed.overlaps.open.size)

        document.redo(0)
        document.journal!!.flush()
        assertFalse(Journal.status(directory).overlaps)
        assertTrue(Journal.status(directory).modified)
    }

    @Test
    fun `a journal that records every overlap kept as it was replays with none left open`() {
        val document = document()
        document.resolve()
        document.journal!!.recordSettle(Overlaps.ALL, Choice.YOURS, 0)
        document.journal!!.flush()
        assertFalse(Journal.status(directory).overlaps)
        val replayed = recoverCopy()
        assertEquals("a\nb!\nc\nd!\n", replayed.text())
        assertFalse(replayed.hasOpenOverlaps)
        assertEquals(listOf("b!\n", "d!\n"), replayed.resolvedMarks())
    }

    @Test
    fun `a journal that records every overlap settled with the other side's lines replays with none left open`() {
        val document = document()
        document.resolve()
        // The edits such a settling made, last first, and then its record.
        document.replace(7, 3, bytes("D\nE\n"), 7)
        document.replace(2, 3, bytes("B\n"), 2)
        document.journal!!.recordSettle(Overlaps.ALL, Choice.THEIRS, 0)
        document.journal!!.flush()
        assertFalse(Journal.status(directory).overlaps)
        val replayed = recoverCopy()
        assertEquals("a\nB\nc\nD\nE\n", replayed.text())
        assertFalse(replayed.hasOpenOverlaps)
    }

    @Test
    fun `a log cut short within the merge's step drops the whole step`() {
        val document = document()
        document.journal!!.flush()
        val before = logSize()
        document.resolve()
        document.journal!!.flush()
        val after = logSize()
        // Cut within the last edit, within the first, which follows the record of the overlaps, and within that record. An edit's
        // record is 50 bytes.
        for (cut in listOf(after - 1, after - 75, before + 1)) {
            cutLog(cut)
            val replayed = recoverCopy()
            assertEquals(THEIRS, replayed.text())
            assertFalse(replayed.canUndo)
            assertEquals(Overlaps.NONE, replayed.overlaps)
            assertFalse(Journal.status(directory).modified)
            assertFalse(Journal.status(directory).overlaps)
        }
    }

    @Test
    fun `a log cut short between Theirs' edit and its settling leaves the overlap open over the other side's lines`() {
        val document = document()
        document.resolve()
        document.journal!!.flush()
        document.settle(1, Choice.THEIRS, 0)
        document.journal!!.flush()
        val replayed = run {
            // The settling's record holds its number, its choice, and the cursor, after its length and type, with its checksum.
            cutLog(logSize() - (4 + 1 + 4 + 1 + 8 + 4))
            recoverCopy()
        }
        assertEquals("a\nB\nc\nd!\n", replayed.text())
        assertEquals(listOf("B\n" to "B\n", "d!\n" to "D\nE\n"), replayed.open())
    }

    @Test
    fun `text recovered from a journal counts Yours as an undo step`() {
        val document = document()
        document.resolve()
        document.settle(1, Choice.YOURS, 0)
        document.undo(0)
        document.journal!!.flush()
        // The undo takes back Yours, not the merge, whose text is still there.
        assertEquals(10L, Journal.recoverText(directory).length)
    }

    private companion object {
        const val THEIRS = "a\nb\nc\nd\n"
    }
}

/** Settles each open overlap by [choice], one at a time. */
internal fun Document.settleEvery(choice: Choice) {
    for (number in overlaps.open.map { it.number }) settle(number, choice, 0)
}
