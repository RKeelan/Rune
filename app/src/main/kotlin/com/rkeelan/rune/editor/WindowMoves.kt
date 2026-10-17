package com.rkeelan.rune.editor

/**
 * When to move the keyboard's window of the document (see the design's "The keyboard window"). The window moves at once when the
 * selection has left it, since the keyboard can then neither see nor edit the text at the cursor. When the selection is only near
 * an edge, the window moves once the keyboard has made no call for [quietMillis], because moving it restarts input, which drops
 * any call the keyboard has in flight: Gboard corrects a word in separate calls, and a restart between them would split it.
 */
class WindowMoves(val quietMillis: Long = DEFAULT_QUIET_MILLIS) {
    sealed interface Move {
        /** The window stays where it is. */
        data object None : Move

        data object Now : Move

        /** Move at [time], on the clock the keyboard's calls were timed on, unless another call comes first. */
        data class At(val time: Long) : Move
    }

    /**
     * What to do with the window, given whether the selection is [inWindow] at all, whether it is [nearEdge] (within the margin of
     * an edge that is not an end of the document), and when the keyboard last called, [lastCall], at [now].
     */
    fun decide(inWindow: Boolean, nearEdge: Boolean, lastCall: Long, now: Long): Move = when {
        !inWindow -> Move.Now
        !nearEdge -> Move.None
        now - lastCall >= quietMillis -> Move.Now
        else -> Move.At(lastCall + quietMillis)
    }

    companion object {
        const val DEFAULT_QUIET_MILLIS = 400L
    }
}
