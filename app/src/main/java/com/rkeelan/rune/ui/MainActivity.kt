package com.rkeelan.rune.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rkeelan.rune.data.Snippet
import com.rkeelan.rune.ui.screens.SnippetEditScreen
import com.rkeelan.rune.ui.screens.SnippetListScreen
import com.rkeelan.rune.ui.theme.RuneTheme
import com.rkeelan.rune.viewmodel.SnippetViewModel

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

sealed class Screen {
    data object List : Screen()
    data object Add : Screen()
    data class Edit(val snippet: Snippet) : Screen()
}

@Composable
fun RuneApp() {
    val viewModel: SnippetViewModel = viewModel()
    var currentScreen by remember { mutableStateOf<Screen>(Screen.List) }

    when (val screen = currentScreen) {
        is Screen.List -> {
            SnippetListScreen(
                viewModel = viewModel,
                onAddSnippet = { currentScreen = Screen.Add },
                onEditSnippet = { snippet -> currentScreen = Screen.Edit(snippet) }
            )
        }

        is Screen.Add -> {
            SnippetEditScreen(
                existingSnippet = null,
                onSave = { snippet ->
                    viewModel.addSnippet(snippet)
                    currentScreen = Screen.List
                },
                onCancel = { currentScreen = Screen.List }
            )
        }

        is Screen.Edit -> {
            SnippetEditScreen(
                existingSnippet = screen.snippet,
                onSave = { snippet ->
                    viewModel.updateSnippet(screen.snippet.abbreviation, snippet)
                    currentScreen = Screen.List
                },
                onCancel = { currentScreen = Screen.List }
            )
        }
    }
}
