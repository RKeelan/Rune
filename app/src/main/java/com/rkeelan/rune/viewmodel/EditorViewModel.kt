package com.rkeelan.rune.viewmodel

import android.app.Application
import android.net.Uri
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rkeelan.rune.data.EditorPreferences
import com.rkeelan.rune.data.EditorState
import com.rkeelan.rune.data.RecentFile
import com.rkeelan.rune.data.RecentFilesRepository
import com.rkeelan.rune.editor.UndoManager
import com.rkeelan.rune.file.FileManager
import com.rkeelan.rune.file.FileState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class EditorViewModel(application: Application) : AndroidViewModel(application) {

    private val fileManager = FileManager(application)
    private val recentFilesRepository = RecentFilesRepository(application)
    private val undoManager = UndoManager()

    private val _editorState = MutableStateFlow(EditorState())
    val editorState: StateFlow<EditorState> = _editorState.asStateFlow()

    private val _fileState = MutableStateFlow(FileState())
    val fileState: StateFlow<FileState> = _fileState.asStateFlow()

    private val _preferences = MutableStateFlow(EditorPreferences())
    val preferences: StateFlow<EditorPreferences> = _preferences.asStateFlow()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    val recentFiles: StateFlow<List<RecentFile>> = recentFilesRepository.recentFiles
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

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
        _fileState.value = FileState()
        updateUndoRedoState()
    }

    fun openFile(uri: Uri) {
        viewModelScope.launch {
            fileManager.takePersistablePermission(uri)
            val fileName = fileManager.getFileName(uri)

            fileManager.readFile(uri).fold(
                onSuccess = { content ->
                    undoManager.clear()
                    _editorState.value = EditorState(
                        textFieldValue = TextFieldValue(content)
                    )
                    _fileState.value = FileState(
                        uri = uri,
                        name = fileName,
                        isNewFile = false
                    )
                    updateUndoRedoState()
                    recentFilesRepository.addRecentFile(uri.toString(), fileName)
                },
                onFailure = { error ->
                    _errorMessage.value = "Failed to open file: ${error.message}"
                }
            )
        }
    }

    fun saveFile() {
        val currentUri = _fileState.value.uri
        if (currentUri == null) {
            // No URI yet, need Save As
            return
        }

        viewModelScope.launch {
            fileManager.writeFile(currentUri, _editorState.value.text).fold(
                onSuccess = {
                    _editorState.update { it.markSaved() }
                },
                onFailure = { error ->
                    _errorMessage.value = "Failed to save file: ${error.message}"
                }
            )
        }
    }

    fun saveFileAs(uri: Uri) {
        viewModelScope.launch {
            fileManager.takePersistablePermission(uri)
            val fileName = fileManager.getFileName(uri)

            fileManager.writeFile(uri, _editorState.value.text).fold(
                onSuccess = {
                    _fileState.value = FileState(
                        uri = uri,
                        name = fileName,
                        isNewFile = false
                    )
                    _editorState.update { it.markSaved() }
                    recentFilesRepository.addRecentFile(uri.toString(), fileName)
                },
                onFailure = { error ->
                    _errorMessage.value = "Failed to save file: ${error.message}"
                }
            )
        }
    }

    fun openRecentFile(recentFile: RecentFile) {
        val uri = Uri.parse(recentFile.uriString)
        if (fileManager.hasPermission(uri)) {
            openFile(uri)
        } else {
            viewModelScope.launch {
                recentFilesRepository.removeRecentFile(recentFile.uriString)
                _errorMessage.value = "Permission to access this file has been revoked"
            }
        }
    }

    fun removeRecentFile(recentFile: RecentFile) {
        viewModelScope.launch {
            recentFilesRepository.removeRecentFile(recentFile.uriString)
        }
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun hasUnsavedChanges(): Boolean = _editorState.value.isModified

    private fun updateUndoRedoState() {
        _canUndo.value = undoManager.canUndo
        _canRedo.value = undoManager.canRedo
    }
}
