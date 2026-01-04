package com.rkeelan.rune.service

import com.rkeelan.rune.data.Snippet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TextExpansionMatcherTest {

    private val testSnippets = listOf(
        Snippet(",,t", "\t", "Tab"),
        Snippet(",,n", "\n", "Newline"),
        Snippet(",,sig", "Best regards,\nRichard", "Email signature"),
        Snippet("...", "\u2026", "Ellipsis")
    )

    // findMatchingSnippet tests

    @Test
    fun `findMatchingSnippet with exact match at end returns snippet`() {
        val result = TextExpansionMatcher.findMatchingSnippet("Hello,,t", testSnippets)
        assertEquals(",,t", result?.abbreviation)
    }

    @Test
    fun `findMatchingSnippet with no match returns null`() {
        val result = TextExpansionMatcher.findMatchingSnippet("Hello world", testSnippets)
        assertNull(result)
    }

    @Test
    fun `findMatchingSnippet with partial match does not match`() {
        val result = TextExpansionMatcher.findMatchingSnippet("Hello,,", testSnippets)
        assertNull(result)
    }

    @Test
    fun `findMatchingSnippet with abbreviation in middle does not match`() {
        val result = TextExpansionMatcher.findMatchingSnippet("Hello,,t world", testSnippets)
        assertNull(result)
    }

    @Test
    fun `findMatchingSnippet with multiple snippets returns first match`() {
        val result = TextExpansionMatcher.findMatchingSnippet("Text,,t", testSnippets)
        assertEquals(",,t", result?.abbreviation)
    }

    @Test
    fun `findMatchingSnippet with longer abbreviation matches`() {
        val result = TextExpansionMatcher.findMatchingSnippet("Dear John,,sig", testSnippets)
        assertEquals(",,sig", result?.abbreviation)
    }

    @Test
    fun `findMatchingSnippet with empty snippets list returns null`() {
        val result = TextExpansionMatcher.findMatchingSnippet("Hello,,t", emptyList())
        assertNull(result)
    }

    @Test
    fun `findMatchingSnippet with empty text returns null`() {
        val result = TextExpansionMatcher.findMatchingSnippet("", testSnippets)
        assertNull(result)
    }

    @Test
    fun `findMatchingSnippet with only abbreviation matches`() {
        val result = TextExpansionMatcher.findMatchingSnippet(",,t", testSnippets)
        assertEquals(",,t", result?.abbreviation)
    }

    @Test
    fun `findMatchingSnippet with special character abbreviation`() {
        val result = TextExpansionMatcher.findMatchingSnippet("Wait...", testSnippets)
        assertEquals("...", result?.abbreviation)
    }

    // performExpansion tests

    @Test
    fun `performExpansion replaces abbreviation with expansion`() {
        val snippet = Snippet(",,t", "\t", "Tab")
        val result = TextExpansionMatcher.performExpansion("Hello,,t", snippet)
        assertEquals("Hello\t", result)
    }

    @Test
    fun `performExpansion preserves text before abbreviation`() {
        val snippet = Snippet(",,sig", "Best regards,\nRichard", "Signature")
        val result = TextExpansionMatcher.performExpansion("Dear John,,,sig", snippet)
        assertEquals("Dear John,Best regards,\nRichard", result)
    }

    @Test
    fun `performExpansion with abbreviation only returns expansion`() {
        val snippet = Snippet(",,t", "\t", "Tab")
        val result = TextExpansionMatcher.performExpansion(",,t", snippet)
        assertEquals("\t", result)
    }

    @Test
    fun `performExpansion with multiline expansion`() {
        val snippet = Snippet(",,addr", "123 Main St\nCity, State 12345", "Address")
        val result = TextExpansionMatcher.performExpansion("Ship to:,,addr", snippet)
        assertEquals("Ship to:123 Main St\nCity, State 12345", result)
    }

    @Test
    fun `performExpansion with tab expansion`() {
        val snippet = Snippet(",,t", "\t", "Tab")
        val result = TextExpansionMatcher.performExpansion("Column1,,t", snippet)
        assertEquals("Column1\t", result)
    }

    @Test
    fun `performExpansion with unicode expansion`() {
        val snippet = Snippet("...", "\u2026", "Ellipsis")
        val result = TextExpansionMatcher.performExpansion("Wait...", snippet)
        assertEquals("Wait\u2026", result)
    }

    @Test
    fun `performExpansion with longer expansion than abbreviation`() {
        val snippet = Snippet(",,e", "example@email.com", "Email")
        val result = TextExpansionMatcher.performExpansion("Contact:,,e", snippet)
        assertEquals("Contact:example@email.com", result)
    }

    @Test
    fun `performExpansion with shorter expansion than abbreviation`() {
        val snippet = Snippet(",,tab", "\t", "Tab")
        val result = TextExpansionMatcher.performExpansion("Data,,tab", snippet)
        assertEquals("Data\t", result)
    }

    // Integration-like tests

    @Test
    fun `find and expand workflow`() {
        val text = "Hello World,,n"
        val match = TextExpansionMatcher.findMatchingSnippet(text, testSnippets)

        assertEquals(",,n", match?.abbreviation)

        val expanded = TextExpansionMatcher.performExpansion(text, match!!)
        assertEquals("Hello World\n", expanded)
    }

    @Test
    fun `find and expand with signature`() {
        val text = "Thank you for your inquiry.,,sig"
        val match = TextExpansionMatcher.findMatchingSnippet(text, testSnippets)

        assertEquals(",,sig", match?.abbreviation)

        val expanded = TextExpansionMatcher.performExpansion(text, match!!)
        assertEquals("Thank you for your inquiry.Best regards,\nRichard", expanded)
    }
}
