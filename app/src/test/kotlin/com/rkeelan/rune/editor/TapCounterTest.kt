package com.rkeelan.rune.editor

import org.junit.Assert.assertEquals
import org.junit.Test

/** Counting taps in a row by the time between them and the distance between where they came down. */
class TapCounterTest {
    private val counter = TapCounter(timeoutMillis = 300, slop = 100f)

    private fun tap(x: Float, y: Float, down: Long, up: Long = down + 50): Int {
        counter.down(x, y, down)
        return counter.tap(up)
    }

    @Test
    fun `taps close in time and place count up to three`() {
        assertEquals(1, tap(10f, 10f, 1_000))
        assertEquals(2, tap(12f, 14f, 1_200))
        assertEquals(3, tap(8f, 9f, 1_400))
    }

    @Test
    fun `the timeout runs from one tap's lift to the next tap's touch`() {
        assertEquals(1, tap(10f, 10f, 1_000, up = 1_050))
        assertEquals("exactly the timeout continues the run", 2, tap(10f, 10f, 1_350, up = 1_400))
        assertEquals("just past it starts a new one", 1, tap(10f, 10f, 1_701))
    }

    @Test
    fun `a tap after the timeout starts again at one`() {
        assertEquals(1, tap(10f, 10f, 1_000))
        assertEquals(2, tap(10f, 10f, 1_200))
        assertEquals(1, tap(10f, 10f, 2_000))
        assertEquals(2, tap(10f, 10f, 2_100))
    }

    @Test
    fun `a tap beyond the slop from the last one starts again at one`() {
        assertEquals(1, tap(10f, 10f, 1_000))
        assertEquals("within 100 px", 2, tap(70f, 90f, 1_200))
        assertEquals("101 px from the tap before", 1, tap(70f, 191f, 1_400))
    }

    @Test
    fun `a fourth tap in a row counts as a third`() {
        assertEquals(1, tap(10f, 10f, 1_000))
        assertEquals(2, tap(10f, 10f, 1_200))
        assertEquals(3, tap(10f, 10f, 1_400))
        assertEquals(3, tap(10f, 10f, 1_600))
        assertEquals("and after the timeout, a first", 1, tap(10f, 10f, 2_500))
    }

    @Test
    fun `a touch that was not a tap ends the run`() {
        assertEquals(1, tap(10f, 10f, 1_000))
        counter.down(10f, 10f, 1_100)
        counter.cancel()
        assertEquals(1, tap(10f, 10f, 1_200))
    }

    @Test
    fun `a touch says as it comes down how many taps in a row it would make`() {
        assertEquals(1, counter.down(10f, 10f, 1_000))
        counter.tap(1_050)
        assertEquals(2, counter.down(10f, 10f, 1_200))
        counter.tap(1_250)
        assertEquals(3, counter.down(10f, 10f, 1_400))
    }

    @Test
    fun `the first tap ever is a first, whenever it comes`() {
        assertEquals(1, tap(0f, 0f, 0))
    }
}
