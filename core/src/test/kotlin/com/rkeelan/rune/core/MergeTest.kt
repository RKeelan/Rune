package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

/**
 * The three-way merge: edits that touch no line the new version changed are put back on it, wherever they are, and an edit that
 * touches such a line, or inserts lines where it inserts them, stops the merge. Lines whose hashes collide are caught.
 */
class MergeTest {
    private val files = ArrayList<Path>()
    private val sources = ArrayList<ByteSource>()

    @After
    fun tearDown() {
        sources.forEach { it.close() }
        files.forEach { Files.deleteIfExists(it) }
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

    private fun document(base: String): Document {
        val file = Files.createTempFile("merge", ".txt")
        files.add(file)
        Files.write(file, base.toByteArray())
        val source = FileChannelByteSource.open(file)
        sources.add(source)
        return Document(Buffers(OriginalBuffer(PageCache(source, 64, maxPages = 4))))
    }

    private fun Document.text() = String(tree.bytes(0, length.toInt()))

    /** [base] with [edit] made to it, merged onto [theirs]: the merged text, or null if it did not merge. */
    private fun merge(
        base: String,
        theirs: String,
        limits: MergeLimits = MergeLimits(),
        hash: ((Long, Long) -> Long)? = null,
        edit: Document.() -> Unit,
    ): String? {
        val ours = document(base)
        ours.edit()
        val source = ArraySource(theirs.toByteArray())
        val original = ours.buffers.original!!
        val outcome =
            if (hash == null) {
                Merge.onto(source, ours.tree, original, limits = limits)
            } else {
                Merge.onto(source, ours.tree, original, { false }, limits, hash)
            }
        if (outcome !is MergeOutcome.Merged) return null
        val merged = document(theirs)
        merged.replaceAll(outcome.replacements, 0)
        return merged.text()
    }

    private fun Document.type(offset: Int, text: String) {
        replace(offset.toLong(), 0, text.toByteArray(), offset.toLong())
        endUndoGroup()
    }

    private fun Document.delete(offset: Int, length: Int) {
        replace(offset.toLong(), length.toLong(), ByteArray(0), offset.toLong())
        endUndoGroup()
    }

    private val base = "one\ntwo\nthree\nfour\nfive\n"

    @Test
    fun `puts edits back around changes before, after, and between them`() {
        val theirs = "ONE\ntwo\nthree\nFOUR\nfive\nsix\n"
        val merged =
            merge(base, theirs) {
                type(7, " 2") // two 2
                delete(10, 5) // three, from the version with " 2" in it
            }
        assertEquals("ONE\ntwo 2\n\nFOUR\nfive\nsix\n", merged)
    }

    @Test
    fun `an unchanged file takes the edits as they are, and edits that leave nothing changed take the new version`() {
        assertEquals("one\ntwo!\nthree\nfour\nfive\n", merge(base, base) { type(7, "!") })
        assertEquals("ONE\n", merge(base, "ONE\n") {})
    }

    @Test
    fun `an edit to a line that changed does not merge`() {
        assertEquals(null, merge(base, "one\nTWO\nthree\nfour\nfive\n") { type(5, "!") })
        assertEquals(null, merge(base, "one\nthree\nfour\nfive\n") { type(5, "!") })
    }

    @Test
    fun `changes to the lines either side of an edit merge`() {
        assertEquals("ONE\ntwo!\nTHREE\nfour\nfive\n", merge(base, "ONE\ntwo\nTHREE\nfour\nfive\n") { type(7, "!") })
    }

    @Test
    fun `whole lines inserted where the file inserted lines do not merge, but beside a change do`() {
        assertEquals(null, merge(base, "one\nnew\ntwo\nthree\nfour\nfive\n") { type(4, "mine\n") })
        assertEquals("one\nmine\nTWO\nthree\nfour\nfive\n", merge(base, "one\nTWO\nthree\nfour\nfive\n") { type(4, "mine\n") })
        assertEquals("one\nTWO\nmine\nthree\nfour\nfive\n", merge(base, "one\nTWO\nthree\nfour\nfive\n") { type(8, "mine\n") })
        assertEquals(null, merge(base, "one\ntwo\nthree\nfour\nfive\nsix\n") { type(base.length, "mine\n") })
    }

    @Test
    fun `text inserted at the start of a line without a newline is an edit to that line`() {
        assertEquals(null, merge(base, "one\nTWO\nthree\nfour\nfive\n") { type(4, "my ") })
        assertEquals("ONE\nmy two\nthree\nfour\nfive\n", merge(base, "ONE\ntwo\nthree\nfour\nfive\n") { type(4, "my ") })
    }

    @Test
    fun `typing at the end of a last line without a newline is an edit to that line`() {
        assertEquals(null, merge("one\ntwo", "one\ntwo\nthree") { type(7, "!") })
        assertEquals("ONE\ntwo!", merge("one\ntwo", "ONE\ntwo") { type(7, "!") })
    }

    @Test
    fun `deleting a whole line merges with a change to the next`() {
        assertEquals("one\nTHREE\nfour\nfive\n", merge(base, "one\ntwo\nTHREE\nfour\nfive\n") { delete(4, 4) })
    }

    @Test
    fun `lines end with a newline alone, so a carriage return is part of the line`() {
        val crlf = "one\r\ntwo\r\nthree\r\n"
        assertEquals("ONE\r\ntwo!\r\nthree\r\n", merge(crlf, "ONE\r\ntwo\r\nthree\r\n") { type(8, "!") })
        assertEquals(null, merge(crlf, "one\r\ntwo\nthree\r\n") { type(8, "!") })
    }

    @Test
    fun `lines whose hashes collide are compared, and an edit placed on a different line does not merge`() {
        val collide: (Long, Long) -> Long = { _, _ -> 0L }
        val twoLines = "a\nb\nc\nd\n"
        // The middle lines all hash alike, so the diff sees no change, and only the comparison finds b and x differ.
        assertEquals(null, merge(twoLines, "a\nx\ny\nd\n", hash = collide) { type(3, "!") })
        // Lines the two share at either end are compared byte by byte, not hashed.
        assertEquals("a\nb!\nX\nd\n", merge(twoLines, "a\nb\nX\nd\n", hash = collide) { type(3, "!") })
    }

    @Test
    fun `gives up beyond its limits`() {
        val many = (1..50).joinToString("") { "line $it\n" }
        val changed = (1..50).joinToString("") { if (it % 2 == 0) "LINE $it\n" else "line $it\n" }
        assertEquals(null, merge(many, changed, MergeLimits(maxLines = 10)) { type(0, "x") })
        assertEquals(null, merge(many, changed, MergeLimits(maxChanges = 5)) { type(0, "x") })
        assertEquals(null, merge(many, many, MergeLimits(maxInserted = 3)) { type(0, "four") })
        assertEquals("x$changed", merge(many, changed) { type(0, "x") })
    }

    @Test(expected = MergeCancelledException::class)
    fun `stops once cancelled`() {
        val ours = document(base)
        Merge.onto(ArraySource("ONE\n".toByteArray()), ours.tree, ours.buffers.original!!, cancelled = { true })
    }

    @Test
    fun `maps an offset of the edited version to the merged one`() {
        val ours = document(base)
        ours.type(7, "!!") // two!!
        val outcome = Merge.onto(ArraySource("zero\none\ntwo\nthree\nfour\nfive\n".toByteArray()), ours.tree, ours.buffers.original!!)
        assertTrue(outcome is MergeOutcome.Merged)
        outcome as MergeOutcome.Merged
        assertEquals(5L, outcome.map(0)) // the start of one
        assertEquals(13L, outcome.map(8)) // inside the inserted text
        assertEquals(15L, outcome.map(10)) // the start of three
    }

    @Test
    fun `merges random edits to lines the new version left alone`() {
        val random = Random(11)
        repeat(200) {
            val count = random.nextInt(1, 60)
            val lines = (0 until count).map { "line $it\n" }
            // Each line is the file's to change, ours to edit, or no one's.
            val owner = IntArray(count) { random.nextInt(3) }
            val replaced = Array(count) { i ->
                when {
                    owner[i] != 1 -> lines[i]
                    random.nextBoolean() -> ""
                    random.nextBoolean() -> "THEIRS $i\n"
                    else -> "THEIRS $i\nextra $i\n"
                }
            }
            val edited = Array(count) { i -> if (owner[i] == 2) lines[i].substring(0, 4) + "!" + lines[i].substring(4) else lines[i] }
            val theirs = replaced.joinToString("")
            val merged =
                merge(lines.joinToString(""), theirs) {
                    var offset = 0
                    for (i in lines.indices) {
                        if (owner[i] == 2) type(offset + 4, "!")
                        offset += edited[i].length
                    }
                }
            val want = lines.indices.joinToString("") { i -> if (owner[i] == 1) replaced[i] else edited[i] }
            assertEquals(want, merged)
        }
    }

    @Test
    fun `an edit to a line the file changed never merges`() {
        val random = Random(12)
        repeat(100) {
            val count = random.nextInt(1, 30)
            val lines = (0 until count).map { "line $it\n" }
            val target = random.nextInt(count)
            val theirs = lines.indices.joinToString("") { if (it == target) "CHANGED\n" else lines[it] }
            val at = lines.take(target).sumOf { it.length } + random.nextInt(1, 6)
            assertEquals(null, merge(lines.joinToString(""), theirs) { type(at, "!") })
        }
    }

    @Test
    fun `an edit that takes away a line's newline touches the line it joins`() {
        val abc = "a\nb\nc\n"
        assertEquals(null, merge(abc, "a\nc\n") { delete(1, 1) })
        assertEquals(null, merge(abc, "a\nX\nb\nc\n") { delete(1, 1) })
        assertEquals(null, merge(abc, "a\nc\n") { replace(1, 1, " ".toByteArray(), 1) })
        assertEquals(null, merge("a\nb\n", "a\nb\nc\n") { delete(3, 1) })
        // The line after the joined one is no obstacle, and nor is replacing a line with one that ends in a newline.
        assertEquals("ab\nC\n", merge(abc, "a\nb\nC\n") { delete(1, 1) })
        assertEquals("a\nB\nc\n", merge(abc, "a\nb\nc\n") { replace(2, 2, "B\n".toByteArray(), 2) })
    }

    @Test
    fun `lines added after the last line do not merge once that line has lost its newline`() {
        assertEquals(null, merge("a\nb\n", "a\nc") { type(4, "foo\n") })
        assertEquals(null, merge("a\nb\n", "a\nb") { type(4, "foo\n") })
    }

    @Test
    fun `lines inserted beside lines the file deleted do not merge`() {
        assertEquals(null, merge("a\nb\n", "") { type(0, "NEW\n") })
        assertEquals(null, merge("x\ny\nz\n", "x\n") { type(6, "w\n") })
        assertEquals(null, merge("x\ny\nz\n", "y\nz\n") { type(2, "w\n") })
    }

    @Test
    fun `a version read again fits only if it holds the bytes the edits were placed by`() {
        val ours = document(base)
        ours.type(7, "!")
        val theirs = "ONE\ntwo\nthree\nfour\nfive\n"
        val outcome = Merge.onto(ArraySource(theirs.toByteArray()), ours.tree, ours.buffers.original!!) as MergeOutcome.Merged
        fun reader(text: String): (Long, ByteArray, Int, Int) -> Unit = { p, d, o, n -> System.arraycopy(text.toByteArray(), p.toInt(), d, o, n) }
        assertTrue(outcome.fits(theirs.length.toLong(), reader(theirs)))
        assertFalse(outcome.fits(theirs.length.toLong(), reader("ONE\nTWO\nthree\nfour\nfive\n")))
        assertFalse(outcome.fits(theirs.length + 1L, reader(theirs + "x")))
        // A change away from the edit's lines is not checked.
        assertTrue(outcome.fits(theirs.length.toLong(), reader("one\ntwo\nthree\nfour\nfive\n")))
    }
}
