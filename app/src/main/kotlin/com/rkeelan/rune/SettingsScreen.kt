package com.rkeelan.rune

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.rkeelan.rune.onedrive.OneDriveAccount

/** Settings, which Home's overflow menu opens: which build this is, whether the editor numbers lines, and the sign-in to OneDrive. */
@Composable
fun SettingsScreen(oneDrive: OneDriveAccount, preferences: Preferences, onSignIn: () -> Unit, onBack: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.screenPadding()) {
            ScreenTop("Settings", subtitle = "Rune ${BuildConfig.VERSION_NAME} (${BuildConfig.FLAVOR})", onBack = onBack)
            LineNumbersRow(preferences)
            OneDriveRow(oneDrive, onSignIn)
        }
    }
}

/** Whether the editor numbers the lines beside the text, which the whole row turns on and off. */
@Composable
private fun LineNumbersRow(preferences: Preferences) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = preferences.lineNumbers, role = Role.Switch, onValueChange = { preferences.lineNumbers = it })
            .padding(horizontal = 16.dp)
            .testTag("line-numbers"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Line numbers", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        // The row takes the tap, so that the switch and its label are one target.
        Switch(checked = preferences.lineNumbers, onCheckedChange = null)
    }
}

/**
 * Whether Rune is signed in to OneDrive, with Sign in or Sign out, and below them why the last sign-in failed, if it did. Sign out
 * asks nothing first, since signing in again undoes it.
 */
@Composable
private fun OneDriveRow(oneDrive: OneDriveAccount, onSignIn: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(oneDrive.name, Modifier.testTag("onedrive-name"), style = MaterialTheme.typography.bodyLarge)
                Text(
                    when {
                        oneDrive.signingIn -> "Signing in…"
                        oneDrive.signedIn -> "Signed in"
                        else -> "Not signed in"
                    },
                    Modifier.testTag("onedrive-status"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (oneDrive.signedIn && !oneDrive.signingIn) {
                FilledTonalButton(onClick = oneDrive::signOut, modifier = Modifier.testTag("sign-out")) { Text("Sign out") }
            } else {
                FilledTonalButton(onClick = onSignIn, enabled = !oneDrive.signingIn, modifier = Modifier.testTag("sign-in")) { Text("Sign in") }
            }
        }
        // Always there, so that nothing moves when it changes.
        Text(
            oneDrive.problem.orEmpty(),
            Modifier.padding(top = 4.dp).testTag("onedrive-problem"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
