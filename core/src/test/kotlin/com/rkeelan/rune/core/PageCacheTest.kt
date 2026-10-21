package com.rkeelan.rune.core

import com.rkeelan.rune.core.highlight.MemorySource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.concurrent.thread

/**
 * A read of the page cache's source stuck in a provider that has stopped answering, which must hold up no other read and no
 * replacement of the source, and a source closed while reads of it are in flight, which closes once they return.
 */
class PageCacheTest {
    private val pageSize = 16
    private val bytes = ByteArray(pageSize * 4) { (it % 251).toByte() }

    private fun page(index: Int) = bytes.copyOfRange(index * pageSize, minOf(bytes.size, (index + 1) * pageSize))

    private fun stallingAt(page: Int) = StallingSource(bytes) { it == page.toLong() * pageSize }

    /** Reads [index] from [cache] on a thread of its own, which [StallingSource.answer] lets finish. */
    private fun readInBackground(cache: PageCache, index: Long): () -> Result<ByteArray> {
        var result: Result<ByteArray>? = null
        val reader = thread(isDaemon = true) { result = runCatching { cache.page(index) } }
        return {
            reader.join(5_000)
            check(!reader.isAlive) { "The read did not return" }
            result!!
        }
    }

    @Test
    fun `a read stuck in the source holds up neither hits nor other reads`() {
        val source = stallingAt(2)
        val cache = PageCache(source, pageSize)
        cache.page(0)
        val stuck = readInBackground(cache, 2)
        source.awaitStall()

        returnsAtOnce("a hit") { assertArrayEquals(page(0), cache.page(0)) }
        returnsAtOnce("a miss") { assertArrayEquals(page(1), cache.page(1)) }
        returnsAtOnce("a read around the cache") {
            val dst = ByteArray(pageSize)
            cache.readThrough(3L * pageSize, dst, 0, pageSize)
            assertArrayEquals(page(3), dst)
        }

        source.answer()
        assertArrayEquals(page(2), stuck().getOrThrow())
    }

    @Test
    fun `replacing the source waits for no read of it, and the old source closes once its last read returns`() {
        val old = stallingAt(1)
        val leftOpen = Collections.synchronizedList(ArrayList<Int>())
        val cache = PageCache(ClosesWhenIdle(old) { leftOpen += it }, pageSize)
        val stuck = readInBackground(cache, 1)
        old.awaitStall()

        // The replacement holds the same bytes, as a copy of the file, or the source a save leaves, does.
        returnsAtOnce("replacing the source") { cache.replaceSource(MemorySource(bytes)) }
        eventually("the old source to be left open") { leftOpen.toList() == listOf(1) }
        assertFalse(old.closed)
        val readsOfOld = old.reads.get()
        assertArrayEquals(page(2), cache.page(2))
        assertEquals("the replacement serves later reads", readsOfOld, old.reads.get())

        old.answer()
        assertArrayEquals("a read across the swap returns the same bytes", page(1), stuck().getOrThrow())
        eventually("the old source to close") { old.closed }
    }

    @Test
    fun `a read that fails on a replaced source is read again from its replacement, which holds the same bytes`() {
        val old = stallingAt(1)
        val cache = PageCache(old, pageSize)
        val stuck = readInBackground(cache, 1)
        old.awaitStall()
        returnsAtOnce("replacing the source") { cache.replaceSource(MemorySource(bytes)) }

        old.failOnAnswer = true
        old.answer()
        assertArrayEquals(page(1), stuck().getOrThrow())
    }

    @Test
    fun `a read that fails on the source the cache still reads is not read again`() {
        val source = stallingAt(1)
        val cache = PageCache(source, pageSize)
        val stuck = readInBackground(cache, 1)
        source.awaitStall()

        source.failOnAnswer = true
        source.answer()
        assertTrue(stuck().exceptionOrNull() is SourceChangedException)
        assertEquals(1, source.reads.get())
    }

    @Test
    fun `a source closed with no read in flight closes at once`() {
        val base = stallingAt(-1)
        val leftOpen = ArrayList<Int>()
        ClosesWhenIdle(base) { leftOpen += it }.close()
        assertTrue(base.closed)
        assertEquals(emptyList<Int>(), leftOpen)
    }

    @Test
    fun `a source closed with a read in flight is left open, says so, and closes once the read returns`() {
        val base = stallingAt(0)
        val leftOpen = Collections.synchronizedList(ArrayList<Int>())
        val source = ClosesWhenIdle(base) { leftOpen += it }
        var result: Result<Int>? = null
        val reader = thread(isDaemon = true) { result = runCatching { source.read(0, ByteArray(pageSize), 0, pageSize) } }
        base.awaitStall()

        returnsAtOnce("closing") { source.close() }
        assertEquals(listOf(1), leftOpen.toList())
        assertFalse(base.closed)
        assertThrows("a read begun after the close", SourceChangedException::class.java) { source.read(pageSize.toLong(), ByteArray(1), 0, 1) }

        base.answer()
        reader.join(5_000)
        assertEquals(pageSize, result!!.getOrThrow())
        eventually("the source to close") { base.closed }
    }
}
