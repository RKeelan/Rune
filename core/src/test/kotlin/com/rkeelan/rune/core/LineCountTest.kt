package com.rkeelan.rune.core

import com.rkeelan.rune.core.highlight.MemorySource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Counting lines reads only the pages the cache holds, since the main thread counts them as it edits, undoes, and saves: a count
 * that needs a page not held is unknown, never wrong, and the page is asked for, so that the count can be had once it arrives.
 */
class LineCountTest {
    private val root: Path = Files.createTempDirectory("line-count-test")
    private val documents = ArrayList<Document>()

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    // Forty pages of eight lines each, every line eight bytes.
    private val text = (0 until 40 * 8).joinToString("") { "line${it.toString().padStart(3, '0')}\n" }
    private val lines = text.count { it == '\n' } + 1L

    /** Reads queued by the pool, run when the test says. */
    private val queued = ArrayList<Runnable>()
    private val pool = PagePool(PAGE, maxPages = 64, reader = { queued += it })

    private fun runQueued() {
        while (queued.isNotEmpty()) queued.removeAt(0).run()
    }

    /** A document of [text] with its line index built, reading pages only through the queue, and keeping none yet. */
    private fun document(): Document {
        val original = OriginalBuffer(PageCache(MemorySource(text.toByteArray()), pool))
        assertTrue(original.buildIndex())
        val journal = Journal.create(root.resolve("journal"), OriginalIdentity("file", text.length.toLong(), null), pool)
        return Document(Buffers(original), journal = journal).also(documents::add)
    }

    @Test
    fun `a count that needs a page not held is unknown, and asks for the page`() {
        val original = OriginalBuffer(PageCache(MemorySource(text.toByteArray()), pool))
        assertTrue(original.buildIndex())
        assertEquals(UNKNOWN, original.countNewlines(PAGE / 2L, 2L * PAGE + 10))
        assertTrue(queued.isNotEmpty())
        runQueued()
        assertEquals(text.substring(PAGE / 2, 2 * PAGE + 10).count { it == '\n' }.toLong(), original.countNewlines(PAGE / 2L, 2L * PAGE + 10))
    }

    @Test
    fun `the end of the file needs no page`() {
        val original = OriginalBuffer(PageCache(MemorySource(text.toByteArray()), pool))
        assertTrue(original.buildIndex())
        assertEquals(lines - 1, original.countNewlines(0, text.length.toLong()))
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `an edit whose count needs a page not held leaves the count unknown until the page arrives`() {
        val document = document()
        assertEquals(lines, document.tree.lineCount)
        val at = 10L * PAGE + 3
        document.replace(at, 0, "new\n".toByteArray(), at)
        assertNull(document.tree.lineCount)
        assertNull(document.tree.knownLineOf(at + 4))
        assertThrows("never a wrong line", IllegalStateException::class.java) { document.tree.lineStart(lines - 1) }

        runQueued()
        document.onLineIndexReady()
        assertEquals(lines + 1, document.tree.lineCount)
        assertEquals(text.substring(0, at.toInt()).count { it == '\n' } + 1L, document.tree.lineOf(at + 4))

        // The version before the edit had its counts, so undoing to it reads nothing.
        document.undo(0)
        assertEquals(lines, document.tree.lineCount)
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `finishing a save counts the new original's lines from the old one's pages, without reading the new one`() {
        val document = document()
        // As drawing would, so that the pages around the edits are held.
        document.buffers.original!!.cache.load(10)
        document.buffers.original!!.cache.load(20)
        document.replace(10L * PAGE + 3, 0, "new\n".toByteArray(), 10L * PAGE + 3)
        val save = document.beginSave()
        assertTrue(save.write())
        // An edit made while the save writes, whose piece the save moves to its own file.
        document.replace(20L * PAGE + 4 + 4, 0, "two\n".toByteArray(), 20L * PAGE + 8)
        assertTrue(queued.isEmpty())

        document.finishSave(save)
        assertEquals(lines + 2, document.tree.lineCount)
        assertTrue("no page of the new original is asked for", queued.isEmpty())
    }

    private companion object {
        const val PAGE = 64
    }
}
