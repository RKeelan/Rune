package com.rkeelan.rune.core

/** Lines [aStart, aEnd) of one side that the other replaces with its lines [bStart, bEnd). Either run may be empty, but not both. */
internal data class Hunk(val aStart: Int, val aEnd: Int, val bStart: Int, val bEnd: Int)

/** Thrown when whoever asked for a merge gives up on it, as Cancel does. */
class MergeCancelledException : RuntimeException("The merge was cancelled", null, false, false)

/**
 * A minimal line diff by Myers' O(ND) algorithm, in linear space, over lines given as hashes, so that a file's lines are never held
 * as strings. It is a port of the line diff in Rift (`client/src/diff.ts`).
 *
 * Myers costs O((N + M) * D) for D lines inserted and deleted, so capping D caps the work however long the files are. Ordinary
 * editing makes a D in the tens; the cap trips only on a rewrite, where there is nothing to merge into.
 */
internal object LineDiff {
    const val MAX_EDIT_DISTANCE = 1000

    private class Search(val forward: IntArray, val reverse: IntArray, val offset: Int, val budget: Int, val cancelled: () -> Boolean)

    private class Snake(val xStart: Int, val yStart: Int, val xEnd: Int, val yEnd: Int)

    /** Builds hunks from the runs of equal, deleted, and inserted lines that the diff finds, in order. */
    private class Hunks {
        val found = ArrayList<Hunk>()
        private var a = 0
        private var b = 0
        private var startA = -1
        private var startB = -1

        fun equal(count: Int) {
            if (count == 0) return
            close()
            a += count
            b += count
        }

        fun delete(count: Int) {
            if (count == 0) return
            open()
            a += count
        }

        fun insert(count: Int) {
            if (count == 0) return
            open()
            b += count
        }

        private fun open() {
            if (startA < 0) {
                startA = a
                startB = b
            }
        }

        fun close() {
            if (startA < 0) return
            found += Hunk(startA, a, startB, b)
            startA = -1
        }
    }

    /**
     * The hunks that turn the first [aCount] lines of [a] into the first [bCount] of [b], in order, or null if the two differ by more
     * than [budget] lines inserted and deleted. Throws [MergeCancelledException] once [cancelled] says so.
     */
    fun diff(a: LongArray, aCount: Int, b: LongArray, bCount: Int, cancelled: () -> Boolean = { false }, budget: Int = MAX_EDIT_DISTANCE): List<Hunk>? {
        val limit = minOf(budget.toLong(), (aCount.toLong() + bCount + 1) / 2).toInt()
        // Diagonals run from -limit to +limit, with a slot of headroom at each end for the neighbour lookups.
        val search = Search(IntArray(2 * limit + 3), IntArray(2 * limit + 3), limit + 1, limit, cancelled)
        val hunks = Hunks()
        if (!diffRange(a, 0, aCount, b, 0, bCount, search, hunks)) return null
        hunks.close()
        return hunks.found
    }

    /**
     * Finds the middle snake of an optimal edit path through `a[aStart, aStop)` and `b[bStart, bStop)`, per section 4b of Myers
     * 1986: a forward and a reverse search run in lockstep until their furthest-reaching paths overlap. The overlap sits on a
     * diagonal run that every optimal path crosses, so the two sides of it can be solved independently. Each search keeps only its
     * furthest-reaching endpoint per diagonal, which holds memory to O(N + M). Returns null when the search runs past the budget.
     */
    private fun findMiddleSnake(a: LongArray, aStart: Int, aStop: Int, b: LongArray, bStart: Int, bStop: Int, search: Search): Snake? {
        val forward = search.forward
        val reverse = search.reverse
        val offset = search.offset
        val rows = aStop - aStart
        val columns = bStop - bStart
        val delta = rows - columns
        val deltaIsOdd = (delta and 1) != 0
        val maxDistance = minOf(((rows.toLong() + columns + 1) / 2).toInt(), search.budget)

        forward[offset + 1] = 0
        reverse[offset + 1] = 0

        for (distance in 0..maxDistance) {
            if (search.cancelled()) throw MergeCancelledException()
            var k = -distance
            while (k <= distance) {
                // Extend whichever neighbouring diagonal reaches further: down from k + 1 (an insertion) or right from k - 1 (a
                // deletion).
                var x =
                    if (k == -distance || (k != distance && forward[offset + k - 1] < forward[offset + k + 1])) {
                        forward[offset + k + 1]
                    } else {
                        forward[offset + k - 1] + 1
                    }
                var y = x - k
                val snakeX = x
                val snakeY = y
                while (x < rows && y < columns && a[aStart + x] == b[bStart + y]) {
                    x++
                    y++
                }
                forward[offset + k] = x
                // The reverse search has covered only the diagonals within distance - 1 of delta.
                if (deltaIsOdd && k - delta >= 1 - distance && k - delta <= distance - 1 && x + reverse[offset + delta - k] >= rows) {
                    return Snake(snakeX, snakeY, x, y)
                }
                k += 2
            }

            k = -distance
            while (k <= distance) {
                var x =
                    if (k == -distance || (k != distance && reverse[offset + k - 1] < reverse[offset + k + 1])) {
                        reverse[offset + k + 1]
                    } else {
                        reverse[offset + k - 1] + 1
                    }
                var y = x - k
                val snakeX = x
                val snakeY = y
                while (x < rows && y < columns && a[aStop - x - 1] == b[bStop - y - 1]) {
                    x++
                    y++
                }
                reverse[offset + k] = x
                if (!deltaIsOdd && k - delta >= -distance && k - delta <= distance && x + forward[offset + delta - k] >= rows) {
                    // The reverse search counts from the far end, so its coordinates are flipped back.
                    return Snake(rows - x, columns - y, rows - snakeX, columns - snakeY)
                }
                k += 2
            }
        }
        return null
    }

    /**
     * Adds the hunks for `a[aStart, aStop)` against `b[bStart, bStop)` to [hunks], splitting the range at its middle snake and
     * recursing on each side. Returns false when the search exceeds its budget.
     */
    private fun diffRange(a: LongArray, aStart: Int, aStop: Int, b: LongArray, bStart: Int, bStop: Int, search: Search, hunks: Hunks): Boolean {
        // Peeling the shared head and tail costs a linear scan, and shrinks the region the O(ND) search has to cover.
        var aHead = aStart
        var bHead = bStart
        while (aHead < aStop && bHead < bStop && a[aHead] == b[bHead]) {
            aHead++
            bHead++
        }
        hunks.equal(aHead - aStart)

        var tail = 0
        while (aStop - tail > aHead && bStop - tail > bHead && a[aStop - tail - 1] == b[bStop - tail - 1]) tail++
        val aMiddleStop = aStop - tail
        val bMiddleStop = bStop - tail

        when {
            aHead == aMiddleStop -> hunks.insert(bMiddleStop - bHead)

            bHead == bMiddleStop -> hunks.delete(aMiddleStop - aHead)

            else -> {
                val snake = findMiddleSnake(a, aHead, aMiddleStop, b, bHead, bMiddleStop, search) ?: return false
                if (!diffRange(a, aHead, aHead + snake.xStart, b, bHead, bHead + snake.yStart, search, hunks)) return false
                hunks.equal(snake.xEnd - snake.xStart)
                if (!diffRange(a, aHead + snake.xEnd, aMiddleStop, b, bHead + snake.yEnd, bMiddleStop, search, hunks)) return false
            }
        }
        hunks.equal(tail)
        return true
    }
}
