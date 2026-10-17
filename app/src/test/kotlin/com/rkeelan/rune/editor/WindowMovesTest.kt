package com.rkeelan.rune.editor

import com.rkeelan.rune.editor.WindowMoves.Move
import org.junit.Assert.assertEquals
import org.junit.Test

/** When the keyboard's window moves: at once when the selection leaves it, and after 400 ms of quiet when it nears an edge. */
class WindowMovesTest {
    private val moves = WindowMoves()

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
    fun `the quiet period can be changed, down to none`() {
        assertEquals(Move.Now, WindowMoves(0).decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_000))
        assertEquals(Move.At(1_050), WindowMoves(50).decide(inWindow = true, nearEdge = true, lastCall = 1_000, now = 1_010))
    }
}
