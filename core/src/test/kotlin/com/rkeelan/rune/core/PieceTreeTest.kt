package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

class PieceTreeTest {
    private val files = ArrayList<Path>()
    private val sources = ArrayList<ByteSource>()

    @After
    fun tearDown() {
        sources.forEach { it.close() }
        files.forEach { Files.deleteIfExists(it) }
    }

    // Small pages, so that reads and line lookups cross page boundaries often.
    private fun open(content: ByteArray, pageSize: Int = 64): OriginalBuffer {
        val file = Files.createTempFile("piece-tree", ".txt")
        files.add(file)
        Files.write(file, content)
        val source = FileChannelByteSource.open(file)
        sources.add(source)
        return OriginalBuffer(PageCache(source, pageSize, maxPages = 4))
    }

    private fun randomText(random: Random, length: Int): String {
        val alphabet = "abcdefghij \n\n"
        return String(CharArray(length) { alphabet[random.nextInt(alphabet.length)] })
    }

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun text(tree: PieceTree) = String(tree.bytes(0, tree.length.toInt()), Charsets.ISO_8859_1)

    private fun assertMatches(model: String, tree: PieceTree, random: Random) {
        assertEquals(model.length.toLong(), tree.length)
        assertEquals(model, text(tree))
        tree.checkInvariants()
        val lines = tree.lineCount ?: return
        assertEquals(model.count { it == '\n' } + 1L, lines)
        repeat(5) {
            val line = random.nextLong(lines)
            val expected = if (line == 0L) 0 else nthIndexOf(model, line) + 1
            assertEquals("start of line $line", expected.toLong(), tree.lineStart(line))
            val offset = random.nextLong(model.length + 1L)
            assertEquals("line of $offset", model.substring(0, offset.toInt()).count { it == '\n' }.toLong(), tree.lineOf(offset))
        }
    }

    private fun nthIndexOf(s: String, n: Long): Int {
        var found = 0L
        for (i in s.indices) if (s[i] == '\n' && ++found == n) return i
        error("Not found")
    }

    @Test
    fun randomEditsAndUndoMatchAStringBuilder() {
        val random = Random(1234)
        val initial = randomText(random, 5000)
        val original = open(bytes(initial))
        val document = Document(Buffers(original))
        // The model's version history mirrors the document's undo and redo stacks.
        val undo = ArrayList<String>()
        val redo = ArrayList<String>()
        var model = StringBuilder(initial)
        var clock = 0L

        for (step in 0 until 5000) {
            // Build the line index part way through, so that versions made before and after it are both exercised.
            if (step == 1500) {
                original.index = LineIndex.build(original.cache.source, original.cache.pageSize)
                document.onLineIndexReady()
            }
            clock += random.nextLong(3000)
            when (random.nextInt(10)) {
                in 0..6 -> {
                    val offset = random.nextLong(model.length + 1L)
                    val length = minOf(random.nextLong(20), model.length - offset)
                    val insert = if (random.nextInt(3) == 0) "" else randomText(random, random.nextInt(1, 30))
                    val before = model.toString()
                    val depthBefore = undoDepth(document)
                    document.replace(offset, length, bytes(insert), cursorBefore = offset, now = clock)
                    model.replace(offset.toInt(), (offset + length).toInt(), insert)
                    // The document merges some edits into one undo step; the model follows its lead.
                    if (undoDepth(document) > depthBefore) undo.add(before)
                    redo.clear()
                }

                in 7..8 -> {
                    if (document.undo(0) != null) {
                        redo.add(model.toString())
                        model = StringBuilder(undo.removeAt(undo.size - 1))
                    }
                }

                else -> {
                    if (document.redo(0) != null) {
                        undo.add(model.toString())
                        model = StringBuilder(redo.removeAt(redo.size - 1))
                    }
                }
            }
            assertEquals(undo.size, undoDepth(document))
            if (step % 25 == 0) assertMatches(model.toString(), document.tree, random)
        }
        assertMatches(model.toString(), document.tree, random)
        while (document.undo(0) != null) model = StringBuilder(undo.removeAt(undo.size - 1))
        assertEquals(initial, model.toString())
        assertEquals(initial, text(document.tree))
    }

    // The test reads the undo depth through reflection so that Document need not expose its stack.
    private fun undoDepth(document: Document): Int {
        val field = Document::class.java.getDeclaredField("undoStack")
        field.isAccessible = true
        return (field.get(document) as List<*>).size
    }

    @Test
    fun lineCountsAreUnknownUntilTheIndexIsBuilt() {
        val original = open(bytes("a\nb\nc"))
        val tree = PieceTree(Buffers(original)).insert(1, bytes("x\n"))
        assertNull(tree.lineCount)
        original.index = LineIndex.build(original.cache.source, original.cache.pageSize)
        val filled = tree.withLineCounts()
        assertEquals(4L, filled.lineCount)
        assertEquals(3L, filled.lineStart(1))
    }

    @Test
    fun linesAreKnownAsTheIndexScans() {
        val random = Random(3)
        val content = randomText(random, 5000)
        val original = open(bytes(content))
        val tree = PieceTree(Buffers(original)).insert(4000, bytes("x\ny"))
        val model = content.substring(0, 4000) + "x\ny" + content.substring(4000)
        var chunks = 0
        // Pages of 64 bytes, read 16 to a chunk: stop after two chunks, 2,048 bytes.
        assertFalse(original.buildIndex(cancelled = { chunks++ == 2 }))
        val index = original.index!!
        assertFalse(index.isComplete)
        assertEquals(2048L, index.indexedBytes)
        assertNull(tree.lineCount)
        for (offset in listOf(0L, 100L, 2047L)) {
            assertEquals(model.substring(0, offset.toInt()).count { it == '\n' }.toLong(), tree.knownLineOf(offset))
        }
        assertNull(tree.knownLineOf(3000))
        val knownLines = index.knownNewlines
        assertEquals(nthIndexOf(model, knownLines) + 1L, tree.knownLineStart(knownLines))
        assertNull(tree.knownLineStart(knownLines + 1))
        // Resuming finishes the scan, and the counts fill in.
        assertTrue(original.buildIndex())
        val filled = tree.withLineCounts()
        assertEquals(model.count { it == '\n' } + 1L, filled.lineCount)
        assertMatches(model, filled, random)
    }

    @Test
    fun readersSeeAConsistentIndexWhileItScans() {
        val random = Random(4)
        val content = randomText(random, 50_000)
        val original = open(bytes(content))
        val tree = PieceTree(Buffers(original))
        val newlinesBefore = IntArray(content.length + 1)
        for (i in content.indices) newlinesBefore[i + 1] = newlinesBefore[i] + if (content[i] == '\n') 1 else 0
        val scanner = Thread {
            original.buildIndex(cancelled = {
                Thread.sleep(1)
                false
            })
        }
        scanner.start()
        while (scanner.isAlive) {
            val offset = random.nextLong(content.length + 1L)
            val line = tree.knownLineOf(offset) ?: continue
            assertEquals(newlinesBefore[offset.toInt()].toLong(), line)
        }
        scanner.join()
        assertTrue(original.index!!.isComplete)
    }

    @Test
    fun typingGrowsOnePiece() {
        var tree = PieceTree(Buffers(open(bytes("hello world"))))
        for ((i, c) in "abcdef".withIndex()) tree = tree.insert(5L + i, bytes(c.toString()))
        assertEquals("helloabcdef world", text(tree))
        assertEquals(3, tree.pieceCount)
    }

    @Test
    fun scansForBytesBothWays() {
        val tree = PieceTree(Buffers(open(bytes("ab\ncd\nef")))).insert(4, bytes("\n"))
        assertEquals(2L, tree.indexOf('\n'.code.toByte(), 0))
        assertEquals(4L, tree.indexOf('\n'.code.toByte(), 3))
        assertEquals(4L, tree.lastIndexOf('\n'.code.toByte(), 6))
        assertEquals(-1L, tree.lastIndexOf('\n'.code.toByte(), 2))
    }

    @Test
    fun findsTheLineHoldingAnOffset() {
        val tree = PieceTree(Buffers(open(bytes("ab\r\ncd\nef")))).insert(5, bytes("x"))
        // "ab\r\n", "cxd\n", "ef": a line ends after its break, CR LF included, and the last line at the end.
        assertEquals(0L, tree.lineStartOf(1))
        assertEquals(4L, tree.lineEndOf(1))
        assertEquals(4L, tree.lineStartOf(4))
        assertEquals("from its line break", 8L, tree.lineEndOf(7))
        assertEquals(8L, tree.lineStartOf(9))
        assertEquals(10L, tree.lineEndOf(9))
        assertEquals(10L, tree.lineEndOf(10))
    }

    @Test
    fun findsNoLineBeyondItsLimitsOrOnceToldToStop() {
        val tree = PieceTree(Buffers(open(bytes("ab\ncdefgh\nij"))))
        assertNull("no break between 4 and 6", tree.lineStartOf(6, limit = 4))
        assertEquals(3L, tree.lineStartOf(6, limit = 2))
        assertNull(tree.lineEndOf(4, limit = 8))
        assertEquals(10L, tree.lineEndOf(4, limit = 10))
        assertNull(tree.lineStartOf(6, stop = { true }))
        assertNull(tree.lineEndOf(4, stop = { true }))
    }

    @Test
    fun writesItsBytes() {
        val tree = PieceTree(Buffers(open(bytes("0123456789")))).replace(2, 3, bytes("abc")).delete(0, 1)
        val out = ByteArrayOutputStream()
        tree.writeTo(out)
        assertArrayEquals(bytes("1abc56789"), out.toByteArray())
    }

    @Test
    fun emptyDocumentsAcceptInserts() {
        var tree = PieceTree(Buffers(null))
        assertEquals(1L, tree.lineCount)
        tree = tree.insert(0, bytes("x\ny"))
        assertEquals(2L, tree.lineCount)
        assertEquals(2L, tree.lineStart(1))
    }

    @Test
    fun aTruncatedSourceFailsReadsCleanly() {
        val file = Files.createTempFile("truncated", ".txt")
        files.add(file)
        Files.write(file, ByteArray(1000) { 'a'.code.toByte() })
        val source = FileChannelByteSource.open(file)
        sources.add(source)
        val cache = PageCache(source, 256)
        java.io.RandomAccessFile(file.toFile(), "rw").use { it.setLength(300) }
        cache.page(0)
        try {
            cache.page(3)
            error("Expected a SourceChangedException")
        } catch (e: SourceChangedException) {
            assertSame(source, e.source)
            assertEquals(768L, e.position)
            assertEquals(1000L, e.expectedSize)
        }
    }
}
