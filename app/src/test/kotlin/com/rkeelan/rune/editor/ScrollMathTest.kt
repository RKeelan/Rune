package com.rkeelan.rune.editor

import org.junit.Assert.assertEquals
import org.junit.Test

/** The scrollbar's arithmetic by bytes, the segments of long lines, the scroll anchor, and the speed of a handle's scroll. */
class ScrollMathTest {
    @Test
    fun `the scrollbar measures position by bytes`() {
        assertEquals(0.0, Scrollbar.fraction(0, 1_000), 0.0)
        assertEquals(0.25, Scrollbar.fraction(250, 1_000), 0.0)
        assertEquals(1.0, Scrollbar.fraction(1_000, 1_000), 0.0)
        assertEquals("an empty document is at its start", 0.0, Scrollbar.fraction(0, 0), 0.0)
    }

    @Test
    fun `a position on the scrollbar names every byte of a file far larger than an Int`() {
        // 4 GB plus one: a Float has 24 bits of precision, and would round these to the same value.
        val length = 4_000_000_001L
        for (offset in longArrayOf(1, 3_999_999_999, 4_000_000_000, 2_147_483_648)) {
            assertEquals(offset, Scrollbar.offsetAt(Scrollbar.fraction(offset, length), length))
        }
        val lines = 36_000_000L
        assertEquals("a line far into a 36-million-line file", 35_999_999L, Scrollbar.offsetAt(35_999_999.0 / lines, lines))
    }

    @Test
    fun `positions outside the scrollbar are clamped to its ends`() {
        assertEquals(0L, Scrollbar.offsetAt(-0.5, 1_000))
        assertEquals(1_000L, Scrollbar.offsetAt(1.5, 1_000))
    }

    @Test
    fun `the thumb travels the track less its own height`() {
        assertEquals(0.0, Scrollbar.thumbTop(0.0, trackHeight = 1_000, thumbHeight = 100), 0.0)
        assertEquals(450.0, Scrollbar.thumbTop(0.5, trackHeight = 1_000, thumbHeight = 100), 0.0)
        assertEquals(900.0, Scrollbar.thumbTop(1.0, trackHeight = 1_000, thumbHeight = 100), 0.0)
        assertEquals(0.5, Scrollbar.fractionAtThumbTop(450.0, trackHeight = 1_000, thumbHeight = 100), 0.0)
        assertEquals(1.0, Scrollbar.fractionAtThumbTop(2_000.0, trackHeight = 1_000, thumbHeight = 100), 0.0)
        assertEquals("a track no taller than the thumb", 0.0, Scrollbar.fractionAtThumbTop(10.0, trackHeight = 50, thumbHeight = 100), 0.0)
    }

    @Test
    fun `a segment of a long line ends on a character boundary`() {
        val ascii = ByteArray(Blocks.MAX_BLOCK + 1) { 'a'.code.toByte() }
        assertEquals(Blocks.MAX_BLOCK, Blocks.cut(ascii, Blocks.MAX_BLOCK))

        // A three-byte character, €, straddling the limit: the segment ends before it.
        val euro = "€".toByteArray()
        val straddling = ascii.copyOf().also { euro.copyInto(it, Blocks.MAX_BLOCK - 2) }
        assertEquals(Blocks.MAX_BLOCK - 2, Blocks.cut(straddling, Blocks.MAX_BLOCK))

        // A character that starts at the limit is not split.
        val starting = ascii.copyOf().also { it[Blocks.MAX_BLOCK] = euro[0] }
        assertEquals(Blocks.MAX_BLOCK, Blocks.cut(starting, Blocks.MAX_BLOCK))
    }

    @Test
    fun `a run of continuation bytes, which is not UTF-8, is cut at the limit`() {
        val junk = ByteArray(Blocks.MAX_BLOCK + 1) { 0x80.toByte() }
        assertEquals(Blocks.MAX_BLOCK, Blocks.cut(junk, Blocks.MAX_BLOCK))
    }

    @Test
    fun `bytes shorter than the limit are one segment`() {
        assertEquals(10, Blocks.cut(ByteArray(10), Blocks.MAX_BLOCK))
    }

    @Test
    fun `the anchor is the row at the top of the view and the pixels of it scrolled away`() {
        val tops = intArrayOf(0, 40, 80, 120)
        assertEquals(ScrollAnchor(500, 0, 0), Blocks.anchor(500, tops.size, 0) { tops[it] })
        assertEquals(ScrollAnchor(500, 0, 39), Blocks.anchor(500, tops.size, 39) { tops[it] })
        assertEquals(ScrollAnchor(500, 1, 0), Blocks.anchor(500, tops.size, 40) { tops[it] })
        assertEquals(ScrollAnchor(500, 3, 5), Blocks.anchor(500, tops.size, 125) { tops[it] })
        assertEquals("past the last row's top stays in the last row", ScrollAnchor(500, 3, 80), Blocks.anchor(500, tops.size, 200) { tops[it] })
    }

    @Test
    fun `an anchor converts back to the same pixel offset`() {
        val tops = intArrayOf(0, 40, 80, 120)
        for (px in 0 until 160) {
            val anchor = Blocks.anchor(0, tops.size, px) { tops[it] }
            assertEquals(px, Blocks.scrollPx(anchor, tops.size) { tops[it] })
        }
    }

    @Test
    fun `an anchor whose row a rewrap removed falls to the block's last row`() {
        val tops = intArrayOf(0, 40)
        assertEquals(50, Blocks.scrollPx(ScrollAnchor(0, row = 5, pixel = 10), tops.size) { tops[it] })
    }

    @Test
    fun `a handle held past the edge scrolls slowly near it and fastest at the end of the ramp`() {
        assertEquals("none within the text", 0f, EdgeScroll.linesPerSecond(0f, 40f), 0f)
        assertEquals(EdgeScroll.SLOWEST, EdgeScroll.linesPerSecond(0.001f, 40f), 0.01f)
        assertEquals("a quarter of the way up at half the ramp", 11.5f, EdgeScroll.linesPerSecond(20f, 40f), 0.01f)
        assertEquals(EdgeScroll.FASTEST, EdgeScroll.linesPerSecond(40f, 40f), 0f)
        assertEquals("and no faster beyond it", EdgeScroll.FASTEST, EdgeScroll.linesPerSecond(400f, 40f), 0f)
    }
}
