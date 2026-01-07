package com.rkeelan.rune.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import com.rkeelan.rune.data.EditorPreferences
import com.rkeelan.rune.editor.ButtonBar
import com.rkeelan.rune.editor.EditorTextField
import com.rkeelan.rune.editor.LineNumbers
import com.rkeelan.rune.search.SearchBar
import com.rkeelan.rune.search.SearchState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    fileName: String,
    isModified: Boolean,
    textFieldValue: TextFieldValue,
    onTextChange: (TextFieldValue) -> Unit,
    preferences: EditorPreferences,
    lineCount: Int,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onTab: () -> Unit,
    onSave: () -> Unit,
    onSaveAs: () -> Unit,
    onClose: () -> Unit,
    onSettings: () -> Unit,
    searchState: SearchState,
    onOpenSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onReplaceTextChange: (String) -> Unit,
    onSearchNext: () -> Unit,
    onSearchPrevious: () -> Unit,
    onReplace: () -> Unit,
    onReplaceAll: () -> Unit,
    onToggleReplace: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    var showMenu by remember { mutableStateOf(false) }

    val title = if (isModified) "$fileName *" else fileName

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Close"
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onOpenSearch) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Search"
                        )
                    }
                    IconButton(onClick = { showMenu = true }) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "Menu"
                        )
                    }
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Save") },
                            onClick = {
                                showMenu = false
                                onSave()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Save As...") },
                            onClick = {
                                showMenu = false
                                onSaveAs()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Settings") },
                            onClick = {
                                showMenu = false
                                onSettings()
                            }
                        )
                    }
                }
            )
        },
        bottomBar = {
            ButtonBar(
                canUndo = canUndo,
                canRedo = canRedo,
                onUndo = onUndo,
                onRedo = onRedo,
                onTab = onTab,
                modifier = Modifier.imePadding()
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            SearchBar(
                state = searchState,
                onQueryChange = onSearchQueryChange,
                onReplaceTextChange = onReplaceTextChange,
                onNext = onSearchNext,
                onPrevious = onSearchPrevious,
                onReplace = onReplace,
                onReplaceAll = onReplaceAll,
                onToggleReplace = onToggleReplace,
                onClose = onCloseSearch
            )

            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f)
            ) {
                if (preferences.showLineNumbers) {
                    LineNumbers(
                        lineCount = lineCount,
                        fontSize = preferences.fontSize,
                        scrollState = scrollState
                    )
                }

                EditorTextField(
                    value = textFieldValue,
                    onValueChange = onTextChange,
                    fontSize = preferences.fontSize,
                    wordWrap = preferences.wordWrap,
                    syntaxHighlighting = preferences.syntaxHighlighting,
                    verticalScrollState = scrollState,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
