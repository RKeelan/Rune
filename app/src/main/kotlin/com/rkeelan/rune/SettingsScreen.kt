package com.rkeelan.rune

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.onedrive.OneDriveAccount

/**
 * Settings, which Home's overflow menu opens: which build this is, Rune's theme, the sign-in to OneDrive, Updates, whose Check calls
 * [onCheckForUpdates], whether the editor numbers lines, and the snippets, whose row calls [onSnippets]. While Undo is offered for a
 * snippet deleted, as after Back from the snippets, the snackbar says so at the foot of the screen.
 */
@Composable
fun SettingsScreen(
    oneDrive: OneDriveAccount,
    preferences: Preferences,
    onSignIn: () -> Unit,
    onBack: () -> Unit,
    onCheckForUpdates: () -> Unit = {},
    onSnippets: () -> Unit = {},
) {
    // Settings has no bar at the bottom, so the paper runs behind the navigation handle.
    NavigationHandle(overCloth = false)
    Box(Modifier.fillMaxSize().windowInsetsPadding(screenInsets()).navigationBarsPadding()) {
        Column(Modifier.fillMaxSize()) {
            // Only a flavour other than the one on Google Play names itself.
            val flavour = if (BuildConfig.FLAVOR == "prod") "" else " (${BuildConfig.FLAVOR})"
            ScreenTop("Settings", subtitle = "Rune ${BuildConfig.VERSION_NAME}$flavour", onBack = onBack)
            ThemeRow(preferences)
            // It keeps a line below it for why a sign-in failed, so that nothing below it moves when one does.
            OneDriveRow(oneDrive, onSignIn)
            UpdatesRow(onCheckForUpdates)
            SwitchRow("Line numbers", checked = preferences.lineNumbers, onChange = { preferences.lineNumbers = it }, Modifier.testTag("line-numbers"))
            SnippetsRow(preferences.snippets, onSnippets)
        }
        val deleted = preferences.deletedSnippet
        if (deleted != null) Box(Modifier.align(Alignment.BottomCenter)) { UndoSnackbar(deleted.message, preferences::undoDeleteSnippet) }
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

/**
 * The snippets' row, which opens their screen through [onOpen]: Snippets, over the triggers, or None, and a chevron, since it opens a
 * screen of its own.
 */
@Composable
private fun SnippetsRow(snippets: List<Snippet>, onOpen: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)
            .testTag("snippets"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Snippets", style = MaterialTheme.typography.bodyLarge)
            Text(
                if (snippets.isEmpty()) "None" else snippets.joinToString(", ") { it.trigger },
                Modifier.testTag("snippets-summary"),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = monoFamily()),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.Forward, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * A row with [label], and [detail] below it if given, and a switch at its end, [checked] or not, which the whole row turns on and
 * off, calling [onChange]. It is [sides] in from each side.
 */
@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    sides: Dp = 16.dp,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = sides, vertical = if (detail == null) 0.dp else 6.dp)
            .then(modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // The row takes the tap, so that the switch and its label are one target.
        val colours = MaterialTheme.colorScheme
        val runeColours = LocalRuneColours.current
        Switch(
            checked = checked,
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
