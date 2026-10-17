package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.Utf8

/** The highlighting of a run of lines of one version of a document. */
class HighlightResult internal constructor(
    /** The version the lines were lexed from; a result for any other version is stale. */
    val version: PieceTree,
    /** The offset of the first line, as requested. */
    val start: Long,
    val lines: List<HighlightedLine>,
    /**
     * False if the lexer had not reached this far into the document and assumed the first line's state, so that a code fence
     * open across the start is highlighted wrongly. An exact result follows once the background pass catches up.
     */
    val exact: Boolean,
)

/**
 * One line's highlighting. Spans are byte offsets within the line, counted from its first byte (a byte order mark included, on
 * the first line), never covering its line break or a CR before it. They are sorted by start, with an outer span before those
 * nested in it, such as emphasis in a heading. Lines longer than 64 KB are highlighted only in their first 64 KB.
 */
class HighlightedLine internal constructor(
    /** The line's offset in the document. */
    val start: Long,
    /** The bytes from [start] to the next line's start, the line break included, or to the end of the document. */
    val length: Long,
    /** The lexer state at the line's start. A rendered view parsing from a block's first line starts from this state. */
    val state: LineState,
    /** The kind of block this line starts, or null if it continues the block above, or is blank. */
    val block: BlockKind?,
    private val spans: IntArray,
) {
    val spanCount: Int get() = spans.size / 3

    fun spanStart(i: Int): Int = spans[i * 3]

    fun spanEnd(i: Int): Int = spans[i * 3 + 1]

    fun spanType(i: Int): TokenType = TokenType.all[spans[i * 3 + 2]]

    /**
     * The spans as char indices into [decoded], which holds this line's bytes from [byteOffset] on: the whole line from 0, or
     * one of the 8 KB segments a long line is drawn in, or the line after its byte order mark. Spans outside it are dropped and
     * spans across its edges are clipped. Returns triples of start, end, and [TokenType] ordinal.
     */
    fun charSpans(decoded: Utf8.Decoded, byteOffset: Int = 0): IntArray {
        val byteLength = decoded.charToByte[decoded.text.length]
        var n = 0
        val out = IntArray(spans.size)
        for (i in 0 until spanCount) {
            val from = maxOf(spanStart(i) - byteOffset, 0)
            val to = minOf(spanEnd(i) - byteOffset, byteLength)
            if (from >= to) continue
            out[n++] = decoded.charAt(from)
            out[n++] = decoded.charAt(to)
            out[n++] = spans[i * 3 + 2]
        }
        return if (n == out.size) out else out.copyOf(n)
    }

    override fun toString(): String = buildString {
        append(start).append(": ").append(block ?: "-").append(' ')
        for (i in 0 until spanCount) append(spanType(i)).append('[').append(spanStart(i)).append(',').append(spanEnd(i)).append(") ")
    }
}

/** A lexed line kept in the engine's window, with what lexing it found. */
internal class LexedLine(
    var start: Long,
    val length: Long,
    val last: Boolean,
    val startState: LineState,
    val endState: LineState,
    val block: BlockKind?,
    val hint: LineHint,
    val spans: IntArray,
    val textStart: Int,
    val textEnd: Int,
    val pipes: IntArray?,
)
