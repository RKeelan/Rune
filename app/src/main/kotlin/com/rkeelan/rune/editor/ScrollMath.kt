package com.rkeelan.rune.editor

import com.rkeelan.rune.core.Utf8

/**
 * Where the editor is scrolled to: the block (a line, or an 8 KB segment of a longer one) starting at byte [start], the wrapped
 * [row] within it at the top of the view, and [pixel] rows of pixels of that row scrolled above the top. It never needs the lines
 * above it laid out, as a pixel offset from the top of the document would.
 */
data class ScrollAnchor(val start: Long, val row: Int = 0, val pixel: Int = 0)

/**
 * The scrollbar's arithmetic. It measures position by bytes, the offset of the top line over the document's length, since the
 * number of lines is unknown until the line index is complete. It works in Double and Long, because a Float has too few digits to
 * name every line of a 36-million-line file.
 */
object Scrollbar {
    /** How far through a document of [length] bytes [offset] is, from 0 to 1. */
    fun fraction(offset: Long, length: Long): Double = if (length <= 0) 0.0 else (offset.toDouble() / length).coerceIn(0.0, 1.0)

    /** The byte [fraction] of the way through a document of [length] bytes. */
    fun offsetAt(fraction: Double, length: Long): Long = (fraction.coerceIn(0.0, 1.0) * length).toLong().coerceIn(0, length)

    /** The top of the thumb, [thumbHeight] tall, on a track [trackHeight] tall, at [fraction]. */
    fun thumbTop(fraction: Double, trackHeight: Int, thumbHeight: Int): Double = fraction * maxOf(0, trackHeight - thumbHeight)

    /** The fraction at which the thumb's top is at [top]. */
    fun fractionAtThumbTop(top: Double, trackHeight: Int, thumbHeight: Int): Double {
        val travel = trackHeight - thumbHeight
        return if (travel <= 0) 0.0 else (top / travel).coerceIn(0.0, 1.0)
    }
}

/** The editor's blocks: each line is laid out whole, unless it is longer than [MAX_BLOCK] bytes, when it is laid out in segments. */
object Blocks {
    /** The most bytes laid out as one block, so that a line of any length lays out quickly. */
    const val MAX_BLOCK = 8192

    /**
     * Where to end a segment of [bytes] that would otherwise run to [limit]: the last character boundary at or before it, so that
     * no character is split between segments. A run of more than four continuation bytes is not UTF-8, and is cut where it is.
     */
    fun cut(bytes: ByteArray, limit: Int): Int {
        if (limit >= bytes.size) return bytes.size
        var cut = limit
        while (cut > 0 && limit - cut < 4 && Utf8.isContinuation(bytes[cut])) cut--
        return if (cut == 0 || limit - cut >= 4) limit else cut
    }

    /**
     * The anchor for a view scrolled [scrollPx] into the block starting at [start], which has [rows] rows, row r starting
     * [rowTop] (r) pixels into the block. A scroll past the last row's top stays in the last row.
     */
    inline fun anchor(start: Long, rows: Int, scrollPx: Int, rowTop: (Int) -> Int): ScrollAnchor {
        var lo = 0
        var hi = maxOf(0, rows - 1)
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (rowTop(mid) <= scrollPx) lo = mid else hi = mid - 1
        }
        return ScrollAnchor(start, lo, scrollPx - rowTop(lo))
    }

    /** The pixel offset into its block that [anchor] names, for a block of [rows] rows; a row beyond the last is taken as the last. */
    inline fun scrollPx(anchor: ScrollAnchor, rows: Int, rowTop: (Int) -> Int): Int = rowTop(anchor.row.coerceIn(0, maxOf(0, rows - 1))) + anchor.pixel
}

/** How fast the text scrolls while a selection's handle, or the cursor's, is held past the top or bottom of the text. */
object EdgeScroll {
    /** Lines a second at the edge. */
    const val SLOWEST = 2f

    /** Lines a second at the end of the ramp and beyond. */
    const val FASTEST = 40f

    /**
     * Lines a second for a handle that marks a point [depth] pixels past the edge, rising with the square of the depth from
     * [SLOWEST] to [FASTEST] at [ramp] pixels, so that the first part of the ramp is slow enough to read by. None within the text.
     */
    fun linesPerSecond(depth: Float, ramp: Float): Float {
        if (depth <= 0f) return 0f
        val f = (depth / ramp).coerceAtMost(1f)
        return SLOWEST + (FASTEST - SLOWEST) * f * f
    }
}
