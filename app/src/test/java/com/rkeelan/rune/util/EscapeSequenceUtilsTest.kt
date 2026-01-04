package com.rkeelan.rune.util

import org.junit.Assert.assertEquals
import org.junit.Test

class EscapeSequenceUtilsTest {

    // parseEscapeSequences tests

    @Test
    fun `parseEscapeSequences converts tab escape`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("\\t")
        assertEquals("\t", result)
    }

    @Test
    fun `parseEscapeSequences converts newline escape`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("\\n")
        assertEquals("\n", result)
    }

    @Test
    fun `parseEscapeSequences converts carriage return escape`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("\\r")
        assertEquals("\r", result)
    }

    @Test
    fun `parseEscapeSequences converts mixed escapes`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("Hello\\tWorld\\nNew Line\\rReturn")
        assertEquals("Hello\tWorld\nNew Line\rReturn", result)
    }

    @Test
    fun `parseEscapeSequences leaves plain text unchanged`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("Hello World")
        assertEquals("Hello World", result)
    }

    @Test
    fun `parseEscapeSequences handles empty string`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("")
        assertEquals("", result)
    }

    @Test
    fun `parseEscapeSequences handles multiple consecutive escapes`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("\\t\\t\\n\\n")
        assertEquals("\t\t\n\n", result)
    }

    @Test
    fun `parseEscapeSequences handles escape at start`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("\\tStart with tab")
        assertEquals("\tStart with tab", result)
    }

    @Test
    fun `parseEscapeSequences handles escape at end`() {
        val result = EscapeSequenceUtils.parseEscapeSequences("End with tab\\t")
        assertEquals("End with tab\t", result)
    }

    // formatExpansionForDisplay tests

    @Test
    fun `formatExpansionForDisplay converts tab to escape`() {
        val result = EscapeSequenceUtils.formatExpansionForDisplay("\t")
        assertEquals("\\t", result)
    }

    @Test
    fun `formatExpansionForDisplay converts newline to escape`() {
        val result = EscapeSequenceUtils.formatExpansionForDisplay("\n")
        assertEquals("\\n", result)
    }

    @Test
    fun `formatExpansionForDisplay converts carriage return to escape`() {
        val result = EscapeSequenceUtils.formatExpansionForDisplay("\r")
        assertEquals("\\r", result)
    }

    @Test
    fun `formatExpansionForDisplay converts mixed characters`() {
        val result = EscapeSequenceUtils.formatExpansionForDisplay("Hello\tWorld\nNew Line\rReturn")
        assertEquals("Hello\\tWorld\\nNew Line\\rReturn", result)
    }

    @Test
    fun `formatExpansionForDisplay leaves plain text unchanged`() {
        val result = EscapeSequenceUtils.formatExpansionForDisplay("Hello World")
        assertEquals("Hello World", result)
    }

    @Test
    fun `formatExpansionForDisplay handles empty string`() {
        val result = EscapeSequenceUtils.formatExpansionForDisplay("")
        assertEquals("", result)
    }

    // formatExpansionForEditing tests

    @Test
    fun `formatExpansionForEditing converts tab to escape`() {
        val result = EscapeSequenceUtils.formatExpansionForEditing("\t")
        assertEquals("\\t", result)
    }

    @Test
    fun `formatExpansionForEditing converts newline to escape`() {
        val result = EscapeSequenceUtils.formatExpansionForEditing("\n")
        assertEquals("\\n", result)
    }

    @Test
    fun `formatExpansionForEditing converts carriage return to escape`() {
        val result = EscapeSequenceUtils.formatExpansionForEditing("\r")
        assertEquals("\\r", result)
    }

    @Test
    fun `formatExpansionForEditing and formatExpansionForDisplay produce same output`() {
        val input = "Test\t\n\r"
        val displayResult = EscapeSequenceUtils.formatExpansionForDisplay(input)
        val editingResult = EscapeSequenceUtils.formatExpansionForEditing(input)
        assertEquals(displayResult, editingResult)
    }

    // Round-trip tests

    @Test
    fun `round trip parse then format preserves escapes`() {
        val original = "\\t\\n\\r"
        val parsed = EscapeSequenceUtils.parseEscapeSequences(original)
        val formatted = EscapeSequenceUtils.formatExpansionForDisplay(parsed)
        assertEquals(original, formatted)
    }

    @Test
    fun `round trip format then parse preserves characters`() {
        val original = "\t\n\r"
        val formatted = EscapeSequenceUtils.formatExpansionForDisplay(original)
        val parsed = EscapeSequenceUtils.parseEscapeSequences(formatted)
        assertEquals(original, parsed)
    }

    @Test
    fun `complex round trip with mixed content`() {
        val original = "Line 1\\nLine 2\\tTabbed\\rCarriage"
        val parsed = EscapeSequenceUtils.parseEscapeSequences(original)
        val formatted = EscapeSequenceUtils.formatExpansionForDisplay(parsed)
        assertEquals(original, formatted)
    }
}
