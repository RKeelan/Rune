package com.rkeelan.rune.data

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

data class EditorState(
    val textFieldValue: TextFieldValue = TextFieldValue(),
    val isModified: Boolean = false
) {
    val text: String get() = textFieldValue.text
    val selection: TextRange get() = textFieldValue.selection
    val cursorPosition: Int get() = textFieldValue.selection.start
    val lineCount: Int get() = text.count { it == '\n' } + 1

    fun withText(newText: String): EditorState = copy(
        textFieldValue = textFieldValue.copy(text = newText),
        isModified = true
    )

    fun withTextFieldValue(value: TextFieldValue): EditorState = copy(
        textFieldValue = value,
        isModified = text != value.text || isModified
    )

    fun markSaved(): EditorState = copy(isModified = false)
}
