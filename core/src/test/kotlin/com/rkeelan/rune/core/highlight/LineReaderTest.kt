package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PieceTree
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class LineReaderTest {
    /** A source that counts the bytes read from it. */
    private class CountingSource(private val memory: MemorySource) : ByteSource by memory {
        var read = 0L

        override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
            val n = memory.read(position, dst, offset, length)
            if (n > 0) read += n
            return n
        }
    }

    /** Lines of up to [maxLength] bytes, about [size] bytes in all. */
    private fun lines(size: Int, maxLength: Int): String {
        val random = Random(7)
        return buildString {
            while (length < size) append("é".repeat(random.nextInt(maxLength / 2))).append('\n')
        }
    }

    /** Every line of [text] as the reader gives it, reading around the page cache, and the bytes read from the source. */
    private fun readAll(text: String): Pair<List<String>, Long> {
        val source = CountingSource(MemorySource(text.toByteArray()))
        val tree = PieceTree(Buffers(OriginalBuffer(PageCache(source))))
        val reader = LineReader()
        reader.begin(tree, cached = false)
        val lines = ArrayList<String>()
        var start = 0L
        while (true) {
            reader.line(start)
            lines.add(String(reader.bytes, reader.from, reader.to - reader.from, Charsets.UTF_8))
            if (reader.last) break
            start = reader.next
        }
        return lines to source.read
    }

    @Test
    fun readingEveryLineReadsEachByteOnce() {
        val text = lines(2_000_000, 40_000)
        val (lines, read) = readAll(text)
        assertEquals(text.split('\n'), lines)
        assertEquals(text.toByteArray().size.toLong(), read)
    }

    @Test
    fun aLongLineIsReadOnlyAsFarAsItIsLexed() {
        val long = "x".repeat(SpanSink.MAX_LEXED_LINE + 10_000)
        val text = lines(300_000, 1000) + long + "\n" + lines(300_000, 1000)
        val expected = text.split('\n').map { if (it.length > SpanSink.MAX_LEXED_LINE) it.take(SpanSink.MAX_LEXED_LINE) else it }
        assertEquals(expected, readAll(text).first)
    }
}
