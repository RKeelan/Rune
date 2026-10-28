package com.rkeelan.rune.editor

import org.junit.Assert.assertEquals
import org.junit.Test

/** The gutter's width in digits, and the digits of a line number. */
class GutterTest {
    @Test
    fun `the gutter is wide enough for the line count, and at least three digits`() {
        assertEquals(3, Gutter.digitsFor(1))
        assertEquals(3, Gutter.digitsFor(999))
        assertEquals(4, Gutter.digitsFor(1_000))
        assertEquals(8, Gutter.digitsFor(36_000_000))
        assertEquals(19, Gutter.digitsFor(Long.MAX_VALUE))
    }

    @Test
    fun `until the line count is known, the gutter is wide enough for a line per byte`() {
        assertEquals(4, Gutter.digitsFor(lineCount = 2_001, length = 24_000))
        assertEquals(5, Gutter.digitsFor(lineCount = null, length = 24_000))
        assertEquals("a byte more than 9,999", 5, Gutter.digitsFor(lineCount = null, length = 9_999))
        assertEquals("a 2.2 GB file", 10, Gutter.digitsFor(lineCount = null, length = 2_362_232_012))
    }

    @Test
    fun `a number's digits are written at the end of the array`() {
        val chars = CharArray(20)
        val from = Gutter.format(1_234_567, chars)
        assertEquals("1234567", String(chars, from, chars.size - from))
        val zero = Gutter.format(0, chars)
        assertEquals("0", String(chars, zero, chars.size - zero))
        val largest = Gutter.format(Long.MAX_VALUE, chars)
        assertEquals(Long.MAX_VALUE.toString(), String(chars, largest, chars.size - largest))
    }
}
