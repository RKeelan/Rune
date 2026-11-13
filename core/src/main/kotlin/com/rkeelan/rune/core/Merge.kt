package com.rkeelan.rune.core

/** [length] bytes at [offset] replaced by [bytes]. */
class Replacement(val offset: Long, val length: Long, val bytes: ByteArray) {
    override fun toString() = "Replacement(at $offset, -$length, +${bytes.size})"
}

/** How far [Merge.onto] goes before it gives up and leaves the edits to be set aside. */
data class MergeLimits(
    /** The most lines either version may hold between the lines the two share at their start and at their end. */
    val maxLines: Int = 1_000_000,
    /** The most places at which the new version may differ from the original, and the most lines inserted and deleted. */
    val maxChanges: Int = LineDiff.MAX_EDIT_DISTANCE,
    /** The most bytes of inserted text the edits may hold, which are held in memory until they are put back. */
    val maxInserted: Long = 16L shl 20,
)

/** What [Merge.onto] came to. */
sealed interface MergeOutcome {
    /**
     * The edits fit the new version, as [replacements] of its bytes, in order. [map] gives where an offset of the edited version
     * falls once they are made, and [fits] whether a version read again holds the bytes they were placed by.
     */
    class Merged internal constructor(
        val replacements: List<Replacement>,
        private val edits: List<Edit>,
        private val hunks: List<ByteHunk>,
        private val size: Long,
        private val checks: List<Check>,
    ) : MergeOutcome {
        /**
         * Whether a version of [size] bytes, read by [read], holds what the new version held where the edits were placed by it, as a
         * file read again after the merge must, in case it changed in between.
         */
        fun fits(size: Long, read: (position: Long, dst: ByteArray, offset: Int, length: Int) -> Unit): Boolean =
            size == this.size && checks.all { it.offset + it.length <= size && crcOf(read, it.offset, it.length) == it.crc }

        /** Where [offset], in the edited version, falls in the new version once [replacements] are made in it. */
        fun map(offset: Long): Long {
            // Back to the original, through the edits before it; an offset inside inserted text goes to where it was inserted.
            var base = offset
            var within = -1L
            for (e in edits) {
                if (offset < e.offset) break
                if (offset < e.offset + e.length) {
                    base = e.baseStart
                    within = offset - e.offset
                    break
                }
                base = e.baseEnd + (offset - e.offset - e.length)
            }
            // On to the new version, through its changes; an offset inside a change goes to where the change starts.
            var theirs = base
            for (h in hunks) {
                if (h.baseEnd <= base) {
                    theirs += (h.theirEnd - h.theirStart) - (h.baseEnd - h.baseStart)
                } else {
                    if (h.baseStart < base) theirs = h.theirStart
                    break
                }
            }
            // And through the replacements before it.
            var merged = theirs
            for (r in replacements) {
                if (r.offset + r.length > theirs || (within >= 0 && r.offset >= theirs)) break
                merged += r.bytes.size - r.length
            }
            return merged + within.coerceAtLeast(0)
        }
    }

    /** The edits could not be put back, for the reason [why] gives, for the log. */
    data class NotMerged(val why: String) : MergeOutcome
}

/** The CRC-32 of the [length] bytes at [offset] of a version that [Merge] placed an edit by, for [MergeOutcome.Merged.fits]. */
internal class Check(val offset: Long, val length: Long, val crc: Long)

/** The CRC-32 of the [length] bytes at [offset] that [read] reads. */
internal fun crcOf(read: (Long, ByteArray, Int, Int) -> Unit, offset: Long, length: Long): Long {
    val crc = java.util.zip.CRC32()
    val buffer = ByteArray(minOf(length, 64L * 1024).toInt().coerceAtLeast(1))
    var at = offset
    while (at < offset + length) {
        val n = minOf(buffer.size.toLong(), offset + length - at).toInt()
        read(at, buffer, 0, n)
        crc.update(buffer, 0, n)
        at += n
    }
    return crc.value
}

/** Bytes [baseStart, baseEnd) of the original that the new version replaces with its bytes [theirStart, theirEnd), on line starts. */
internal data class ByteHunk(val baseStart: Long, val baseEnd: Long, val theirStart: Long, val theirEnd: Long)

/**
 * Puts a document's unsaved edits on a new version of its file, where they do not touch the lines that changed in it, as a three-way
 * merge: the document's original is the version both start from, the edited version is the document's, and the new version is the
 * file as it now is.
 *
 * The edits are known exactly from the piece tree ([PieceTree.editsFrom]), without reading either version. What changed in the new
 * version is found by a line diff ([LineDiff]) of the original and the new version, done over a 64-bit hash of each line, so that
 * neither is held in memory: the lines the two share at their start and at their end are compared byte by byte as they stream past,
 * and only the lines between are hashed, up to [MergeLimits.maxLines] of them.
 *
 * An edit fits where none of the changes touches a line it touches, and none inserts lines where it inserts them. A change to the
 * line before or after an edit is no obstacle. Two lines with the same hash count as the same, so a collision could place an edit on
 * a line that differs. Each edit's lines are therefore compared byte by byte with the lines of the new version they are placed on,
 * or for an edit that inserts whole lines, the lines either side of it that did not change, and any difference counts as overlap.
 */
object Merge {
    private const val CHUNK = 64 * 1024
    private const val NEWLINE = '\n'.code.toByte()

    /** A reason the edits cannot be put back. */
    private class Refused(val why: String) : Exception(why, null, false, false)

    /** A version to read: [size] bytes, read exactly by [read]. */
    private class Side(val size: Long, val read: (position: Long, dst: ByteArray, offset: Int, length: Int) -> Unit) {
        private val one = ByteArray(1)

        fun byteAt(position: Long): Byte {
            read(position, one, 0, 1)
            return one[0]
        }

        fun isLineStart(position: Long): Boolean = position == 0L || byteAt(position - 1) == NEWLINE

        /** Where the line holding [position] starts, which is [position] itself if it starts a line. */
        fun lineStart(position: Long): Long {
            val buffer = ByteArray(CHUNK)
            var end = position
            while (end > 0) {
                val n = minOf(CHUNK.toLong(), end).toInt()
                read(end - n, buffer, 0, n)
                for (i in n - 1 downTo 0) if (buffer[i] == NEWLINE) return end - n + i + 1
                end -= n
            }
            return 0
        }

        /** Where the line holding the byte at [position] ends, after its newline, or at the end if it has none. */
        fun lineEnd(position: Long): Long {
            val buffer = ByteArray(CHUNK)
            var at = position
            while (at < size) {
                val n = minOf(CHUNK.toLong(), size - at).toInt()
                read(at, buffer, 0, n)
                for (i in 0 until n) if (buffer[i] == NEWLINE) return at + i + 1
                at += n
            }
            return size
        }
    }

    /**
     * Puts the edits that make [version] from [original] on [theirs], the new version, and says how, or why it could not. Reads
     * [original] around its page cache and [theirs] once each, in full, so call it off the main thread. Throws
     * [MergeCancelledException] once [cancelled] says so, and anything a read throws.
     */
    fun onto(
        theirs: ByteSource,
        version: PieceTree,
        original: OriginalBuffer,
        cancelled: () -> Boolean = { false },
        limits: MergeLimits = MergeLimits(),
    ): MergeOutcome = onto(theirs, version, original, cancelled, limits, ::mix)

    /** [onto], with [hash] finishing each line's hash from its FNV-1a hash and its length, so that tests can make lines collide. */
    internal fun onto(
        theirs: ByteSource,
        version: PieceTree,
        original: OriginalBuffer,
        cancelled: () -> Boolean,
        limits: MergeLimits,
        hash: (Long, Long) -> Long,
    ): MergeOutcome {
        val edits = version.editsFrom(original)
        var previous = 0L
        for (edit in edits) {
            if (edit.baseStart < previous || edit.baseEnd < edit.baseStart) return MergeOutcome.NotMerged("its edits are out of order")
            previous = edit.baseEnd
        }
        if (edits.sumOf { it.length } > limits.maxInserted) return MergeOutcome.NotMerged("it inserts too much text")
        val base = Side(original.size) { p, d, o, n -> original.readThrough(p, d, o, n) }
        val their = Side(theirs.size) { p, d, o, n -> readFully(theirs, p, d, o, n) }
        return try {
            val hunks = changes(base, their, cancelled, limits, hash)
            val checks = ArrayList<Check>()
            val replacements = edits.map { place(it, version, base, their, hunks, checks) }
            MergeOutcome.Merged(replacements, edits, hunks, their.size, checks)
        } catch (e: Refused) {
            MergeOutcome.NotMerged(e.why)
        }
    }

    /** Where [their] differs from [base], in order. */
    private fun changes(base: Side, their: Side, cancelled: () -> Boolean, limits: MergeLimits, hash: (Long, Long) -> Long): List<ByteHunk> {
        val prefix = commonPrefix(base, their, cancelled)
        val suffix = commonSuffix(base, their, prefix, cancelled)
        val baseEnd = base.size - suffix
        val theirEnd = their.size - suffix
        if (prefix == baseEnd && prefix == theirEnd) return emptyList()
        if (prefix == baseEnd || prefix == theirEnd) return listOf(ByteHunk(prefix, baseEnd, prefix, theirEnd))
        val baseLines = hashLines(base, prefix, baseEnd, cancelled, limits, hash)
        val theirLines = hashLines(their, prefix, theirEnd, cancelled, limits, hash)
        val hunks =
            LineDiff.diff(baseLines.hashes, baseLines.count, theirLines.hashes, theirLines.count, cancelled, limits.maxChanges)
                ?: throw Refused("too many lines changed")
        if (hunks.size > limits.maxChanges) throw Refused("it changed in too many places")
        return hunks.map {
            ByteHunk(baseLines.starts[it.aStart], baseLines.starts[it.aEnd], theirLines.starts[it.bStart], theirLines.starts[it.bEnd])
        }
    }

    /** The length of the whole lines [a] and [b] start with, or of either, if they are the same. */
    private fun commonPrefix(a: Side, b: Side, cancelled: () -> Boolean): Long {
        val limit = minOf(a.size, b.size)
        val bufferA = ByteArray(CHUNK)
        val bufferB = ByteArray(CHUNK)
        var position = 0L
        var lineStart = 0L
        while (position < limit) {
            if (cancelled()) throw MergeCancelledException()
            val n = minOf(CHUNK.toLong(), limit - position).toInt()
            a.read(position, bufferA, 0, n)
            b.read(position, bufferB, 0, n)
            for (i in 0 until n) {
                if (bufferA[i] != bufferB[i]) return lineStart
                if (bufferA[i] == NEWLINE) lineStart = position + i + 1
            }
            position += n
        }
        return if (a.size == b.size) a.size else lineStart
    }

    /**
     * The length of the whole lines [a] and [b] end with, short of the first [prefix] bytes, which they share: the most of their
     * last bytes they share that start a line in both.
     */
    private fun commonSuffix(a: Side, b: Side, prefix: Long, cancelled: () -> Boolean): Long {
        val limit = minOf(a.size, b.size) - prefix
        val bufferA = ByteArray(CHUNK)
        val bufferB = ByteArray(CHUNK)
        // How many of their last bytes they share, and the most of them that start a line in both.
        var shared = 0L
        var best = 0L
        scan@ while (shared < limit) {
            if (cancelled()) throw MergeCancelledException()
            val n = minOf(CHUNK.toLong(), limit - shared).toInt()
            a.read(a.size - shared - n, bufferA, 0, n)
            b.read(b.size - shared - n, bufferB, 0, n)
            for (i in n - 1 downTo 0) {
                if (bufferA[i] != bufferB[i]) break@scan
                // The bytes after this newline start a line in both.
                if (bufferA[i] == NEWLINE) best = shared
                shared++
            }
        }
        // All the bytes up to the prefix are shared: the shorter one's start a line there, and the other's if it has a newline before.
        if (shared == limit && shared > best && a.isLineStart(a.size - shared) && b.isLineStart(b.size - shared)) best = shared
        return best
    }

    /** The hashes of the lines of [side] in [from, to), and where each starts, with [to] after the last. */
    private class Lines(val hashes: LongArray, val starts: LongArray, val count: Int)

    private fun hashLines(side: Side, from: Long, to: Long, cancelled: () -> Boolean, limits: MergeLimits, finish: (Long, Long) -> Long): Lines {
        var hashes = LongArray(1024)
        var starts = LongArray(1025)
        var count = 0
        val buffer = ByteArray(CHUNK)
        var position = from
        var fnv = FNV_OFFSET
        var lineStart = from
        fun endLine(end: Long) {
            if (count == limits.maxLines) throw Refused("too many lines changed")
            if (count == hashes.size) {
                hashes = hashes.copyOf(count * 2)
                starts = starts.copyOf(count * 2 + 1)
            }
            hashes[count] = finish(fnv, end - lineStart)
            starts[count] = lineStart
            count++
            fnv = FNV_OFFSET
            lineStart = end
        }
        while (position < to) {
            if (cancelled()) throw MergeCancelledException()
            val n = minOf(CHUNK.toLong(), to - position).toInt()
            side.read(position, buffer, 0, n)
            for (i in 0 until n) {
                val b = buffer[i]
                fnv = (fnv xor (b.toLong() and 0xff)) * FNV_PRIME
                if (b == NEWLINE) endLine(position + i + 1)
            }
            position += n
        }
        if (lineStart < to) endLine(to)
        starts[count] = to
        return Lines(hashes, starts, count)
    }

    private const val FNV_OFFSET = -0x340d631b7bdddcdbL
    private const val FNV_PRIME = 0x100000001b3L

    /** FNV-1a [hash] of a line of [length] bytes, finished with the length and a 64-bit mix, so that its bits are spread evenly. */
    private fun mix(hash: Long, length: Long): Long {
        var h = hash xor (length * -0x61c8864680b583ebL)
        h = (h xor (h ushr 33)) * -0xae502812aa7333L
        h = (h xor (h ushr 33)) * -0x3b314601e57a13adL
        return h xor (h ushr 33)
    }

    /**
     * Whether whole lines inserted beside lines the new version deleted count as overlap, as they do in `git`, rather than being kept
     * with nothing of what was around them, as a line added at the end of a section that another device deleted would be.
     */
    private const val INSERTION_BESIDE_DELETION_OVERLAPS = true

    /**
     * [edit] as a replacement of [their] bytes, or [Refused] if a change touches its lines, or its lines differ. Adds what it placed
     * the edit by to [checks].
     */
    private fun place(edit: Edit, version: PieceTree, base: Side, their: Side, hunks: List<ByteHunk>, checks: MutableList<Check>): Replacement {
        val s = edit.baseStart
        val e = edit.baseEnd
        val bytes = ByteArray(Math.toIntExact(edit.length))
        version.readThrough(edit.offset, bytes, 0, bytes.size)
        val atLineStart = s == e && base.isLineStart(s)
        val shift: Long
        if (atLineStart && (s == base.size || bytes.last() == NEWLINE)) {
            // Whole lines inserted between two lines, or at the start or end.
            for (h in hunks) {
                val overlaps =
                    when {
                        h.baseStart == h.baseEnd -> h.baseStart == s
                        h.baseStart < s && s < h.baseEnd -> true
                        INSERTION_BESIDE_DELETION_OVERLAPS && h.theirStart == h.theirEnd -> h.baseStart == s || h.baseEnd == s
                        else -> false
                    }
                if (overlaps) throw Refused("an edit inserts lines where the file changed")
            }
            shift = shiftBefore(hunks, s)
            // The new version starts a line where the lines go, which it may not if its last line lost its newline.
            val at = s + shift
            if (at < 0 || at > their.size) throw Refused("an edit's place is not in the new version")
            if (at > 0) {
                if (their.byteAt(at - 1) != NEWLINE) throw Refused("an edit inserts lines where the file starts no line")
                checks += Check(at - 1, 1, crcOf(their.read, at - 1, 1))
            }
            // The lines either side, where they did not change, are the same in both.
            if (s > 0 && hunks.none { it.baseEnd == s && it.baseStart < it.baseEnd }) verify(base, their, base.lineStart(s - 1), s, shift, checks)
            if (s < base.size && hunks.none { it.baseStart == s && it.baseStart < it.baseEnd }) verify(base, their, s, base.lineEnd(s), shift, checks)
        } else {
            // An edit that takes away the newline ending the lines it touches, without putting one back, joins the line after them,
            // which it then touches too.
            val joins =
                e > s && base.byteAt(e - 1) == NEWLINE && (if (bytes.isEmpty()) !base.isLineStart(s) else bytes.last() != NEWLINE)
            // The lines the edit touches: those its deletion spans, or the one its insertion goes in, which text without a newline at
            // the start of a line joins.
            val lo = base.lineStart(s)
            val hi =
                when {
                    joins -> base.lineEnd(e)
                    e > s -> base.lineEnd(e - 1)
                    atLineStart -> base.lineEnd(s)
                    else -> base.lineEnd(s - 1)
                }
            for (h in hunks) {
                val spans = if (h.baseStart < h.baseEnd) lo < h.baseEnd && h.baseStart < hi else lo < h.baseStart && h.baseStart < hi
                val overlaps = spans || (joins && h.baseStart == e)
                if (overlaps) throw Refused("an edit touches a line that changed")
            }
            shift = shiftBefore(hunks, lo)
            verify(base, their, lo, hi, shift, checks)
        }
        return Replacement(s + shift, e - s, bytes)
    }

    /** How far the changes that end at or before [position] of the original move it in the new version. */
    private fun shiftBefore(hunks: List<ByteHunk>, position: Long): Long =
        hunks.filter { it.baseEnd <= position }.sumOf { (it.theirEnd - it.theirStart) - (it.baseEnd - it.baseStart) }

    /** Refuses unless the bytes [from, to) of [base] are those at [from] + [shift] in [their], which it adds to [checks]. */
    private fun verify(base: Side, their: Side, from: Long, to: Long, shift: Long, checks: MutableList<Check>) {
        if (from + shift < 0 || to + shift > their.size) throw Refused("an edit's lines are not in the new version")
        val a = ByteArray(CHUNK)
        val b = ByteArray(CHUNK)
        val crc = java.util.zip.CRC32()
        var at = from
        while (at < to) {
            val n = minOf(CHUNK.toLong(), to - at).toInt()
            base.read(at, a, 0, n)
            their.read(at + shift, b, 0, n)
            if (!a.copyOf(n).contentEquals(b.copyOf(n))) throw Refused("an edit's lines differ in the new version")
            crc.update(b, 0, n)
            at += n
        }
        if (to > from) checks += Check(from + shift, to - from, crc.value)
    }
}
