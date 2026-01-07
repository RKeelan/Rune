package com.rkeelan.rune.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.rkeelan.rune.data.EditorPreferences

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    preferences: EditorPreferences,
    onWordWrapChange: (Boolean) -> Unit,
    onFontSizeChange: (Int) -> Unit,
    onShowLineNumbersChange: (Boolean) -> Unit,
    onTabSizeChange: (Int) -> Unit,
    onDarkThemeChange: (Boolean) -> Unit,
    onUseSystemThemeChange: (Boolean) -> Unit,
    onSyntaxHighlightingChange: (Boolean) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Appearance section
            SectionHeader("Appearance")

            SwitchSetting(
                title = "Use system theme",
                description = "Follow system dark/light mode",
                checked = preferences.useSystemTheme,
                onCheckedChange = onUseSystemThemeChange
            )

            if (!preferences.useSystemTheme) {
                SwitchSetting(
                    title = "Dark theme",
                    description = "Use dark colour scheme",
                    checked = preferences.darkTheme,
                    onCheckedChange = onDarkThemeChange
                )
            }

            SwitchSetting(
                title = "Syntax highlighting",
                description = "Highlight Markdown/MDX syntax",
                checked = preferences.syntaxHighlighting,
                onCheckedChange = onSyntaxHighlightingChange
            )

            Divider(modifier = Modifier.padding(vertical = 8.dp))

            // Editor section
            SectionHeader("Editor")

            SliderSetting(
                title = "Font size",
                value = preferences.fontSize,
                valueRange = 8..32,
                onValueChange = onFontSizeChange,
                valueLabel = "${preferences.fontSize} sp"
            )

            SwitchSetting(
                title = "Word wrap",
                description = "Wrap long lines to fit screen",
                checked = preferences.wordWrap,
                onCheckedChange = onWordWrapChange
            )

            SwitchSetting(
                title = "Show line numbers",
                description = "Display line numbers in margin",
                checked = preferences.showLineNumbers,
                onCheckedChange = onShowLineNumbersChange
            )

            SliderSetting(
                title = "Tab size",
                value = preferences.tabSize,
                valueRange = 2..8,
                onValueChange = onTabSizeChange,
                valueLabel = "${preferences.tabSize} spaces"
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(vertical = 8.dp)
    )
}

@Composable
private fun SwitchSetting(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
private fun SliderSetting(
    title: String,
    value: Int,
    valueRange: IntRange,
    onValueChange: (Int) -> Unit,
    valueLabel: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(it.toInt()) },
            valueRange = valueRange.first.toFloat()..valueRange.last.toFloat(),
            steps = valueRange.last - valueRange.first - 1
        )
    }
}
