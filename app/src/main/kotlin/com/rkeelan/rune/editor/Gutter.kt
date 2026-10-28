package com.rkeelan.rune.editor

/**
 * The arithmetic of the gutter that numbers the lines: how many digits wide it is, and the digits of a number, written without
 * allocating so that drawing a frame makes no garbage.
 */
object Gutter {
    /** The fewest digits the gutter is wide enough for, so that a short document's gutter need not widen as lines are added. */
    const val MIN_DIGITS = 3

    /** The digits needed to number [lines] lines, and at least [MIN_DIGITS]. */
    fun digitsFor(lines: Long): Int {
        var digits = 1
        var n = lines
        while (n >= 10) {
            n /= 10
            digits++
        }
        return maxOf(MIN_DIGITS, digits)
    }

    /**
     * The digits needed for a document of [length] bytes and [lineCount] lines, or, while that is not known, for the most lines
     * the document could have: one more than its bytes, were every byte a line break.
     */
    fun digitsFor(lineCount: Long?, length: Long): Int = digitsFor(lineCount ?: (length + 1))

    /** Writes the digits of [number], which is not negative, at the end of [chars], and returns the index of the first. */
    fun format(number: Long, chars: CharArray): Int {
        var n = number
        var i = chars.size
        do {
            chars[--i] = '0' + (n % 10).toInt()
            n /= 10
        } while (n > 0)
        return i
    }
}
