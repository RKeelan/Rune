package com.rkeelan.rune

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.KeptJournal
import com.rkeelan.rune.documents.ListedDocument
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.RecentFile
import com.rkeelan.rune.documents.RecentFolder
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.documents.RestoredDocument
import com.rkeelan.rune.documents.formatWait
import kotlinx.coroutines.delay

/** How long Undo is offered after closing a document, as Material's short snackbars show. */
internal const val UNDO_MILLIS = 4_000L

/**
 * The document closed last, by a swipe on Home, by its tab's ×, or by Close in the editor's menu, which Undo can bring back until the offer expires,
 * another is closed, a recent file or folder is removed, or Rune leaves the screen. Only then is its file closed and its journal and
 * private copies deleted. Or else the recent file or folder swiped off Home last, which Undo puts back on the same terms. One offer
 * stands at a time, as the snackbar shows one. It outlives the activity, as [Documents] does, so that an activity made again for a
 * change of configuration offers Undo as the one before did.
 */
@Stable
class Closing(private val documents: Documents) {
    /** [document], closed from [index] in its list, and whether it had unsaved edits, which closing it discards. */
    class Closed(val document: ListedDocument, val index: Int, val hadEdits: Boolean)

    /** A recent file or folder swiped off Home, which Undo puts back where it was. */
    sealed interface Removal {
        val message: String

        fun undo(recents: Recents)

        class File(val recent: RecentFile, val index: Int) : Removal {
            override val message get() = "Removed ${recent.name} from Recent files"

            override fun undo(recents: Recents) = recents.restore(recent, index)
        }

        class Folder(val folder: RecentFolder, val index: Int) : Removal {
            override val message get() = "Removed ${folder.name} from Recent folders"

            override fun undo(recents: Recents) = recents.restoreFolder(folder, index)
        }
    }

    var closed: Closed? by mutableStateOf(null)
        private set

    var removed: Removal? by mutableStateOf(null)
        private set

    fun close(document: ListedDocument) {
        finish()
        val hadEdits = document.dirty
        closed = Closed(document, documents.close(document), hadEdits)
    }

    /**
     * Removes the recent file [recent] from its list, offering Undo. The close offered before is finished first, so that, should the
     * file be that document's own, its journal is asked to be deleted before the file leaves the list a restored document is named from.
     */
    fun remove(recent: RecentFile) {
        val recents = documents.recents
        finish()
        val index = recents.files.indexOfFirst { it.key == recent.key }
        if (index < 0) return
        recents.forget(recent.key)
        removed = Removal.File(recent, index)
    }

    /** Removes the recent folder [folder] from its list, offering Undo. */
    fun remove(folder: RecentFolder) {
        val recents = documents.recents
        finish()
        val index = recents.folders.indexOfFirst { it.key == folder.key }
        if (index < 0) return
        recents.forgetFolder(folder.key)
        removed = Removal.Folder(folder, index)
    }

    /**
     * Takes back what was offered: brings back the document closed, which it returns, or puts back the recent file or folder
     * removed.
     */
    fun undo(): ListedDocument? {
        removed?.undo(documents.recents)
        removed = null
        val undone = closed?.document
        closed?.let { documents.undoClose(it.document, it.index) }
        closed = null
        return undone
    }

    /**
     * What the snackbar says while Undo is offered: what was removed, or what was closed, unless that document has since been opened
     * again, which made the offer moot.
     */
    val message: String?
        get() = removed?.message ?: closed?.takeIf { documents.isClosing(it.document) }?.let(::closedMessage)

    /** Closes the document for good, unless it has been brought back, and ends any offer to put back what was removed. */
    fun finish() {
        closed?.let { documents.finishClose(it.document) }
        closed = null
        removed = null
    }

    /** Ends [offer] if it is still the one offered. */
    fun expire(offer: Closed) {
        if (closed === offer) finish()
    }

    /** Ends [offer] if it is still the one offered. */
    fun expire(offer: Removal) {
        if (removed === offer) removed = null
    }
}

/** A recent file as Home lists it: [recent], and [document], the document of its tab, if it is open. */
class HomeRecent(val recent: RecentFile, val document: ListedDocument?)

/**
 * Home as [documents] and [closing] have it, with its sections shown or collapsed as [preferences] keep them. Tapping a recent file
 * that is open shows its tab with [onOpenDocument]; tapping one that is not, a restored document's, or a kept journal opens it with
 * [onReopen], given its key; and tapping a recent folder shows it with [onOpenFolder]. Tabs calls [onTabs].
 */
@Composable
fun HomeRoute(
    documents: Documents,
    closing: Closing,
    preferences: Preferences,
    onOpenDocument: (OpenDocument) -> Unit,
    onReopen: (String) -> Unit,
    onOpenFolder: (RecentFolder) -> Unit,
    onOpen: () -> Unit,
    onNew: () -> Unit,
    onTabs: () -> Unit,
    onSettings: () -> Unit,
) {
    val kept = documents.kept.toList()
    val tabs = documents.tabs.associateBy { it.key }
    // A document not swiped away because it is saving, which the line under the title explains until the save ends, or until
    // something newer is said there.
    var refused: ListedDocument? by remember(documents.error) { mutableStateOf(null) }
    val waited = waitedFor(documents.openingSince)
    val cancellable = waited != null && waited >= OFFER_CANCEL_MILLIS
    // Not the file's name, which a provider is asked for off the main thread as the file opens.
    val status =
        when {
            waited == null -> refused?.takeIf { it.isSaving || it.isReloading }?.let(::closeRefusal) ?: documents.error.orEmpty()
            cancellable -> ""
            else -> "Opening…"
        }
    val recents = documents.recents
    HomeScreen(
        kept = kept,
        recents = recents.files.map { HomeRecent(it, tabs[it.key]) } + unlisted(documents),
        tabs = documents.tabs.size,
        folders = recents.folders,
        filesShown = preferences.recentFilesShown,
        foldersShown = preferences.recentFoldersShown,
        status = status,
        opening = if (cancellable) "Opening… ${formatWait(waited)}" else null,
        snackbar = closing.message,
        onOpenKept = { onReopen(it.key) },
        onOpenRecent = { listed ->
            when (val document = listed.document) {
                is OpenDocument -> onOpenDocument(document)
                else -> onReopen(listed.recent.key)
            }
        },
        onOpenFolder = onOpenFolder,
        onToggleFiles = { preferences.recentFilesShown = !preferences.recentFilesShown },
        onToggleFolders = { preferences.recentFoldersShown = !preferences.recentFoldersShown },
        // Not until the documents an earlier process had open are listed, since until then a recent file may be one whose restored
        // document is still to be listed, and, should the record of the tabs be missing, takes its name and its IDs in OneDrive from
        // the recent file. Once listed, a tab keeps its file's identity itself.
        recentsRemovable = documents.listedRestored,
        onRemoveRecent = closing::remove,
        onRemoveFolder = closing::remove,
        // As the editor's close does, a close stops the open of a restored document under way, so that the open, finishing, does
        // not bring it back.
        onClose = { document ->
            if (document.key in documents.openingKeys) documents.cancelOpening(document.key)
            closing.close(document)
        },
        onCloseRefused = { refused = it },
        onUndo = { closing.undo() },
        onOpen = onOpen,
        onNew = onNew,
        onTabs = onTabs,
        onCancelOpening = documents::cancelOpening,
        onSettings = onSettings,
        onUpdate = LocalInstallUpdate.current,
    )
}

/**
 * The documents with tabs whose files are not among the recent files, in the order of their tabs, as rows of the recent files, so
 * that every tab shows on Home: as after the list was cut at its length, or could not be read, or for a journal an earlier process
 * left for a file it no longer listed. Text recovered from a kept journal is listed as the journal instead.
 */
private fun unlisted(documents: Documents): List<HomeRecent> {
    val listed = documents.recents.files.mapTo(HashSet()) { it.key }
    return documents.tabs.filter { it.key !in listed && !documents.isPrivate(it.key) }.map { document ->
        HomeRecent(RecentFile(document.key, document.name, document.location, openedAt = 0), document)
    }
}

/**
 * Ends each offer [closing] makes once it has been shown for [UNDO_MILLIS], on whichever screen shows it, Home or the editor. An offer
 * to undo closing a document that has since been opened again is moot, and is left to end with the next.
 */
@Composable
internal fun UndoOffers(documents: Documents, closing: Closing) {
    val offer = closing.closed?.takeIf { documents.isClosing(it.document) }
    if (offer != null) {
        LaunchedEffect(offer) {
            delay(UNDO_MILLIS)
            closing.expire(offer)
        }
    }
    val removed = closing.removed
    if (removed != null) {
        LaunchedEffect(removed) {
            delay(UNDO_MILLIS)
            closing.expire(removed)
        }
    }
}

/**
 * What the snackbar says once [closed] is closed: "Closed Log.md", and that its edits were discarded if it had any. A kept journal is
 * named for the file it was made for, and closing it is only ever discarding edits.
 */
internal fun closedMessage(closed: Closing.Closed): String {
    val name = closed.document.name
    return when {
        closed.document is KeptJournal -> "Discarded the edits to $name"
        closed.hadEdits -> "Closed $name and discarded its edits"
        else -> "Closed $name"
    }
}

/**
 * What the line under the title says when [document] is swiped while it is saving or reloading. A kept journal is named, as its row
 * is, for the file it was made for, though what is saving is the text recovered from it.
 */
private fun closeRefusal(document: ListedDocument): String = if (document.isReloading) {
    "${document.name} is reloading; open it to cancel the reload"
} else if (document is KeptJournal) {
    "Edits to ${document.name} are saving; open them to cancel the save"
} else {
    "${document.name} is saving; open it to cancel the save"
}

/**
 * The first screen: the journals whose edits were not put back ([kept]), then the files opened recently and the folders files were
 * opened or made in, each most recent first, with Open, New, and Tabs below them, within reach of the thumb. A recent file open in a
 * tab is marked Open, with whether it has unsaved edits or is being saved. The recent files and the recent folders are each a section
 * that a tap on its label collapses to a count, or shows again, as [filesShown] and [foldersShown] say.
 *
 * Swiping an open recent file away closes its tab and leaves it a recent file, and swiping one that is not open, or a recent folder,
 * removes it from its list; swiping a kept journal away discards it. Each time a snackbar saying so, [snackbar], offers to undo that.
 * A document being saved or reloaded stays where it is when swiped, and [onCloseRefused] is called instead. While a file is slow to
 * open, [opening] says how long it has taken, with Cancel, in place of the buttons. Tabs, which counts the editor's [tabs], and is
 * disabled with none, calls [onTabs]. While Play has a newer version, Update beside the menu calls [onUpdate].
 */
@Composable
fun HomeScreen(
    kept: List<KeptJournal>,
    recents: List<HomeRecent>,
    status: String,
    opening: String?,
    snackbar: String?,
    onOpenKept: (KeptJournal) -> Unit,
    onOpenRecent: (HomeRecent) -> Unit,
    onClose: (ListedDocument) -> Unit,
    onCloseRefused: (ListedDocument) -> Unit,
    onUndo: () -> Unit,
    onOpen: () -> Unit,
    onNew: () -> Unit,
    onCancelOpening: () -> Unit,
    onSettings: () -> Unit,
    onUpdate: (() -> Unit)? = null,
    tabs: Int = 0,
    onTabs: () -> Unit = {},
    folders: List<RecentFolder> = emptyList(),
    recentsRemovable: Boolean = true,
    filesShown: Boolean = true,
    foldersShown: Boolean = true,
    onOpenFolder: (RecentFolder) -> Unit = {},
    onToggleFiles: () -> Unit = {},
    onToggleFolders: () -> Unit = {},
    onRemoveRecent: (RecentFile) -> Unit = {},
    onRemoveFolder: (RecentFolder) -> Unit = {},
) {
    NavigationHandle(overCloth = true)
    Column(Modifier.fillMaxSize().windowInsetsPadding(screenInsets())) {
        ClothTop {
            OnTitleLine(
                Modifier.weight(1f),
                title = {
                    Column(Modifier.padding(start = 16.dp)) {
                        Text("Rune", style = MaterialTheme.typography.titleLarge)
                        // Always present, so that nothing below moves when it says something.
                        Text(status, Modifier.testTag("status"), style = subtitleStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                action = onUpdate?.let { { BarTextButton("Update", it, Modifier.testTag("update")) } },
                menu = { HomeMenu(onSettings) },
            )
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(kept, key = { "kept:" + it.key }, contentType = { "kept" }) { journal ->
                SwipeAway("Close", enabled = !journal.isSaving && !journal.isReloading, onSwiped = {
                    onClose(journal)
                }, onRefused = { onCloseRefused(journal) }) {
                    FileRow(journal.name, detailOf(journal.location, stateOf(journal)), "kept", open = journal.document != null, onClick = {
                        onOpenKept(journal)
                    })
                }
            }
            if (recents.isNotEmpty()) {
                item(key = "recent-header", contentType = "toggle") {
                    SectionToggle("Recent files", recents.size, filesShown, "recent-files", onToggleFiles)
                }
                if (filesShown) {
                    items(recents, key = { "recent:" + it.recent.key }, contentType = { "recent" }) { listed ->
                        val recent = listed.recent
                        val document = listed.document
                        if (document != null) {
                            // Closes its tab, and leaves it a recent file, which a second swipe removes.
                            SwipeAway("Close", enabled = !document.isSaving && !document.isReloading, onSwiped = {
                                onClose(document)
                            }, onRefused = { onCloseRefused(document) }) {
                                FileRow(recent.name, detailOf(recent.location, stateOf(document)), "recent", open = true, onClick = { onOpenRecent(listed) })
                            }
                        } else {
                            SwipeAway("Remove", enabled = recentsRemovable, onSwiped = { onRemoveRecent(recent) }) {
                                FileRow(recent.name, AnnotatedString(recent.location), "recent", onClick = { onOpenRecent(listed) })
                            }
                        }
                    }
                }
            }
            if (folders.isNotEmpty()) {
                item(key = "folder-header", contentType = "toggle") {
                    SectionToggle("Recent folders", folders.size, foldersShown, "recent-folders", onToggleFolders)
                }
                if (foldersShown) {
                    items(folders, key = { "folder:" + it.key }, contentType = { "folder" }) { folder ->
                        SwipeAway("Remove", onSwiped = { onRemoveFolder(folder) }) {
                            FolderRow(if (folder.uri != null) Icons.Phone else Icons.Folder, folder.name, folder.location, onClick = { onOpenFolder(folder) })
                        }
                    }
                }
            }
            if (kept.isEmpty() && recents.isEmpty() && folders.isEmpty()) {
                item(key = "empty", contentType = "note") {
                    Text(
                        "Open a file, or make a new one.",
                        Modifier.padding(16.dp).testTag("empty"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        // Drawn whole, with no animation, as the screens are, and below the list rather than over it.
        if (snackbar != null) UndoSnackbar(snackbar, onUndo)
        ClothBar(BUTTON_BAR_HEIGHT) {
            Row(
                Modifier.fillMaxSize().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // At the buttons' height, so that nothing above moves when it takes their place.
                if (opening != null) {
                    Text(
                        opening,
                        Modifier.weight(1f).padding(start = 4.dp).testTag("opening"),
                        style = barTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    ToolButton("Cancel", onCancelOpening, Modifier.weight(1f).testTag("cancel-opening"))
                } else {
                    ToolButton("Open", onOpen, Modifier.weight(1f).testTag("open"))
                    ToolButton("New", onNew, Modifier.weight(1f).testTag("new"))
                    ToolButton(if (tabs > 0) "Tabs $tabs" else "Tabs", onTabs, Modifier.weight(1f).testTag("tabs-button"), enabled = tabs > 0)
                }
            }
        }
    }
}

/**
 * The snackbar that says what was closed or removed, as [message] does, and offers to undo it with an action tagged [undoTag]: 8 dp
 * above the bar, with a shadow.
 */
@Composable
internal fun UndoSnackbar(message: String, onUndo: () -> Unit, undoTag: String = "undo") {
    val colours = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.extraSmall
    Row(
        Modifier
            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
            .fillMaxWidth()
            .dropShadow(shape, Shadow(radius = 6.dp, color = LocalRuneColours.current.shadow, offset = DpOffset(0.dp, 2.dp)))
            .background(colours.inverseSurface, shape)
            .heightIn(min = 48.dp)
            .padding(start = 16.dp, end = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            Modifier.weight(1f).padding(vertical = 14.dp).testTag("snackbar"),
            style = MaterialTheme.typography.bodyMedium,
            color = colours.inverseOnSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        BarTextButton("Undo", onUndo, Modifier.testTag(undoTag), colour = colours.inversePrimary, stamped = false)
    }
}

/**
 * [title], then [action], if given, and [menu] at the end of the space it is given, all on the title's first line. The title is as
 * high as this is, and so sits in the bar as it would alone. The action's label is on the title's first baseline, and the menu is
 * centred on the middle of the action's capitals, whether or not there is an action. Both are placed by the baseline only, so neither
 * moves with anything the title's second line says.
 */
@Composable
private fun OnTitleLine(modifier: Modifier, title: @Composable () -> Unit, action: (@Composable () -> Unit)?, menu: @Composable () -> Unit) {
    // Half the height of a text button's capitals, in labelMedium's Crimson Pro, above the baseline.
    val capitalsMiddle = MaterialTheme.typography.labelMedium.fontSize * (CRIMSON_CAP_HEIGHT / 2)
    Layout(content = {
        title()
        menu()
        action?.invoke()
    }, modifier = modifier) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val dots = measurables[1].measure(loose)
        val end = measurables.getOrNull(2)?.measure(loose.copy(maxWidth = (loose.maxWidth - dots.width).coerceAtLeast(0)))
        val ends = dots.width + (end?.width ?: 0)
        val start = measurables[0].measure(loose.copy(maxWidth = (loose.maxWidth - ends).coerceAtLeast(0)))
        val width = constraints.maxWidth.takeIf { it != Constraints.Infinity } ?: (start.width + ends)
        val baseline = start[FirstBaseline]
        layout(width, start.height.coerceAtLeast(constraints.minHeight)) {
            start.place(0, 0)
            end?.place(width - ends, baseline - end[FirstBaseline])
            dots.place(width - dots.width, baseline - capitalsMiddle.roundToPx() - dots.height / 2)
        }
    }
}

@Composable
private fun HomeMenu(onSettings: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        StampedIconButton(Icons.More, "More", enabled = true, onClick = { open = true }, modifier = Modifier.testTag("menu"))
        // A popup is a window of its own, outside the activity's content, so it needs its own test tags as resource ids.
        Menu(expanded = open, onDismiss = { open = false }, modifier = Modifier.semantics { testTagsAsResourceId = true }) {
            MenuItem(
                "Settings",
                onClick = {
                    open = false
                    onSettings()
                },
                modifier = Modifier.testTag("menu-settings"),
            )
        }
    }
}

/** What Home says of a document's state, after where it is: whether it is saving, opening, or has edits of some kind. */
private fun stateOf(document: ListedDocument): String? = when {
    document.isSaving -> "Saving…"
    document.isReloading -> "Opening…"
    document.overlapsOpen -> "Conflicts to resolve"
    document.suspect -> "Edits to check"
    document.dirty -> "Unsaved edits"
    else -> null
}

/** [location], then [state] in italic and in primary, so that it stands apart from the folder. */
@Composable
private fun detailOf(location: String, state: String?): AnnotatedString {
    val primary = MaterialTheme.colorScheme.primary
    return buildAnnotatedString {
        append(location)
        if (state != null) {
            if (location.isNotEmpty()) append(" · ")
            withStyle(SpanStyle(color = primary, fontStyle = FontStyle.Italic)) { append(state) }
        }
    }
}

/**
 * The label of a section that can be collapsed, [text], which a tap anywhere along it collapses to [count], or shows again, as [shown]
 * says, with a chevron at its end that says which a tap does.
 */
@Composable
private fun SectionToggle(text: String, count: Int, shown: Boolean, tag: String, onToggle: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClickLabel = if (shown) "Collapse" else "Show", onClick = onToggle)
            .padding(start = 16.dp, end = 12.dp)
            .testTag(tag),
        verticalAlignment = Alignment.Bottom,
    ) {
        Row(Modifier.weight(1f).padding(top = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.Bottom) {
            Capitals(text, style = MaterialTheme.typography.labelSmall, colour = MaterialTheme.colorScheme.primary)
            if (!shown) {
                Text(
                    count.toString(),
                    Modifier.padding(start = 6.dp).testTag("$tag-count"),
                    // Figures rather than capitals: lining, and without the label's spacing.
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp, fontFeatureSettings = "tnum, lnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Icon(
            if (shown) Icons.Collapse else Icons.Expand,
            contentDescription = null,
            modifier = Modifier.padding(bottom = 2.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A recent folder's row: [icon], then the folder's [name] over [detail], the way to it. */
@Composable
private fun FolderRow(icon: ImageVector, name: String, detail: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("recent-folder"),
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
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A file's row: its [name], marked Open after it if it is [open] in a tab, over [detail]. */
@Composable
private fun FileRow(name: String, detail: AnnotatedString, tag: String, open: Boolean = false, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(tag),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (open) {
                Capitals(
                    "Open",
                    Modifier.padding(start = 12.dp).testTag("open-mark"),
                    style = MaterialTheme.typography.labelSmall,
                    colour = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (detail.isNotEmpty()) {
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * A row that a swipe either way takes off its list, calling [onSwiped]: it slides off the cloth beneath it, which says what the swipe
 * does, [action], with its paper and text, and is lifted at the edge it moves towards. While it is not [enabled], a swipe leaves it
 * where it is, and calls [onRefused] instead.
 */
@Composable
private fun SwipeAway(action: String, enabled: Boolean = true, onSwiped: () -> Unit, onRefused: () -> Unit = {}, content: @Composable () -> Unit) {
    // Not saved with the list: a row that Undo brings back would otherwise return swiped away, and be closed again.
    val state = remember { SwipeToDismissBoxState(SwipeToDismissBoxValue.Settled, positionalThreshold = { distance -> distance * 0.4f }) }
    SwipeToDismissBox(
        state = state,
        modifier = Modifier.draggable(rememberDraggableState {}, Orientation.Horizontal, enabled = !enabled, onDragStopped = { onRefused() }),
        gesturesEnabled = enabled,
        backgroundContent = {
            Box(Modifier.fillMaxSize().cloth().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterEnd) {
                Capitals(action, style = MaterialTheme.typography.labelMedium.stamped(), colour = MaterialTheme.colorScheme.onErrorContainer)
            }
        },
        onDismiss = { onSwiped() },
    ) {
        val shadow = LocalRuneColours.current.shadow
        Surface(Modifier.liftedEdge({ state.requireOffset() }, shadow), color = MaterialTheme.colorScheme.background) { content() }
    }
}

/**
 * The edge a swiped row lifts off the cloth by, on the side it has moved towards, while it is moved by [offset]: a 1 dp line of black
 * at 12% along it, and on the cloth beyond it a shadow in [shadow], 3 dp across and blurred over 6 dp.
 */
private fun Modifier.liftedEdge(offset: () -> Float, shadow: Color): Modifier = drawWithContent {
    drawContent()
    val moved = offset()
    if (moved != 0f) {
        val line = 1.dp.toPx()
        val reach = 9.dp.toPx()
        // The row's edge on the side it has moved towards, and which way the cloth lies from it.
        val edge = if (moved < 0) size.width else 0f
        val out = if (moved < 0) 1f else -1f
        drawRect(LIFTED_EDGE, Offset(if (moved < 0) edge - line else edge, 0f), Size(line, size.height))
        drawRect(
            Brush.horizontalGradient(listOf(shadow, Color.Transparent), startX = edge, endX = edge + out * reach),
            Offset(minOf(edge, edge + out * reach), 0f),
            Size(reach, size.height),
        )
    }
}

private val LIFTED_EDGE = Color.Black.copy(alpha = 0.12f)

/** The height of Crimson Pro's capitals as a fraction of its size: 587 of the 1,024 units to its em, as its OS/2 table gives. */
private const val CRIMSON_CAP_HEIGHT = 587f / 1024
