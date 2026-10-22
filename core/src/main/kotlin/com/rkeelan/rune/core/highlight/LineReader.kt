package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.PieceTree

/**
 * Reads a document version a line at a time for the lexer, through a buffer of several pages, so that a line costs no
 * allocation. A line longer than [SpanSink.MAX_LEXED_LINE] is lexed only that far; the rest is skipped by scanning for its end.
 */
internal class LineReader {
    /** The buffer that holds the current line's bytes, from [from] until [to], without its line break. */
    val bytes = ByteArray(BUFFER)
    var from = 0
        private set
    var to = 0
        private set

    /** The offset at which the next line starts, or the document's length if [last]. */
    var next = 0L
        private set

    /** Whether the line is the document's last, which ends at the end of the document rather than at a line break. */
    var last = false
        private set

    private val scratch = ByteArray(SCAN)
    private var tree: PieceTree? = null
    private var cached = true
    private var bufferStart = 0L
    private var bufferLength = 0

    /** Reads from [tree] from now on, through its page cache if [cached], or straight from its sources if not. */
    fun begin(tree: PieceTree, cached: Boolean) {
        if (tree !== this.tree || cached != this.cached) bufferLength = 0
        this.tree = tree
        this.cached = cached
    }

    /** Reads the line that starts at [start], which must be the start of a line. */
    fun line(start: Long) {
        val tree = this.tree!!
        val length = tree.length
        val max = SpanSink.MAX_LEXED_LINE
        val want = minOf(max + 1L, length - start).toInt()
        if (start < bufferStart || start + want > bufferStart + bufferLength) refill(tree, start)
        val i0 = (start - bufferStart).toInt()
        val limit = i0 + want
        var k = i0
        while (k < limit && bytes[k] != NEWLINE) k++
        from = i0
        if (k < limit) {
            to = k
            next = bufferStart + k + 1
            last = false
        } else if (start + want == length) {
            to = limit
            next = length
            last = true
        } else {
            to = i0 + max
            val newline = findNewline(tree, start + max)
            last = newline < 0
            next = if (last) length else newline + 1
        }
    }

    /** Fills the buffer from [start], keeping the bytes from there that it already holds rather than reading them again. */
    private fun refill(tree: PieceTree, start: Long) {
        val kept = if (start >= bufferStart && start < bufferStart + bufferLength) (bufferStart + bufferLength - start).toInt() else 0
        if (kept > 0) System.arraycopy(bytes, (start - bufferStart).toInt(), bytes, 0, kept)
        bufferStart = start
        bufferLength = minOf(BUFFER.toLong(), tree.length - start).toInt()
        read(tree, start + kept, bytes, kept, bufferLength - kept, cached)
    }

    // Skipping the rest of a long line reads past the pages on screen, so it bypasses the page cache.
    private fun findNewline(tree: PieceTree, from: Long): Long {
        var pos = from
        while (pos < tree.length) {
            val n = minOf(SCAN.toLong(), tree.length - pos).toInt()
            read(tree, pos, scratch, 0, n, cached = false)
            for (i in 0 until n) if (scratch[i] == NEWLINE) return pos + i
            pos += n
        }
        return -1
    }

    private companion object {
        const val BUFFER = 4 * SpanSink.MAX_LEXED_LINE
        const val SCAN = 64 * 1024
        const val NEWLINE = '\n'.code.toByte()
    }
}

/** Reads [length] bytes of [tree] at [offset], through the page cache if [cached], or around it, as the line index's scan does. */
private fun read(tree: PieceTree, offset: Long, dst: ByteArray, dstOffset: Int, length: Int, cached: Boolean) {
    if (cached) tree.read(offset, dst, dstOffset, length) else tree.readThrough(offset, dst, dstOffset, length)
}
