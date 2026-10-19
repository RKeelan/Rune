package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PieceTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class HighlightEngineTest {
    private fun document(lines: Int): String = buildString {
        for (i in 0 until lines) append(if (i % 5 == 4) "\n" else "Line $i has *emphasis* and `code`.\n")
    }

    private fun lineStart(text: String, line: Int): Long {
        var n = 0
        for (i in text.indices) if (text[i] == '\n' && ++n == line) return i + 1L
        check(line == 0)
        return 0
    }

    private fun describe(lines: List<HighlightedLine>) = lines.map { "$it ${it.state}" }

    /** What an engine that has seen nothing but [tree] makes of the same lines. */
    private fun reference(tree: PieceTree, start: Long, count: Int, dialect: Dialect = Dialect.MARKDOWN, pageSize: Int = 1024): List<HighlightedLine> {
        val engine = HighlightEngine(dialect, tree, pageSize)
        engine.settle(Long.MAX_VALUE)
        val result = engine.highlight(start, count)!!
        assertTrue(result.exact)
        return result.lines
    }

    private class Doc(var text: String, var tree: PieceTree, val engine: HighlightEngine) {
        fun replace(offset: Int, removed: Int, inserted: String) {
            text = text.substring(0, offset) + inserted + text.substring(offset + removed)
            tree = tree.replace(offset.toLong(), removed.toLong(), inserted.toByteArray())
            engine.edit(tree, offset.toLong(), removed.toLong(), inserted.length.toLong())
        }
    }

    private fun doc(text: String, dialect: Dialect = Dialect.MARKDOWN, pageSize: Int = 1024): Doc {
        val tree = treeOf(text.toByteArray(), pageSize)
        return Doc(text, tree, HighlightEngine(dialect, tree, pageSize))
    }

    @Test
    fun typingACharacterRelexesOneLine() {
        val d = doc(document(300))
        d.engine.highlight(0, 200)
        val before = d.engine.linesLexed
        d.replace(lineStart(d.text, 50).toInt() + 3, 0, "x")
        val result = d.engine.highlight(0, 200)!!
        assertEquals(1, d.engine.linesLexed - before)
        assertEquals(describe(reference(d.tree, 0, 200)), describe(result.lines))
    }

    @Test
    fun openingAFenceRelexesToTheEndOfTheRange() {
        val d = doc(document(300))
        d.engine.highlight(0, 200)
        val before = d.engine.linesLexed
        d.replace(lineStart(d.text, 50).toInt(), 0, "```\n")
        val result = d.engine.highlight(0, 200)!!
        // Lines 50 to 199 of the new version, and the line after them that the result looks ahead to.
        assertEquals(151, d.engine.linesLexed - before)
        assertEquals(Block.FENCE, result.lines[199].state.block)
        assertEquals(describe(reference(d.tree, 0, 200)), describe(result.lines))
        // The rest of the document is settled in the background.
        assertTrue(d.engine.hasWork)
        d.engine.settle(4096)
        val end = lineStart(d.text, 300)
        assertEquals(Block.FENCE, d.engine.highlight(end, 1)!!.lines[0].state.block)
    }

    @Test
    fun pastingAClosedFenceRelexesUntilItCloses() {
        val d = doc(document(300))
        d.engine.highlight(0, 200)
        val before = d.engine.linesLexed
        d.replace(lineStart(d.text, 50).toInt(), 0, "```\ncode\n```\n")
        val result = d.engine.highlight(0, 200)!!
        // The three lines pasted, and the line they pushed down, whose end state is as before.
        assertEquals(4, d.engine.linesLexed - before)
        assertEquals(describe(reference(d.tree, 0, 200)), describe(result.lines))
    }

    @Test
    fun closingAFenceSettlesInTheBackground() {
        val d = doc("```\n" + document(2000))
        d.engine.settle(Long.MAX_VALUE)
        d.engine.highlight(0, 100)
        d.replace(lineStart(d.text, 20).toInt(), 0, "```\n")
        d.engine.highlight(0, 100)
        d.engine.settle(4096)
        val last = lineStart(d.text, 1990)
        assertEquals(describe(reference(d.tree, last, 10)), describe(d.engine.highlight(last, 10)!!.lines))
    }

    @Test
    fun aLineReadsAtMostAboutAPageBeforeIt() {
        val pageSize = 1024
        val text = document(5000)
        val d = doc(text, pageSize = pageSize)
        d.engine.settle(Long.MAX_VALUE)
        assertTrue(d.engine.complete)
        val pages = (text.length + pageSize - 1) / pageSize
        assertTrue("${d.engine.checkpointCount} checkpoints for $pages pages", d.engine.checkpointCount in pages - 1..pages + 1)
        val linesPerPage = pageSize / 30
        for (line in listOf(1000, 2500, 4999)) {
            val engine = HighlightEngine(Dialect.MARKDOWN, d.tree, pageSize)
            engine.settle(Long.MAX_VALUE)
            val before = engine.linesLexed
            engine.highlight(lineStart(text, line), 10)
            assertTrue("${engine.linesLexed - before} lines lexed", engine.linesLexed - before <= linesPerPage + 11)
        }
    }

    @Test
    fun aFarRequestIsApproximateUntilTheBackgroundPassArrives() {
        val d = doc("```\n" + document(5000))
        val far = lineStart(d.text, 4000)
        val first = d.engine.highlight(far, 10)!!
        assertFalse(first.exact)
        assertEquals(Block.NONE, first.lines[0].state.block)
        assertFalse(d.engine.canBeExact(far))
        d.engine.settle(64 * 1024)
        assertTrue(d.engine.canBeExact(far))
        val second = d.engine.highlight(far, 10)!!
        assertTrue(second.exact)
        assertEquals(Block.FENCE, second.lines[0].state.block)
    }

    @Test
    fun aRequestWithinTheLastIsExact() {
        val d = doc("```\n" + document(5000))
        d.engine.settle(Long.MAX_VALUE)
        assertTrue(d.engine.highlight(lineStart(d.text, 4000), 50)!!.exact)
        // The nearest state known before line 4010 is the line kept from the request before, not a checkpoint.
        val within = lineStart(d.text, 4010)
        assertTrue(d.engine.canBeExact(within))
        val again = d.engine.highlight(within, 10)!!
        assertTrue(again.exact)
        assertEquals(describe(reference(d.tree, within, 10)), describe(again.lines))
    }

    @Test
    fun anEditAheadOfThePassSettlesPastALineLongerThanTheBudget() {
        val d = doc(document(200) + "a".repeat(20_000) + "\n" + document(200))
        d.engine.highlight(0, 10)
        val end = lineStart(d.text, 388)
        d.replace(end.toInt() + 3, 0, "x")
        var slices = 0
        while (d.engine.hasWork && slices < 1000) {
            d.engine.advance(4096)
            slices++
        }
        assertFalse("still working after $slices slices", d.engine.hasWork)
        assertEquals(describe(reference(d.tree, end, 10)), describe(d.engine.highlight(end, 10)!!.lines))
    }

    @Test
    fun resetForgetsEverything() {
        val d = doc(document(100))
        d.engine.highlight(0, 50)
        val other = treeOf("```\ncode\n")
        d.engine.reset(other)
        assertEquals(describe(reference(other, 0, 3)), describe(d.engine.highlight(0, 3)!!.lines))
    }

    @Test
    fun cancelledRequestsReturnNull() {
        val d = doc(document(100))
        var calls = 0
        assertEquals(null, d.engine.highlight(0, 50) { ++calls > 10 })
        // What it learned before being cancelled is kept, and correct.
        assertEquals(describe(reference(d.tree, 0, 50)), describe(d.engine.highlight(0, 50)!!.lines))
    }

    @Test
    fun undoAndRedoInvalidateOnlyWhatTheyChange() {
        val text = document(300)
        var clock = 0L
        val document = Document(Buffers(OriginalBuffer(PageCache(MemorySource(text.toByteArray()), 1024))), { clock })
        val engine = HighlightEngine(Dialect.MARKDOWN, document.tree, 1024)
        fun follow() = engine.edit(document.tree, document.lastChange!!.offset, document.lastChange!!.removed, document.lastChange!!.inserted)

        engine.highlight(0, 200)
        document.replace(lineStart(text, 50) + 3, 0, "x".toByteArray(), 0)
        follow()
        engine.highlight(0, 200)
        var before = engine.linesLexed
        document.undo(0)
        follow()
        var result = engine.highlight(0, 200)!!
        assertEquals(1, engine.linesLexed - before)
        assertEquals(describe(reference(document.tree, 0, 200)), describe(result.lines))

        before = engine.linesLexed
        document.redo(0)
        follow()
        result = engine.highlight(0, 200)!!
        assertEquals(1, engine.linesLexed - before)
        assertEquals(describe(reference(document.tree, 0, 200)), describe(result.lines))

        // A random run of grouped edits, undos, and redos, followed change by change.
        val random = Random(3)
        repeat(300) { step ->
            clock += random.nextLong(1500)
            val revision = document.revision
            when (random.nextInt(10)) {
                in 0..6 -> {
                    val offset = random.nextLong(document.length + 1)
                    val length = minOf(random.nextLong(4), document.length - offset)
                    document.replace(offset, length, listOf("a", "*", "```\n", "\n", "# ", "b c")[random.nextInt(6)].toByteArray(), offset)
                }

                in 7..8 -> document.undo(0)

                else -> document.redo(0)
            }
            // An undo or redo with nothing to step to changes nothing.
            if (document.revision != revision) follow()
            val result = engine.highlight(0, 100)!!
            assertEquals("step $step", describe(reference(document.tree, 0, 100)), describe(result.lines))
        }
    }

    @Test
    fun randomEditsMatchAFreshLex() {
        val snippets = listOf(
            "x", "*", "`", "\n", "```\n", "~~~\n", "# ", "> ", "- ", "---\n", "<!--", "-->\n", "<div>\n", "\n\n", "| a | b |\n|---|---|\n",
            "{", "}\n", "<Tag\n", "/>\n", "import x from 'y'\n", "text with *emphasis*\n", "\r\n",
        )
        for (seed in 0 until 6) {
            val dialect = Dialect.entries[seed % 2]
            val random = Random(seed)
            val d = doc("---\na: 1\n---\n" + document(400), dialect, pageSize = 512)
            // Edits cluster where the cursor is, and the view mostly shows the lines around it.
            var cursor = d.text.length / 2
            var compared = 0
            repeat(400) { step ->
                val text = d.text
                if (random.nextInt(8) == 0) cursor = random.nextInt(text.length + 1)
                cursor = (cursor + random.nextInt(-200, 200)).coerceIn(0, text.length)
                when (random.nextInt(10)) {
                    in 0..5 -> d.replace(cursor, 0, snippets[random.nextInt(snippets.size)])
                    in 6..7 -> if (cursor < text.length) d.replace(cursor, minOf(random.nextInt(1, 40), text.length - cursor), "")
                    8 -> d.engine.advance(random.nextLong(100, 20_000))
                    else -> {}
                }
                cursor = cursor.coerceAtMost(d.text.length)
                val lines = d.text.count { it == '\n' } + 1
                val cursorLine = d.text.substring(0, cursor).count { it == '\n' }
                val first = if (random.nextBoolean()) random.nextInt(lines) else maxOf(0, cursorLine - random.nextInt(40))
                val start = lineStart(d.text, first)
                val result = d.engine.highlight(start, 40)!!
                if (result.exact) {
                    compared++
                    assertEquals("$dialect seed $seed step $step", describe(reference(d.tree, start, 40, dialect, 512)), describe(result.lines))
                }
            }
            assertTrue("$compared exact results compared", compared > 100)
            d.engine.settle(Long.MAX_VALUE)
            val all = d.text.count { it == '\n' } + 1
            assertEquals(describe(reference(d.tree, 0, all, dialect, 512)), describe(d.engine.highlight(0, all)!!.lines))
        }
    }
}
