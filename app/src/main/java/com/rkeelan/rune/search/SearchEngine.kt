package com.rkeelan.rune.search

class SearchEngine {

    fun findAll(text: String, query: String, caseSensitive: Boolean): List<SearchMatch> {
        if (query.isEmpty()) return emptyList()

        val matches = mutableListOf<SearchMatch>()
        val searchText = if (caseSensitive) text else text.lowercase()
        val searchQuery = if (caseSensitive) query else query.lowercase()

        var index = 0
        while (index < searchText.length) {
            val foundIndex = searchText.indexOf(searchQuery, index)
            if (foundIndex == -1) break

            matches.add(SearchMatch(foundIndex, foundIndex + query.length))
            index = foundIndex + 1
        }

        return matches
    }

    fun replaceAt(text: String, match: SearchMatch, replacement: String): String {
        return text.substring(0, match.start) + replacement + text.substring(match.end)
    }

    fun replaceAll(text: String, query: String, replacement: String, caseSensitive: Boolean): String {
        if (query.isEmpty()) return text

        return if (caseSensitive) {
            text.replace(query, replacement)
        } else {
            text.replace(Regex(Regex.escape(query), RegexOption.IGNORE_CASE), replacement)
        }
    }

    fun findNextMatchIndex(matches: List<SearchMatch>, cursorPosition: Int): Int {
        if (matches.isEmpty()) return -1

        // Find the next match after cursor position
        for (i in matches.indices) {
            if (matches[i].start >= cursorPosition) {
                return i
            }
        }

        // Wrap around to start
        return 0
    }

    fun findPreviousMatchIndex(matches: List<SearchMatch>, currentIndex: Int): Int {
        if (matches.isEmpty()) return -1

        return if (currentIndex <= 0) {
            matches.size - 1
        } else {
            currentIndex - 1
        }
    }
}
