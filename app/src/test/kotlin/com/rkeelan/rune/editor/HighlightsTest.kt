package com.rkeelan.rune.editor

import com.rkeelan.rune.MemorySource
import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.Utf8
import com.rkeelan.rune.core.highlight.Dialect
import com.rkeelan.rune.core.highlight.HighlightEngine
import com.rkeelan.rune.core.highlight.TokenType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The highlighting the editor draws with: byte spans as char indices, and spans that follow edits. */
class HighlightsTest {
    private fun document(text: String) = Document(Buffers(OriginalBuffer(PageCache(MemorySource(text.toByteArray())))))

    private fun highlights(document: Document, lines: Int = 1000) = Highlights.of(HighlightEngine(Dialect.MARKDOWN, document.tree).highlight(0, lines)!!)

    private fun offset(document: Document, text: String): Long {
        val all = String(document.tree.bytes(0, document.length.toInt()), Charsets.UTF_8)
        return Utf8.length(all, 0, all.indexOf(text).also { check(it >= 0) { "No \"$text\"" } })
    }

    /** The spans over the document from [start] until [end], as "TYPE text". */
    private fun spans(highlights: Highlights, document: Document, start: Long, end: Long): List<String> {
        val decoded = Utf8.decode(document.tree.bytes(start, (end - start).toInt()))
        val spans = highlights.charSpans(start, decoded) ?: return emptyList()
        return (0 until spans.size / 3).map { "${TokenType.entries[spans[it * 3 + 2]]} ${decoded.text.substring(spans[it * 3], spans[it * 3 + 1])}" }
    }

    /** The spans over the line that starts with [prefix], without its line break. */
    private fun line(highlights: Highlights, document: Document, prefix: String): List<String> {
        val start = offset(document, prefix)
        var end = start
        while (end < document.length && document.tree.byteAt(end) != '\n'.code.toByte()) end++
        return spans(highlights, document, start, end)
    }

    @Test
    fun `byte spans become char indices in text with multi-byte characters`() {
        val document = document("# Café ☕\nSome *naïve* text with `código` and 😀 [enlace](https://example.com/ü).\n")
        val highlights = highlights(document)
        assertEquals(listOf("HEADING_MARKER #", "HEADING Café ☕"), line(highlights, document, "# Café"))
        assertEquals(
            listOf("EMPHASIS *naïve*", "CODE_SPAN `código`", "LINK_TEXT [enlace]", "LINK_URL (https://example.com/ü)"),
            line(highlights, document, "Some"),
        )
    }

    @Test
    fun `a segment of a line has the spans over it, clipped to its edges`() {
        val document = document("Before `código très long` after\n")
        val highlights = highlights(document)
        val inside = offset(document, "très")
        assertEquals(listOf("CODE_SPAN très long`"), spans(highlights, document, inside, offset(document, "\n")))
        assertEquals(listOf("CODE_SPAN `código "), spans(highlights, document, 0, inside))
    }

    @Test
    fun `a line not yet highlighted has no spans`() {
        val document = document("# One\n# Two\n")
        val highlights = highlights(document, lines = 1)
        assertEquals(listOf("HEADING_MARKER #", "HEADING One"), line(highlights, document, "# One"))
        val two = offset(document, "# Two")
        assertNull(highlights.charSpans(two, Utf8.decode(document.tree.bytes(two, 5))))
    }

    @Test
    fun `typing at the end of a heading stretches its span, and moves the spans after it`() {
        val document = document("# Title\nA `code` span\n")
        val before = highlights(document)
        val change = document.replace(7, 0, "s".toByteArray(), 7)
        val after = before.edited(change, document.tree)
        assertSame(document.tree, after.version)
        assertFalse("moved spans are not exact", after.exact)
        assertEquals(listOf("HEADING_MARKER #", "HEADING Titles"), line(after, document, "# Title"))
        assertEquals(listOf("CODE_SPAN `code`"), line(after, document, "A `code`"))
    }

    @Test
    fun `text typed at the start of a line joins it`() {
        val document = document("# Title\nA `code` span\n")
        val before = highlights(document)
        val start = offset(document, "A `code`")
        val after = before.edited(document.replace(start, 0, "Then ".toByteArray(), start), document.tree)
        assertEquals(listOf("CODE_SPAN `code`"), line(after, document, "Then A"))
    }

    @Test
    fun `a span whose text is deleted goes, and a span the deletion falls in shrinks`() {
        val document = document("# Title\nA `code` span\n")
        val before = highlights(document)
        val code = offset(document, "`code`")
        val deleted = before.edited(document.replace(code, 6, ByteArray(0), code + 6), document.tree)
        assertEquals(listOf<String>(), line(deleted, document, "A  span"))
        val shrunk = deleted.edited(document.replace(3, 2, ByteArray(0), 5), document.tree)
        assertEquals(listOf("HEADING_MARKER #", "HEADING Tle"), line(shrunk, document, "# Tle"))
    }

    @Test
    fun `a new version with the same bytes keeps the spans`() {
        val document = document("# Title\n")
        val before = highlights(document)
        val other = document("# Title\n")
        val after = before.edited(Document.Change.SAME, other.tree)
        assertSame(other.tree, after.version)
        assertTrue(after.exact)
        assertEquals(listOf("HEADING_MARKER #", "HEADING Title"), line(after, other, "# Title"))
    }
}
