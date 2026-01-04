package com.rkeelan.rune.viewmodel

import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import com.rkeelan.rune.data.EditorPreferences
import com.rkeelan.rune.data.EditorState
import com.rkeelan.rune.editor.UndoManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class EditorViewModel : ViewModel() {

    private val undoManager = UndoManager()

    private val _editorState = MutableStateFlow(EditorState())
    val editorState: StateFlow<EditorState> = _editorState.asStateFlow()

    private val _preferences = MutableStateFlow(EditorPreferences())
    val preferences: StateFlow<EditorPreferences> = _preferences.asStateFlow()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    fun onTextChange(newValue: TextFieldValue) {
        val oldValue = _editorState.value.textFieldValue
        if (oldValue.text != newValue.text) {
            undoManager.recordChange(oldValue, newValue)
            updateUndoRedoState()
        }
        _editorState.update { it.withTextFieldValue(newValue) }
    }

    fun undo() {
        undoManager.undo(_editorState.value.textFieldValue)?.let { restoredState ->
            _editorState.update { it.withTextFieldValue(restoredState) }
            updateUndoRedoState()
        }
    }

    fun redo() {
        undoManager.redo(_editorState.value.textFieldValue)?.let { restoredState ->
            _editorState.update { it.withTextFieldValue(restoredState) }
            updateUndoRedoState()
        }
    }

    fun setWordWrap(enabled: Boolean) {
        _preferences.update { it.copy(wordWrap = enabled) }
    }

    fun setFontSize(size: Int) {
        _preferences.update { it.copy(fontSize = size.coerceIn(8, 32)) }
    }

    fun setShowLineNumbers(show: Boolean) {
        _preferences.update { it.copy(showLineNumbers = show) }
    }

    fun insertTab() {
        val currentValue = _editorState.value.textFieldValue
        val cursorPos = currentValue.selection.start
        val tabSpaces = " ".repeat(_preferences.value.tabSize)
        val newText = currentValue.text.substring(0, cursorPos) +
            tabSpaces +
            currentValue.text.substring(cursorPos)
        val newValue = currentValue.copy(
            text = newText,
            selection = androidx.compose.ui.text.TextRange(cursorPos + tabSpaces.length)
        )
        onTextChange(newValue)
    }

    fun newDocument() {
        undoManager.clear()
        _editorState.value = EditorState()
        updateUndoRedoState()
    }

    fun loadContent(content: String) {
        undoManager.clear()
        _editorState.value = EditorState(
            textFieldValue = TextFieldValue(content)
        )
        updateUndoRedoState()
    }

    fun markSaved() {
        _editorState.update { it.markSaved() }
    }

    private fun updateUndoRedoState() {
        _canUndo.value = undoManager.canUndo
        _canRedo.value = undoManager.canRedo
    }
}
