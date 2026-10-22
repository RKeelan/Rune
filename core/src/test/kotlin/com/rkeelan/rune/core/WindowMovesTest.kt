package com.rkeelan.rune.core

import com.rkeelan.rune.core.ImeWindowPolicy.Move
import org.junit.Assert.assertEquals
import org.junit.Test

/** When the keyboard's window moves: at once when the selection leaves it, and after 400 ms of quiet when it nears an edge. */
class WindowMovesTest {
    private val moves = ImeWindowPolicy()

    @Test
    fun `a selection well inside the window leaves it where it is`() {
        assertEquals(Move.None, moves.decide(inWindow = true, nearEdge = false, lastCall = 1_000, now = 1_000))
        assertEquals(Move.None, moves.decide(inWindow = true, nearEdge = false, lastCall = 1_000, now = 9_000))
    }

    @Test
    fun `a selection outside the window moves it at once, however recently the keyboard called`() {
        assertEquals(Move.Now, moves.decide(inWindow = false, nearEdge = false, lastCall = 1_000, now = 1_000))
        assertEquals(Move.Now, moves.decide(inWindow = false, nearEdge = true, lastCall = 1_000, now = 1_001))
    }

    @Test
    fun `a selection near an edge moves the window 400 ms after the keyboard's last call`() {
        assertEquals(Move.At(1_400), moves.decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_000))
        assertEquals(Move.At(1_400), moves.decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_399))
        assertEquals(Move.Now, moves.decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_400))
        assertEquals(Move.Now, moves.decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_401))
    }

    @Test
    fun `each call from the keyboard puts the move off again`() {
        // An autocorrection arrives as deleteSurroundingText, commitCorrection, and commitText in separate calls; the window must
        // not move between them.
        assertEquals(Move.At(1_400), moves.decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_000))
        assertEquals(Move.At(1_650), moves.decide(inWindow = true, nearEdge = true, lastCall = 1_250, now = 1_400))
        assertEquals(Move.Now, moves.decide(inWindow = true, nearEdge = true, lastCall = 1_250, now = 1_650))
    }

    @Test
    fun `a call a millisecond before the move puts it off by the whole quiet period`() {
        assertEquals(Move.At(1_799), moves.decide(inWindow = true, nearEdge = true, lastCall = 1_399, now = 1_400))
        assertEquals(Move.At(1_799), moves.decide(inWindow = true, nearEdge = true, lastCall = 1_399, now = 1_798))
        assertEquals(Move.Now, moves.decide(inWindow = true, nearEdge = true, lastCall = 1_399, now = 1_799))
    }

    @Test
    fun `a selection that leaves the edge during the wait leaves the window where it is`() {
        assertEquals(Move.At(1_400), moves.decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_000))
        assertEquals(Move.None, moves.decide(inWindow = true, nearEdge = false, lastCall = 1_000, now = 1_200))
        assertEquals(Move.None, moves.decide(inWindow = true, nearEdge = false, lastCall = 1_000, now = 1_400))
    }

    @Test
    fun `a selection that leaves the window during the wait moves it at once`() {
        assertEquals(Move.At(1_400), moves.decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_000))
        assertEquals(Move.Now, moves.decide(inWindow = false, nearEdge = false, lastCall = 1_000, now = 1_200))
    }

    @Test
    fun `a selection brought near an edge long after the keyboard last called moves the window at once`() {
        // A tap moves the cursor without a call from the keyboard, which may not have called at all.
        assertEquals(Move.Now, moves.decide(inWindow = true, nearEdge = true, lastCall = 0, now = 60_000))
        assertEquals(Move.Now, moves.decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 9_000))
    }

    @Test
    fun `the quiet period can be changed, down to none`() {
        assertEquals(Move.Now, ImeWindowPolicy(quietMillis = 0).decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_000))
        assertEquals(Move.At(1_050), ImeWindowPolicy(quietMillis = 50).decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_010))
    }
}
