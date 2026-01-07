package com.rkeelan.rune.data

data class EditorPreferences(
    val wordWrap: Boolean = true,
    val fontSize: Int = 14,
    val showLineNumbers: Boolean = true,
    val tabSize: Int = 4,
    val darkTheme: Boolean = false,
    val useSystemTheme: Boolean = true,
    val syntaxHighlighting: Boolean = true
)
