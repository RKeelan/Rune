package com.rkeelan.rune

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rkeelan.rune.documents.formatWait
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.ListedItem
import com.rkeelan.rune.onedrive.OneDriveAccount
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** What This phone's row says it does. */
internal const val THIS_PHONE_DETAIL = "Opens Android's picker, for files on the phone and in other apps"

/** What a folder screen says while Rune is not signed in and has no listing of the folder to show. */
internal const val SIGN_IN_NOTE = "Sign in to OneDrive to see your folders and files here."

/**
 * The picker's top level, which Open shows when no folder has been entered: OneDrive, with whether Rune is signed in, which
 * [onOneDrive] enters, and This phone, which [onPhone] hands off to the system's picker.
 */
@Composable
fun PickerScreen(picker: Picker, oneDrive: OneDriveAccount, onOneDrive: () -> Unit, onPhone: () -> Unit, onBack: () -> Unit) {
    val waited = waitedFor(picker.waiting?.since)
    val status = when {
        oneDrive.signingIn -> "Signing in…"
        oneDrive.signedIn -> "Signed in"
        oneDrive.expired -> "Sign-in expired"
        else -> "Not signed in"
    }
    PickerLayout(
        title = "Open",
        subtitle = subtitle(picker, Screen.Picker, usual = "", waited),
        onBack = onBack,
        picker = picker,
        waited = waited,
        bar = {},
    ) {
        item(key = "onedrive") {
            PickerRow(Icons.Cloud, "OneDrive", status, "picker-onedrive", picker.waiting?.folder == FolderStep.ROOT, onOneDrive)
        }
        item(key = "phone") { PickerRow(Icons.Phone, "This phone", THIS_PHONE_DETAIL, "picker-phone", waiting = false, onClick = onPhone) }
    }
}

/**
 * A folder in OneDrive: its folders, then its files, each by name, as last listed, with the way to it from the root under its
 * name, unless something more pressing is said there. Without a sign-in it shows the listing it has kept, if any, with Sign in
 * in the bar, and once a sign-in succeeds it is listed again. Tapping a folder calls [onFolder], and tapping a file [onFile].
 */
@Composable
fun FolderScreen(
    screen: Screen.Folder,
    picker: Picker,
    oneDrive: OneDriveAccount,
    onFolder: (FolderStep) -> Unit,
    onFile: (ListedItem) -> Unit,
    onSignIn: () -> Unit,
    onBack: () -> Unit,
) {
    LaunchedEffect(screen, oneDrive) {
        snapshotFlow { oneDrive.signedIn }.drop(1).filter { it }.collect { picker.refresh(screen) }
    }
    val folder = screen.folder
    val listing = oneDrive.kept[folder]
    val now = System.currentTimeMillis()
    val refresh = picker.refreshOf(folder)
    val usual = when {
        oneDrive.signingIn -> "Signing in…"

        !oneDrive.signedIn -> oneDrive.problem ?: when {
            !oneDrive.expired -> "Not signed in"
            listing == null -> "Sign-in expired"
            else -> "Sign-in expired · as listed ${formatListedAt(listing.listedAt, now)}"
        }

        listing == null -> when (refresh) {
            Picker.Refresh.OFFLINE -> Picker.cannotListOffline(folder)
            Picker.Refresh.FAILED -> Picker.cannotList(folder)
            else -> "Opening…"
        }

        refresh == Picker.Refresh.OFFLINE -> "Offline · as listed ${formatListedAt(listing.listedAt, now)}"

        refresh == Picker.Refresh.FAILED -> "Couldn't refresh · as listed ${formatListedAt(listing.listedAt, now)}"

        else -> screen.chain.joinToString(" › ") { it.name }
    }
    val waited = waitedFor(picker.waiting?.since)
    PickerLayout(
        title = folder.name,
        subtitle = subtitle(picker, screen, usual, waited),
        onBack = onBack,
        picker = picker,
        waited = waited,
        bar = {
            if (!oneDrive.signedIn) {
                FilledTonalButton(
                    onClick = onSignIn,
                    enabled = !oneDrive.signingIn,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("sign-in"),
                ) {
                    Text("Sign in")
                }
            }
        },
    ) {
        when {
            listing == null -> if (!oneDrive.signedIn) item(key = "note") { Note(SIGN_IN_NOTE) }

            listing.items.isEmpty() -> item(key = "note") { Note("${folder.name} is empty.") }

            else -> items(listing.items, key = { it.itemId }, contentType = { if (it.isFolder) "folder" else "file" }) { item ->
                if (item.isFolder) {
                    val waiting = picker.waiting?.folder?.key == item.step.key
                    PickerRow(Icons.Folder, item.name, formatItems(item.childCount ?: 0), "folder", waiting) { onFolder(item.step) }
                } else {
                    val detail = listOfNotNull(formatSize(item.size), item.modified?.let { formatWhen(it, now) }).joinToString(" · ")
                    PickerRow(Icons.File, item.name, detail, "file", waiting = false) { onFile(item) }
                }
            }
        }
    }
}

/**
 * What the line under [screen]'s title says: "Opening…" for the first second of waiting for a folder tapped there, as Home does
 * for a file, then anything the picker has to say, and otherwise [usual].
 */
private fun subtitle(picker: Picker, screen: Screen, usual: String, waited: Long?): String {
    val waiting = picker.waiting
    if (waiting != null && waiting.from == screen && waited != null && waited < OFFER_CANCEL_MILLIS) return "Opening…"
    return picker.messageFor(screen) ?: usual
}

/**
 * A screen of the picker: the top, the list, and a bar of fixed height at the bottom, so that nothing moves when what it holds
 * changes. While a folder has been waited for a second or more, the bar says how long, with Cancel, as Home does for a file, in
 * place of [bar].
 */
@Composable
private fun PickerLayout(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    picker: Picker,
    waited: Long?,
    bar: @Composable RowScope.() -> Unit,
    list: LazyListScope.() -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.screenPadding()) {
            ScreenTop(title, subtitle, onBack)
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), content = list)
            Row(
                Modifier.fillMaxWidth().height(72.dp).padding(12.dp).testTag("picker-bar"),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val waiting = picker.waiting
                if (waiting != null && waited != null && waited >= OFFER_CANCEL_MILLIS) {
                    Text(
                        "Opening ${waiting.folder.name}… ${formatWait(waited)}",
                        Modifier.weight(1f).padding(start = 4.dp).testTag("opening"),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FilledTonalButton(onClick = picker::cancel, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("cancel-opening")) {
                        Text("Cancel")
                    }
                } else {
                    bar()
                }
            }
        }
    }
}

/** A folder, a file, or a place to open from, shaded while [waiting] for it to be listed. */
@Composable
private fun PickerRow(icon: ImageVector, name: String, detail: String, tag: String, waiting: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .background(if (waiting) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(tag),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        Modifier.padding(16.dp).testTag("note"),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** [bytes] as a folder's listing shows a file's size: "312 bytes", "2.4 KB", "1.2 MB", or "3.1 GB", in units of 1,024. */
internal fun formatSize(bytes: Long): String = when {
    bytes == 1L -> "1 byte"
    bytes < KIB -> "$bytes bytes"
    bytes < KIB * KIB -> String.format(Locale.ROOT, "%.1f KB", bytes / KIB.toDouble())
    bytes < KIB * KIB * KIB -> String.format(Locale.ROOT, "%.1f MB", bytes / (KIB * KIB).toDouble())
    else -> String.format(Locale.ROOT, "%.1f GB", bytes / (KIB * KIB * KIB).toDouble())
}

/** How many items a folder holds, as its row says: "Empty", "1 item", or "12 items". */
internal fun formatItems(count: Int): String = when (count) {
    0 -> "Empty"
    1 -> "1 item"
    else -> "$count items"
}

/** When a file was last changed, [millis] since the epoch, as of [now]: "Today, 14:02", "Yesterday, 14:02", or "23 Oct 2026". */
internal fun formatWhen(millis: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val time = Instant.ofEpochMilli(millis).atZone(zone)
    val days = ChronoUnit.DAYS.between(time.toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
    return when (days) {
        0L -> "Today, ${CLOCK.format(time)}"
        1L -> "Yesterday, ${CLOCK.format(time)}"
        else -> DATE.format(time)
    }
}

/** When a kept listing was made, [millis] since the epoch, as of [now], to follow "as listed": "at 14:02", "yesterday at 14:02", or "on 23 Oct 2026". */
internal fun formatListedAt(millis: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val time = Instant.ofEpochMilli(millis).atZone(zone)
    val days = ChronoUnit.DAYS.between(time.toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
    return when (days) {
        0L -> "at ${CLOCK.format(time)}"
        1L -> "yesterday at ${CLOCK.format(time)}"
        else -> "on ${DATE.format(time)}"
    }
}

private const val KIB = 1024L

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
