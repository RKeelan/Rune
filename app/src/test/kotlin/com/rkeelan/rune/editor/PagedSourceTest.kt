package com.rkeelan.rune.editor

import com.rkeelan.rune.MemorySource
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.SourceChangedException
import com.rkeelan.rune.core.readFully
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Pages read in the background while the editor draws, and read at once otherwise. */
class PagedSourceTest {
    private val bytes = ByteArray(10 * PAGE) { (it % 251).toByte() }

    /** Reads queued by the source, run when the test says. */
    private val queued = ArrayList<Runnable>()
    private var arrivals = 0
    private val failures = ArrayList<IOException>()

    private fun source(base: ByteSource = MemorySource(bytes)) =
        PagedSource(base, { queued += it }, onArrived = { arrivals++ }, onFailed = { failures += it }, pageSize = PAGE, maxPages = 4)

    private fun runQueued() {
        while (queued.isNotEmpty()) queued.removeAt(0).run()
    }

    @Test
    fun `outside drawing, a page not yet read is read at once`() {
        val source = source()
        val dst = ByteArray(10)
        assertEquals(10, source.read(PAGE * 3L + 5, dst, 0, 10))
        assertArrayEquals(bytes.copyOfRange(PAGE * 3 + 5, PAGE * 3 + 15), dst)
        assertTrue(source.isResident(3))
        assertTrue("nothing is asked for in the background", queued.isEmpty())
    }

    @Test
    fun `while drawing, a page not yet read is asked for and the read gives up`() {
        val source = source()
        assertThrows(PageNotReadyException::class.java) { source.whileDrawing { source.read(PAGE * 2L, ByteArray(1), 0, 1) } }
        assertEquals("one read, however often it is asked for", 1, queued.size)
        assertThrows(PageNotReadyException::class.java) { source.whileDrawing { source.read(PAGE * 2L, ByteArray(1), 0, 1) } }
        assertEquals(1, queued.size)

        runQueued()
        assertEquals(1, arrivals)
        val dst = ByteArray(1)
        source.whileDrawing { source.read(PAGE * 2L, dst, 0, 1) }
        assertEquals(bytes[PAGE * 2], dst[0])
    }

    @Test
    fun `a page read while drawing asks for the pages either side`() {
        val source = source()
        source.load(PAGE * 5L)
        source.whileDrawing { source.read(PAGE * 5L, ByteArray(1), 0, 1) }
        runQueued()
        assertTrue(source.isResident(4))
        assertTrue(source.isResident(6))
        assertFalse(source.isResident(7))
    }

    @Test
    fun `while scanning, a page not yet read is read at once and not kept, and a page kept is still used`() {
        val source = source()
        source.load(PAGE * 2L)
        val dst = ByteArray(3 * PAGE)
        PagedSource.whileScanning { readFully(source, 0, dst, 0, dst.size) }
        assertArrayEquals(bytes.copyOfRange(0, 3 * PAGE), dst)
        assertFalse(source.isResident(0))
        assertFalse(source.isResident(1))
        assertTrue(source.isResident(2))
        source.read(0, ByteArray(1), 0, 1)
        assertTrue("outside a scan, pages are kept again", source.isResident(0))
    }

    @Test
    fun `a read ends at the page's end`() {
        val source = source()
        source.load(0)
        assertEquals(6, source.read(PAGE - 6L, ByteArray(100), 0, 100))
        assertEquals(-1, source.read(bytes.size.toLong(), ByteArray(1), 0, 1))
    }

    @Test
    fun `only the most recently used pages are kept`() {
        val source = source()
        for (page in 0L until 6) source.load(page * PAGE)
        assertFalse(source.isResident(0))
        assertFalse(source.isResident(1))
        assertTrue(source.isResident(5))
    }

    @Test
    fun `a failed read stops all reading, once, and pages already read can still be read`() {
        // A file truncated to three pages after it was opened at ten.
        val truncated =
            object : ByteSource {
                override val size = bytes.size.toLong()

                override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int = if (position >=
                    3 * PAGE
                ) {
                    -1
                } else {
                    MemorySource(bytes).read(position, dst, offset, length)
                }

                override fun close() = Unit
            }
        val source = source(truncated)
        source.load(0)
        assertThrows(SourceChangedException::class.java) { source.load(PAGE * 4L) }
        assertTrue(source.stopped)
        assertEquals(1, failures.size)

        assertThrows("a page that could be read is not read once reading has stopped", SourceChangedException::class.java) { source.load(PAGE * 1L) }
        assertEquals(1, failures.size)
        source.read(0, ByteArray(1), 0, 1)

        assertThrows(PageNotReadyException::class.java) { source.whileDrawing { source.read(PAGE * 2L, ByteArray(1), 0, 1) } }
        assertTrue("nothing more is asked for", queued.isEmpty())
    }

    @Test
    fun `stopping, as for a change found by its stamp, stops reading too`() {
        val source = source()
        source.stop()
        assertThrows(SourceChangedException::class.java) { source.load(0) }
    }

    private companion object {
        const val PAGE = 1024
    }
}
