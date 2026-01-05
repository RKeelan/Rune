package com.rkeelan.rune.search

data class SearchMatch(
    val start: Int,
    val end: Int
)

data class SearchState(
    val isActive: Boolean = false,
    val query: String = "",
    val replaceText: String = "",
    val matches: List<SearchMatch> = emptyList(),
    val currentMatchIndex: Int = -1,
    val caseSensitive: Boolean = false,
    val showReplace: Boolean = false
) {
    val matchCount: Int get() = matches.size
    val hasMatches: Boolean get() = matches.isNotEmpty()
    val currentMatch: SearchMatch? get() = matches.getOrNull(currentMatchIndex)

    val displayText: String
        get() = when {
            query.isEmpty() -> ""
            matches.isEmpty() -> "No matches"
            else -> "${currentMatchIndex + 1} of $matchCount"
        }
}
