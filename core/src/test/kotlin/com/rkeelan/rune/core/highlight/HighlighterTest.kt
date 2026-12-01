package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.StallingSource
import com.rkeelan.rune.core.eventually
import com.rkeelan.rune.core.graph.DownloadSource
import com.rkeelan.rune.core.graph.DownloadStoppedException
import com.rkeelan.rune.core.returnsAtOnce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class HighlighterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun LinkedBlockingQueue<HighlightResult>.next(): HighlightResult {
        val result = poll(10, TimeUnit.SECONDS)
        assertNotNull("No result within 10 seconds", result)
        return result!!
    }

    @Test
    fun closingInterruptsNoReadOfTheFile() {
        // Interrupting a thread blocked in a read of a FileChannel closes the channel, and waits for every read of it to return.
        val file = StallingSource("# Title\n\nSome text.\n".toByteArray()) { Thread.currentThread().name == "Rune highlighter" }
        val tree = PieceTree(Buffers(OriginalBuffer(PageCache(file))))
        val highlighter = Highlighter(Dialect.MARKDOWN, tree)
        highlighter.request(tree, 0, 10) {}
        file.awaitStall()

        returnsAtOnce("closing the highlighter") { highlighter.close() }
        file.answer()
        eventually("the read to return") { file.returned.get() == file.reads.get() }
        assertFalse(file.interrupted)
    }

    @Test
    fun answersRequestsAndEditsInOrder() {
        val text = "# Title\n\nSome *text*.\n"
        val tree = treeOf(text)
        Highlighter(Dialect.MARKDOWN, tree).use { highlighter ->
            val results = LinkedBlockingQueue<HighlightResult>()
            highlighter.request(tree, 0, 10) { results.add(it) }
            val first = results.next()
            assertSame(tree, first.version)
            assertTrue(first.exact)
            assertEquals(listOf("HEADING_MARKER #", "HEADING Title"), tokens(tree, first.lines[0]))

            val edited = tree.insert(9, "```\n".toByteArray())
            highlighter.edit(edited, 9, 0, 4)
            highlighter.request(edited, 0, 10) { results.add(it) }
            val second = results.next()
            assertSame(edited, second.version)
            assertEquals(Block.FENCE, second.lines[3].state.block)
        }
    }

    @Test
    fun anInexactResultIsAnsweredAgainOnceExact() {
        // Far enough into the file that the first answer comes before the background pass reaches it.
        val text = "```\n" + "plain line of text that is code\n".repeat(200_000)
        val tree = treeOf(text)
        val start = text.length - 32L * 10
        Highlighter(Dialect.MARKDOWN, tree).use { highlighter ->
            val results = LinkedBlockingQueue<HighlightResult>()
            highlighter.request(tree, start, 5) { results.add(it) }
            var result = results.next()
            if (!result.exact) result = results.next()
            assertTrue(result.exact)
            assertEquals(Block.FENCE, result.lines[0].state.block)
        }
    }

    @Test
    fun aNewRequestCancelsTheOneBefore() {
        val tree = treeOf("text\n".repeat(1000))
        Highlighter(Dialect.MARKDOWN, tree).use { highlighter ->
            val results = LinkedBlockingQueue<HighlightResult>()
            val first = highlighter.request(tree, 0, 10) { results.add(it) }
            val second = highlighter.request(tree, 50, 10) { results.add(it) }
            assertTrue(first.cancelled)
            assertFalse(second.cancelled)
            var result = results.next()
            if (result.start == 0L) result = results.next()
            assertEquals(50L, result.start)
        }
    }

    @Test
    fun lexingOnThroughTheDocumentKeepsNoPages() {
        // Opened in a fence that the background pass must lex through to answer the last line exactly.
        val text = "```\n" + "plain line of text that is code\n".repeat(80_000)
        val cache = PageCache(MemorySource(text.toByteArray()), maxPages = 1000)
        val tree = PieceTree(Buffers(OriginalBuffer(cache)))
        val last = text.length - 32L
        Highlighter(Dialect.MARKDOWN, tree).use { highlighter ->
            val results = LinkedBlockingQueue<HighlightResult>()
            highlighter.request(tree, last, 1) { results.add(it) }
            var result = results.next()
            while (!result.exact) result = results.next()
        }
        // Only the pages that lexing the line asked for reads, from the start of its page, through the lexer's buffer.
        val pages = text.length / PageCache.DEFAULT_PAGE_SIZE
        assertTrue("${cache.pool.residentPages} of $pages pages kept", cache.pool.residentPages <= 6)
    }

    @Test
    fun aReadThatFailsStopsHighlightingUntilRestarted() {
        // Opened in a fence that the lines past where the download stopped are still in.
        val text = "```\n" + "plain line of text that is code\n".repeat(20_000)
        val bytes = text.toByteArray()
        val file = folder.newFile("Log.md").toPath().also { it.toFile().writeBytes(bytes) }
        val source = DownloadSource(file, bytes.size.toLong(), FileStamp(bytes.size.toLong(), null), "Log.md")
        source.arrived(300_000)
        source.stop(DownloadStoppedException.Reason.SIGN_IN_NEEDED)
        val cache = PageCache(source)
        val tree = PieceTree(Buffers(OriginalBuffer(cache)))
        val failures = LinkedBlockingQueue<Exception>()
        Highlighter(Dialect.MARKDOWN, tree) { failures.add(it) }.use { highlighter ->
            val results = LinkedBlockingQueue<HighlightResult>()
            highlighter.request(tree, 0, 5) { results.add(it) }
            assertTrue(results.next().exact)
            // Lexing on through the document reaches where the download stopped.
            val failure = failures.poll(10, TimeUnit.SECONDS)
            assertTrue("$failure", failure is DownloadStoppedException)

            // An edit reported while highlighting is stopped is honoured once it starts again.
            val edited = tree.insert(0, "# Notes\n".toByteArray())
            highlighter.edit(edited, 0, 0, 8)
            val last = edited.length - 32
            highlighter.request(edited, last, 1) { results.add(it) }
            assertNull(results.poll(300, TimeUnit.MILLISECONDS))

            source.restart()
            source.arrived(bytes.size.toLong())
            cache.restart()
            highlighter.restart(edited)
            var result = results.next()
            while (!result.exact) result = results.next()
            assertSame(edited, result.version)
            assertEquals(last, result.start)
            assertEquals(Block.FENCE, result.lines[0].state.block)
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun anExceptionStopsHighlightingWithoutEndingItsThreadUntilRestarted() {
        val escaped = AtomicReference<Throwable>()
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> escaped.set(e) }
        try {
            val tree = treeOf("# Title\n\nSome *text*.\n")
            val failures = LinkedBlockingQueue<Exception>()
            val highlighter = Highlighter(Dialect.MARKDOWN, tree) { failures.add(it) }
            highlighter.use {
                val results = LinkedBlockingQueue<HighlightResult>()
                val thrown = AtomicBoolean()
                highlighter.request(tree, 0, 10) {
                    if (thrown.compareAndSet(false, true)) throw IllegalStateException("a bug")
                    results.add(it)
                }
                val failure = failures.poll(10, TimeUnit.SECONDS)
                assertTrue("$failure", failure is IllegalStateException)
                highlighter.request(tree, 0, 10) { results.add(it) }
                assertNull(results.poll(300, TimeUnit.MILLISECONDS))

                highlighter.restart(tree)
                val result = results.next()
                assertTrue(result.exact)
                assertEquals(listOf("HEADING_MARKER #", "HEADING Title"), tokens(tree, result.lines[0]))
            }
            returnsAtOnce("restarting a closed highlighter") { highlighter.restart(tree) }
            assertTrue(failures.isEmpty())
            assertNull(escaped.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(handler)
        }
    }
}
