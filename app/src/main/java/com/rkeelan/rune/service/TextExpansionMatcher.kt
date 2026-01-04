package com.rkeelan.rune.service

import com.rkeelan.rune.data.Snippet

/**
 * Pure functions for text expansion matching logic.
 * Extracted from RuneAccessibilityService for testability.
 */
object TextExpansionMatcher {

    /**
     * Finds a snippet whose abbreviation matches the end of the given text.
     * Returns the first matching snippet, or null if no match is found.
     */
    fun findMatchingSnippet(text: String, snippets: List<Snippet>): Snippet? {
        if (text.isEmpty() || snippets.isEmpty()) return null

        return snippets.firstOrNull { snippet ->
            text.endsWith(snippet.abbreviation)
        }
    }

    /**
     * Calculates the expanded text by replacing the abbreviation at the end
     * of the current text with the snippet's expansion.
     *
     * @param currentText The text containing the abbreviation at the end
     * @param snippet The snippet to expand
     * @return The text with the abbreviation replaced by the expansion
     */
    fun performExpansion(currentText: String, snippet: Snippet): String {
        val abbreviationLength = snippet.abbreviation.length
        val textBeforeAbbreviation = currentText.dropLast(abbreviationLength)
        return textBeforeAbbreviation + snippet.expansion
    }
}
