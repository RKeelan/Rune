package com.rkeelan.rune

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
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

/** What New file on this phone's row says it does. */
internal const val NEW_ON_PHONE_DETAIL = "Makes a file with Android's picker"

/** What the line under the top level's title says while it is titled Open. */
internal const val OPEN_SUBTITLE = "Choose a file, or make one"

/** What a folder screen says while Rune is not signed in and has no listing of the folder to show. */
internal const val SIGN_IN_NOTE = "Sign in to OneDrive to see your folders and files here."

/**
 * The picker's top level, which Open shows when no folder has been entered: OneDrive, with whether Rune is signed in, which
 * [onOneDrive] enters; This phone, which [onPhone] hands off to the system's picker; and New file on this phone, which
 * [onNewOnPhone] hands off to the system's create-document picker. Both of the phone's rows say which folder they start in, if
 * the picker has one for them ([Picker.phoneStart]). Shown by New, it is titled New file, and [onPhone] starts the system's
 * create-document picker instead, as it does shown by Save as, when it is titled Save as; neither has New file on this phone.
 */
@Composable
fun PickerScreen(
    picker: Picker,
    oneDrive: OneDriveAccount,
    onOneDrive: () -> Unit,
    onPhone: () -> Unit,
    onNewOnPhone: () -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit,
) {
    val waited = waitedFor(picker.waiting?.since)
    val status = when {
        oneDrive.signingIn -> "Signing in…"
        oneDrive.signedIn -> "Signed in"
        oneDrive.expired -> "Sign-in expired"
        else -> "Not signed in"
    }
    val opening = picker.savingAs == null && !picker.forNew
    val folder = picker.phoneStart?.folder?.name
    PickerLayout(
        title = when {
            picker.savingAs != null -> "Save as"
            picker.forNew -> "New file"
            else -> "Open"
        },
        subtitle = subtitle(picker, Screen.Picker, usual = if (opening) OPEN_SUBTITLE else "", waited),
        onBack = onBack,
        onClose = onClose,
        picker = picker,
        waited = waited,
        bar = {},
    ) {
        item(key = "onedrive") {
            PickerRow(Icons.Cloud, "OneDrive", status, "picker-onedrive", picker.waiting?.key == FolderStep.ROOT.key, onClick = onOneDrive)
        }
        val phoneDetail = if (folder != null && opening) "Opens Android's picker in $folder" else THIS_PHONE_DETAIL
        item(key = "phone") { PickerRow(Icons.Phone, "This phone", phoneDetail, "picker-phone", waiting = false, onClick = onPhone) }
        if (opening) {
            val newDetail = if (folder != null) "Makes a file in $folder with Android's picker" else NEW_ON_PHONE_DETAIL
            item(key = "phone-new") {
                PickerRow(Icons.NoteAdd, "New file on this phone", newDetail, "picker-phone-new", waiting = false, onClick = onNewOnPhone)
            }
        }
    }
}

/**
 * A folder in OneDrive: its folders, then its files, each by name, as last listed, with the way to it from the root under its
 * name, unless something more pressing is said there. Without a sign-in it shows the listing it has kept, if any, with Sign in
 * in the bar, and once a sign-in succeeds it is listed again. Tapping a folder calls [onFolder], and tapping a file [onFile].
 *
 * With a sign-in, the bar holds New file here, which puts a field that names a new file in the bar, with Create (see
 * [Picker.create]), and beside it New folder, which puts the same field in the bar, filled with "New folder", with Create (see
 * [Picker.createFolder]). Both are disabled while the folder cannot be listed for want of a network. A long press on a file opens
 * a menu with Rename, which puts the same field in the bar, filled with the file's name, with Rename (see [Picker.rename]).
 *
 * While the picker saves a document as a new file ([Picker.savingAs]), the bar holds Save here in place of New file here, and the
 * field it opens holds the name Save as offers, with Save (see [Picker.saveHere]); tapping a file fills the field with its name.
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
    onClose: () -> Unit,
) {
    LaunchedEffect(screen, oneDrive) {
        snapshotFlow { oneDrive.signedIn }.drop(1).filter { it }.collect { picker.refresh(screen) }
    }
    val folder = screen.folder
    val listing = oneDrive.kept[folder]
    val now = System.currentTimeMillis()
    val refresh = picker.refreshOf(folder)
    val naming = picker.naming == screen && oneDrive.signedIn
    val renaming = picker.renaming.takeIf { naming }
    val namingFolder = naming && renaming == null && picker.namingFolder
    val savingAs = picker.savingAs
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

        renaming != null -> "Rename ${renaming.name}"

        namingFolder -> "New folder in ${Picker.pathOf(screen.chain)}"

        naming && savingAs != null -> "Save as a new file in ${Picker.pathOf(screen.chain)}"

        naming -> "New file in ${Picker.pathOf(screen.chain)}"

        else -> Picker.pathOf(screen.chain)
    }
    val waited = waitedFor(picker.waiting?.since)
    PickerLayout(
        title = folder.name,
        subtitle = subtitle(picker, screen, usual, waited),
        onBack = onBack,
        onClose = onClose,
        picker = picker,
        waited = waited,
        typing = naming,
        bar = {
            when {
                !oneDrive.signedIn -> ToolButton("Sign in", onSignIn, Modifier.weight(1f).testTag("sign-in"), enabled = !oneDrive.signingIn)

                renaming != null -> NameField(
                    initial = renaming.name,
                    key = renaming.key,
                    refused = picker.messageFor(screen) != null,
                    action = "Rename",
                    actionTag = "rename",
                    enabled = picker.canRename(renaming),
                    onEdited = { picker.clearMessage(screen) },
                    onDone = { picker.rename(screen, it) },
                )

                namingFolder -> NameField(
                    initial = Picker.NEW_FOLDER,
                    key = screen to Picker.NEW_FOLDER,
                    refused = picker.messageFor(screen) != null,
                    action = "Create",
                    actionTag = "create-folder",
                    enabled = picker.waiting == null,
                    onEdited = { picker.clearMessage(screen) },
                    onDone = { picker.createFolder(screen, it) },
                )

                naming && savingAs != null -> NameField(
                    initial = picker.field.first,
                    key = screen to picker.field.second,
                    refused = picker.messageFor(screen) != null,
                    action = "Save",
                    actionTag = "save-as",
                    enabled = picker.waiting == null,
                    onEdited = { picker.clearMessage(screen) },
                    onDone = { picker.saveHere(screen, it) },
                )

                naming -> NameField(
                    initial = Picker.UNTITLED,
                    key = screen,
                    refused = picker.messageFor(screen) != null,
                    action = "Create",
                    actionTag = "create",
                    enabled = picker.waiting == null,
                    onEdited = { picker.clearMessage(screen) },
                    onDone = { picker.create(screen, it) },
                )

                else -> {
                    ToolButton(
                        if (savingAs != null) "Save here" else "New file here",
                        onClick = { picker.startNaming(screen) },
                        modifier = Modifier.weight(1f).testTag(if (savingAs != null) "save-here" else "new-file"),
                        enabled = refresh != Picker.Refresh.OFFLINE,
                    )
                    ToolButton(
                        "New folder",
                        onClick = { picker.startNamingFolder(screen) },
                        modifier = Modifier.weight(1f).testTag("new-folder"),
                        enabled = refresh != Picker.Refresh.OFFLINE,
                    )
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
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        PickerRow(Icons.File, item.name, detail, "file", waiting, onLongClick = { if (oneDrive.signedIn) menu = true }) { onFile(item) }
                        Menu(expanded = menu, onDismiss = { menu = false }, modifier = Modifier.semantics { testTagsAsResourceId = true }) {
                            MenuItem("Rename", onClick = {
                                menu = false
                                picker.startRenaming(screen, item)
                            }, Modifier.testTag("menu-rename"), enabled = picker.canRename(item))
                        }
                    }
                }
            }
        }
    }
}

/**
 * What the line under [screen]'s title says: "Opening…", or "Creating…", "Renaming…", or "Saving…", for the first second of waiting
 * for a folder or a file tapped, made, renamed, or saved there, as Home does for a file, then anything the picker has to say, and
 * otherwise [usual].
 */
private fun subtitle(picker: Picker, screen: Screen, usual: String, waited: Long?): String {
    val waiting = picker.waiting
    if (waiting != null && waiting.from == screen && waited != null && waited < OFFER_CANCEL_MILLIS) return "${waiting.act.doing}…"
    return picker.messageFor(screen) ?: usual
}

/**
 * The field that names a file, in a bar, filled at first with [initial], its stem selected, and a button that says [action], which
 * calls [onDone] with the name, as the keyboard's Done does, while [enabled]. It starts afresh for each [key]. Editing the name calls
 * [onEdited], which clears what the line under the title said of it, which [refused] marks it for, with a 2 dp border in error inside
 * its edge. The field is a paper label set into the cloth: the paper, with an inner shadow along its top, and a light edge below it.
 */
@Composable
internal fun RowScope.NameField(
    initial: String,
    key: Any,
    refused: Boolean,
    action: String,
    actionTag: String,
    enabled: Boolean,
    onEdited: () -> Unit,
    onDone: (String) -> Unit,
) {
    val fieldState = remember(key) { TextFieldState(initial, initialSelection = TextRange(0, initial.substringBeforeLast('.').length)) }
    val edited by rememberUpdatedState(onEdited)
    LaunchedEffect(fieldState) {
        var previous = fieldState.text.toString()
        snapshotFlow { fieldState.text.toString() }.collect { current ->
            if (current != previous) edited()
            previous = current
        }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(key) { focus.requestFocus() }
    val colours = MaterialTheme.colorScheme
    val runeColours = LocalRuneColours.current
    val shape = MaterialTheme.shapes.extraSmall
    CompositionLocalProvider(LocalTextSelectionColors provides TextSelectionColors(handleColor = colours.primary, backgroundColor = runeColours.selection)) {
        BasicTextField(
            state = fieldState,
            modifier = Modifier.weight(1f).fillMaxHeight().focusRequester(focus).testTag("name-field"),
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colours.onSurface),
            cursorBrush = SolidColor(colours.primary),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            onKeyboardAction = { if (enabled) onDone(fieldState.text.toString()) },
            decorator = { field ->
                Box(
                    Modifier
                        .fillMaxSize()
                        .drawBehind {
                            // The light edge below the label, on the cloth.
                            drawRect(FIELD_LIGHT_EDGE, Offset(0f, size.height), Size(size.width, 1.dp.toPx()))
                        }.clip(shape)
                        .background(colours.surface)
                        .then(if (refused) Modifier.background(runeColours.errorGround) else Modifier)
                        .innerShadow(shape, FIELD_SHADOW)
                        .border(1.dp, runeColours.fieldBorder, shape)
                        .then(if (refused) Modifier.border(2.dp, colours.error, shape) else Modifier)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) { field() }
            },
        )
    }
    ToolButton(action, onClick = { onDone(fieldState.text.toString()) }, modifier = Modifier.testTag(actionTag), enabled = enabled)
}

/** A text field's inner shadow along its top, of black at 35% falling 1 dp and blurred over 2 dp, and the light edge below it. */
internal val FIELD_SHADOW = Shadow(radius = 2.dp, color = Color.Black.copy(alpha = 0.35f), offset = DpOffset(0.dp, 1.dp))
internal val FIELD_LIGHT_EDGE = Color(0xFFFFD6BE).copy(alpha = 0.17f)

/**
 * A screen of the picker: the top, the list, and a bar of fixed height at the bottom, so that nothing moves when what it holds
 * changes. While a folder or a file has been waited for a second or more, the bar says how long, with Cancel, as Home does for a
 * file, in place of [bar]. While [typing] in the bar, it rides above the keyboard. The top's × calls [onClose], whatever the bar holds.
 */
@Composable
private fun PickerLayout(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    onClose: () -> Unit,
    picker: Picker,
    waited: Long?,
    typing: Boolean = false,
    bar: @Composable RowScope.() -> Unit,
    list: LazyListScope.() -> Unit,
) {
    NavigationHandle(overCloth = true)
    Column(Modifier.fillMaxSize().windowInsetsPadding(screenInsets(typing))) {
        ScreenTop(title, subtitle, onBack, onClose = onClose)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), content = list)
        ClothBar(BUTTON_BAR_HEIGHT) {
            Row(
                Modifier.fillMaxSize().padding(12.dp).testTag("picker-bar"),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val waiting = picker.waiting
                if (waiting != null && waited != null && waited >= OFFER_CANCEL_MILLIS) {
                    Text(
                        "${waiting.act.doing} ${waiting.name}… ${formatWait(waited)}",
                        Modifier.weight(1f).padding(start = 4.dp).testTag("opening"),
                        style = barTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    ToolButton("Cancel", picker::cancel, Modifier.weight(1f).testTag("cancel-opening"))
                } else {
                    bar()
                }
            }
        }
    }
}

/** A folder, a file, or a place to open from, shaded while [waiting] for it to be listed, opened, or renamed. */
@Composable
private fun PickerRow(icon: ImageVector, name: String, detail: String, tag: String, waiting: Boolean, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .background(if (waiting) LocalRuneColours.current.shade else Color.Transparent)
            .combinedClickable(onLongClick = onLongClick, onClick = onClick)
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
