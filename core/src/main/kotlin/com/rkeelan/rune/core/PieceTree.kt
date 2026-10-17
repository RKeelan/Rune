package com.rkeelan.rune.core

import java.io.OutputStream

/** A run of [length] bytes at [start] in the original file or the add buffer, holding [newlines] newlines, or [UNKNOWN]. */
internal class Piece(val inAdd: Boolean, val start: Long, val length: Long, val newlines: Long) {
    val end: Long get() = start + length
}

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

/** The storage for a document's original file and inserted text, shared by every version of the document. */
class Buffers(val original: OriginalBuffer?) {
    val add = AddBuffer()

    internal fun of(piece: Piece): TextBuffer = if (piece.inAdd) add else original!!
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
        val (before, rest) = split(root, offset)
        val after = split(rest, length).second
        if (bytes.isEmpty()) return PieceTree(concat(before, after), buffers)
        val add = buffers.add
        val addEnd = add.size
        val start = add.append(bytes)
        val newlines = countNewlines(bytes, 0, bytes.size)
        // Typing appends to the add buffer right after the previous keystroke's bytes, so that piece grows rather than a new
        // piece being made per keystroke.
        if (before != null) {
            val (head, last) = splitLast(before)
            if (last.inAdd && last.end == addEnd && start == addEnd) {
                val grown = Piece(true, last.start, last.length + bytes.size, last.newlines + newlines)
                return PieceTree(join(head, grown, after), buffers)
            }
        }
        return PieceTree(join(before, Piece(true, start, bytes.size.toLong(), newlines), after), buffers)
    }

    /** Copies [length] bytes at [offset] into [dst] at [dstOffset]. */
    fun read(offset: Long, dst: ByteArray, dstOffset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= this.length) { "Read of $length at $offset in ${this.length}" }
        var written = dstOffset
        forEachPiece(root, 0, offset, offset + length) { piece, from, to ->
            val n = (to - from).toInt()
            buffers.of(piece).read(piece.start + from, dst, written, n)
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

    /** The offset at which zero-based [line] starts. Needs [lineCount]. */
    fun lineStart(line: Long): Long {
        val count = checkNotNull(lineCount) { "Line counts are not known yet" }
        require(line in 0 until count) { "Line $line is outside $count lines" }
        if (line == 0L) return 0
        // Line n starts after the newline with ordinal n - 1.
        var k = line - 1
        var node = root
        var base = 0L
        while (node != null) {
            val leftNewlines = node.left.newlines
            if (k < leftNewlines) {
                node = node.left
                continue
            }
            k -= leftNewlines
            base += node.left.length
            val piece = node.piece
            if (k < piece.newlines) return base + buffers.of(piece).nthNewline(piece.start, piece.end, k) - piece.start + 1
            k -= piece.newlines
            base += piece.length
            node = node.right
        }
        error("Line $line not found")
    }

    /** The zero-based line that holds [offset]. Needs [lineCount]. */
    fun lineOf(offset: Long): Long {
        checkNotNull(lineCount) { "Line counts are not known yet" }
        var node = root
        var base = 0L
        var count = 0L
        while (node != null) {
            if (offset < base + node.left.length) {
                node = node.left
                continue
            }
            count += node.left.newlines
            base += node.left.length
            val piece = node.piece
            if (offset < base + piece.length) return count + buffers.of(piece).countNewlines(piece.start, piece.start + offset - base)
            count += piece.newlines
            base += piece.length
            node = node.right
        }
        return count
    }

    /** This version with the newline counts of its original-file pieces filled in, once the line index is built. */
    fun withLineCounts(): PieceTree {
        if (root.newlines != UNKNOWN || buffers.original?.index == null) return this
        return PieceTree(fill(root), buffers)
    }

    private fun fill(node: Node?): Node? {
        if (node == null || node.newlines != UNKNOWN) return node
        val p = node.piece
        val piece = if (p.newlines == UNKNOWN) Piece(p.inAdd, p.start, p.length, buffers.of(p).countNewlines(p.start, p.end)) else p
        return Node(fill(node.left), piece, fill(node.right))
    }

    fun writeTo(out: OutputStream) {
        val chunk = ByteArray(SCAN_CHUNK * 16)
        forEachPiece(root, 0, 0, length) { piece, from, to ->
            var pos = from
            while (pos < to) {
                val n = minOf(chunk.size.toLong(), to - pos).toInt()
                buffers.of(piece).read(piece.start + pos, chunk, 0, n)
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
        val buffer = buffers.of(piece)
        val leftNewlines = if (piece.newlines == UNKNOWN) UNKNOWN else buffer.countNewlines(piece.start, piece.start + at)
        val rightNewlines = if (leftNewlines == UNKNOWN) UNKNOWN else piece.newlines - leftNewlines
        return Piece(piece.inAdd, piece.start, at, leftNewlines) to Piece(piece.inAdd, piece.start + at, piece.length - at, rightNewlines)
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
    val piece = Piece(false, 0, original.size, original.countNewlines(0, original.size))
    return PieceTree(Node(null, piece, null), buffers)
}
