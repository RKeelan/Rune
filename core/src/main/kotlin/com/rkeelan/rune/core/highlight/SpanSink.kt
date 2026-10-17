package com.rkeelan.rune.core.highlight

/**
 * Collects a line's spans as they are found, in any order, and sorts them by start, with an outer span before the spans nested
 * in it. Reused from line to line, so lexing allocates only each line's finished span array.
 */
internal class SpanSink {
    // Each span packed as start << 40 | (MAX_END - end) << 16 | type, so that sorting the longs sorts the spans.
    private var packed = LongArray(64)
    var size = 0
        private set

    /** The position in the lexer's byte array of the line's first byte; spans are stored relative to it. */
    var base = 0

    fun clear(base: Int) {
        size = 0
        this.base = base
    }

    /** Adds a span of [type] over from until to, positions in the lexer's byte array. Empty spans are dropped. */
    fun add(from: Int, to: Int, type: TokenType) {
        if (to <= from) return
        if (size == packed.size) packed = packed.copyOf(size * 2)
        val start = (from - base).toLong()
        val end = (to - base).toLong()
        packed[size++] = (start shl 40) or ((MAX_END - end) shl 16) or type.ordinal.toLong()
    }

    /** The spans as triples of start, end, and [TokenType] ordinal, sorted. */
    fun toArray(): IntArray {
        if (size == 0) return EMPTY
        java.util.Arrays.sort(packed, 0, size)
        val out = IntArray(size * 3)
        for (i in 0 until size) {
            val p = packed[i]
            val start = (p ushr 40).toInt()
            out[i * 3] = start
            out[i * 3 + 1] = (MAX_END - ((p ushr 16) and 0xFFFFFF)).toInt()
            out[i * 3 + 2] = (p and 0xFFFF).toInt()
        }
        return out
    }

    companion object {
        // Lines are lexed only as far as MAX_LEXED_LINE bytes, so positions fit in 24 bits.
        private const val MAX_END = 0xFFFFFFL
        val EMPTY = IntArray(0)

        /** The longest stretch of a line that is lexed; the rest of a longer line is drawn plain. */
        const val MAX_LEXED_LINE = 64 * 1024
    }
}
