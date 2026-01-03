package com.rkeelan.rune.data

import kotlinx.serialization.Serializable

@Serializable
data class Snippet(
    val abbreviation: String,
    val expansion: String,
    val description: String = ""
)

@Serializable
data class SnippetConfig(
    val snippets: List<Snippet> = emptyList()
)
