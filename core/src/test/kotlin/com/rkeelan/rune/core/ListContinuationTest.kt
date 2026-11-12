package com.rkeelan.rune.core

import com.rkeelan.rune.core.ListEnter.Continue
import com.rkeelan.rune.core.ListEnter.Rewrite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ListContinuationTest {
    private fun enter(before: String, restBlank: Boolean = true) = ListContinuation.enter(before, restBlank)

    @Test
    fun bulletsContinueAsTheSameBullet() {
        assertEquals(Continue("\n- "), enter("- milk"))
        assertEquals(Continue("\n* "), enter("* milk"))
        assertEquals(Continue("\n+ "), enter("+ milk"))
        assertEquals(Continue("\n-   "), enter("-   milk"))
        assertEquals(Continue("\n-\t"), enter("-\tmilk"))
    }

    @Test
    fun numbersContinueAsTheNextNumber() {
        assertEquals(Continue("\n2. "), enter("1. one"))
        assertEquals(Continue("\n10) "), enter("9) nine"))
        assertEquals(Continue("\n08. "), enter("07. seven"))
    }

    @Test
    fun tasksContinueAsOpenTasks() {
        assertEquals(Continue("\n- [ ] "), enter("- [x] done"))
        assertEquals(Continue("\n- [ ] "), enter("- [X] done"))
        assertEquals(Continue("\n3. [ ] "), enter("2. [ ] open"))
        assertEquals(Continue("\n- [ ] "), enter("- [ ]", restBlank = false))
    }

    @Test
    fun indentationAndQuotesCarryOver() {
        assertEquals(Continue("\n    - "), enter("- one\n    - two"))
        assertEquals(Continue("\n\t* "), enter("\t* two"))
        assertEquals(Continue("\n> - "), enter("> - quoted"))
        assertEquals(Continue("\n> >   1. "), enter("> >   0. deep"))
        assertEquals(Continue("\n> "), enter("> a quote"))
        assertEquals(Continue("\n> > "), enter("> > a deeper quote"))
    }

    @Test
    fun enterInTheMiddleOfAnItemSplitsIt() {
        assertEquals(Continue("\n- "), enter("- mi", restBlank = false))
        // An item that looks empty before the cursor has text after it, so it is split rather than ended.
        assertEquals(Continue("\n- "), enter("- ", restBlank = false))
        assertEquals(Continue("\n> "), enter("> ", restBlank = false))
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
    fun anEmptyTopLevelItemLosesItsMarker() {
        assertEquals(Rewrite(""), enter("- milk\n- "))
        assertEquals(Rewrite(""), enter("1. one\n2. "))
        assertEquals(Rewrite(""), enter("- [ ] "))
        assertEquals(Rewrite("> "), enter("> - "))
    }

    @Test
    fun anEmptyQuotedLineLosesItsInnermostQuote() {
        assertEquals(Rewrite(""), enter("> "))
        assertEquals(Rewrite("> "), enter("> > "))
        assertEquals(Rewrite(""), enter(">"))
    }

    @Test
    fun anEmptyNestedItemOutdentsToItsParent() {
        assertEquals(Rewrite("- "), enter("- milk\n  - "))
        assertEquals(Rewrite("  - "), enter("- a\n  - b\n      - "))
        assertEquals(Rewrite("\t- "), enter("\t- b\n\t\t- "))
        assertEquals(Rewrite("1. "), enter("1. one\n   1. "))
        assertEquals(Rewrite("- [ ] "), enter("- [x] a\n    - [ ] "))
        // Siblings and blank lines between the item and its parent are passed over.
        assertEquals(Rewrite("- "), enter("- a\n\n    - b\n    - c\n\n    - "))
        assertEquals(Rewrite("> - "), enter("> - a\n>   - b\n>\n>   - "))
    }

    @Test
    fun anEmptyNestedItemWithNoParentOutdentsToTheTabStopBefore() {
        assertEquals(Rewrite("    - "), enter("        - "))
        assertEquals(Rewrite("- "), enter("  - "))
        assertEquals(Rewrite("\t- "), enter("\t\t- "))
        assertEquals(Rewrite("    - "), enter("      - "))
        // Two spaces and a tab reach the first stop, so the item outdents to none.
        assertEquals(Rewrite("- "), enter("  \t- "))
        // An unindented paragraph ends the list, so the item above it is not the parent.
        assertEquals(Rewrite("    - "), enter("- a\nText\n        - "))
        // Nor is an item at another depth of quotes.
        assertEquals(Rewrite("- "), enter("> - a\n    - "))
    }
}
