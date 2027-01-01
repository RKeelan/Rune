package com.rkeelan.rune.core

import com.rkeelan.rune.core.highlight.MemorySource
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The pages a document keeps: read in the background while the editor draws, and at once otherwise, never by reads that pass
 * over the whole file, and shared by all the document's originals, the least recently used evicted first.
 */
class PagePoolTest {
    private val bytes = ByteArray(10 * PAGE) { (it % 251).toByte() }

    /** Reads queued by the pool, run when the test says. */
    private val queued = ArrayList<Runnable>()
    private var arrivals = 0
    private val failures = ArrayList<IOException>()
    private val pool = PagePool(PAGE, maxPages = 4, reader = { queued += it }, onArrived = { arrivals++ }, onFailed = { _, e -> failures += e })

    private val root: Path = Files.createTempDirectory("page-pool-test")
    private val documents = ArrayList<Document>()

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private fun runQueued() {
        while (queued.isNotEmpty()) queued.removeAt(0).run()
    }

    private fun drawing(cache: PageCache, page: Long) = PageCache.whileDrawing { cache.byteAt(page * PAGE) }

    @Test
    fun `outside drawing, a page not kept is read at once, and kept`() {
        val cache = PageCache(MemorySource(bytes), pool)
        val dst = ByteArray(10)
        cache.read(PAGE * 3L + 5, dst, 0, 10)
        assertArrayEquals(bytes.copyOfRange(PAGE * 3 + 5, PAGE * 3 + 15), dst)
        assertTrue(cache.isKept(3))
        assertTrue("nothing is asked for in the background", queued.isEmpty())
    }

    @Test
    fun `while drawing, a page not kept is asked for, with the pages either side, and the read gives up`() {
        val cache = PageCache(MemorySource(bytes), pool)
        assertThrows(PageNotReadyException::class.java) { drawing(cache, 2) }
        assertEquals("the page and the pages either side", 3, queued.size)
        assertThrows(PageNotReadyException::class.java) { drawing(cache, 2) }
        assertEquals("one read each, however often they are asked for", 3, queued.size)

        runQueued()
        assertEquals(3, arrivals)
        assertEquals(bytes[PAGE * 2], drawing(cache, 2))
        assertTrue(cache.isKept(1))
        assertTrue(cache.isKept(3))
    }

    @Test
    fun `a page drawn for the first time asks for the pages either side`() {
        val cache = PageCache(MemorySource(bytes), pool)
        cache.load(5)
        drawing(cache, 5)
        runQueued()
        assertTrue(cache.isKept(4))
        assertTrue(cache.isKept(6))
        assertFalse(cache.isKept(7))
        drawing(cache, 5)
        assertTrue("a page already drawn asks for nothing more", queued.isEmpty())
    }

    @Test
    fun `a read around the pool keeps nothing, and uses no page kept`() {
        var reads = 0
        val counting =
            object : ByteSource by MemorySource(bytes) {
                override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
                    reads++
                    return MemorySource(bytes).read(position, dst, offset, length)
                }
            }
        val cache = PageCache(counting, pool)
        cache.load(2)
        val before = reads
        val dst = ByteArray(3 * PAGE)
        cache.readThrough(0, dst, 0, dst.size)
        assertArrayEquals(bytes.copyOfRange(0, 3 * PAGE), dst)
        assertTrue(reads > before)
        assertFalse(cache.isKept(0))
        assertFalse(cache.isKept(1))
        assertTrue(cache.isKept(2))
    }

    @Test
    fun `only the most recently used pages are kept`() {
        val cache = PageCache(MemorySource(bytes), pool)
        for (page in 0L until 6) cache.load(page)
        assertFalse(cache.isKept(0))
        assertFalse(cache.isKept(1))
        assertTrue(cache.isKept(5))
    }

    @Test
    fun `a document's originals share the pool, so the pages of one evict those of another`() {
        val older = PageCache(MemorySource(bytes), pool)
        val newer = PageCache(MemorySource(bytes), pool)
        older.load(0)
        older.load(1)
        for (page in 0L until 3) newer.load(page)
        assertFalse(older.isKept(0))
        assertTrue(older.isKept(1))
        assertEquals(4, pool.residentPages)
    }

    @Test
    fun `a failed read stops all reading, once, and pages already read can still be read`() {
        // A file truncated to three pages after it was opened at ten.
        val truncated =
            object : ByteSource by MemorySource(bytes) {
                override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int =
                    if (position >= 3 * PAGE) -1 else MemorySource(bytes).read(position, dst, offset, length)
            }
        val cache = PageCache(truncated, pool)
        cache.load(0)
        assertThrows(SourceChangedException::class.java) { cache.load(4) }
        assertTrue(cache.stopped)
        assertEquals(1, failures.size)

        assertThrows("a page that could be read is not read once reading has stopped", SourceChangedException::class.java) { cache.load(1) }
        assertEquals(1, failures.size)
        cache.read(0, ByteArray(1), 0, 1)

        assertThrows(PageNotReadyException::class.java) { drawing(cache, 2) }
        assertTrue("nothing more is asked for", queued.isEmpty())
    }

    @Test
    fun `stopping, as for a change found by its stamp, stops reading too`() {
        val cache = PageCache(MemorySource(bytes), pool)
        cache.stop()
        assertThrows(SourceChangedException::class.java) { cache.load(0) }
    }

    @Test
    fun `a closed pool reads nothing more that was asked for`() {
        val cache = PageCache(MemorySource(bytes), pool)
        assertThrows(PageNotReadyException::class.java) { drawing(cache, 2) }
        pool.close()
        runQueued()
        assertFalse(cache.isKept(2))
        assertEquals(0, arrivals)
    }

    @Test
    fun `drawing a version from before a save reads its archive in the background`() {
        val file = root.resolve("user.txt")
        val initial = "abcdefghij".map { it.toString().repeat(PAGE) }.joinToString("")
        Files.write(file, initial.toByteArray())
        val journal = Journal.create(root.resolve("journal"), OriginalIdentity("user.txt", initial.length.toLong(), null), pool)
        val document = Document(Buffers(OriginalBuffer(PageCache(FileChannelByteSource.open(file), pool))), journal = journal)
        documents.add(document)
        // A replacement, whose bytes the save moves to the archive.
        document.replace(4L * PAGE, PAGE.toLong(), "x".toByteArray(), 4L * PAGE)
        val save = document.beginSave()
        assertTrue(save.write())
        document.finishSave(save)
        document.undo(0)
        // Evicts every page the edit and the save kept, from the pool of four.
        val other = PageCache(MemorySource(bytes), pool)
        for (page in 0L until 4) other.load(page)

        assertThrows(PageNotReadyException::class.java) { PageCache.whileDrawing { document.tree.byteAt(4L * PAGE) } }
        runQueued()
        assertEquals('e'.code.toByte(), PageCache.whileDrawing { document.tree.byteAt(4L * PAGE) })
    }

    private companion object {
        const val PAGE = 1024
    }
}
