package com.rkeelan.rune.viewmodel

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rkeelan.rune.data.EditorPreferences
import com.rkeelan.rune.data.EditorState
import com.rkeelan.rune.data.PreferencesRepository
import com.rkeelan.rune.data.RecentFile
import com.rkeelan.rune.data.RecentFilesRepository
import com.rkeelan.rune.editor.UndoManager
import com.rkeelan.rune.file.FileManager
import com.rkeelan.rune.file.FileState
import com.rkeelan.rune.search.SearchEngine
import com.rkeelan.rune.search.SearchState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class EditorViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "RuneEditor"
    }

    private val fileManager = FileManager(application)
    private val recentFilesRepository = RecentFilesRepository(application)
    private val preferencesRepository = PreferencesRepository(application)
    private val undoManager = UndoManager()
    private val searchEngine = SearchEngine()

    private val _editorState = MutableStateFlow(EditorState())
    val editorState: StateFlow<EditorState> = _editorState.asStateFlow()

    private val _fileState = MutableStateFlow(FileState())
    val fileState: StateFlow<FileState> = _fileState.asStateFlow()

    val preferences: StateFlow<EditorPreferences> = preferencesRepository.preferences
        .stateIn(viewModelScope, SharingStarted.Eagerly, EditorPreferences())

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _searchState = MutableStateFlow(SearchState())
    val searchState: StateFlow<SearchState> = _searchState.asStateFlow()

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
        viewModelScope.launch {
            preferencesRepository.setWordWrap(enabled)
        }
    }

    fun setFontSize(size: Int) {
        viewModelScope.launch {
            preferencesRepository.setFontSize(size)
        }
    }

    fun setShowLineNumbers(show: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setShowLineNumbers(show)
        }
    }

    fun setTabSize(size: Int) {
        viewModelScope.launch {
            preferencesRepository.setTabSize(size)
        }
    }

    fun setDarkTheme(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setDarkTheme(enabled)
        }
    }

    fun setUseSystemTheme(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setUseSystemTheme(enabled)
        }
    }

    fun setSyntaxHighlighting(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setSyntaxHighlighting(enabled)
        }
    }

    fun insertTab() {
        val currentValue = _editorState.value.textFieldValue
        val cursorPos = currentValue.selection.start
        val tabSpaces = " ".repeat(preferences.value.tabSize)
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
        val openStartTime = System.currentTimeMillis()
        Log.i(TAG, "openFile: START uri=$uri")

        viewModelScope.launch {
            fileManager.takePersistablePermission(uri)
            val fileName = fileManager.getFileName(uri)
            Log.i(TAG, "openFile: fileName=$fileName, permission taken")

            val readStartTime = System.currentTimeMillis()
            fileManager.readFile(uri).fold(
                onSuccess = { content ->
                    val readEndTime = System.currentTimeMillis()
                    Log.i(TAG, "openFile: file read complete in ${readEndTime - readStartTime}ms, " +
                            "contentLength=${content.length}")

                    val stateStartTime = System.currentTimeMillis()
                    undoManager.clear()
                    _editorState.value = EditorState(
                        textFieldValue = TextFieldValue(content)
                    )
                    val stateEndTime = System.currentTimeMillis()
                    Log.i(TAG, "openFile: editor state set in ${stateEndTime - stateStartTime}ms")

                    _fileState.value = FileState(
                        uri = uri,
                        name = fileName,
                        isNewFile = false
                    )
                    updateUndoRedoState()
                    recentFilesRepository.addRecentFile(uri.toString(), fileName)

                    val totalTime = System.currentTimeMillis() - openStartTime
                    Log.i(TAG, "openFile: COMPLETE total=${totalTime}ms")
                },
                onFailure = { error ->
                    val elapsed = System.currentTimeMillis() - openStartTime
                    Log.e(TAG, "openFile: FAILED after ${elapsed}ms - ${error.javaClass.simpleName}: ${error.message}")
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

    // Search functions

    fun openSearch() {
        _searchState.update { it.copy(isActive = true) }
    }

    fun closeSearch() {
        _searchState.update { SearchState() }
    }

    fun onSearchQueryChange(query: String) {
        val matches = searchEngine.findAll(
            _editorState.value.text,
            query,
            _searchState.value.caseSensitive
        )
        val currentIndex = if (matches.isNotEmpty()) {
            searchEngine.findNextMatchIndex(matches, _editorState.value.cursorPosition)
        } else -1

        _searchState.update {
            it.copy(
                query = query,
                matches = matches,
                currentMatchIndex = currentIndex
            )
        }

        // Select current match if any
        if (currentIndex >= 0 && matches.isNotEmpty()) {
            selectMatch(matches[currentIndex])
        }
    }

    fun onReplaceTextChange(text: String) {
        _searchState.update { it.copy(replaceText = text) }
    }

    fun searchNext() {
        val state = _searchState.value
        if (state.matches.isEmpty()) return

        val nextIndex = if (state.currentMatchIndex < state.matches.size - 1) {
            state.currentMatchIndex + 1
        } else {
            0
        }

        _searchState.update { it.copy(currentMatchIndex = nextIndex) }
        selectMatch(state.matches[nextIndex])
    }

    fun searchPrevious() {
        val state = _searchState.value
        if (state.matches.isEmpty()) return

        val prevIndex = if (state.currentMatchIndex > 0) {
            state.currentMatchIndex - 1
        } else {
            state.matches.size - 1
        }

        _searchState.update { it.copy(currentMatchIndex = prevIndex) }
        selectMatch(state.matches[prevIndex])
    }

    fun replace() {
        val state = _searchState.value
        val match = state.currentMatch ?: return

        val currentValue = _editorState.value.textFieldValue
        val newText = searchEngine.replaceAt(currentValue.text, match, state.replaceText)
        val newCursorPos = match.start + state.replaceText.length

        val newValue = currentValue.copy(
            text = newText,
            selection = androidx.compose.ui.text.TextRange(newCursorPos)
        )
        onTextChange(newValue)

        // Re-search to update matches
        onSearchQueryChange(state.query)
    }

    fun replaceAll() {
        val state = _searchState.value
        if (state.query.isEmpty() || state.matches.isEmpty()) return

        val currentValue = _editorState.value.textFieldValue
        val newText = searchEngine.replaceAll(
            currentValue.text,
            state.query,
            state.replaceText,
            state.caseSensitive
        )

        val newValue = currentValue.copy(
            text = newText,
            selection = androidx.compose.ui.text.TextRange(0)
        )
        onTextChange(newValue)

        // Re-search to update matches (should be empty now)
        onSearchQueryChange(state.query)
    }

    fun toggleReplaceMode() {
        _searchState.update { it.copy(showReplace = !it.showReplace) }
    }

    private fun selectMatch(match: com.rkeelan.rune.search.SearchMatch) {
        val currentValue = _editorState.value.textFieldValue
        val newValue = currentValue.copy(
            selection = androidx.compose.ui.text.TextRange(match.start, match.end)
        )
        _editorState.update { it.withTextFieldValue(newValue) }
    }
}
