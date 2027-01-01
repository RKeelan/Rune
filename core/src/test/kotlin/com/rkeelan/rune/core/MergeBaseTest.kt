package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

/**
 * Where putting the edits back on a new version of the file starts ([Document.mergeBase]): the original the file holds, which a
 * save moves on only once it is marked saved, so that the edits a save whose write failed wrote into its own original are still put
 * back, before and after the app is killed.
 */
class MergeBaseTest {
    private val root: Path = Files.createTempDirectory("merge-base-test")
    private val documents = ArrayList<Document>()
    private val sources = ArrayList<ByteSource>()
    private val file = root.resolve("user.txt")
    private val journalDir = root.resolve("journal")

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.close() } }
        sources.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private val pageSize = 64
    private val maxPages = 4

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun open(path: Path): ByteSource = FileChannelByteSource.open(path).also { sources.add(it) }

    private fun identity() = OriginalIdentity(file.toUri().toString(), Files.size(file), Files.getLastModifiedTime(file).toMillis())

    /** A document opened from a file holding [text], with a journal. */
    private fun open(text: String): Document {
        journalDir.toFile().deleteRecursively()
        Files.write(file, bytes(text))
        val journal = Journal.create(journalDir, identity(), PagePool(pageSize, maxPages), ::open)
        return Document(Buffers(OriginalBuffer(PageCache(open(file), pageSize, maxPages))), journal = journal).also { documents.add(it) }
    }

    /** Writes and finishes a save of [document]'s current version, as a save does before it writes the file. */
    private fun save(document: Document): Save {
        val save = document.beginSave()
        assertTrue(save.write())
        document.finishSave(save)
        return save
    }

    private fun Document.text() = String(tree.bytes(0, length.toInt()), Charsets.ISO_8859_1)

    private fun Document.type(offset: Int, text: String) {
        replace(offset.toLong(), 0, bytes(text), offset.toLong())
        endUndoGroup()
    }

    private class ArraySource(private val bytes: ByteArray) : ByteSource {
        override val size: Long get() = bytes.size.toLong()

        override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            val n = minOf(length.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), dst, offset, n)
            return n
        }

        override fun close() {}
    }

    /** [theirs], with [document]'s edits put back on it from its merge base, overlaps open, as a document of its own. */
    private fun merged(document: Document, theirs: String): Document {
        val outcome = Merge.onto(ArraySource(bytes(theirs)), document.mergeBase()!!) as MergeOutcome.Merged
        val file = Files.createTempFile(root, "theirs", ".txt")
        Files.write(file, bytes(theirs))
        return Document(Buffers(OriginalBuffer(PageCache(open(file), pageSize, maxPages))))
            .apply { replaceAll(outcome.replacements, 0, outcome.overlaps, outcome.fromTheirs) }
    }

    /** Closes [document], leaving its journal as flushed, and replays it. */
    private fun restored(document: Document, directory: Path = journalDir): Document {
        document.journal!!.flush()
        document.abandon()
        documents.remove(document)
        return Journal.recover(directory, PagePool(pageSize, maxPages), openSaved = ::open) { open(file) }.also { documents.add(it) }
    }

    @Test
    fun `a save never marked saved leaves the base at the file as opened, and its edits are put back`() {
        val document = open("one\ntwo\nthree\n")
        document.type(0, "# Today\n")
        save(document)
        assertEquals(2, document.buffers.originals.size)
        assertSame(document.buffers.originals.first(), document.fileOriginal)

        val merged = merged(document, "one\ntwo\nthree\nfour\n")

        assertEquals("# Today\none\ntwo\nthree\nfour\n", merged.text())
    }

    @Test
    fun `a new version that is a save never marked saved is merged from that save, and becomes the base`() {
        val document = open("one\ntwo\nthree\n")
        document.type(0, "# Today\n")
        document.type(12, "!")
        val save = save(document)
        val landed = document.text()
        document.type(document.length.toInt(), "four\n")

        val outcome = Merge.onto(ArraySource(bytes(landed)), document.mergeBase()!!) as MergeOutcome.Merged

        assertEquals(save.id, outcome.heldSave)
        assertEquals(1, outcome.editCount)
        assertTrue(outcome.overlaps.isEmpty())
        assertEquals(landed + "four\n", merged(document, landed).text())
        document.fileHoldsSave(save.id)
        assertSame(document.buffers.original, document.fileOriginal)
    }

    @Test
    fun `a new version that is an older save never marked saved is merged from it, with the edits after it put back`() {
        val document = open("one\ntwo\n")
        document.type(0, "zero\n")
        val first = save(document)
        val landed = document.text()
        document.type(5, "!")
        save(document)
        document.type(document.length.toInt(), "three\n")

        val outcome = Merge.onto(ArraySource(bytes(landed)), document.mergeBase()!!) as MergeOutcome.Merged

        assertEquals(first.id, outcome.heldSave)
        assertEquals("zero\n!one\ntwo\nthree\n", merged(document, landed).text())
    }

    @Test
    fun `a new version the same size as a save but different bytes is merged from the file as opened`() {
        val document = open("one\ntwo\n")
        document.type(0, "zero\n")
        save(document)

        val outcome = Merge.onto(ArraySource(bytes("zero\nTWO\n")), document.mergeBase()!!) as MergeOutcome.Merged

        assertNull(outcome.heldSave)
    }

    @Test
    fun `a save marked saved moves the base to its own original`() {
        val document = open("one\ntwo\n")
        document.type(0, "zero\n")
        val save = save(document)
        document.markSaved(save, identity())
        assertSame(document.buffers.original, document.fileOriginal)
        document.type(5, "!")

        // From the saved version, only the "!" is an edit; "zero" is in the file.
        assertEquals(listOf(Edit(5, 5, 5, 1)), document.mergeBase()!!.version.editsFrom(document.fileOriginal!!))
    }

    @Test
    fun `a restored document whose save was never marked saved keeps the base at the file as opened`() {
        val document = open("one\ntwo\nthree\n")
        document.type(0, "# Today\n")
        save(document)
        document.type(document.length.toInt(), "after\n")

        val restored = restored(document)

        assertEquals(2, restored.buffers.originals.size)
        assertSame(restored.buffers.originals.first(), restored.fileOriginal)
        assertEquals("# Today\nONE\ntwo\nthree\nafter\n", merged(restored, "ONE\ntwo\nthree\n").text())
    }

    @Test
    fun `a restored document whose save was marked saved has the base at that save`() {
        val document = open("one\ntwo\n")
        document.type(0, "zero\n")
        document.markSaved(save(document), identity())

        val restored = restored(document)

        assertSame(restored.buffers.original, restored.fileOriginal)
        assertTrue(restored.mergeBase()!!.version.editsFrom(restored.fileOriginal!!).isEmpty())
    }

    @Test
    fun `a document moved to a new file has no base until a save to it is marked saved`() {
        val document = open("one\ntwo\n")
        document.type(0, "zero\n")
        document.markSaved(save(document), identity())
        document.journal!!.flush()
        document.abandon()
        documents.remove(document)
        val moved = root.resolve("moved")
        Journal.move(journalDir, moved, file.toUri().toString(), FileStamp(0, 1, "tag"))

        val restored = Journal.recover(moved, PagePool(pageSize, maxPages), openSaved = ::open) { open(file) }.also { documents.add(it) }
        assertNull(restored.fileOriginal)
        assertNull(restored.mergeBase())

        restored.markSaved(save(restored), identity())
        assertNotNull(restored.fileOriginal)
        assertNotSame(restored.buffers.originals.first(), restored.fileOriginal)
    }

    @Test
    fun `random edits across saves never marked saved are all put back on random changes, and Yours keeps the user's text`() {
        val random = Random(21)
        repeat(150) {
            val count = random.nextInt(1, 30)
            val lines = (0 until count).map { "line $it\n" }
            // Each line is the file's to change, ours to edit, both sides', or no one's.
            val owner = IntArray(count) { random.nextInt(4) }
            val replaced = Array(count) { i ->
                when {
                    owner[i] != 1 && owner[i] != 3 -> lines[i]
                    random.nextBoolean() -> ""
                    random.nextBoolean() -> "THEIRS $i\n"
                    else -> "THEIRS $i\nextra $i\n"
                }
            }
            val edited = Array(count) { i -> if (owner[i] >= 2) lines[i].substring(0, 4) + "!" + lines[i].substring(4) else lines[i] }
            val document = open(lines.joinToString(""))
            // The edits are made in rounds, with a save that is never marked saved after each but the last.
            val saves = random.nextInt(1, 3)
            val round = IntArray(count) { random.nextInt(saves + 1) }
            val now = lines.toTypedArray()
            val saved = ArrayList<String>()
            for (r in 0..saves) {
                var offset = 0
                for (i in lines.indices) {
                    if (owner[i] >= 2 && round[i] == r) {
                        document.type(offset + 4, "!")
                        now[i] = edited[i]
                    }
                    offset += now[i].length
                }
                if (r < saves) {
                    save(document)
                    saved.add(document.text())
                }
            }
            val user = edited.joinToString("")
            assertEquals(user, document.text())
            val current = if (random.nextBoolean()) restored(document) else document
            assertEquals(user, current.text())

            // A save that reached the file, though it was never marked saved, is never settled against the user's own edits.
            if (random.nextInt(3) == 0) {
                val landed = saved.random(random)
                val outcome = Merge.onto(ArraySource(bytes(landed)), current.mergeBase()!!) as MergeOutcome.Merged
                assertNotNull(outcome.heldSave)
                assertTrue(outcome.overlaps.isEmpty())
                assertEquals(user, merged(current, landed).text())
                current.close()
                documents.remove(current)
                return@repeat
            }

            val merged = merged(current, replaced.joinToString(""))
            merged.settleEvery(Choice.YOURS)

            // Every edit is in the text, and where the file changed none of the user's lines, the text is both sides' changes exactly.
            for (i in lines.indices) if (owner[i] >= 2) assertTrue(edited[i] in merged.text())
            if (owner.none { it == 3 }) {
                assertEquals(lines.indices.joinToString("") { i -> if (owner[i] == 1) replaced[i] else edited[i] }, merged.text())
            }
            current.close()
            documents.remove(current)
        }
    }
}
