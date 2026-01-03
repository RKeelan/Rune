package com.rkeelan.rune.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.rkeelan.rune.data.Snippet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SnippetEditScreen(
    existingSnippet: Snippet?,
    onSave: (Snippet) -> Unit,
    onCancel: () -> Unit
) {
    val isEditing = existingSnippet != null

    var abbreviation by remember { mutableStateOf(existingSnippet?.abbreviation ?: "") }
    var expansion by remember {
        mutableStateOf(formatExpansionForEditing(existingSnippet?.expansion ?: ""))
    }
    var description by remember { mutableStateOf(existingSnippet?.description ?: "") }

    var abbreviationError by remember { mutableStateOf<String?>(null) }
    var expansionError by remember { mutableStateOf<String?>(null) }

    fun validate(): Boolean {
        var isValid = true

        if (abbreviation.isBlank()) {
            abbreviationError = "Abbreviation is required"
            isValid = false
        } else {
            abbreviationError = null
        }

        if (expansion.isBlank()) {
            expansionError = "Expansion is required"
            isValid = false
        } else {
            expansionError = null
        }

        return isValid
    }

    fun handleSave() {
        if (validate()) {
            val snippet = Snippet(
                abbreviation = abbreviation,
                expansion = parseEscapeSequences(expansion),
                description = description
            )
            onSave(snippet)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isEditing) "Edit Snippet" else "Add Snippet") },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Cancel")
                    }
                },
                actions = {
                    IconButton(onClick = { handleSave() }) {
                        Icon(Icons.Default.Check, contentDescription = "Save")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp)
        ) {
            OutlinedTextField(
                value = abbreviation,
                onValueChange = {
                    abbreviation = it
                    abbreviationError = null
                },
                label = { Text("Abbreviation") },
                placeholder = { Text("e.g., ,,t") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                isError = abbreviationError != null,
                supportingText = abbreviationError?.let { { Text(it) } },
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                enabled = !isEditing
            )

            Spacer(modifier = Modifier.height(16.dp))

            OutlinedTextField(
                value = expansion,
                onValueChange = {
                    expansion = it
                    expansionError = null
                },
                label = { Text("Expansion") },
                placeholder = { Text("e.g., \\t for tab") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                isError = expansionError != null,
                supportingText = {
                    Text(
                        expansionError ?: "Use \\t for tab, \\n for newline"
                    )
                },
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace)
            )

            Spacer(modifier = Modifier.height(16.dp))

            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { Text("Description (optional)") },
                placeholder = { Text("e.g., Tab character") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
        }
    }
}

private fun formatExpansionForEditing(expansion: String): String {
    return expansion
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
}

private fun parseEscapeSequences(text: String): String {
    return text
        .replace("\\t", "\t")
        .replace("\\n", "\n")
        .replace("\\r", "\r")
}
