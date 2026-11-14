package com.rkeelan.rune.core

import java.io.OutputStream
import java.util.IdentityHashMap

/** A run of [length] bytes at [start] in [buffer], holding [newlines] newlines, or [UNKNOWN]. */
internal class Piece(val buffer: TextBuffer, val start: Long, val length: Long, val newlines: Long) {
    val end: Long get() = start + length
}

/**
 * A place where a version of a document differs from its original (see [PieceTree.differencesFrom]): [length] bytes inserted at
 * [offset], with or without bytes of the original deleted beside them, or, with a [length] of 0, bytes deleted there alone.
 */
data class Difference(val offset: Long, val length: Long)

/**
 * One of the edits that make a version of a document from its original (see [PieceTree.editsFrom]): the bytes [baseStart, baseEnd)
 * of the original replaced by the [length] bytes at [offset] in the version, either of which may be empty, but not both.
 */
data class Edit(val baseStart: Long, val baseEnd: Long, val offset: Long, val length: Long)

/** A node of an AVL tree of pieces in document order, caching its subtree's length and newline count. Nodes are never changed. */
internal class Node(val left: Node?, val piece: Piece, val right: Node?) {
    val height: Int = maxOf(left.height, right.height) + 1
    val length: Long = left.length + piece.length + right.length
    val newlines: Long =
        if (left.newlines == UNKNOWN || piece.newlines == UNKNOWN || right.newlines == UNKNOWN) {
            UNKNOWN
        } else {
            left.newlines + piece.newlines + right.newlines
        }
    val pieceCount: Int = (left?.pieceCount ?: 0) + 1 + (right?.pieceCount ?: 0)
}

private val Node?.height get() = this?.height ?: 0
private val Node?.length get() = this?.length ?: 0L
private val Node?.newlines get() = this?.newlines ?: 0L

/**
 * The storage for a document's originals and inserted text, shared by every version of the document. [original] is the newest
 * original, which the current version reads: the file as opened, until a save makes the file it wrote the original.
 */
class Buffers(original: OriginalBuffer?) {
    var original: OriginalBuffer? = original
        internal set

    val add = AddBuffer()

    private val all = ArrayList<OriginalBuffer>().apply { original?.let(::add) }

    /** Every original the document has had, oldest first. Older versions still read the earlier ones. */
    val originals: List<OriginalBuffer> get() = synchronized(all) { all.toList() }

    internal fun addOriginal(buffer: OriginalBuffer) {
        synchronized(all) { all.add(buffer) }
        original = buffer
    }
}

/**
 * One version of a document's bytes: a piece table kept in a balanced tree. Versions are immutable and share structure, so an
 * edit costs O(log pieces) and keeping old versions for undo costs only the nodes each edit replaced.
 */
class PieceTree internal constructor(internal val root: Node?, val buffers: Buffers) {
    val length: Long get() = root.length
    val pieceCount: Int get() = root?.pieceCount ?: 0

    /** The number of lines, or null until the original file's line index is built. */
    val lineCount: Long? get() = if (root.newlines == UNKNOWN) null else root.newlines + 1

    fun insert(offset: Long, bytes: ByteArray): PieceTree = replace(offset, 0, bytes)

    fun delete(offset: Long, length: Long): PieceTree = replace(offset, length, ByteArray(0))

    /** Replaces [length] bytes at [offset] with [bytes]. */
    fun replace(offset: Long, length: Long, bytes: ByteArray): PieceTree {
        require(offset >= 0 && length >= 0 && offset + length <= this.length) { "Replace of $length at $offset in ${this.length}" }
        if (bytes.isEmpty()) return replaceAdded(offset, length, 0, 0)
        val start = buffers.add.append(bytes)
        return replaceAdded(offset, length, start, bytes.size.toLong())
    }

    /** Replaces [length] bytes at [offset] with the [addLength] bytes at [addStart] in the add buffer, which already holds them. */
    internal fun replaceAdded(offset: Long, length: Long, addStart: Long, addLength: Long): PieceTree {
        require(offset >= 0 && length >= 0 && offset + length <= this.length) { "Replace of $length at $offset in ${this.length}" }
        val (before, rest) = split(root, offset)
        val after = split(rest, length).second
        if (addLength == 0L) return PieceTree(concat(before, after), buffers)
        val add = buffers.add
        val newlines = add.countNewlines(addStart, addStart + addLength)
        // Typing appends to the add buffer right after the previous keystroke's bytes, so that piece grows rather than a new
        // piece being made per keystroke.
        if (before != null) {
            val (head, last) = splitLast(before)
            if (last.buffer === add && last.end == addStart) {
                val grown = Piece(add, last.start, last.length + addLength, last.newlines + newlines)
                return PieceTree(join(head, grown, after), buffers)
            }
        }
        return PieceTree(join(before, Piece(add, addStart, addLength, newlines), after), buffers)
    }

    /** Copies [length] bytes at [offset] into [dst] at [dstOffset]. */
    fun read(offset: Long, dst: ByteArray, dstOffset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= this.length) { "Read of $length at $offset in ${this.length}" }
        var written = dstOffset
        forEachPiece(root, 0, offset, offset + length) { piece, from, to ->
            val n = (to - from).toInt()
            piece.buffer.read(piece.start + from, dst, written, n)
            written += n
        }
    }

    /**
     * Copies like [read], but reads originals around their page caches, through whatever source holds their bytes now, so that a
     * scan far through the document neither evicts the pages on screen nor misses bytes that saving has moved.
     */
    fun readThrough(offset: Long, dst: ByteArray, dstOffset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= this.length) { "Read of $length at $offset in ${this.length}" }
        var written = dstOffset
        forEachPiece(root, 0, offset, offset + length) { piece, from, to ->
            val n = (to - from).toInt()
            piece.buffer.readThrough(piece.start + from, dst, written, n)
            written += n
        }
    }

    fun bytes(offset: Long, length: Int): ByteArray = ByteArray(length).also { read(offset, it, 0, length) }

    fun byteAt(offset: Long): Byte = bytes(offset, 1)[0]

    /** The offset of the first [byte] at or after [from] and before [limit], or -1. */
    fun indexOf(byte: Byte, from: Long, limit: Long = length): Long {
        val chunk = ByteArray(SCAN_CHUNK)
        var pos = from
        val end = minOf(limit, length)
        while (pos < end) {
            val n = minOf(SCAN_CHUNK.toLong(), end - pos).toInt()
            read(pos, chunk, 0, n)
            for (i in 0 until n) if (chunk[i] == byte) return pos + i
            pos += n
        }
        return -1
    }

    /** The offset of the last [byte] before [before] and at or after [limit], or -1. */
    fun lastIndexOf(byte: Byte, before: Long, limit: Long = 0): Long {
        val chunk = ByteArray(SCAN_CHUNK)
        var end = before
        val start = maxOf(limit, 0)
        while (end > start) {
            val n = minOf(SCAN_CHUNK.toLong(), end - start).toInt()
            read(end - n, chunk, 0, n)
            for (i in n - 1 downTo 0) if (chunk[i] == byte) return end - n + i
            end -= n
        }
        return -1
    }

    /**
     * The start of the line holding [offset]: just after the last line break before it, or 0. Scans back no further than [limit],
     * and returns null if it finds no line break before reaching it, or once [stop] is true, which is asked between steps of
     * [LINE_SCAN_STEP] bytes so that a long scan on another thread can be abandoned.
     */
    fun lineStartOf(offset: Long, limit: Long = 0, stop: () -> Boolean = { false }): Long? {
        val floor = maxOf(0, limit)
        var end = offset
        while (end > floor) {
            if (stop()) return null
            val from = maxOf(floor, end - LINE_SCAN_STEP)
            val newline = lastIndexOf(NEWLINE, end, from)
            if (newline >= 0) return newline + 1
            end = from
        }
        return if (floor == 0L) 0 else null
    }

    /**
     * The end of the line holding [offset], including its line break, which a CR LF ends with too, or the document's length for
     * the last line, which has none. Scans no further than [limit], and returns null if it finds no line break before reaching it,
     * or once [stop] is true, as [lineStartOf] does.
     */
    fun lineEndOf(offset: Long, limit: Long = length, stop: () -> Boolean = { false }): Long? {
        val ceiling = minOf(limit, length)
        var from = offset
        while (from < ceiling) {
            if (stop()) return null
            val to = minOf(ceiling, from + LINE_SCAN_STEP)
            val newline = indexOf(NEWLINE, from, to)
            if (newline >= 0) return newline + 1
            from = to
        }
        return if (ceiling == length) length else null
    }

    /**
     * The offset at which zero-based [line] starts. Needs [lineCount], and the page that holds the line's start in the cache, since
     * finding it never waits on storage (see [knownLineStart]).
     */
    fun lineStart(line: Long): Long {
        val count = checkNotNull(lineCount) { "Line counts are not known yet" }
        require(line in 0 until count) { "Line $line is outside $count lines" }
        return checkNotNull(knownLineStart(line)) { "The page that holds the start of line $line is not read yet" }
    }

    /** The zero-based line that holds [offset]. Needs [lineCount], and the page that holds [offset] in the cache (see [knownLineOf]). */
    fun lineOf(offset: Long): Long {
        checkNotNull(lineCount) { "Line counts are not known yet" }
        return checkNotNull(knownLineOf(offset)) { "The page that holds $offset is not read yet" }
    }

    /**
     * The zero-based line that holds [offset] if the newlines before it are known, or null. They can be known before [lineCount]
     * is, because a line index publishes its counts as it scans, and are not known while counting them needs a page that the
     * cache does not hold, which is then asked for. Subtrees whose counts were unknown when they were made are counted piece by
     * piece until [withLineCounts] fills them in.
     */
    fun knownLineOf(offset: Long): Long? {
        require(offset in 0..length) { "Offset $offset is outside $length" }
        return newlinesBefore(root, offset).takeIf { it != UNKNOWN }
    }

    private fun newlinesBefore(node: Node?, offset: Long): Long {
        if (node == null || offset <= 0) return 0
        if (offset >= node.length && node.newlines != UNKNOWN) return node.newlines
        val leftLength = node.left.length
        if (offset <= leftLength) return newlinesBefore(node.left, offset)
        val left = newlinesBefore(node.left, leftLength)
        if (left == UNKNOWN) return UNKNOWN
        val piece = node.piece
        val inPiece = offset - leftLength
        if (inPiece < piece.length) {
            val n = piece.buffer.countNewlines(piece.start, piece.start + inPiece)
            return if (n == UNKNOWN) UNKNOWN else left + n
        }
        val n = piece.knownNewlines()
        if (n == UNKNOWN) return UNKNOWN
        val right = newlinesBefore(node.right, inPiece - piece.length)
        return if (right == UNKNOWN) UNKNOWN else left + n + right
    }

    /** The offset at which zero-based [line] starts if the newlines before it are known, or null. See [knownLineOf]. */
    fun knownLineStart(line: Long): Long? {
        require(line >= 0) { "Line $line" }
        if (line == 0L) return 0
        // Line n starts after the newline with ordinal n - 1.
        val position = seekNewline(root, longArrayOf(line - 1, 0))
        return if (position >= 0) position + 1 else null
    }

    /**
     * The document offset of the newline with ordinal seek[0] in [node]'s subtree, which starts at document offset seek[1].
     * Returns -1 having advanced seek past the subtree if it holds fewer newlines, or -2 if the position is not yet known.
     */
    private fun seekNewline(node: Node?, seek: LongArray): Long {
        if (node == null) return -1
        if (node.newlines != UNKNOWN && seek[0] >= node.newlines) {
            seek[0] -= node.newlines
            seek[1] += node.length
            return -1
        }
        val left = seekNewline(node.left, seek)
        if (left != -1L) return left
        val piece = node.piece
        val n = piece.knownNewlines()
        if (n == UNKNOWN || seek[0] < n) {
            val position = piece.buffer.nthNewline(piece.start, piece.end, seek[0])
            return if (position >= 0) seek[1] + position - piece.start else -2
        }
        seek[0] -= n
        seek[1] += piece.length
        return seekNewline(node.right, seek)
    }

    private fun Piece.knownNewlines(): Long = if (newlines != UNKNOWN) newlines else buffer.countNewlines(start, end)

    /**
     * This version with the newline counts filled in that the line indexes now know. Indexes publish counts as they scan, so this
     * is worth calling as they progress as well as once they finish.
     */
    fun withLineCounts(): PieceTree {
        if (root.newlines != UNKNOWN) return this
        val filled = fill(root)
        return if (filled === root) this else PieceTree(filled, buffers)
    }

    private fun fill(node: Node?): Node? {
        if (node == null || node.newlines != UNKNOWN) return node
        val left = fill(node.left)
        val right = fill(node.right)
        val p = node.piece
        val piece = if (p.newlines == UNKNOWN) p.withNewlines(p.buffer.countNewlines(p.start, p.end)) else p
        return if (left === node.left && right === node.right && piece === p) node else Node(left, piece, right)
    }

    /**
     * Where this version differs from [original], in order: each run of inserted text, and each place where bytes of [original]
     * were deleted, a deletion beside inserted text being one difference with it. Walks the pieces alone, reading no bytes, so it
     * takes time in proportion to the pieces, which grow in number with the edits, not with the size of the document.
     */
    fun differencesFrom(original: OriginalBuffer): List<Difference> = editsFrom(original).map { Difference(it.offset, it.length) }

    /**
     * The edits that make this version from [original], in order, as [differencesFrom] finds them, each with the bytes of
     * [original] it replaced. Each byte of an original appears at most once in a version, and in order, so a piece of [original]
     * that starts beyond where the one before it ended follows a deletion, and every piece of another buffer is inserted text.
     */
    fun editsFrom(original: OriginalBuffer): List<Edit> {
        val found = ArrayList<Edit>()
        // Where the next piece of the original starts if nothing before it was deleted.
        var expected = 0L
        // Where the run of inserted text that the pieces so far end with starts, and its length, if they end with one.
        var runOffset = -1L
        var runLength = 0L
        forEachPiece { piece, offset ->
            if (piece.buffer === original) {
                when {
                    runOffset >= 0 -> found += Edit(expected, piece.start, runOffset, runLength)

                    // Bytes of the original deleted just before this piece, with nothing inserted in their place.
                    piece.start != expected -> found += Edit(expected, piece.start, offset, 0)
                }
                runOffset = -1
                expected = piece.end
            } else {
                if (runOffset < 0) {
                    runOffset = offset
                    runLength = 0
                }
                runLength += piece.length
            }
        }
        when {
            runOffset >= 0 -> found += Edit(expected, original.size, runOffset, runLength)
            expected < original.size -> found += Edit(expected, original.size, length, 0)
        }
        return found
    }

    /** Calls [action] with each piece in document order and the document offset at which it starts. */
    internal fun forEachPiece(action: (Piece, Long) -> Unit) {
        var base = 0L
        forEachPiece(root, 0, 0, length) { piece, _, _ ->
            action(piece, base)
            base += piece.length
        }
    }

    /**
     * This version with every run of bytes that [saved] holds read from [target] instead, which holds [saved]'s bytes in order.
     * Each byte of a buffer appears at most once in a version, so a run's place in [target] is the offset at which [saved] holds
     * it. Runs that [saved] does not hold keep their pieces. Adjacent pieces that continue each other are joined, so [saved]
     * itself becomes a single piece.
     */
    internal fun rebasedOnto(saved: PieceTree, target: OriginalBuffer): PieceTree {
        // For each buffer, the runs of it that saved holds, as start, length, and offset in target, sorted by start.
        val runs = IdentityHashMap<TextBuffer, ArrayList<LongArray>>()
        saved.forEachPiece { piece, offset -> runs.getOrPut(piece.buffer) { ArrayList() }.add(longArrayOf(piece.start, piece.length, offset)) }
        runs.values.forEach { list -> list.sortBy { it[0] } }
        val out = ArrayList<Piece>()

        fun emit(buffer: TextBuffer, start: Long, end: Long, newlines: Long) {
            val last = out.lastOrNull()
            if (last != null && last.buffer === buffer && last.end == start) {
                val total = if (last.newlines == UNKNOWN || newlines == UNKNOWN) UNKNOWN else last.newlines + newlines
                out[out.size - 1] = Piece(buffer, last.start, end - last.start, total)
            } else {
                out.add(Piece(buffer, start, end - start, newlines))
            }
        }

        // The newlines in start until end of a piece's buffer, from the piece itself when the run is all of it. A run moved to target
        // holds the same bytes there, so it is counted here too, where the pages around recent edits are likely to be cached,
        // unlike in target, whose cache starts empty.
        fun newlines(piece: Piece, start: Long, end: Long): Long =
            if (start == piece.start && end == piece.end && piece.newlines != UNKNOWN) piece.newlines else piece.buffer.countNewlines(start, end)

        forEachPiece { piece, _ ->
            val list = runs[piece.buffer]
            var pos = piece.start
            if (list != null) {
                // Runs never overlap, so the first that might hold pos is the last that starts at or before it.
                var i = list.binarySearchBy(pos) { it[0] }.let { if (it >= 0) it else maxOf(0, -it - 2) }
                while (pos < piece.end) {
                    while (i < list.size && list[i][0] + list[i][1] <= pos) i++
                    if (i == list.size || list[i][0] >= piece.end) break
                    val run = list[i]
                    if (run[0] > pos) {
                        emit(piece.buffer, pos, run[0], newlines(piece, pos, run[0]))
                        pos = run[0]
                    }
                    val end = minOf(piece.end, run[0] + run[1])
                    val at = run[2] + (pos - run[0])
                    emit(target, at, at + (end - pos), newlines(piece, pos, end))
                    pos = end
                }
            }
            if (pos < piece.end) emit(piece.buffer, pos, piece.end, newlines(piece, pos, piece.end))
        }
        return PieceTree(build(out, 0, out.size), buffers)
    }

    /**
     * This version with each piece of a save's original read instead from the version that save wrote, so that it reads none of
     * those originals: the inverse of [rebasedOnto], for each save in [saves], oldest first, given as the original the save made
     * and the version it saved. The bytes are the same, at the same offsets. Reads no bytes; a piece cut from a longer one counts
     * its newlines as unknown.
     */
    internal fun beforeSaves(saves: List<Pair<OriginalBuffer, PieceTree>>): PieceTree {
        if (saves.isEmpty()) return this
        var pieces = ArrayList<Piece>()
        forEachPiece { piece, _ -> pieces.add(piece) }
        for ((original, saved) in saves.asReversed()) {
            val held = ArrayList<Piece>()
            val offsets = ArrayList<Long>()
            saved.forEachPiece { piece, offset ->
                held.add(piece)
                offsets.add(offset)
            }
            val out = ArrayList<Piece>(pieces.size)
            for (piece in pieces) {
                if (piece.buffer !== original) {
                    out.add(piece)
                    continue
                }
                // The original holds the saved version's bytes in order, so a piece of it is the saved version's run at its offsets.
                var i = offsets.binarySearch(piece.start).let { if (it >= 0) it else -it - 2 }
                var pos = piece.start
                while (pos < piece.end) {
                    val from = pos - offsets[i]
                    val to = minOf(piece.end - offsets[i], held[i].length)
                    val h = held[i]
                    out.add(if (from == 0L && to == h.length) h else Piece(h.buffer, h.start + from, to - from, UNKNOWN))
                    pos = offsets[i] + to
                    i++
                }
            }
            pieces = out
        }
        return PieceTree(build(pieces, 0, pieces.size), buffers)
    }

    fun writeTo(out: OutputStream) {
        val chunk = ByteArray(SCAN_CHUNK * 16)
        forEachPiece(root, 0, 0, length) { piece, from, to ->
            var pos = from
            while (pos < to) {
                val n = minOf(chunk.size.toLong(), to - pos).toInt()
                piece.buffer.read(piece.start + pos, chunk, 0, n)
                out.write(chunk, 0, n)
                pos += n
            }
        }
    }

    /** Checks the AVL and cache invariants, for tests. */
    fun checkInvariants() {
        fun check(node: Node?) {
            if (node == null) return
            check(node.left)
            check(node.right)
            require(kotlin.math.abs(node.left.height - node.right.height) <= 1) { "Unbalanced node" }
            require(node.piece.length > 0) { "Empty piece" }
        }
        check(root)
    }

    private fun splitPiece(piece: Piece, at: Long): Pair<Piece, Piece> {
        val buffer = piece.buffer
        val leftNewlines = if (piece.newlines == UNKNOWN) UNKNOWN else buffer.countNewlines(piece.start, piece.start + at)
        val rightNewlines = if (leftNewlines == UNKNOWN) UNKNOWN else piece.newlines - leftNewlines
        return Piece(buffer, piece.start, at, leftNewlines) to Piece(buffer, piece.start + at, piece.length - at, rightNewlines)
    }

    /** Splits [node] into the bytes before [offset] and the bytes from it, splitting a piece that straddles it. */
    private fun split(node: Node?, offset: Long): Pair<Node?, Node?> {
        if (node == null) return null to null
        val leftLength = node.left.length
        val pieceEnd = leftLength + node.piece.length
        return when {
            offset <= leftLength -> {
                val (a, b) = split(node.left, offset)
                a to join(b, node.piece, node.right)
            }

            offset >= pieceEnd -> {
                val (a, b) = split(node.right, offset - pieceEnd)
                join(node.left, node.piece, a) to b
            }

            else -> {
                val (p1, p2) = splitPiece(node.piece, offset - leftLength)
                join(node.left, p1, null) to join(null, p2, node.right)
            }
        }
    }

    private companion object {
        const val SCAN_CHUNK = 4096
        const val NEWLINE = '\n'.code.toByte()

        /** How far [lineStartOf] and [lineEndOf] scan between asking whether to stop: 1 MB, a few milliseconds' reading. */
        const val LINE_SCAN_STEP = 1L shl 20
    }
}

/** Calls [action] with each piece overlapping from until to, and the overlapping range within the piece. */
private fun forEachPiece(node: Node?, base: Long, from: Long, to: Long, action: (Piece, Long, Long) -> Unit) {
    if (node == null || to <= base || from >= base + node.length) return
    forEachPiece(node.left, base, from, to, action)
    val pieceStart = base + node.left.length
    val pieceEnd = pieceStart + node.piece.length
    if (from < pieceEnd && to > pieceStart) action(node.piece, maxOf(from, pieceStart) - pieceStart, minOf(to, pieceEnd) - pieceStart)
    forEachPiece(node.right, pieceEnd, from, to, action)
}

private fun Piece.withNewlines(newlines: Long): Piece = if (newlines == this.newlines) this else Piece(buffer, start, length, newlines)

/** A balanced tree of the pieces from until to, in order. */
private fun build(pieces: List<Piece>, from: Int, to: Int): Node? {
    if (from >= to) return null
    val mid = (from + to) ushr 1
    return Node(build(pieces, from, mid), pieces[mid], build(pieces, mid + 1, to))
}

private fun rotateLeft(n: Node): Node {
    val r = n.right!!
    return Node(Node(n.left, n.piece, r.left), r.piece, r.right)
}

private fun rotateRight(n: Node): Node {
    val l = n.left!!
    return Node(l.left, l.piece, Node(l.right, n.piece, n.right))
}

// Join-based AVL operations, after Blelloch, Ferizovic and Sun, "Just Join for Parallel Ordered Sets" (2016).
internal fun join(left: Node?, piece: Piece, right: Node?): Node = when {
    left.height > right.height + 1 -> joinRight(left!!, piece, right)
    right.height > left.height + 1 -> joinLeft(left, piece, right!!)
    else -> Node(left, piece, right)
}

private fun joinRight(left: Node, piece: Piece, right: Node?): Node {
    val c = left.right
    if (c.height <= right.height + 1) {
        val t = Node(c, piece, right)
        return if (t.height <= left.left.height + 1) Node(left.left, left.piece, t) else rotateLeft(Node(left.left, left.piece, rotateRight(t)))
    }
    val t = joinRight(c!!, piece, right)
    val joined = Node(left.left, left.piece, t)
    return if (t.height <= left.left.height + 1) joined else rotateLeft(joined)
}

private fun joinLeft(left: Node?, piece: Piece, right: Node): Node {
    val c = right.left
    if (c.height <= left.height + 1) {
        val t = Node(left, piece, c)
        return if (t.height <= right.right.height + 1) {
            Node(t, right.piece, right.right)
        } else {
            rotateRight(Node(rotateLeft(t), right.piece, right.right))
        }
    }
    val t = joinLeft(left, piece, c!!)
    val joined = Node(t, right.piece, right.right)
    return if (t.height <= right.right.height + 1) joined else rotateRight(joined)
}

private fun splitLast(node: Node): Pair<Node?, Piece> {
    val right = node.right ?: return node.left to node.piece
    val (rest, last) = splitLast(right)
    return join(node.left, node.piece, rest) to last
}

private fun concat(left: Node?, right: Node?): Node? {
    if (left == null) return right
    if (right == null) return left
    val (head, last) = splitLast(left)
    return join(head, last, right)
}

/** A document's first version: the whole of [original], or nothing. */
fun PieceTree(buffers: Buffers): PieceTree {
    val original = buffers.original
    if (original == null || original.size == 0L) return PieceTree(null, buffers)
    val piece = Piece(original, 0, original.size, original.countNewlines(0, original.size))
    return PieceTree(Node(null, piece, null), buffers)
}
