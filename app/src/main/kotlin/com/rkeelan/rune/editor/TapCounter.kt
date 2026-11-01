package com.rkeelan.rune.editor

/**
 * Counts taps in a row, so that the editor can tell a double tap from a single one and a triple tap from a double, which
 * `GestureDetector` cannot. A tap continues a run if its finger comes down within [timeoutMillis] of the last tap's finger lifting,
 * and within [slop] pixels of where the last tap's finger came down; `ViewConfiguration`'s double-tap timeout and double-tap slop
 * are the usual values. A run counts up to [MAX] and stays there, so that a fourth tap in a row is a third again rather than a
 * first, which would drop the line a third tap selected.
 */
class TapCounter(private val timeoutMillis: Long, private val slop: Float) {
    private var count = 0
    private var lastX = 0f
    private var lastY = 0f
    private var lastUp = 0L

    private var downX = 0f
    private var downY = 0f
    private var downCount = 0

    /**
     * A finger has come down at [x], [y] at [time], in milliseconds, which may start a tap. Returns how many taps in a row it makes
     * if it lifts as a tap, so that a second tap can be acted on as it comes down.
     */
    fun down(x: Float, y: Float, time: Long): Int {
        val dx = x - lastX
        val dy = y - lastY
        val continues = count > 0 && time - lastUp in 0..timeoutMillis && dx * dx + dy * dy <= slop * slop
        downCount = if (continues) minOf(count + 1, MAX) else 1
        downX = x
        downY = y
        return downCount
    }

    /** The finger that last came down has lifted at [time], making a tap. Returns how many taps in a row it makes, 1 to [MAX]. */
    fun tap(time: Long): Int {
        count = maxOf(1, downCount)
        lastX = downX
        lastY = downY
        lastUp = time
        return count
    }

    /** The touch since the finger last came down was not a tap, such as a scroll or a long press, which ends the run. */
    fun cancel() {
        count = 0
        downCount = 0
    }

    companion object {
        /** The most taps a run counts: three, which select a line. */
        const val MAX = 3
    }
}
