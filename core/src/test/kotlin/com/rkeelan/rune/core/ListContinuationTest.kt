package com.rkeelan.rune.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ListContinuationTest {
    private fun enter(before: String, restBlank: Boolean = true) = ListContinuation.enter(before, restBlank)

    @Test
    fun bulletsContinueAsTheSameBullet() {
        assertEquals("\n- ", enter("- milk"))
        assertEquals("\n* ", enter("* milk"))
        assertEquals("\n+ ", enter("+ milk"))
        assertEquals("\n-   ", enter("-   milk"))
        assertEquals("\n-\t", enter("-\tmilk"))
    }

    @Test
    fun numbersContinueAsTheNextNumber() {
        assertEquals("\n2. ", enter("1. one"))
        assertEquals("\n10) ", enter("9) nine"))
        assertEquals("\n08. ", enter("07. seven"))
    }

    @Test
    fun tasksContinueAsOpenTasks() {
        assertEquals("\n- [ ] ", enter("- [x] done"))
        assertEquals("\n- [ ] ", enter("- [X] done"))
        assertEquals("\n3. [ ] ", enter("2. [ ] open"))
        assertEquals("\n- [ ] ", enter("- [ ]", restBlank = false))
    }

    @Test
    fun indentationAndQuotesCarryOver() {
        assertEquals("\n    - ", enter("- one\n    - two"))
        assertEquals("\n\t* ", enter("\t* two"))
        assertEquals("\n> - ", enter("> - quoted"))
        assertEquals("\n> >   1. ", enter("> >   0. deep"))
        assertEquals("\n> ", enter("> a quote"))
        assertEquals("\n> > ", enter("> > a deeper quote"))
    }

    @Test
    fun enterInTheMiddleOfAnItemSplitsIt() {
        assertEquals("\n- ", enter("- mi", restBlank = false))
        // An item that looks empty before the cursor has text after it, so it is split rather than ended.
        assertEquals("\n- ", enter("- ", restBlank = false))
        assertEquals("\n> ", enter("> ", restBlank = false))
    }

    @Test
    fun otherLinesTypeAPlainNewline() {
        assertNull(enter(""))
        assertNull(enter("Some text"))
        assertNull(enter("    indented text"))
        assertNull(enter("-"))
        assertNull(enter("-word"))
        assertNull(enter("1.5 litres"))
        assertNull(enter("# Heading"))
        assertNull(enter("- - -"))
        assertNull(enter("* * *"))
        assertNull(enter("- milk\nSome text"))
        assertNull(enter("1234567890. too long"))
    }

    @Test
    fun enterOnAnEmptyItemOrQuotedLineTypesAPlainNewline() {
        assertNull(enter("- milk\n- "))
        assertNull(enter("1. one\n2. "))
        assertNull(enter("- [ ] "))
        assertNull(enter("- [ ]"))
        assertNull(enter("- milk\n    - "))
        assertNull(enter("> - "))
        assertNull(enter("> "))
        assertNull(enter("> > "))
        assertNull(enter(">"))
    }

    // Backspace with the cursor at the `|` in [line], which holds the cursor's line and may hold lines before and after it.
    private fun backspace(line: String): String? {
        val cursor = line.indexOf('|')
        return ListContinuation.backspace(line.substring(0, cursor), line.substring(cursor + 1))
    }

    @Test
    fun backspaceRemovesTheMarkerOfAnItemThatIsNotIndented() {
        assertEquals("", backspace("- milk\n- |"))
        assertEquals("", backspace("- |milk"))
        assertEquals("", backspace("1. one\n2. |two"))
        assertEquals("", backspace("- [ ] |task"))
        assertEquals("", backspace("- [x]|"))
        assertEquals("", backspace("-\t|tab"))
        assertEquals("> ", backspace("> - |quoted"))
        assertEquals("> > ", backspace("> > 1. |deep"))
    }

    @Test
    fun backspaceRemovesTheInnermostQuote() {
        assertEquals("", backspace("> |"))
        assertEquals("", backspace("> |a quote"))
        assertEquals("> ", backspace("> > |deeper"))
        assertEquals("", backspace(">|"))
        assertEquals("", backspace(">|text"))
        assertEquals("  ", backspace("  > |indented quote"))
    }

    @Test
    fun backspaceOutdentsANestedItemToItsParent() {
        assertEquals("- ", backspace("- milk\n  - |"))
        assertEquals("- ", backspace("- milk\n  - |eggs"))
        assertEquals("  - ", backspace("- a\n  - b\n      - |c"))
        assertEquals("\t- ", backspace("\t- b\n\t\t- |c"))
        assertEquals("1. ", backspace("1. one\n   1. |two"))
        assertEquals("- [ ] ", backspace("- [x] a\n    - [ ] |b"))
        // Siblings and blank lines between the item and its parent are passed over.
        assertEquals("- ", backspace("- a\n\n    - b\n    - c\n\n    - |d"))
        assertEquals("> - ", backspace("> - a\n>   - b\n>\n>   - |c"))
    }

    @Test
    fun backspaceOutdentsANestedItemWithNoParentToTheTabStopBefore() {
        assertEquals("    - ", backspace("        - |"))
        assertEquals("- ", backspace("  - |text"))
        assertEquals("\t- ", backspace("\t\t- |"))
        assertEquals("    - ", backspace("      - |"))
        // Two spaces and a tab reach the first stop, so the item outdents to none.
        assertEquals("- ", backspace("  \t- |"))
        // An unindented paragraph ends the list, so the item above it is not the parent.
        assertEquals("    - ", backspace("- a\nText\n        - |"))
        // Nor is an item at another depth of quotes.
        assertEquals("- ", backspace("> - a\n    - |"))
    }

    @Test
    fun backspaceIgnoresTheLinesAfterTheCursorsAndItsLineBreak() {
        assertEquals("- ", backspace("- a\n  - |b\r\n- c"))
        assertEquals("", backspace("- [ ]|\r\nnext"))
        assertEquals("", backspace("> |\r\n"))
    }

    @Test
    fun backspaceElsewhereDeletesACharacter() {
        assertNull(backspace("|"))
        assertNull(backspace("Some |text"))
        assertNull(backspace("    |indented text"))
        assertNull(backspace("- m|ilk"))
        assertNull(backspace("- milk|"))
        // Only the start of the item's text counts: not within its indentation, its marker, or the space after it.
        assertNull(backspace("  |  - nested"))
        assertNull(backspace("-| milk"))
        assertNull(backspace("1.| one"))
        assertNull(backspace("-  | two spaces"))
        // An item with a task box starts its text after the box.
        assertNull(backspace("- |[ ] task"))
        assertNull(backspace("- [ ]| task"))
        // A quoted item starts its text after its marker, not after its `>`.
        assertNull(backspace("> |- quoted"))
        assertNull(backspace("> a| quote"))
        assertNull(backspace("- |- -"))
        assertNull(backspace("- milk\n|Some text"))
    }
}
