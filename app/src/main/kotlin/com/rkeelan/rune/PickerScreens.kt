package com.rkeelan.rune

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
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
 * [onOneDrive] enters, and This phone, which [onPhone] hands off to the system's picker. Shown by Home's New, it is titled New file,
 * and [onPhone] starts the system's create-document picker instead.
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
        title = if (picker.forNew) "New file" else "Open",
        subtitle = subtitle(picker, Screen.Picker, usual = "", waited),
        onBack = onBack,
        picker = picker,
        waited = waited,
        bar = {},
    ) {
        item(key = "onedrive") {
            PickerRow(Icons.Cloud, "OneDrive", status, "picker-onedrive", picker.waiting?.key == FolderStep.ROOT.key, onOneDrive)
        }
        item(key = "phone") { PickerRow(Icons.Phone, "This phone", THIS_PHONE_DETAIL, "picker-phone", waiting = false, onClick = onPhone) }
    }
}

/**
 * A folder in OneDrive: its folders, then its files, each by name, as last listed, with the way to it from the root under its
 * name, unless something more pressing is said there. Without a sign-in it shows the listing it has kept, if any, with Sign in
 * in the bar, and once a sign-in succeeds it is listed again. Tapping a folder calls [onFolder], and tapping a file [onFile].
 *
 * Where the picker makes files, the bar holds New file here, which puts a field that names a new file in the bar, with Create (see
 * [Picker.create]). It is disabled while the folder cannot be listed for want of a network.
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
    val naming = picker.naming == screen && oneDrive.signedIn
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

        naming -> "New file in ${Picker.pathOf(screen.chain)}"

        else -> Picker.pathOf(screen.chain)
    }
    val waited = waitedFor(picker.waiting?.since)
    PickerLayout(
        title = folder.name,
        subtitle = subtitle(picker, screen, usual, waited),
        onBack = onBack,
        picker = picker,
        waited = waited,
        typing = naming,
        bar = {
            when {
                !oneDrive.signedIn -> FilledTonalButton(
                    onClick = onSignIn,
                    enabled = !oneDrive.signingIn,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("sign-in"),
                ) {
                    Text("Sign in")
                }

                naming -> NameField(picker, screen, refused = picker.messageFor(screen) != null)

                picker.createsFiles -> FilledTonalButton(
                    onClick = { picker.startNaming(screen) },
                    enabled = refresh != Picker.Refresh.OFFLINE,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("new-file"),
                ) {
                    Text("New file here")
                }
            }
        },
    ) {
        when {
            listing == null -> if (!oneDrive.signedIn) item(key = "note") { Note(SIGN_IN_NOTE) }

            listing.items.isEmpty() -> item(key = "note") { Note("${folder.name} is empty.") }

            else -> items(listing.items, key = { it.itemId }, contentType = { if (it.isFolder) "folder" else "file" }) { item ->
                val waiting = picker.waiting?.key == item.key
                if (item.isFolder) {
                    PickerRow(Icons.Folder, item.name, formatItems(item.childCount ?: 0), "folder", waiting) { onFolder(item.step) }
                } else {
                    val detail = listOfNotNull(formatSize(item.size), item.modified?.let { formatWhen(it, now) }).joinToString(" · ")
                    PickerRow(Icons.File, item.name, detail, "file", waiting) { onFile(item) }
                }
            }
        }
    }
}

/**
 * What the line under [screen]'s title says: "Opening…", or "Creating…" for a new file, for the first second of waiting for a folder
 * or a file tapped or made there, as Home does for a file, then anything the picker has to say, and otherwise [usual].
 */
private fun subtitle(picker: Picker, screen: Screen, usual: String, waited: Long?): String {
    val waiting = picker.waiting
    if (waiting != null && waiting.from == screen && waited != null && waited < OFFER_CANCEL_MILLIS) {
        return if (waiting.creating) "Creating…" else "Opening…"
    }
    return picker.messageFor(screen) ?: usual
}

/**
 * The field that names a new file, filled at first with [Picker.UNTITLED], its stem selected, and Create. The keyboard's Done
 * creates it too, and editing the name clears what the line under the title said of it, which [refused] marks it for.
 */
@Composable
private fun RowScope.NameField(picker: Picker, screen: Screen.Folder, refused: Boolean) {
    var value by remember(screen) {
        mutableStateOf(TextFieldValue(Picker.UNTITLED, selection = TextRange(0, Picker.UNTITLED.substringBeforeLast('.').length)))
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(screen) { focus.requestFocus() }
    val colours = MaterialTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = { changed ->
            if (changed.text != value.text) picker.clearMessage(screen)
            value = changed
        },
        modifier = Modifier.weight(1f).fillMaxHeight().focusRequester(focus).testTag("name-field"),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colours.onSurface),
        cursorBrush = SolidColor(colours.primary),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { picker.create(screen, value.text) }),
        decorationBox = { field ->
            Box(
                Modifier
                    .fillMaxSize()
                    .border(if (refused) 2.dp else 1.dp, if (refused) colours.error else colours.outline, RoundedCornerShape(4.dp))
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) { field() }
        },
    )
    FilledTonalButton(
        onClick = { picker.create(screen, value.text) },
        enabled = picker.waiting == null,
        modifier = Modifier.heightIn(min = 48.dp).testTag("create"),
    ) {
        Text("Create")
    }
}

/**
 * A screen of the picker: the top, the list, and a bar of fixed height at the bottom, so that nothing moves when what it holds
 * changes. While a folder or a file has been waited for a second or more, the bar says how long, with Cancel, as Home does for a
 * file, in place of [bar]. While [typing] in the bar, it rides above the keyboard.
 */
@Composable
private fun PickerLayout(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    picker: Picker,
    waited: Long?,
    typing: Boolean = false,
    bar: @Composable RowScope.() -> Unit,
    list: LazyListScope.() -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.screenPadding(typing)) {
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
                        "${if (waiting.creating) "Creating" else "Opening"} ${waiting.name}… ${formatWait(waited)}",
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

/** A folder, a file, or a place to open from, shaded while [waiting] for it to be listed or opened. */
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
