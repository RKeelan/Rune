package com.rkeelan.rune.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rkeelan.rune.editor.ButtonBar
import com.rkeelan.rune.editor.EditorTextField
import com.rkeelan.rune.editor.LineNumbers
import com.rkeelan.rune.ui.theme.RuneTheme
import com.rkeelan.rune.viewmodel.EditorViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            RuneTheme {
                RuneApp()
            }
        }
    }
}

@Composable
fun RuneApp(
    viewModel: EditorViewModel = viewModel()
) {
    val editorState by viewModel.editorState.collectAsState()
    val preferences by viewModel.preferences.collectAsState()
    val canUndo by viewModel.canUndo.collectAsState()
    val canRedo by viewModel.canRedo.collectAsState()

    val scrollState = rememberScrollState()

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            ButtonBar(
                canUndo = canUndo,
                canRedo = canRedo,
                onUndo = viewModel::undo,
                onRedo = viewModel::redo,
                onTab = viewModel::insertTab,
                modifier = Modifier.imePadding()
            )
        }
    ) { innerPadding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (preferences.showLineNumbers) {
                LineNumbers(
                    lineCount = editorState.lineCount,
                    fontSize = preferences.fontSize,
                    scrollState = scrollState
                )
            }

            EditorTextField(
                value = editorState.textFieldValue,
                onValueChange = viewModel::onTextChange,
                fontSize = preferences.fontSize,
                wordWrap = preferences.wordWrap,
                verticalScrollState = scrollState,
                modifier = Modifier.weight(1f)
            )
        }
    }
}
