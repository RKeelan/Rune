package com.rkeelan.rune.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rkeelan.rune.file.FileManager
import com.rkeelan.rune.ui.screens.EditorScreen
import com.rkeelan.rune.ui.screens.FilePickerScreen
import com.rkeelan.rune.ui.screens.SettingsScreen
import com.rkeelan.rune.ui.theme.RuneTheme
import com.rkeelan.rune.viewmodel.EditorViewModel

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "RuneMain"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Check for incoming file intent
        val incomingUri = handleIncomingIntent(intent)

        setContent {
            RuneAppWithTheme(initialUri = incomingUri)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Handle file opened while app is already running
        val uri = handleIncomingIntent(intent)
        if (uri != null) {
            Log.i(TAG, "onNewIntent: received uri=$uri (app already running)")
            // For now, log it - proper handling would require passing to ViewModel
        }
    }

    private fun handleIncomingIntent(intent: Intent?): Uri? {
        if (intent == null) return null

        Log.i(TAG, "handleIncomingIntent: action=${intent.action}, data=${intent.data}, type=${intent.type}")

        return when (intent.action) {
            Intent.ACTION_VIEW -> {
                intent.data?.also { uri ->
                    Log.i(TAG, "handleIncomingIntent: ACTION_VIEW uri=$uri")
                }
            }
            else -> null
        }
    }
}

@Composable
fun RuneAppWithTheme(
    viewModel: EditorViewModel = viewModel(),
    initialUri: Uri? = null
) {
    val preferences by viewModel.preferences.collectAsState()
    val systemDarkTheme = isSystemInDarkTheme()

    val darkTheme = if (preferences.useSystemTheme) {
        systemDarkTheme
    } else {
        preferences.darkTheme
    }

    RuneTheme(darkTheme = darkTheme) {
        RuneApp(viewModel = viewModel, initialUri = initialUri)
    }
}

sealed class Screen {
    data object FilePicker : Screen()
    data object Editor : Screen()
    data object Settings : Screen()
}

@Composable
fun RuneApp(
    viewModel: EditorViewModel = viewModel(),
    initialUri: Uri? = null
) {
    val editorState by viewModel.editorState.collectAsState()
    val fileState by viewModel.fileState.collectAsState()
    val preferences by viewModel.preferences.collectAsState()
    val canUndo by viewModel.canUndo.collectAsState()
    val canRedo by viewModel.canRedo.collectAsState()
    val recentFiles by viewModel.recentFiles.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val searchState by viewModel.searchState.collectAsState()

    // Start on editor screen if we have an initial URI to open
    var currentScreen by remember { mutableStateOf<Screen>(
        if (initialUri != null) Screen.Editor else Screen.FilePicker
    ) }

    // Handle initial URI from intent
    LaunchedEffect(initialUri) {
        initialUri?.let { uri ->
            viewModel.openFile(uri)
        }
    }
    var showUnsavedDialog by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }

    // File picker launcher
    val openFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            viewModel.openFile(it)
            currentScreen = Screen.Editor
        }
    }

    // Save file launcher (for Save As / new files)
    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri: Uri? ->
        uri?.let {
            viewModel.saveFileAs(it)
        }
    }

    // Show error messages
    LaunchedEffect(errorMessage) {
        errorMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearError()
        }
    }

    fun handleClose() {
        if (viewModel.hasUnsavedChanges()) {
            pendingAction = { currentScreen = Screen.FilePicker }
            showUnsavedDialog = true
        } else {
            currentScreen = Screen.FilePicker
        }
    }

    fun handleSave() {
        if (fileState.isNewFile) {
            saveFileLauncher.launch("untitled.md")
        } else {
            viewModel.saveFile()
        }
    }

    // Unsaved changes dialog
    if (showUnsavedDialog) {
        AlertDialog(
            onDismissRequest = {
                showUnsavedDialog = false
                pendingAction = null
            },
            title = { Text("Unsaved Changes") },
            text = { Text("You have unsaved changes. Do you want to save before closing?") },
            confirmButton = {
                TextButton(onClick = {
                    showUnsavedDialog = false
                    handleSave()
                    pendingAction?.invoke()
                    pendingAction = null
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showUnsavedDialog = false
                    pendingAction?.invoke()
                    pendingAction = null
                }) {
                    Text("Discard")
                }
            }
        )
    }

    when (currentScreen) {
        Screen.FilePicker -> {
            FilePickerScreen(
                recentFiles = recentFiles,
                onNewFile = {
                    viewModel.newDocument()
                    currentScreen = Screen.Editor
                },
                onOpenFile = {
                    openFileLauncher.launch(FileManager.SUPPORTED_MIME_TYPES)
                },
                onRecentFileClick = { recentFile ->
                    viewModel.openRecentFile(recentFile)
                    currentScreen = Screen.Editor
                },
                onRecentFileRemove = { recentFile ->
                    viewModel.removeRecentFile(recentFile)
                }
            )
        }

        Screen.Editor -> {
            EditorScreen(
                fileName = fileState.displayName,
                isModified = editorState.isModified,
                textFieldValue = editorState.textFieldValue,
                onTextChange = viewModel::onTextChange,
                preferences = preferences,
                lineCount = editorState.lineCount,
                canUndo = canUndo,
                canRedo = canRedo,
                onUndo = viewModel::undo,
                onRedo = viewModel::redo,
                onTab = viewModel::insertTab,
                onSave = ::handleSave,
                onSaveAs = { saveFileLauncher.launch("${fileState.displayName}.md") },
                onClose = ::handleClose,
                onSettings = { currentScreen = Screen.Settings },
                searchState = searchState,
                onOpenSearch = viewModel::openSearch,
                onCloseSearch = viewModel::closeSearch,
                onSearchQueryChange = viewModel::onSearchQueryChange,
                onReplaceTextChange = viewModel::onReplaceTextChange,
                onSearchNext = viewModel::searchNext,
                onSearchPrevious = viewModel::searchPrevious,
                onReplace = viewModel::replace,
                onReplaceAll = viewModel::replaceAll,
                onToggleReplace = viewModel::toggleReplaceMode
            )
        }

        Screen.Settings -> {
            SettingsScreen(
                preferences = preferences,
                onWordWrapChange = viewModel::setWordWrap,
                onFontSizeChange = viewModel::setFontSize,
                onShowLineNumbersChange = viewModel::setShowLineNumbers,
                onTabSizeChange = viewModel::setTabSize,
                onDarkThemeChange = viewModel::setDarkTheme,
                onUseSystemThemeChange = viewModel::setUseSystemTheme,
                onSyntaxHighlightingChange = viewModel::setSyntaxHighlighting,
                onBack = { currentScreen = Screen.Editor }
            )
        }
    }

    SnackbarHost(hostState = snackbarHostState)
}
