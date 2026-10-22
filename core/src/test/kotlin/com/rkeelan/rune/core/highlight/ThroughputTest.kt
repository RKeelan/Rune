package com.rkeelan.rune.core.highlight

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.management.ManagementFactory

/**
 * Measures lexing speed and the background pass's allocation, and prints them. It asserts a ceiling on allocation, which is the
 * same on any machine, and nothing about time, which is not.
 */
class ThroughputTest {
    private fun sample(dialect: Dialect, megabytes: Int): ByteArray {
        val seed = buildString {
            append(fixture("constructs.md"))
            append(fixture("unicode.md"))
            append(fixture("not-front-matter.md"))
            append("\n```kotlin\nfun main() = println(\"*not emphasis*\")\n```\n\n")
            if (dialect == Dialect.MDX) append(fixture("constructs.mdx").substringAfter("---\n").substringAfter("---\n"))
            append("A longer paragraph line, with **strong** and _emphasis_ and a [link](https://example.com/path) in it. ".repeat(10))
            append("\n\n")
        }.toByteArray()
        val out = ByteArray(megabytes * 1024 * 1024)
        var i = 0
        while (i < out.size) {
            val n = minOf(seed.size, out.size - i)
            System.arraycopy(seed, 0, out, i, n)
            i += n
        }
        return out
    }

    /** Lexes every line of [bytes] directly, returning the number of spans found. */
    private fun lexAll(lexer: MarkdownLexer, bytes: ByteArray, sink: SpanSink?): Long {
        var state = LineState.START
        var spans = 0L
        var start = 0
        while (start <= bytes.size) {
            var end = start
            while (end < bytes.size && bytes[end] != '\n'.code.toByte()) end++
            state = lexer.lex(bytes, start, end, state, sink)
            if (sink != null) spans += sink.size
            start = end + 1
        }
        return spans
    }

    private fun rate(bytes: Int, nanos: Long) = "%.0f MB/s".format(bytes / 1e6 / (nanos / 1e9))

    @Test
    fun lexingThroughput() {
        for (dialect in Dialect.entries) {
            val bytes = sample(dialect, 8)
            val lexer = MarkdownLexer(dialect)
            val sink = SpanSink()
            repeat(3) {
                lexAll(lexer, bytes, sink)
                lexAll(lexer, bytes, null)
            }

            var t = System.nanoTime()
            val spans = lexAll(lexer, bytes, sink)
            val withSpans = System.nanoTime() - t
            t = System.nanoTime()
            lexAll(lexer, bytes, null)
            val stateOnly = System.nanoTime() - t

            val tree = treeOf(bytes)
            val engine = HighlightEngine(dialect, tree)
            t = System.nanoTime()
            engine.settle(1L shl 20)
            val pass = System.nanoTime() - t

            println(
                "RUNE highlight $dialect, ${bytes.size / (1024 * 1024)} MB: with spans ${rate(bytes.size, withSpans)} ($spans spans), " +
                    "state only ${rate(bytes.size, stateOnly)}, background pass ${rate(bytes.size, pass)} (${engine.checkpointCount} checkpoints)",
            )
            assertTrue(spans > 0)
            assertTrue(engine.complete)
        }
    }

    @Test
    fun theBackgroundPassAllocatesAlmostNothing() {
        // HotSpot's count of the bytes a thread has allocated.
        val threads = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        assumeTrue(threads != null && threads.isThreadAllocatedMemorySupported)
        threads!!
        val megabytes = 16
        val allocation =
            Dialect.entries.associateWith { dialect ->
                val bytes = sample(dialect, megabytes)
                HighlightEngine(dialect, treeOf(bytes)).settle(SLICE)
                val engine = HighlightEngine(dialect, treeOf(bytes))
                val allocated = threads.currentThreadAllocatedBytes
                val t = System.nanoTime()
                engine.settle(SLICE)
                val nanos = System.nanoTime() - t
                val perMegabyte = (threads.currentThreadAllocatedBytes - allocated) / megabytes
                println("RUNE background pass $dialect: $perMegabyte bytes allocated per MB, ${rate(bytes.size, nanos)}")
                perMegabyte
            }
        for ((dialect, perMegabyte) in allocation) {
            assertTrue("The background pass allocates $perMegabyte bytes per MB of $dialect", perMegabyte < MAX_BYTES_PER_MEGABYTE)
        }
    }

    private companion object {
        // The highlighter's slice.
        const val SLICE = 256L * 1024

        const val MAX_BYTES_PER_MEGABYTE = 4096
    }
}
