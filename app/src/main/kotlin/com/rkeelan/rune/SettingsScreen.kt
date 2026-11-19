package com.rkeelan.rune

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.rkeelan.rune.onedrive.OneDriveAccount

/**
 * Settings, which Home's overflow menu opens: which build this is, whether the editor numbers lines, Rune's theme, Updates, whose
 * Check calls [onCheckForUpdates], and the sign-in to OneDrive.
 */
@Composable
fun SettingsScreen(oneDrive: OneDriveAccount, preferences: Preferences, onSignIn: () -> Unit, onBack: () -> Unit, onCheckForUpdates: () -> Unit = {}) {
    // Settings has no bar at the bottom, so the paper runs behind the navigation handle.
    NavigationHandle(overCloth = false)
    Column(Modifier.fillMaxSize().windowInsetsPadding(screenInsets()).navigationBarsPadding()) {
        // Only a flavour other than the one on Google Play names itself.
        val flavour = if (BuildConfig.FLAVOR == "prod") "" else " (${BuildConfig.FLAVOR})"
        ScreenTop("Settings", subtitle = "Rune ${BuildConfig.VERSION_NAME}$flavour", onBack = onBack)
        LineNumbersRow(preferences)
        ThemeRow(preferences)
        UpdatesRow(onCheckForUpdates)
        // Last, since it keeps a line below it for why a sign-in failed, which would otherwise leave a gap above the next row.
        OneDriveRow(oneDrive, onSignIn)
    }
}

/**
 * Updates, with Check, which calls [onCheck]. Play can be hours behind a release in saying so, so Check is there for when Home has
 * no Update and a newer version should exist (see [AppUpdates.checkNow]).
 */
@Composable
private fun UpdatesRow(onCheck: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Updates", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        ClothButton("Check", onCheck, Modifier.testTag("check-for-updates"))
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
        val colours = MaterialTheme.colorScheme
        val runeColours = LocalRuneColours.current
        Switch(
            checked = preferences.lineNumbers,
            onCheckedChange = null,
            colors =
            SwitchDefaults.colors(
                checkedTrackColor = runeColours.cloth,
                checkedBorderColor = runeColours.cloth,
                checkedThumbColor = runeColours.gilt,
                uncheckedTrackColor = colours.surface,
                uncheckedBorderColor = colours.outline,
                uncheckedThumbColor = colours.outline,
            ),
        )
    }
}

/**
 * Light, Dark, or System, as segments below the label, the width of the row, so that their labels have room. Choosing one recreates
 * the activity in that theme (see [Preferences.theme]).
 */
@Composable
private fun ThemeRow(preferences: Preferences) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("Theme", style = MaterialTheme.typography.bodyLarge)
        SegmentedButtons(
            Theme.entries,
            chosen = preferences.theme,
            label = { it.name },
            onChoose = { preferences.theme = it },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            segment = { Modifier.testTag("theme-${it.name.lowercase()}") },
        )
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
                ClothButton("Sign out", oneDrive::signOut, Modifier.testTag("sign-out"))
            } else {
                ClothButton("Sign in", onSignIn, Modifier.testTag("sign-in"), enabled = !oneDrive.signingIn)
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
