package com.rkeelan.rune.util

/**
 * Utility functions for handling escape sequences in snippet expansions.
 */
object EscapeSequenceUtils {

    /**
     * Converts escape sequence notation (\\t, \\n, \\r) to actual characters.
     * Used when saving user input to storage.
     */
    fun parseEscapeSequences(text: String): String {
        return text
            .replace("\\t", "\t")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
    }

    /**
     * Converts actual whitespace characters to escape sequence notation for display.
     * Used when showing expansions in the snippet list.
     */
    fun formatExpansionForDisplay(expansion: String): String {
        return expansion
            .replace("\t", "\\t")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
    }

    /**
     * Converts actual whitespace characters to escape sequence notation for editing.
     * Used when pre-filling the edit form with existing snippet data.
     */
    fun formatExpansionForEditing(expansion: String): String {
        return expansion
            .replace("\t", "\\t")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
    }
}
