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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.unit.dp
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.KeptJournal
import com.rkeelan.rune.documents.ListedDocument
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.RecentFile
import com.rkeelan.rune.documents.RestoredDocument
import com.rkeelan.rune.documents.formatWait
import kotlinx.coroutines.delay

/** How long Undo is offered after closing a document, as Material's short snackbars show. */
internal const val UNDO_MILLIS = 4_000L

/**
 * The document closed last by a swipe on Home, which Undo can bring back until the offer expires or another is closed. Only then is
 * its file closed and its journal and private copies deleted.
 */
@Stable
class Closing(private val documents: Documents) {
    class Closed(val document: ListedDocument, val index: Int)

    var closed: Closed? by mutableStateOf(null)
        private set

    fun close(document: ListedDocument) {
        finish()
        closed = Closed(document, documents.close(document))
    }

    fun undo() {
        closed?.let { documents.undoClose(it.document, it.index) }
        closed = null
    }

    /** Closes the document for good, unless it has been brought back. */
    fun finish() {
        closed?.let { documents.finishClose(it.document) }
        closed = null
    }

    /** Ends [offer] if it is still the one offered. */
    fun expire(offer: Closed) {
        if (closed === offer) finish()
    }
}

/**
 * Home as [documents] and [closing] have it. Tapping an open document shows it with [onOpenDocument]; tapping a restored document,
 * a kept journal, or a recent file opens it with [onReopen], given its key.
 */
@Composable
fun HomeRoute(
    documents: Documents,
    closing: Closing,
    onOpenDocument: (OpenDocument) -> Unit,
    onReopen: (String) -> Unit,
    onOpen: () -> Unit,
    onNew: () -> Unit,
    onSettings: () -> Unit,
) {
    // An offer to undo closing a document that has since been opened again is moot.
    val offer = closing.closed?.takeIf { documents.isClosing(it.document) }
    if (offer != null) {
        LaunchedEffect(offer) {
            delay(UNDO_MILLIS)
            closing.expire(offer)
        }
    }
    // Those this process opened, most recent first, then those an earlier process had open, then the journals that could not be
    // replayed. The text recovered from a kept journal is listed as the journal, whose key its document has while it is open.
    val kept = documents.kept.toList()
    val keptKeys = kept.mapTo(HashSet()) { it.key }
    val open: List<ListedDocument> = documents.open.filter { it.key !in keptKeys } + documents.restored.toList() + kept
    val openKeys = open.mapTo(HashSet()) { it.key }
    // A document not swiped away because it is saving, which the line under the title explains until the save ends, or until
    // something newer is said there.
    var refused: ListedDocument? by remember(documents.error) { mutableStateOf(null) }
    val waited = waitedFor(documents.openingSince)
    val cancellable = waited != null && waited >= OFFER_CANCEL_MILLIS
    // Not the file's name, which a provider is asked for off the main thread as the file opens.
    val status =
        when {
            waited == null -> refused?.takeIf { it.isSaving }?.let(::savingRefusal) ?: documents.error.orEmpty()
            cancellable -> ""
            else -> "Opening…"
        }
    HomeScreen(
        open = open,
        recents = documents.recents.files.filter { it.key !in openKeys },
        status = status,
        opening = if (cancellable) "Opening… ${formatWait(waited)}" else null,
        closed = offer?.document?.let { if (it is KeptJournal) "Discarded the edits to ${it.name}" else "Closed ${it.name}" },
        onOpenDocument = { document ->
            when (document) {
                is OpenDocument -> onOpenDocument(document)
                is RestoredDocument -> onReopen(document.key)
                is KeptJournal -> onReopen(document.key)
            }
        },
        onOpenRecent = { onReopen(it.key) },
        onClose = closing::close,
        onCloseRefused = { refused = it },
        onUndo = closing::undo,
        onOpen = onOpen,
        onNew = onNew,
        onCancelOpening = documents::cancelOpening,
        onSettings = onSettings,
    )
}

/**
 * What the line under the title says when [document] is swiped while it is saving. A kept journal is named, as its row is, for the
 * file it was made for, though what is saving is the text recovered from it.
 */
private fun savingRefusal(document: ListedDocument): String = if (document is KeptJournal) {
    "Edits to ${document.name} are saving; open them to cancel the save"
} else {
    "${document.name} is saving; open it to cancel the save"
}

/**
 * The first screen: the documents open, each with whether it has unsaved edits or is being saved, above the files opened recently,
 * most recent first, with Open and New below them, within reach of the thumb. Swiping an open document away closes it, and a
 * snackbar saying so, [closed], offers to undo that. A document being saved stays where it is when swiped, and [onCloseRefused]
 * is called instead. While a file is slow to open, [opening] says how long it has taken, with Cancel, in place of Open and New.
 */
@Composable
fun HomeScreen(
    open: List<ListedDocument>,
    recents: List<RecentFile>,
    status: String,
    opening: String?,
    closed: String?,
    onOpenDocument: (ListedDocument) -> Unit,
    onOpenRecent: (RecentFile) -> Unit,
    onClose: (ListedDocument) -> Unit,
    onCloseRefused: (ListedDocument) -> Unit,
    onUndo: () -> Unit,
    onOpen: () -> Unit,
    onNew: () -> Unit,
    onCancelOpening: () -> Unit,
    onSettings: () -> Unit,
) {
    Column(Modifier.fillMaxSize().screenPadding()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = TOP_HEIGHT).ruleBelow(MaterialTheme.colorScheme.outlineVariant).padding(start = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Rune", style = MaterialTheme.typography.titleLarge)
                // Always present, so that nothing below moves when it says something.
                Text(
                    status,
                    Modifier.testTag("status"),
                    style = subtitleStyle(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HomeMenu(onSettings)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (open.isNotEmpty()) {
                item(key = "open-header", contentType = "header") { SectionHeader("Open") }
                items(open, key = { "open:" + it.key }, contentType = { "document" }) { document ->
                    val state =
                        when {
                            document.isSaving -> "Saving…"
                            document.suspect -> "Edits to check"
                            document.dirty -> "Unsaved edits"
                            else -> null
                        }
                    // The state in italic and in primary, so that it stands apart from the folder.
                    val detail =
                        buildAnnotatedString {
                            append(document.location)
                            if (state != null) {
                                if (document.location.isNotEmpty()) append(" · ")
                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary, fontStyle = FontStyle.Italic)) { append(state) }
                            }
                        }
                    SwipeToClose(closable = !document.isSaving, onClose = { onClose(document) }, onRefused = { onCloseRefused(document) }) {
                        FileRow(
                            name = document.name,
                            detail = detail,
                            tag = "document",
                            onClick = { onOpenDocument(document) },
                        )
                    }
                }
            }
            if (recents.isNotEmpty()) {
                item(key = "recent-header", contentType = "header") { SectionHeader("Recent") }
                items(recents, key = { "recent:" + it.key }, contentType = { "recent" }) { recent ->
                    FileRow(recent.name, AnnotatedString(recent.location), "recent", onClick = { onOpenRecent(recent) })
                }
            }
            if (open.isEmpty() && recents.isEmpty()) {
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
        if (closed != null) {
            Snackbar(
                modifier = Modifier.padding(horizontal = 12.dp).padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                action = {
                    TextButton(
                        onClick = onUndo,
                        modifier = Modifier.testTag("undo"),
                        colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor),
                    ) {
                        Text("Undo")
                    }
                },
            ) {
                Text(closed, Modifier.testTag("snackbar"), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // At the buttons' height, so that nothing above moves when it takes their place.
            if (opening != null) {
                Text(
                    opening,
                    Modifier.weight(1f).padding(start = 4.dp).testTag("opening"),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FilledTonalButton(onClick = onCancelOpening, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("cancel-opening")) {
                    Text("Cancel")
                }
            } else {
                FilledTonalButton(onClick = onOpen, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("open")) { Text("Open") }
                FilledTonalButton(onClick = onNew, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("new")) { Text("New") }
            }
        }
    }
}

@Composable
private fun HomeMenu(onSettings: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("menu")) {
            Icon(Icons.More, contentDescription = "More")
        }
        // A popup is a window of its own, outside the activity's content, so it needs its own test tags as resource ids.
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.semantics { testTagsAsResourceId = true }) {
            DropdownMenuItem(
                text = { Text("Settings", style = MaterialTheme.typography.bodyLarge) },
                onClick = {
                    open = false
                    onSettings()
                },
                modifier = Modifier.testTag("menu-settings"),
            )
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Capitals(
        text,
        Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelSmall,
        colour = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun FileRow(name: String, detail: AnnotatedString, tag: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(tag),
    ) {
        Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
 * An open document's row, which a swipe either way closes. While it is not [closable], a swipe leaves it where it is, and calls
 * [onRefused] instead.
 */
@Composable
private fun SwipeToClose(closable: Boolean, onClose: () -> Unit, onRefused: () -> Unit, content: @Composable () -> Unit) {
    // Not saved with the list: a row that Undo brings back would otherwise return swiped away, and be closed again.
    val state = remember { SwipeToDismissBoxState(SwipeToDismissBoxValue.Settled, positionalThreshold = { distance -> distance * 0.4f }) }
    SwipeToDismissBox(
        state = state,
        modifier = Modifier.draggable(rememberDraggableState {}, Orientation.Horizontal, enabled = !closable, onDragStopped = { onRefused() }),
        gesturesEnabled = closable,
        backgroundContent = {
            Box(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.errorContainer).padding(horizontal = 24.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Text("Close", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        },
        onDismiss = { onClose() },
    ) {
        Surface(color = MaterialTheme.colorScheme.background) { content() }
    }
}
