package com.rkeelan.rune

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.ReportDrawn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.SaveState
import com.rkeelan.rune.documents.formatWait
import com.rkeelan.rune.editor.EditorColours
import com.rkeelan.rune.editor.EditorView
import com.rkeelan.rune.editor.HighlightColours
import java.text.NumberFormat

/**
 * The editor: the document's name and state at the top, its text, with its lines numbered beside it if [lineNumbers], and the bar
 * of editing controls at the bottom, which rides above the keyboard while it is up. [createEditor] makes the editor view, which the
 * screen shows [document] in. Close in the bar's menu calls [onClose], except while the document is saving.
 */
@Composable
fun EditorScreen(
    document: OpenDocument,
    lineNumbers: Boolean,
    createEditor: (Context) -> EditorView,
    onReleased: (EditorView) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit = {},
) {
    val interactions = LocalInteractions.current
    var editor by remember { mutableStateOf<EditorView?>(null) }
    // Whether the changes to a document whose edits were put back on a changed file are being stepped through, and which.
    var reviewing by remember { mutableStateOf(false) }
    var change by remember { mutableIntStateOf(0) }
    BackHandler(enabled = reviewing) { reviewing = false }
    val colours = MaterialTheme.colorScheme
    val runeColours = LocalRuneColours.current
    val highlightColours =
        HighlightColours(
            heading = colours.primary.toArgb(),
            link = colours.primary.toArgb(),
            code = colours.tertiary.toArgb(),
            marker = colours.secondary.toArgb(),
            markup = colours.secondary.toArgb(),
            muted = colours.onSurfaceVariant.toArgb(),
        )
    val editorColours =
        EditorColours(
            text = colours.onSurface.toArgb(),
            caret = colours.primary.toArgb(),
            selection = runeColours.selection.toArgb(),
            handle = colours.primary.toArgb(),
            scrollbar = colours.outline.toArgb(),
            lineNumber = colours.onSurfaceVariant.toArgb(),
            marginRule = runeColours.marginRule.toArgb(),
            highlight = highlightColours,
        )
    // The editor's text is in its first frame, since the screen opens only once its first page has been read.
    ReportDrawn()
    NavigationHandle(overCloth = true)
    Column(Modifier.fillMaxSize().windowInsetsPadding(screenInsets(typing = true))) {
        ScreenTop(document.name, subtitle = editorStatus(document), onBack = onBack)
        AndroidView(
            factory = { context -> createEditor(context).also { editor = it } },
            modifier = Modifier.weight(1f).fillMaxWidth(),
            onRelease = { view ->
                view.context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
                view.show(null)
                onReleased(view)
            },
            update = { view ->
                view.setColours(editorColours)
                // Before the document is shown, so that it is laid out once, at the gutter's width.
                view.lineNumbers = lineNumbers
                view.show(document)
            },
        )
        val save = document.saveState
        // A save shows its progress, with Cancel, only once it has taken a second, as a slow open does on Home.
        val waited = waitedFor((save as? SaveState.Saving)?.since)
        ClothBar(EDITOR_BAR_HEIGHT) {
            when {
                save == SaveState.Conflict -> ConflictBar(
                    changedMessage(document),
                    onCancel = document::cancelSave,
                    onOverwrite = { document.save(overwrite = true) },
                )

                save == SaveState.Unchecked -> UncheckedBar(onCancel = document::cancelSave, onSave = { document.save(checked = true) })

                save is SaveState.Saving && waited != null && waited >= OFFER_CANCEL_MILLIS -> SavingBar(
                    save.fraction,
                    waited,
                    onCancel = document::cancelSave,
                )

                reviewing -> {
                    // Found again only when the version changes, as editing while reviewing can.
                    val changes = remember(document.revision) { document.changes() }
                    val shown = change.coerceIn(0, maxOf(0, changes.lastIndex))
                    fun show(index: Int) {
                        change = index
                        changes.getOrNull(index)?.let { editor?.showSelected(it.offset, it.offset + it.length) }
                    }
                    ReviewBar(
                        change = shown,
                        count = changes.size,
                        onPrevious = { show(shown - 1) },
                        onNext = { show(shown + 1) },
                        onDone = {
                            document.markReviewed()
                            reviewing = false
                        },
                    )
                }

                else -> EditorBar(
                    canUndo = document.canUndo,
                    canRedo = document.canRedo,
                    canCopy = document.hasSelection,
                    canSave = canSave(document),
                    onUndo = {
                        interactions.start("undo")
                        editor?.undo()
                    },
                    onRedo = {
                        interactions.start("redo")
                        editor?.redo()
                    },
                    onCopy = { editor?.copy() },
                    onPaste = {
                        interactions.start("paste")
                        editor?.paste()
                    },
                    onSave = document::save,
                    onSelectAll = { editor?.selectAll() },
                    onGoToStart = { editor?.goToStart() },
                    onGoToEnd = { editor?.goToEnd() },
                    canCheckEdits = document.suspect,
                    onCheckEdits = {
                        reviewing = true
                        change = 0
                        document.changes().firstOrNull()?.let { editor?.showSelected(it.offset, it.offset + it.length) }
                    },
                    canClose = !document.isSaving,
                    onClose = onClose,
                )
            }
        }
    }
}

/**
 * What the line under the name says: a notice, such as why Copy refused; whether the file has changed on disk, or on OneDrive, is
 * being saved, or what became of it when a save failed or was cancelled; whether the edits were put back on a file changed since
 * they were made; whether it has changed while the editor shows a copy of Rune's own; unsaved edits; and its lines. Why a file in
 * OneDrive stopped arriving before it was whole takes the whole line, after any notice, since its lines are never counted to its
 * end, and the reason needs the room on the phone.
 */
internal fun editorStatus(document: OpenDocument): String {
    val notice = document.notice
    if (notice == null) document.arrivalStopped?.let { return it }
    val save = document.saveState
    val state =
        notice ?: when {
            document.changedOnDisk -> "Changed ${document.file.changedWhere}; Rune has stopped reading it"
            save is SaveState.Saving -> "Saving…"
            save is SaveState.Failed -> save.message
            document.suspect -> "Edits put back on a changed file"
            document.fileChanged -> changedMessage(document)
            document.dirty -> "Unsaved edits"
            else -> document.file.location
        }
    return "$state · ${linesStatus(document.lineCount, document.indexed)}"
}

/** That [document]'s file has changed since it was opened or last saved, and where: "Changed on disk since opened", or on OneDrive. */
internal fun changedMessage(document: OpenDocument): String = "Changed ${document.file.changedWhere} since opened"

/**
 * Whether Save is enabled: while the document has unsaved edits, or a save failed, and no save is in progress, unless the document
 * is of a file in OneDrive that stopped arriving before it was whole, which cannot be saved.
 */
internal fun canSave(document: OpenDocument): Boolean {
    val save = document.saveState
    return save !is SaveState.Saving && (document.dirty || save is SaveState.Failed) && document.arrivalStopped == null
}

/**
 * How many lines the document has, if that is known. Until the line index is complete it says how far it has got. Once it is, the
 * count can still be unknown for a moment after an edit, while a page that counting needs is read, and the line says so rather
 * than show a count that is out of date.
 */
internal fun linesStatus(lineCount: Long?, indexed: Float): String = when {
    lineCount != null -> "${NumberFormat.getIntegerInstance().format(lineCount)} lines"
    indexed < 1f -> "Counting lines, ${(indexed * 100).toInt()}%"
    else -> "Counting lines"
}

/**
 * Undo, Redo, Copy, Paste, Search, Save, and an overflow menu, as stamped icons. None of them takes focus, so tapping one never closes
 * the keyboard or ends what it is composing. A disabled button keeps its place. Search is not built yet, and is always disabled.
 * The menu holds Select all, Go to start, Go to end, Check edits for a document whose edits were put back on a changed file, and
 * Close, last, which is disabled while the document is saving.
 */
@Composable
fun EditorBar(
    canUndo: Boolean,
    canRedo: Boolean,
    canCopy: Boolean,
    canSave: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onSave: () -> Unit,
    onSelectAll: () -> Unit,
    onGoToStart: () -> Unit,
    onGoToEnd: () -> Unit,
    canCheckEdits: Boolean = false,
    onCheckEdits: () -> Unit = {},
    canClose: Boolean = true,
    onClose: () -> Unit = {},
) {
    Row(
        Modifier.fillMaxSize().testTag("bar"),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BarButton(Icons.Undo, "Undo", "undo", canUndo, onUndo)
        BarButton(Icons.Redo, "Redo", "redo", canRedo, onRedo)
        BarButton(Icons.Copy, "Copy", "copy", canCopy, onCopy)
        BarButton(Icons.Paste, "Paste", "paste", enabled = true, onClick = onPaste)
        BarButton(Icons.Search, "Search", "search", enabled = false, onClick = {})
        BarButton(Icons.Save, "Save", "save", canSave, onSave)
        BarMenu(onSelectAll, onGoToStart, onGoToEnd, canCheckEdits, onCheckEdits, canClose, onClose)
    }
}

@Composable
private fun BarButton(icon: ImageVector, description: String, tag: String, enabled: Boolean, onClick: () -> Unit) {
    StampedIconButton(icon, description, enabled, onClick, Modifier.focusProperties { canFocus = false }.testTag(tag))
}

@Composable
private fun BarMenu(
    onSelectAll: () -> Unit,
    onGoToStart: () -> Unit,
    onGoToEnd: () -> Unit,
    canCheckEdits: Boolean,
    onCheckEdits: () -> Unit,
    canClose: Boolean,
    onClose: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        BarButton(Icons.More, "More", "menu", enabled = true) { open = true }
        // Not focusable, so that opening it does not take focus from the editor, which would close the keyboard.
        Menu(expanded = open, onDismiss = { open = false }, modifier = Modifier.semantics { testTagsAsResourceId = true }, focusable = false) {
            MenuItem("Select all", "menu-select-all") {
                open = false
                onSelectAll()
            }
            MenuItem("Go to start", "menu-start") {
                open = false
                onGoToStart()
            }
            MenuItem("Go to end", "menu-end") {
                open = false
                onGoToEnd()
            }
            // Only for a document whose edits were put back on a changed file.
            if (canCheckEdits) {
                MenuItem("Check edits", "menu-check-edits") {
                    open = false
                    onCheckEdits()
                }
            }
            // Disabled while saving, since closing would delete what the save is writing; the bar offers Cancel instead.
            MenuItem("Close", "menu-close", enabled = canClose) {
                open = false
                onClose()
            }
        }
    }
}

@Composable
private fun MenuItem(text: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    MenuItem(text, onClick, Modifier.focusProperties { canFocus = false }.testTag(tag), enabled)
}

/**
 * In place of the bar when Save is pressed for a document whose edits were put back on a changed file and not checked: Cancel, or
 * Save anyway.
 */
@Composable
private fun UncheckedBar(onCancel: () -> Unit, onSave: () -> Unit) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BarText("Edits put back on a changed file", Modifier.weight(1f))
        BarTextButton("Cancel", onCancel, Modifier.focusProperties { canFocus = false }.testTag("cancel-unchecked"))
        BarTextButton("Save anyway", onSave, Modifier.focusProperties { canFocus = false }.testTag("save-anyway"))
    }
}

/** What a bar says, on one line, or on [lines] where it needs them beside its buttons, cut short with an ellipsis. */
@Composable
private fun BarText(text: String, modifier: Modifier = Modifier, lines: Int = 1) {
    Text(text, modifier, style = barTextStyle(), maxLines = lines, overflow = TextOverflow.Ellipsis)
}

/**
 * In place of the bar while the changes to a document whose edits were put back on a changed file are checked: which [change] of
 * [count] is shown, previous and next, which never wrap, and Done, which counts the edits as checked. None takes focus.
 */
@Composable
internal fun ReviewBar(change: Int, count: Int, onPrevious: () -> Unit, onNext: () -> Unit, onDone: () -> Unit) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val format = NumberFormat.getIntegerInstance()
        BarText(if (count == 0) "No changes" else "Change ${format.format(change + 1)} of ${format.format(count)}", Modifier.weight(1f).testTag("review"))
        BarButton(Icons.Previous, "Previous change", "previous-change", enabled = change > 0, onClick = onPrevious)
        BarButton(Icons.Next, "Next change", "next-change", enabled = change < count - 1, onClick = onNext)
        BarTextButton("Done", onDone, Modifier.focusProperties { canFocus = false }.testTag("review-done"))
    }
}

/** In place of the bar when saving found the file changed on disk or on OneDrive, as [message] says: Cancel, or Overwrite it. */
@Composable
private fun ConflictBar(message: String, onCancel: () -> Unit, onOverwrite: () -> Unit) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BarText(message, Modifier.weight(1f).testTag("conflict"), lines = 2)
        BarTextButton("Cancel", onCancel, Modifier.focusProperties { canFocus = false }.testTag("cancel"))
        BarTextButton("Overwrite", onOverwrite, Modifier.focusProperties { canFocus = false }.testTag("overwrite"))
    }
}

/**
 * In place of the bar while a save is slow: how long it has [waited], how far it has got, and Cancel, which never takes focus, so
 * that tapping it never closes the keyboard.
 */
@Composable
internal fun SavingBar(fraction: Float, waited: Long, onCancel: () -> Unit) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            BarText("Saving… ${formatWait(waited)}", Modifier.testTag("saving"))
            SaveProgress(fraction, Modifier.padding(top = 8.dp))
        }
        BarTextButton("Cancel", onCancel, Modifier.padding(start = 8.dp).focusProperties { canFocus = false }.testTag("cancel-save"))
    }
}
