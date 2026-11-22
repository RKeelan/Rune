package com.rkeelan.rune.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LineBreaksTest {
    private val text = "one\r\ntwo\nthree\r\n"

    @Test
    fun onlyTheIndexBetweenACrAndItsLfSplitsABreak() {
        assertEquals(listOf(4, 15), (0..text.length).filter { LineBreaks.splits(text, it) })
        assertFalse(LineBreaks.splits("a\rb", 2))
        assertFalse(LineBreaks.splits("\n", 0))
    }

    @Test
    fun aRangeThatWouldSplitABreakWidensToTakeItWhole() {
        assertEquals(3 to 9, LineBreaks.widened(text, 4, 9))
        assertEquals(0 to 5, LineBreaks.widened(text, 0, 4))
        assertEquals(3 to 5, LineBreaks.widened(text, 4, 5))
        assertEquals("either way round", 3 to 5, LineBreaks.widened(text, 5, 4))
        assertEquals("an empty range moves before the CR", 3 to 3, LineBreaks.widened(text, 4, 4))
        assertEquals(1 to 2, LineBreaks.widened(text, 1, 2))
    }

    @Test
    fun aStepIntoABreakGoesOnPastItFromBeforeAndBackBeforeItOtherwise() {
        assertEquals(5, LineBreaks.stepped(text, 4, 3))
        assertEquals(5, LineBreaks.stepped(text, 4, 0))
        assertEquals(3, LineBreaks.stepped(text, 4, 5))
        assertEquals(3, LineBreaks.stepped(text, 4, -1))
        assertEquals(6, LineBreaks.stepped(text, 6, 5))
    }

    @Test
    fun convertingGivesEveryBreakTheEndingAskedForAndMovesTheCursorWithIt() {
        assertEquals("a\r\nb\r\n" to 3, LineBreaks.converted("a\nb\n", "\r\n", 2))
        assertEquals("a\nb\n" to 2, LineBreaks.converted("a\r\nb\r\n", "\n", 3))
        assertEquals("mixed breaks all take it", "a\r\nb\r\nc" to 7, LineBreaks.converted("a\nb\r\nc", "\r\n"))
        assertEquals("a cursor between a CR and its LF goes before the break", "a\nb" to 1, LineBreaks.converted("a\r\nb", "\n", 2))
        assertEquals("a lone CR is not a break", "a\rb\r\n" to 0, LineBreaks.converted("a\rb\n", "\r\n", 0))
        assertEquals("text without a break is as it was", "abc" to 1, LineBreaks.converted("abc", "\r\n", 1))
    }

    @Test
    fun theKeyboardsWindowNeverStartsOrEndsBetweenACrAndItsLf() {
        val random = Random(3)
        repeat(2_000) {
            val bytes = buildString { repeat(random.nextInt(1, 60)) { append(listOf("a", "é", "\n", "\r\n", "\r\n")[random.nextInt(5)]) } }.toByteArray()
            val cursor = random.nextInt(bytes.size + 1).toLong()
            // The cursor itself is never between them.
            if (cursor in 1 until bytes.size && bytes[cursor.toInt()] == LineBreaks.LF && bytes[cursor.toInt() - 1] == LineBreaks.CR) return@repeat
            val span = ImeWindowPolicy(radius = random.nextInt(1, 20)).span(cursor, bytes.size.toLong()) { bytes[it.toInt()] }
            val start = span.first.toInt()
            val end = span.last.toInt() + 1
            val case = "${String(bytes).replace("\r", "\\r").replace("\n", "\\n")} cursor=$cursor window=$start until $end"
            assertTrue(case, cursor in start..end)
            assertFalse(case, start in 1 until bytes.size && bytes[start] == LineBreaks.LF && bytes[start - 1] == LineBreaks.CR)
            assertFalse(case, end in 1 until bytes.size && bytes[end] == LineBreaks.LF && bytes[end - 1] == LineBreaks.CR)
        }
    }
}
