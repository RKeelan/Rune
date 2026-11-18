package com.rkeelan.rune.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ListIndentTest {
    /**
     * Tab, or Shift+Tab if [outdent], on [marked], whose cursor is `|` or whose selection is `«` until `»`, as the text it leaves,
     * marked the same way, or null where Tab types as it otherwise would.
     */
    private fun tab(marked: String, outdent: Boolean = false): String? {
        val cursor = marked.indexOf('|')
        val from = if (cursor >= 0) cursor else marked.indexOf('«')
        val to = if (cursor >= 0) cursor else marked.indexOf('»') - 1
        val text = marked.replace("|", "").replace("«", "").replace("»", "")
        val tab = ListIndent.tab(text, from, to, outdent) ?: return null
        val after = text.replaceRange(tab.start, tab.end, tab.text)
        if (tab.selectionStart == tab.selectionEnd) return after.substring(0, tab.selectionStart) + "|" + after.substring(tab.selectionStart)
        return after.substring(0, tab.selectionStart) + "«" + after.substring(tab.selectionStart, tab.selectionEnd) + "»" + after.substring(tab.selectionEnd)
    }

    @Test
    fun anItemNestsToTheContentColumnOfTheItemAboveIt() {
        assertEquals("- a\n  - |", tab("- a\n- |"))
        assertEquals("* a\n  * |b", tab("* a\n* |b"))
        assertEquals("1. a\n   2. |b", tab("1. a\n2. |b"))
        assertEquals("10. a\n    11. |", tab("10. a\n11. |"))
        assertEquals("-   a\n    - |", tab("-   a\n- |"))
    }

    @Test
    fun itNestsAfterATaskBoxOrBeforeIt() {
        assertEquals("- [ ] a\n  - [x] |b", tab("- [ ] a\n- [x] |b"))
        assertEquals("- [ ] a\n  - |[x] b", tab("- [ ] a\n- |[x] b"))
        assertEquals("- a\n  - [ ]|", tab("- a\n- [ ]|"))
    }

    @Test
    fun anItemAlreadyTheChildOfTheItemAboveStaysAsItIs() {
        assertEquals("- a\n  - |", tab("- a\n  - |"))
        assertEquals("1. a\n    - |b", tab("1. a\n    - |b"))
    }

    @Test
    fun anItemIndentedShortOfTheContentColumnAboveNestsToIt() {
        assertEquals("- a\n  - |z", tab("- a\n - |z"))
        assertEquals("1. a\n   - |b", tab("1. a\n  - |b"))
    }

    @Test
    fun itNestsByFourColumnsWithNoItemAboveIt() {
        assertEquals("    - |", tab("- |"))
        assertEquals("text\n\n    1. |", tab("text\n\n1. |"))
        assertEquals("- a\n\npara\n    - |", tab("- a\n\npara\n- |"))
        assertEquals("-\tt\n>       - |qi", tab("-\tt\n>   - |qi"))
    }

    @Test
    fun deeperItemsAndTheTextOfItemsAboveArePassedOver() {
        assertEquals("- a\n  - b\n  - |", tab("- a\n  - b\n- |"))
        assertEquals("- a\n  more\n\n  - |", tab("- a\n  more\n\n- |"))
        assertEquals("- a\n  - b\n    - |", tab("- a\n  - b\n  - |"))
    }

    @Test
    fun anItemWithOnlyDeeperItemsAboveItLinesUpWithTheShallowest() {
        assertEquals("    - a\n  - b\n  - |", tab("    - a\n  - b\n- |"))
    }

    @Test
    fun quotedItemsNestWithinTheirQuote() {
        assertEquals("> - a\n>   - |", tab("> - a\n> - |"))
        assertEquals("- a\n> - b\n>   - |", tab("- a\n> - b\n> - |"))
    }

    @Test
    fun tabAnywhereElseTypesAsItOtherwiseWould() {
        assertNull(tab("- a|b"))
        assertNull(tab("-| a"))
        assertNull(tab("- a\n|- b"))
        assertNull(tab("plain|"))
        assertNull(tab("---|"))
        assertNull(tab("- «a»b"))
        assertNull(tab("«one\ntwo»"))
    }

    @Test
    fun shiftTabOutdentsToTheParent() {
        assertEquals("- a\n- |", tab("- a\n  - |", outdent = true))
        assertEquals("1. a\n   1. b\n   - |c", tab("1. a\n   1. b\n         - |c", outdent = true))
        assertEquals("- |", tab("- |", outdent = true))
        assertNull(tab("  - a|", outdent = true))
    }

    @Test
    fun shiftTabWithNoParentOutdentsByFourColumns() {
        assertEquals("  - |", tab("      - |", outdent = true))
        assertEquals("-\tt\n>   - |qi", tab("-\tt\n>       - |qi", outdent = true))
    }

    @Test
    fun aSelectionAcrossLinesNestsEveryItemInIt() {
        assertEquals("- a\n«  - b\n  - c»", tab("- a\n«- b\n- c»"))
        assertEquals("- a\n«  - b\n    - c»\nd", tab("- a\n«- b\n  - c»\nd"))
        assertEquals("- a\n- b«\n  more\n  - c»", tab("- a\n- b«\n  more\n- c»"))
        assertEquals("- a\n  - «b\n  more\n  - c»", tab("- a\n- «b\n  more\n- c»"))
        assertEquals("- a«\n  - b\n  - c»", tab("- a«\n- b\n- c»"))
    }

    @Test
    fun aSelectionWhoseShallowestItemIsAlreadyAChildLeavesTheText() {
        assertEquals("- a\n  «- b\n  - c»", tab("- a\n  «- b\n  - c»"))
    }

    @Test
    fun aSelectionEndingAtTheStartOfALineLeavesThatLineOut() {
        assertEquals("- a\n«  - b\n»- c", tab("- a\n«- b\n»- c"))
    }

    @Test
    fun aSelectionOfOnlyALinesNewlineNestsNothing() {
        assertNull(tab("- a\n- b«\n»- c"))
        assertNull(tab("- a\r\n- b«\r\n»- c"))
    }

    @Test
    fun aSelectionAcrossLinesOutdentsEveryItemInIt() {
        assertEquals("- a\n«- b\n  - c»", tab("- a\n  «- b\n    - c»", outdent = true))
        assertEquals("«- a\n  - b»", tab("«- a\n  - b»", outdent = true))
    }

    private val palette =
        listOf(
            "- a", "  - b", "    - bb", "1. c", "   2. d", "10. e", "> - q", "> > - qq", ">   - qi", "> ", "", "text", "  cont",
            "\t- f", "- [ ] g", "- ", "1. ", "* x", "---", "- [x] ", "  \t- h", "-\tt", "+ y", " - z", "1) w",
        )

    /** The line with its item's indentation taken out, so that two lines that differ only in it are equal. */
    private fun unindented(line: String): String {
        val item = ListContinuation.parse(line) ?: return line
        return item.container + line.substring(item.container.length + item.indent.length)
    }

    /**
     * Whether the item on the last line of [lines] sits where Tab and Shift+Tab are each other's inverse: at its previous sibling's
     * indentation, with only its children between them, or with no item above it at its depth of quotes. An item indented short of
     * its sibling's content column, or with only deeper items above it, is moved to where it belongs, which Shift+Tab does not take
     * back.
     */
    private fun wellPlaced(lines: List<String>): Boolean {
        val item = ListContinuation.parse(lines.last()) ?: return false
        var deeper = Int.MAX_VALUE
        for (above in lines.dropLast(1).reversed()) {
            val other = ListContinuation.parse(above)
            if (other == null) {
                val quote = ListContinuation.QUOTED.find(above)
                val depth = quote?.groupValues?.get(1)?.count { it == '>' } ?: 0
                val content = quote?.groupValues?.get(2) ?: above
                if (content.isBlank()) continue
                if (depth != item.depth || ListContinuation.width(content.takeWhile { it == ' ' || it == '\t' }) == 0) break
                continue
            }
            if (other.depth != item.depth) break
            if (other.width <= item.width) return other.width == item.width && deeper >= other.contentColumn
            deeper = minOf(deeper, other.width)
        }
        return deeper == Int.MAX_VALUE
    }

    @Test
    fun tabChangesOnlyTheIndentationOfItemsAndShiftTabUndoesItWhereTheItemIsWellPlaced() {
        val random = Random(42)
        repeat(20_000) {
            val separator = if (random.nextInt(5) == 0) "\r\n" else "\n"
            val lines = List(1 + random.nextInt(6)) { palette[random.nextInt(palette.size)] }
            val text = lines.joinToString(separator)
            val a = random.nextInt(text.length + 1)
            val b = if (random.nextBoolean()) a else random.nextInt(text.length + 1)
            val from = minOf(a, b)
            val to = maxOf(a, b)
            for (outdent in listOf(false, true)) {
                val tab = ListIndent.tab(text, from, to, outdent) ?: continue
                val case = "${text.replace("\r", "\\r").replace("\n", "\\n")} [$from,$to] outdent=$outdent"
                assertTrue(case, tab.start in 0..tab.end && tab.end <= text.length)
                val after = text.replaceRange(tab.start, tab.end, tab.text)
                assertTrue(case, tab.selectionStart in 0..tab.selectionEnd && tab.selectionEnd <= after.length)
                val before = text.split(separator)
                val now = after.split(separator)
                assertEquals(case, before.size, now.size)
                for (i in before.indices) {
                    if (before[i] == now[i]) continue
                    val was = ListContinuation.parse(before[i])
                    val became = ListContinuation.parse(now[i])
                    assertTrue("$case: line $i is not an item", was != null && became != null)
                    assertEquals("$case: line $i", unindented(before[i]), unindented(now[i]))
                    assertFalse("$case: line $i gained a tab", became!!.indent.contains('\t') && !was!!.indent.contains('\t'))
                    assertTrue("$case: line $i moved the wrong way", if (outdent) became.width < was!!.width else became.width > was!!.width)
                }
                if (outdent || after == text || from != to) continue
                val line = text.substring(0, from).count { it == '\n' }
                if (!wellPlaced(before.subList(0, line + 1))) continue
                val back = ListIndent.tab(after, tab.selectionStart, tab.selectionEnd, outdent = true)
                val restored = back?.let { after.replaceRange(it.start, it.end, it.text) }?.split(separator)
                assertEquals(case, before.map { ListContinuation.parse(it)?.width }, restored?.map { ListContinuation.parse(it)?.width })
                assertEquals(case, before.map(::unindented), restored?.map(::unindented))
            }
        }
    }
}
