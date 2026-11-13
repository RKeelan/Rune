package com.rkeelan.rune.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/** The line diff, ported from Rift's: minimal hunks, both empty sides, the budget, and cancelling. */
class LineDiffTest {
    private fun lines(text: String): LongArray = text.map { it.code.toLong() }.toLongArray()

    private fun diff(a: String, b: String, budget: Int = LineDiff.MAX_EDIT_DISTANCE): List<Hunk>? =
        LineDiff.diff(lines(a), a.length, lines(b), b.length, budget = budget)

    /** [a] with each of [hunks] replaced by the lines of [b] it names. */
    private fun apply(a: String, b: String, hunks: List<Hunk>): String {
        val out = StringBuilder()
        var at = 0
        for (h in hunks) {
            out.append(a, at, h.aStart).append(b, h.bStart, h.bEnd)
            at = h.aEnd
        }
        return out.append(a, at, a.length).toString()
    }

    /** How many lines [hunks] insert and delete. */
    private fun distance(hunks: List<Hunk>) = hunks.sumOf { (it.aEnd - it.aStart) + (it.bEnd - it.bStart) }

    @Test
    fun `reports no hunks for identical input`() {
        assertEquals(emptyList<Hunk>(), diff("abc", "abc"))
        assertEquals(emptyList<Hunk>(), diff("", ""))
    }

    @Test
    fun `handles an empty side in each direction`() {
        assertEquals(listOf(Hunk(0, 0, 0, 3)), diff("", "abc"))
        assertEquals(listOf(Hunk(0, 3, 0, 0)), diff("abc", ""))
    }

    @Test
    fun `places an insertion between the lines that surround it`() {
        assertEquals(listOf(Hunk(1, 1, 1, 2)), diff("ac", "abc"))
    }

    @Test
    fun `pairs a replacement as one hunk`() {
        assertEquals(listOf(Hunk(1, 2, 1, 2)), diff("abc", "axc"))
    }

    @Test
    fun `diffs two edits separated by a long unchanged span`() {
        val middle = "m".repeat(5000)
        assertEquals(listOf(Hunk(0, 1, 0, 1), Hunk(5001, 5002, 5001, 5002)), diff("a${middle}z", "b${middle}y"))
    }

    @Test
    fun `returns null once the edits exceed the budget`() {
        assertNull(diff("abcdefgh", "ijklmnop", budget = 3))
    }

    @Test
    fun `produces a minimal diff that rebuilds the other side`() {
        val random = Random(7)
        repeat(300) {
            val a = String(CharArray(random.nextInt(0, 40)) { "abcd"[random.nextInt(4)] })
            val b = String(CharArray(random.nextInt(0, 40)) { "abcd"[random.nextInt(4)] })
            val hunks = diff(a, b)!!
            assertEquals(b, apply(a, b, hunks))
            // Minimal: as many lines inserted and deleted as the longest common subsequence leaves.
            assertEquals(a.length + b.length - 2 * lcs(a, b), distance(hunks))
        }
    }

    @Test(expected = MergeCancelledException::class)
    fun `stops once cancelled`() {
        LineDiff.diff(lines("abcdef"), 6, lines("fedcba"), 6, cancelled = { true })
    }

    private fun lcs(a: String, b: String): Int {
        val table = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                table[i][j] = if (a[i] == b[j]) table[i + 1][j + 1] + 1 else maxOf(table[i + 1][j], table[i][j + 1])
            }
        }
        return table[0][0]
    }
}
