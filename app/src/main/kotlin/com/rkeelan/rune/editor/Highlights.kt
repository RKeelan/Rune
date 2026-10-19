package com.rkeelan.rune.editor

import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.Utf8
import com.rkeelan.rune.core.highlight.HighlightResult

/**
 * The highlighting the editor draws with: for a run of lines of [version], each line's extent and its spans, in the document's
 * byte offsets. It follows each edit until highlighting of the new version arrives, so that typing does not flash lines plain:
 * spans after the edit move with it, a span the edit falls in stretches or shrinks, and a span it removes goes.
 */
class Highlights private constructor(
    /** The version whose offsets these are. */
    val version: PieceTree,
    // Line i runs from lineStarts[i] until lineEnds[i], its line break included, and holds spans lineSpans[i] until
    // lineSpans[i + 1]. Spans are kept in the highlighter's order, outer before nested.
    private val lineStarts: LongArray,
    private val lineEnds: LongArray,
    private val lineSpans: IntArray,
    private val spanStarts: LongArray,
    private val spanEnds: LongArray,
    private val spanTypes: IntArray,
    /** Whether this is the highlighter's exact result, rather than an approximate one or one an edit has moved since. */
    val exact: Boolean,
) {
    val lineCount: Int get() = lineStarts.size

    /** The offset of the first line, or of the end of the document if there are no lines. */
    val start: Long get() = lineStarts.firstOrNull() ?: version.length

    /** The offset just past the last line. */
    val end: Long get() = lineEnds.lastOrNull() ?: version.length

    /** The index of the line holding [offset], or -1 if it is outside them. */
    fun lineAt(offset: Long): Int {
        var lo = 0
        var hi = lineStarts.size - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineStarts[mid] <= offset) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return if (found >= 0 && offset < lineEnds[found]) found else -1
    }

    /**
     * The spans over the block of the document at [start] whose text is [decoded], a whole line or a segment of one, as triples
     * of start, end, and [com.rkeelan.rune.core.highlight.TokenType] ordinal in char indices into [decoded.text]. Spans across the
     * block's edges are clipped to it. Null if the block has no spans, or its line has no highlighting yet.
     */
    fun charSpans(start: Long, decoded: Utf8.Decoded): IntArray? {
        val line = lineAt(start)
        if (line < 0) return null
        val first = lineSpans[line]
        val last = lineSpans[line + 1]
        val end = start + decoded.charToByte.last()
        var out: IntArray? = null
        var n = 0
        for (k in first until last) {
            val from = maxOf(spanStarts[k], start)
            val to = minOf(spanEnds[k], end)
            if (from >= to) continue
            val charFrom = decoded.charAt((from - start).toInt())
            val charTo = decoded.charAt((to - start).toInt())
            if (charFrom >= charTo) continue
            val spans = out ?: IntArray((last - k) * 3).also { out = it }
            spans[n++] = charFrom
            spans[n++] = charTo
            spans[n++] = spanTypes[k]
        }
        val spans = out ?: return null
        return when (n) {
            0 -> null
            spans.size -> spans
            else -> spans.copyOf(n)
        }
    }

    /**
     * The same highlighting after [change] made [version] from this one. A position before the change stays, and one after it
     * moves by the change's growth. Line boundaries stay before text inserted at them, so that text typed at the start of a line
     * joins that line; span boundaries move past it, so that a span ending where typing happens, such as a heading's text, grows
     * to cover what is typed.
     */
    fun edited(change: Document.Change, version: PieceTree): Highlights {
        if (change.removed == 0L && change.inserted == 0L) return at(version)
        val at = change.offset
        val removedEnd = at + change.removed
        val insertedEnd = at + change.inserted
        val delta = change.inserted - change.removed

        fun lineBoundary(p: Long): Long = when {
            p <= at -> p
            p >= removedEnd -> p + delta
            else -> at
        }

        fun spanBoundary(p: Long): Long = when {
            p < at -> p
            p >= removedEnd -> p + delta
            else -> insertedEnd
        }

        val starts = LongArray(lineStarts.size)
        val ends = LongArray(lineStarts.size)
        val firsts = IntArray(lineStarts.size + 1)
        val sStarts = LongArray(spanStarts.size)
        val sEnds = LongArray(spanStarts.size)
        val sTypes = IntArray(spanStarts.size)
        var lines = 0
        var spans = 0
        for (i in lineStarts.indices) {
            val lineStart = lineBoundary(lineStarts[i])
            val lineEnd = lineBoundary(lineEnds[i])
            // A line the change removed whole.
            if (lineEnd <= lineStart) continue
            starts[lines] = lineStart
            ends[lines] = lineEnd
            firsts[lines] = spans
            for (k in lineSpans[i] until lineSpans[i + 1]) {
                val from = spanBoundary(spanStarts[k])
                val to = spanBoundary(spanEnds[k])
                if (to <= from) continue
                sStarts[spans] = from
                sEnds[spans] = to
                sTypes[spans] = spanTypes[k]
                spans++
            }
            lines++
        }
        firsts[lines] = spans
        return Highlights(
            version,
            starts.copyOf(lines),
            ends.copyOf(lines),
            firsts.copyOf(lines + 1),
            sStarts.copyOf(spans),
            sEnds.copyOf(spans),
            sTypes.copyOf(spans),
            exact = false,
        )
    }

    /** The same highlighting for [version], which holds the same bytes, as after a save. */
    fun at(version: PieceTree): Highlights = Highlights(version, lineStarts, lineEnds, lineSpans, spanStarts, spanEnds, spanTypes, exact)

    override fun toString(): String = "$lineCount lines from $start until $end${if (exact) "" else ", approximate"}"

    companion object {
        /** The highlighting in [result], for its version. */
        fun of(result: HighlightResult): Highlights {
            val lines = result.lines
            val starts = LongArray(lines.size)
            val ends = LongArray(lines.size)
            val firsts = IntArray(lines.size + 1)
            val count = lines.sumOf { it.spanCount }
            val spanStarts = LongArray(count)
            val spanEnds = LongArray(count)
            val spanTypes = IntArray(count)
            var n = 0
            for ((i, line) in lines.withIndex()) {
                starts[i] = line.start
                ends[i] = line.start + line.length
                firsts[i] = n
                for (k in 0 until line.spanCount) {
                    spanStarts[n] = line.start + line.spanStart(k)
                    spanEnds[n] = line.start + line.spanEnd(k)
                    spanTypes[n] = line.spanType(k).ordinal
                    n++
                }
            }
            firsts[lines.size] = n
            return Highlights(result.version, starts, ends, firsts, spanStarts, spanEnds, spanTypes, result.exact)
        }
    }
}
