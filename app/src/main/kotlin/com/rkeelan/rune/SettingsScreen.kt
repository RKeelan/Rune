package com.rkeelan.rune

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Settings, which Home's overflow menu opens. There is nothing to set yet, so it says which build this is. */
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.screenPadding()) {
            ScreenTop("Settings", subtitle = "Rune ${BuildConfig.VERSION_NAME} (${BuildConfig.FLAVOR})", onBack = onBack)
            Text(
                "Nothing to set yet.",
                Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
