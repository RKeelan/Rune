package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.Utf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LexerTest {
    private val markdown = fixture("constructs.md")
    private val mdx = fixture("constructs.mdx")

    @Test
    fun headings() {
        val lines = highlightAll(markdown, Dialect.MARKDOWN)
        val t = tokens(markdown, Dialect.MARKDOWN)
        assertEquals(listOf("HEADING_MARKER #", "HEADING Heading one"), t[0])
        assertEquals(BlockKind.HEADING, lines[0].block)
        // Setext headings are known from the underline, and marked on the line above.
        assertEquals(listOf("HEADING Setext heading"), t[1])
        assertEquals(BlockKind.HEADING, lines[1].block)
        assertEquals(listOf("HEADING_MARKER =============="), t[2])
        assertEquals(listOf("HEADING Second setext"), t[3])
        assertEquals(listOf("HEADING_MARKER ---"), t[4])
        assertEquals(listOf("HEADING_MARKER ##", "HEADING Closed", "HEADING_MARKER ##"), tokens("## Closed ##", Dialect.MARKDOWN)[0])
        assertEquals(listOf<String>(), tokens("#hashtag", Dialect.MARKDOWN)[0])
    }

    @Test
    fun emphasisAndCode() {
        val t = tokens(markdown, Dialect.MARKDOWN)
        assertEquals(
            listOf("EMPHASIS *emphasis*", "STRONG **strong**", "EMPHASIS ***both***", "STRONG **both**", "CODE_SPAN `code`"),
            t[5],
        )
        // Escapes, intraword underscores, and a code span with a backtick inside.
        assertEquals(listOf("CODE_SPAN `` a ` b ``"), t[32])
        assertEquals(listOf("CODE_SPAN `*not*`"), tokens("`*not*` *x", Dialect.MARKDOWN)[0])
        assertEquals(listOf("EMPHASIS _a_"), tokens("_a_ and b_c_d", Dialect.MARKDOWN)[0])
        assertEquals(listOf<String>(), tokens("``unclosed` code", Dialect.MARKDOWN)[0])
    }

    @Test
    fun linksAndImages() {
        val t = tokens(markdown, Dialect.MARKDOWN)
        assertEquals(
            listOf(
                "LINK_TEXT [link]",
                "LINK_URL (https://example.com \"Title\")",
                "IMAGE_TEXT ![alt text]",
                "LINK_URL (img.png)",
                "LINK_TEXT [ref]",
                "LINK_URL [id]",
            ),
            t[6],
        )
        assertEquals(listOf("AUTOLINK <https://example.com>", "AUTOLINK <someone@example.com>"), t[7])
        assertEquals(listOf("LINK_TEXT [id]", "LINK_URL https://example.com/ref"), t[24])
        assertEquals(listOf("LINK_TEXT [a *b*]", "EMPHASIS *b*", "LINK_URL (u_*v*)"), tokens("[a *b*](u_*v*)", Dialect.MARKDOWN)[0])
        assertEquals(listOf<String>(), tokens("[not a link] (x)", Dialect.MARKDOWN)[0])
        // A destination has no length limit, even after a tail that failed far along the line.
        val long = "u".repeat(3000)
        assertEquals(listOf("IMAGE_TEXT ![]", "LINK_URL (data:$long)"), tokens("![](data:$long)", Dialect.MARKDOWN)[0])
        val failed = "[a](x (${"y".repeat(3000)}) z "
        assertEquals(listOf("LINK_TEXT [b]", "LINK_URL ($long)"), tokens("$failed[b]($long)", Dialect.MARKDOWN)[0])
    }

    @Test
    fun html() {
        val lines = highlightAll(markdown, Dialect.MARKDOWN)
        val t = tokens(markdown, Dialect.MARKDOWN)
        assertEquals(listOf("HTML_TAG <span class=\"x\">", "HTML_TAG </span>", "HTML_COMMENT <!-- comment -->"), t[8])
        assertEquals(BlockKind.HTML, lines[26].block)
        // Markdown inside an HTML block is not Markdown.
        assertEquals(listOf<String>(), t[27])
        assertEquals(Block.HTML, lines[27].state.block)
        assertEquals(listOf("HTML_TAG </div>"), t[28])
        assertEquals(Block.NONE, lines[30].state.block)
        val comment = tokens("<!-- one\n*two*\nthree -->\n*four*", Dialect.MARKDOWN)
        assertEquals(listOf("HTML_COMMENT *two*"), comment[1])
        assertEquals(listOf("HTML_COMMENT three -->"), comment[2])
        assertEquals(listOf("EMPHASIS *four*"), comment[3])
    }

    @Test
    fun htmlBlockTagNamesIgnoreCase() {
        // Kinds 1 to 6 interrupt a paragraph and kind 7 does not, so whether the line after a paragraph starts a block shows its kind.
        fun interrupts(tag: String) = highlightAll("Text\n$tag\n", Dialect.MARKDOWN)[1].block == BlockKind.HTML
        for (tag in listOf("<div>", "<DIV>", "<BlockQuote class=\"x\">", "</Table>", "<h1>", "<figcaption>", "<PRE>", "<textarea>")) {
            assertTrue(tag, interrupts(tag))
        }
        for (tag in listOf("<h7>", "<divx>", "<blockquotes>", "<my-element>", "<abcdefghijklmnop>", "</pre>")) assertFalse(tag, interrupts(tag))
        // A complete tag alone on its line starts a block of kind 7, however long its name.
        assertEquals(BlockKind.HTML, highlightAll("<abcdefghijklmnop>\n", Dialect.MARKDOWN)[0].block)
        // A raw block ends at its closing tag in any case.
        val raw = highlightAll("<Script>\n*x*\n</SCRIPT>\n*y*", Dialect.MARKDOWN)
        assertEquals(Block.HTML, raw[1].state.block)
        assertEquals(Block.HTML, raw[2].state.block)
        assertEquals(Block.NONE, raw[3].state.block)
        assertEquals(listOf("EMPHASIS *y*"), tokens("<Script>\n*x*\n</SCRIPT>\n*y*", Dialect.MARKDOWN)[3])
    }

    @Test
    fun listsQuotesBreaksAndTables() {
        val lines = highlightAll(markdown, Dialect.MARKDOWN)
        val t = tokens(markdown, Dialect.MARKDOWN)
        assertEquals(listOf("LIST_MARKER -"), t[10])
        assertEquals(BlockKind.LIST, lines[10].block)
        assertNull(lines[11].block)
        assertEquals(listOf("LIST_MARKER *", "LIST_MARKER [ ]"), t[12])
        assertEquals(listOf("LIST_MARKER 1."), t[13])
        assertNull(lines[13].block)
        assertEquals(listOf("QUOTE_MARKER >", "EMPHASIS *text*"), t[15])
        assertEquals(BlockKind.QUOTE, lines[15].block)
        assertEquals(listOf("QUOTE_MARKER >", "QUOTE_MARKER >"), t[16])
        assertEquals(listOf("THEMATIC_BREAK ***"), t[18])
        assertEquals(BlockKind.THEMATIC_BREAK, lines[18].block)
        // The header row learns it is a table from the delimiter row below it.
        assertEquals(BlockKind.TABLE, lines[20].block)
        assertEquals(listOf("TABLE_PIPE |", "TABLE_PIPE |", "TABLE_PIPE |"), t[20])
        assertEquals(listOf("TABLE_DELIMITER |---|:-:|", "TABLE_PIPE |", "TABLE_PIPE |", "TABLE_PIPE |"), t[21])
        assertEquals(listOf("TABLE_PIPE |", "TABLE_PIPE |", "TABLE_PIPE |"), t[22])
        assertEquals(listOf("CODE_BLOCK indented code"), t[30])
        assertEquals(BlockKind.INDENTED_CODE, lines[30].block)
        // A paragraph's pipes are not a table's without a delimiter row.
        assertEquals(listOf<String>(), tokens("a | b\nc | d", Dialect.MARKDOWN)[0])
    }

    @Test
    fun blockStartsCarryTheirState() {
        val lines = highlightAll(markdown, Dialect.MARKDOWN)
        val starts = lines.filter { it.block != null }.map { it.block }
        assertEquals(
            listOf(
                BlockKind.HEADING, BlockKind.HEADING, BlockKind.HEADING, BlockKind.PARAGRAPH, BlockKind.LIST, BlockKind.QUOTE,
                BlockKind.THEMATIC_BREAK, BlockKind.TABLE, BlockKind.PARAGRAPH, BlockKind.HTML, BlockKind.INDENTED_CODE, BlockKind.PARAGRAPH,
            ),
            starts,
        )
        val fenced = highlightAll("Text\n\n```kotlin\nval x = 1\n```\n", Dialect.MARKDOWN)
        assertEquals(BlockKind.FENCE, fenced[2].block)
        assertEquals(Block.NONE, fenced[2].state.block)
        assertEquals("kotlin", fenced[3].state.language)
    }

    @Test
    fun mdx() {
        val lines = highlightAll(mdx, Dialect.MDX)
        val t = tokens(mdx, Dialect.MDX)
        assertEquals(listOf("FRONT_MATTER_DELIMITER ---"), t[0])
        assertEquals(listOf("FRONT_MATTER title: Example"), t[1])
        assertEquals(listOf("ESM import { Chart } from './chart'"), t[3])
        assertEquals(listOf("ESM export const meta = { draft: true }"), t[4])
        assertEquals(BlockKind.ESM, lines[3].block)
        assertEquals(listOf("HEADING_MARKER #", "HEADING Hello {props.name}", "EXPRESSION {props.name}"), t[6])
        assertEquals(listOf("JSX_TAG <Note type=\"info\">"), t[8])
        assertEquals(BlockKind.JSX, lines[8].block)
        // Markdown inside JSX is Markdown.
        assertEquals(listOf("STRONG **bold**", "EXPRESSION {1 + 1}"), t[9])
        // A tag whose attributes span lines.
        assertEquals(listOf("JSX_TAG <Chart"), t[12])
        assertEquals(listOf("JSX_TAG   data={[1, 2, 3]}", "EXPRESSION {[1, 2, 3]}"), t[13])
        assertEquals(Block.JSX_TAG, lines[14].state.block)
        assertEquals(listOf("JSX_TAG />"), t[15])
        assertEquals(Block.NONE, lines[16].state.block)
        // An expression that spans lines.
        assertEquals(BlockKind.EXPRESSION, lines[17].block)
        assertEquals(listOf("EXPRESSION   items.map((i) => i * 2)"), t[18])
        assertEquals(listOf("EXPRESSION }"), t[19])
        assertEquals(Block.NONE, lines[20].state.block)
        // A comment's apostrophe does not open a string.
        assertEquals(listOf("EXPRESSION {/* a comment that doesn't close a brace */}"), t[21])
        assertEquals(Block.NONE, lines[22].state.block)
        assertEquals(listOf("JSX_TAG <Inline prop={x} />", "EXPRESSION {x}", "CODE_SPAN `<Code />`"), t[23])
    }

    @Test
    fun mdxConstructsOnlyInMdx() {
        val t = tokens(mdx, Dialect.MARKDOWN)
        assertEquals(listOf<String>(), t[3])
        assertEquals(listOf("HEADING_MARKER #", "HEADING Hello {props.name}"), t[6])
        assertEquals(listOf("HTML_TAG <Note type=\"info\">"), t[8])
        // In Markdown the tag starts an HTML block, which runs to the blank line.
        assertEquals(listOf<String>(), t[9])
        // MDX has no autolinks: '<' always starts JSX.
        assertEquals(listOf("JSX_TAG <https://example.com>"), tokens("<https://example.com>", Dialect.MDX)[0])
        assertEquals(Dialect.MARKDOWN, Dialect.forFileName("README.md"))
        assertEquals(Dialect.MARKDOWN, Dialect.forFileName("notes.MARKDOWN"))
        assertEquals(Dialect.MDX, Dialect.forFileName("page.mdx"))
        assertNull(Dialect.forFileName("server.log"))
        assertNull(Dialect.forFileName("notes.txt"))
        assertNull(Dialect.forFileName("Makefile"))
    }

    @Test
    fun nestedAndUnclosedFences() {
        val lines = highlightAll(fixture("fences.md"), Dialect.MARKDOWN)
        val t = tokens(fixture("fences.md"), Dialect.MARKDOWN)
        assertEquals(listOf("FENCE ~~~~markdown", "FENCE_INFO markdown"), t[0])
        // A backtick fence inside a tilde fence is code, and so is a shorter tilde fence.
        assertEquals(listOf("CODE_BLOCK ```js"), t[1])
        assertEquals(listOf("CODE_BLOCK ```"), t[3])
        assertEquals(listOf("CODE_BLOCK ~~~"), t[4])
        assertEquals(listOf("FENCE ~~~~"), t[5])
        assertEquals(Block.NONE, lines[6].state.block)
        assertEquals(listOf("FENCE ```python title=\"x\"", "FENCE_INFO python"), t[7])
        // An unclosed fence runs to the end of the file.
        assertEquals(listOf("CODE_BLOCK # not a heading"), t[9])
        assertEquals(Block.FENCE, lines.last().state.block)
        // Fences in quotes and list items.
        val quoted = tokens("> ```\n> *code*\n> ```\n*text*", Dialect.MARKDOWN)
        assertEquals(listOf("QUOTE_MARKER >", "CODE_BLOCK *code*"), quoted[1])
        assertEquals(listOf("EMPHASIS *text*"), quoted[3])
        val listed = tokens("- item\n\n  ```\n  *code*\n  ```\n  *text*", Dialect.MARKDOWN)
        assertEquals(listOf("CODE_BLOCK *code*"), listed[3])
        assertEquals(listOf("EMPHASIS *text*"), listed[5])
    }

    @Test
    fun fencesAlikeShareTheirState() {
        // Each fence differs from the others in one way: its language, length, character, info, quote, or list.
        val fences =
            listOf(
                "```kotlin\ncode\n```",
                "```kotlinx\ncode\n```",
                "````kotlin\ncode\n````",
                "~~~kotlin\ncode\n~~~",
                "```\ncode\n```",
                "> ```kotlin\n> code\n> ```",
                "- item\n\n  ```kotlin\n  code\n  ```",
            ).joinToString("\n\n")
        // Text between the copies ends the list, so that the second copy's fences open as the first's did.
        val text = "$fences\n\nText\n\n$fences\n"
        val lines = highlightAll(text, Dialect.MARKDOWN)
        val code = text.split('\n').withIndex().filter { it.value.endsWith("code") }.map { lines[it.index].state }
        val (first, second) = code.chunked(code.size / 2)
        for (i in first.indices) {
            assertEquals(Block.FENCE, first[i].block)
            for (j in first.indices) if (i != j) assertNotEquals(first[j], first[i])
            // A fence like one before it shares its state, rather than allocating one.
            assertSame(first[i], second[i])
        }
    }

    @Test
    fun fencesKeepTheirLanguagesWhateverTheirNumber() {
        // More kinds of fence than the lexer keeps states for, in an order that revisits them.
        val languages = (0 until 300).map { "lang$it" } + (0 until 300).reversed().map { "lang$it" } + "x".repeat(100) + "日本語"
        val text = languages.joinToString("") { "```$it\ncode\n```\n\n" }
        val lines = highlightAll(text, Dialect.MARKDOWN)
        // Each fence is four lines, the second inside it. A language is at most the first 64 bytes of the info string's first word.
        assertEquals(languages.map { it.take(64) }, lines.filterIndexed { i, _ -> i % 4 == 1 }.map { it.state.language })
    }

    @Test
    fun blockStatesAreShared() {
        val html = highlightAll("<div>\na\n</div>\n\n<div>\nb\n</div>\n", Dialect.MARKDOWN)
        assertEquals(6, html[1].state.htmlKind)
        assertSame(html[1].state, html[5].state)
        val tag = highlightAll("<Chart\n  a={1}\n/>\n\n<Chart\n  b={2}\n/>\n", Dialect.MDX)
        assertEquals(Block.JSX_TAG, tag[1].state.block)
        assertSame(tag[1].state, tag[5].state)
        val expression = highlightAll("{\n  x\n}\n\n{\n  y\n}\n", Dialect.MDX)
        assertEquals(Block.EXPRESSION, expression[1].state.block)
        assertSame(expression[1].state, expression[5].state)
        // An expression open more deeply than states are shared for keeps its depth.
        val deep = "{".repeat(10) + "\nx\n" + "}".repeat(10) + "\nText *a*\n"
        assertEquals(10, highlightAll(deep, Dialect.MDX)[1].state.depth)
        assertEquals(listOf("EMPHASIS *a*"), tokens(deep, Dialect.MDX)[3])
    }

    @Test
    fun frontMatterOnlyAtFileStart() {
        val t = tokens(fixture("not-front-matter.md"), Dialect.MARKDOWN)
        assertEquals(listOf("THEMATIC_BREAK ---"), t[2])
        assertEquals(listOf("HEADING title: not front matter"), t[3])
        val toml = tokens("+++\ntitle = \"x\"\n+++\n# Body", Dialect.MARKDOWN)
        assertEquals(listOf("FRONT_MATTER title = \"x\""), toml[1])
        assertEquals(listOf("HEADING_MARKER #", "HEADING Body"), toml[3])
        // A byte order mark before the front matter.
        val bom = tokens("﻿---\na: 1\n---\n", Dialect.MARKDOWN)
        assertEquals(listOf("FRONT_MATTER_DELIMITER ---"), bom[0])
        assertEquals(listOf("FRONT_MATTER a: 1"), bom[1])
    }

    @Test
    fun crLfEndingsGiveTheSameSpans() {
        for ((text, dialect) in listOf(markdown to Dialect.MARKDOWN, mdx to Dialect.MDX, fixture("fences.md") to Dialect.MARKDOWN)) {
            val lf = highlightAll(text, dialect)
            val crlf = highlightAll(text.replace("\n", "\r\n"), dialect)
            assertEquals(lf.size, crlf.size)
            for (i in lf.indices) {
                assertEquals("line $i", lf[i].toString().substringAfter(':'), crlf[i].toString().substringAfter(':'))
                assertEquals(lf[i].state, crlf[i].state)
            }
        }
    }

    @Test
    fun nonAsciiAndEmoji() {
        val text = fixture("unicode.md")
        val tree = treeOf(text)
        val lines = HighlightEngine(Dialect.MARKDOWN, tree).highlight(0, 10)!!.lines
        assertEquals(listOf("HEADING_MARKER #", "HEADING Café ☕ heading"), tokens(tree, lines[0]))
        assertEquals(listOf("EMPHASIS *emphasised 🎉 text*", "CODE_SPAN `código`"), tokens(tree, lines[1]))
        assertEquals(listOf("LINK_TEXT [lien]", "LINK_URL (https://exemple.fr/é)"), tokens(tree, lines[2]))
        // Spans convert to char indices in the decoded line the editor draws.
        val line = lines[1]
        val bytes = tree.bytes(line.start, (line.length - 1).toInt())
        val decoded = Utf8.decode(bytes)
        val chars = line.charSpans(decoded)
        assertEquals("*emphasised 🎉 text*", decoded.text.substring(chars[0], chars[1]))
        assertEquals("`código`", decoded.text.substring(chars[3], chars[4]))
        // And to a segment of the line, clipped at its edges.
        val segmentStart = 12
        val segment = Utf8.decode(bytes, segmentStart, bytes.size)
        val clipped = line.charSpans(segment, segmentStart)
        assertEquals("emphasised 🎉 text*", segment.text.substring(clipped[0], clipped[1]))
    }

    @Test
    fun veryLongLines() {
        val long = "*a* " + "x".repeat(3_000_000) + " *b*"
        val text = "$long\n# After\n"
        val tree = treeOf(text)
        val lines = HighlightEngine(Dialect.MARKDOWN, tree).highlight(0, 10)!!.lines
        assertEquals(long.length + 1L, lines[0].length)
        // Only the start of a long line is lexed.
        assertEquals(listOf("EMPHASIS *a*"), tokens(tree, lines[0]))
        assertEquals(listOf("HEADING_MARKER #", "HEADING After"), tokens(tree, lines[1]))
        assertEquals(3, lines.size)
    }

    @Test
    fun pathologicalLinesStayLinear() {
        // Each of these defeats a naive search for a closing delimiter from every opener, which would take four times as long
        // for a line twice as long. Lines are lexed only as far as MAX_LEXED_LINE, so each line ends within it.
        val n = SpanSink.MAX_LEXED_LINE - 8
        val lines = listOf<(Int) -> String>(
            { "[a](".repeat(it / 4) },
            { "`".repeat(30) + "x`".repeat(it / 2) },
            { "<a ".repeat(it / 3) },
            { "**a".repeat(it / 3) },
            { "_(".repeat(it / 2) },
            // Every link tail here fails at the final y, short of the end of the line.
            { "[](".repeat(it / 3) + " y" },
            { "[](x".repeat(it / 4) + " y" },
            { "[](x (".repeat(it / 6) + ") y" },
        )
        for (line in lines) {
            val half = fastestMillis(line(n / 2))
            val full = fastestMillis(line(n))
            assertTrue("${line(n).take(10)} took $full ms, and $half ms at half the length", full < 2000 && full <= 3 * half + 50)
        }
    }

    /** The fewest milliseconds that highlighting [line] in both dialects took in three tries, after one untimed. */
    private fun fastestMillis(line: String): Long {
        highlightAll(line, Dialect.MARKDOWN)
        highlightAll(line, Dialect.MDX)
        return (1..3).minOf {
            val start = System.nanoTime()
            highlightAll(line, Dialect.MARKDOWN)
            highlightAll(line, Dialect.MDX)
            (System.nanoTime() - start) / 1_000_000
        }
    }

    @Test
    fun emptyDocument() {
        val lines = highlightAll("", Dialect.MARKDOWN)
        assertEquals(1, lines.size)
        assertEquals(0, lines[0].spanCount)
        assertFalse(lines[0].state.block != Block.NONE)
    }
}
