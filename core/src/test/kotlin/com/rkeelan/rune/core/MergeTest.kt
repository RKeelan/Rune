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
 * touches such a line, or inserts lines where it inserts them, overlaps the change, and puts the user's version of the lines in place
 * of the new version's. Lines whose hashes collide are caught.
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

    /** [base] with [edit] made to it, merged onto [theirs]: the merged text, or null if it did not merge, or left overlaps. */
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
        if (outcome !is MergeOutcome.Merged || outcome.overlaps.isNotEmpty()) return null
        val merged = document(theirs)
        merged.replaceAll(outcome.replacements, 0)
        return merged.text()
    }

    /** What [overlapping] gives: the merged text, each overlap as the user's lines and the other side's, and the lines brought in. */
    private class Overlapped(val text: String, val raw: List<MergedOverlap>, val fromTheirs: List<String>) {
        val overlaps: List<Pair<String, String>> get() = raw.map { text.substring(it.start.toInt(), it.end.toInt()) to String(it.theirs) }
    }

    /** [base] with [edit] made to it, merged onto [theirs], overlaps and all, or null if it did not merge. */
    private fun overlapping(base: String, theirs: String, limits: MergeLimits = MergeLimits(), edit: Document.() -> Unit): Overlapped? {
        val ours = document(base)
        ours.edit()
        val outcome = Merge.onto(ArraySource(theirs.toByteArray()), ours.tree, ours.buffers.original!!, limits = limits)
        if (outcome !is MergeOutcome.Merged) return null
        val merged = document(theirs)
        merged.replaceAll(outcome.replacements, 0)
        val text = merged.text()
        return Overlapped(text, outcome.overlaps, outcome.fromTheirs.map { text.substring(it.start.toInt(), it.end.toInt()) })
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

    @Test
    fun `an edit to a line that changed overlaps, with the user's line in the text and the new version's beside it`() {
        val merged = overlapping(base, "one\nTWO\nthree\nfour\nfive\n") { type(5, "!") }!!
        assertEquals("one\nt!wo\nthree\nfour\nfive\n", merged.text)
        assertEquals(listOf("t!wo\n" to "TWO\n"), merged.overlaps)
        assertEquals(emptyList<String>(), merged.fromTheirs)
    }

    @Test
    fun `edits and changes around an overlap merge, and the lines brought in are found`() {
        val theirs = "ONE\ntwo\nTHREE\nfour\nFIVE\nsix\n"
        val merged =
            overlapping(base, theirs) {
                type(7, "!") // two!
                type(14, "!") // three!
            }!!
        assertEquals("ONE\ntwo!\nthree!\nfour\nFIVE\nsix\n", merged.text)
        assertEquals(listOf("three!\n" to "THREE\n"), merged.overlaps)
        assertEquals(listOf("ONE\n", "FIVE\nsix\n"), merged.fromTheirs)
    }

    @Test
    fun `a change that spans two edits makes one overlap of them both`() {
        val merged =
            overlapping(base, "one\nX\nfive\n") {
                type(7, "!") // two!
                type(19, "!") // four!
            }!!
        assertEquals("one\ntwo!\nthree\nfour!\nfive\n", merged.text)
        assertEquals(listOf("two!\nthree\nfour!\n" to "X\n"), merged.overlaps)
    }

    @Test
    fun `lines inserted where the file inserted lines, or beside lines it deleted, overlap`() {
        val inserted = overlapping(base, "one\nnew\ntwo\nthree\nfour\nfive\n") { type(4, "mine\n") }!!
        assertEquals("one\nmine\ntwo\nthree\nfour\nfive\n", inserted.text)
        assertEquals(listOf("mine\n" to "new\n"), inserted.overlaps)
        val beside = overlapping("x\ny\nz\n", "x\n") { type(6, "w\n") }!!
        assertEquals("x\ny\nz\nw\n", beside.text)
        assertEquals(listOf("y\nz\nw\n" to ""), beside.overlaps)
        val everything = overlapping("a\nb\n", "") { type(0, "NEW\n") }!!
        assertEquals(listOf("NEW\na\nb\n" to ""), everything.overlaps)
    }

    @Test
    fun `an overlap counts what it holds of both sides against the limit on inserted text`() {
        val theirs = "one\nTWO\nthree\nfour\nfive\n"
        // The overlap holds five bytes of the user's lines and four of the other side's.
        assertEquals(null, overlapping(base, theirs, MergeLimits(maxInserted = 8)) { type(5, "!") })
        assertTrue(overlapping(base, theirs, MergeLimits(maxInserted = 9)) { type(5, "!") } != null)
    }

    @Test
    fun `a version read again fits an overlap only if it holds the lines the overlap replaces`() {
        val ours = document(base)
        ours.type(5, "!")
        val theirs = "one\nTWO\nthree\nfour\nfive\n"
        val outcome = Merge.onto(ArraySource(theirs.toByteArray()), ours.tree, ours.buffers.original!!) as MergeOutcome.Merged
        fun reader(text: String): (Long, ByteArray, Int, Int) -> Unit = { p, d, o, n -> System.arraycopy(text.toByteArray(), p.toInt(), d, o, n) }
        assertTrue(outcome.fits(theirs.length.toLong(), reader(theirs)))
        assertFalse(outcome.fits(theirs.length.toLong(), reader("one\nTWX\nthree\nfour\nfive\n")))
    }

    @Test
    fun `random edits that overlap random changes keep the user's lines, and the other side's make the new version`() {
        val random = Random(13)
        repeat(300) {
            val count = random.nextInt(1, 40)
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
            val merged =
                overlapping(lines.joinToString(""), replaced.joinToString("")) {
                    var offset = 0
                    for (i in lines.indices) {
                        if (owner[i] >= 2) type(offset + 4, "!")
                        offset += edited[i].length
                    }
                }!!
            // Every edit is in the text, and every overlap holds one. A line the file changed beside one both changed is part of their
            // overlap, so the text holds the original's line there.
            for (i in lines.indices) if (owner[i] >= 2) assertTrue(edited[i] in merged.text)
            for ((yours, _) in merged.overlaps) assertTrue('!' in yours)
            assertEquals(owner.any { it == 3 }, merged.raw.isNotEmpty())
            if (merged.raw.isEmpty()) assertEquals(lines.indices.joinToString("") { i -> if (owner[i] == 1) replaced[i] else edited[i] }, merged.text)
            // Taking the other side's lines in every overlap leaves the new version with the edits that did not overlap.
            var text = merged.text
            var end = text.length
            for (o in merged.raw.asReversed()) {
                assertTrue(o.start <= o.end && o.end <= end)
                text = text.substring(0, o.start.toInt()) + String(o.theirs) + text.substring(o.end.toInt())
                end = o.start.toInt()
            }
            assertEquals(lines.indices.joinToString("") { i -> if (owner[i] == 1 || owner[i] == 3) replaced[i] else edited[i] }, text)
        }
    }

    /** [base] with [edit] made to it, merged onto [theirs] with its overlaps open, as a document of the new version. */
    private fun resolved(base: String, theirs: String, edit: Document.() -> Unit): Document {
        val ours = document(base)
        ours.edit()
        val outcome = Merge.onto(ArraySource(theirs.toByteArray()), ours.tree, ours.buffers.original!!) as MergeOutcome.Merged
        return document(theirs).apply { replaceAll(outcome.replacements, 0, outcome.overlaps, outcome.fromTheirs) }
    }

    /** Fails unless the open overlaps, and the marks, are each in order, apart, and within the text. */
    private fun Document.checkOverlaps() {
        for (ranges in listOf(overlaps.open.map { it.start to it.end }, overlaps.marks.map { it.start to it.end })) {
            var previous = 0L
            for ((start, end) in ranges) {
                assertTrue("$overlaps in $length", previous <= start && start <= end && end <= length)
                previous = end
            }
        }
    }

    @Test
    fun `settling an empty overlap leaves the overlap that starts where it is as it was`() {
        val base = "l0a\r\nl1\r\nl2\nl3a\n"
        val theirs = "l0a\r\nI0\nT1\nl2\nI2\nl3a\nI3\n"
        val edit: Document.() -> Unit = {
            delete(5, 4) // l1
            replace(6, 2, "x\ry".toByteArray(), 6) // l2's "2\n"
            endUndoGroup()
        }
        for (first in listOf(Choice.THEIRS, Choice.BOTH)) {
            val document = resolved(base, theirs, edit)
            assertEquals(listOf(5L to 5L, 5L to 13L), document.overlaps.open.map { it.start to it.end })
            document.settle(1, first, 0)
            document.checkOverlaps()
            document.settle(2, Choice.THEIRS, 0)
            assertEquals(theirs, document.text())
        }
        // Typing where the empty overlap is goes in it alone.
        val typed = resolved(base, theirs, edit)
        typed.type(5, "new\n")
        assertEquals(listOf(5L to 9L, 9L to 17L), typed.overlaps.open.map { it.start to it.end })
        typed.settle(2, Choice.THEIRS, 0)
        typed.settle(1, Choice.THEIRS, 0)
        assertEquals(theirs, typed.text())
    }

    @Test
    fun `an offset among an overlap's lines maps to its place in them`() {
        val ours = document(base)
        ours.type(5, "!") // t!wo
        val outcome = Merge.onto(ArraySource("zero\none\nTWO\nthree\nfour\nfive\n".toByteArray()), ours.tree, ours.buffers.original!!)
        outcome as MergeOutcome.Merged
        assertEquals(1, outcome.overlaps.size)
        assertEquals(11L, outcome.map(6)) // the !
        assertEquals(14L, outcome.map(9)) // the start of three
        assertEquals(5L, outcome.map(0)) // the start of one
    }

    @Test
    fun `random edits and settling keep overlaps in order and apart, and every one can then be settled`() {
        val random = Random(14)
        repeat(300) {
            val count = random.nextInt(2, 30)
            val lines = (0 until count).map { "line $it\n" }
            val owner = IntArray(count) { random.nextInt(4) }
            val replaced = Array(count) { i ->
                when {
                    owner[i] != 1 && owner[i] != 3 -> lines[i]
                    random.nextBoolean() -> ""
                    else -> "THEIRS $i\n"
                }
            }
            val document =
                resolved(lines.joinToString(""), replaced.joinToString("")) {
                    var offset = 0
                    for (i in lines.indices) {
                        if (owner[i] >= 2) type(offset + 4, "!")
                        offset += lines[i].length + if (owner[i] >= 2) 1 else 0
                    }
                }
            document.checkOverlaps()
            repeat(random.nextInt(1, 12)) {
                val length = document.length
                when (random.nextInt(5)) {
                    0 -> document.overlaps.open.randomOrNull(random)?.let { document.settle(it.number, Choice.entries.random(random), 0) }

                    1 -> document.undo(0)

                    else -> {
                        // An edit that often starts or ends where an overlap does.
                        val edges = document.overlaps.open.flatMap { listOf(it.start, it.end) }
                        val at = if (edges.isNotEmpty() && random.nextBoolean()) edges.random(random) - random.nextLong(2) else random.nextLong(length + 1)
                        val offset = at.coerceIn(0, length)
                        val removed = random.nextLong(minOf(4, length - offset) + 1)
                        document.replace(offset, removed, "x\n\r".substring(random.nextInt(3)).toByteArray(), offset)
                        document.endUndoGroup()
                    }
                }
                document.checkOverlaps()
            }
            document.settleAll(Choice.THEIRS, 0)
            document.checkOverlaps()
            assertFalse(document.hasOpenOverlaps)
        }
    }
}
