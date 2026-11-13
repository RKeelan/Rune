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
 * screen shows [document] in. Close in the bar's menu calls [onClose], except while the document is saving or reloading. New in the
 * bar's menu calls [onNew], which leaves the document open with its edits, as Back does.
 *
 * Reload in the bar's menu calls [onReload], and Keep theirs in the bar that asks about a change to the file calls
 * [onReloadSettingAside], each with the byte offset at the top of the screen, for the new version to open at. A reload that waits
 * more than a second on the file's provider shows how long it has waited in place of the bar, with Cancel, which calls
 * [onCancelReload].
 *
 * Rename in the bar's menu, given [onRename], as it is for a file in OneDrive, puts a field filled with the file's name in place of
 * the bar, with Rename, which calls [onRename] with the name wanted and what to do once it is renamed or refused. A refusal is said
 * in the line under the name, and the field stays. Back closes the field.
 *
 * A save that finds the file deleted from OneDrive puts "Deleted from OneDrive" in place of the bar, with Cancel and, given
 * [onSaveIn], Save in and the folder the file was in, which [saveInFolder] names if it is known, which calls [onSaveIn] with the
 * file's name. A folder that holds that name
 * already opens the same field, with Save, which calls [onSaveIn] with the name wanted.
 */
@Composable
fun EditorScreen(
    document: OpenDocument,
    lineNumbers: Boolean,
    createEditor: (Context) -> EditorView,
    onReleased: (EditorView) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit = {},
    onNew: () -> Unit = {},
    onReload: (Long?) -> Unit = {},
    onReloadSettingAside: (Long?) -> Unit = {},
    onCancelReload: () -> Unit = {},
    onRename: ((String, (Renamer.Outcome) -> Unit) -> Unit)? = null,
    onSaveIn: ((String, (Recreator.Outcome) -> Unit) -> Unit)? = null,
    saveInFolder: () -> String? = { null },
) {
    val interactions = LocalInteractions.current
    var editor by remember { mutableStateOf<EditorView?>(null) }
    // Whether the changes to a document whose edits were put back on a changed file are being stepped through, and which. A
    // reload's new version starts afresh.
    var reviewing by remember(document) { mutableStateOf(false) }
    var change by remember(document) { mutableIntStateOf(0) }

    // The offset at the top of the screen, where a reload's new version opens.
    fun top(): Long? = editor?.position()?.let { it.jump ?: it.anchor.start }
    BackHandler(enabled = reviewing) { reviewing = false }
    // Whether the field that renames the file is in place of the bar, whether the rename it asked for is under way, and whether
    // the line under the name says why the name was refused.
    var renaming by remember(document) { mutableStateOf(false) }
    var renameBusy by remember(document) { mutableStateOf(false) }
    var renameRefused by remember(document) { mutableStateOf(false) }

    // Whether the field names the file to save in place of one deleted from OneDrive, rather than renaming the file.
    var savingAs by remember(document) { mutableStateOf(false) }
    fun stopRenaming() {
        renaming = false
        savingAs = false
        if (renameRefused) document.clearNotice()
        renameRefused = false
    }

    /** Opens the field for the name to save in place of the file deleted from OneDrive, saying in the line under the name why. */
    fun askForName(why: String) {
        document.refuse(why, wholeLine = true)
        renameRefused = true
        renaming = true
        savingAs = true
    }

    /** Hears what saving in the folder came to, from the bar or the field. */
    fun savedIn(outcome: Recreator.Outcome) {
        renameBusy = false
        when (outcome) {
            // The document has moved, and the screen shows the moved one, whose field starts closed.
            Recreator.Outcome.Saving -> stopRenaming()

            is Recreator.Outcome.NameTaken -> askForName(outcome.message)

            is Recreator.Outcome.Refused -> askForName(outcome.message)

            // The line under the name says why, which closing the field leaves.
            Recreator.Outcome.NotSaved -> {
                renaming = false
                savingAs = false
                renameRefused = false
            }
        }
    }
    BackHandler(enabled = renaming, onBack = ::stopRenaming)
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
        // Back, by the gesture or the arrow, closes the field that renames the file before it leaves the editor.
        ScreenTop(document.name, subtitle = editorStatus(document), onBack = { if (renaming) stopRenaming() else onBack() })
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
        // A save shows its progress, with Cancel, only once it has taken a second, as a slow open does on Home, and so does a reload.
        val waited = waitedFor((save as? SaveState.Saving)?.since)
        val remakeWaited = waitedFor((save as? SaveState.Recreating)?.since)
        val reloadWaited = waitedFor(document.reloadingSince)
        val reloading = document.isReloading
        ClothBar(EDITOR_BAR_HEIGHT) {
            when {
                reloading && document.canCancelReload && reloadWaited != null && reloadWaited >= OFFER_CANCEL_MILLIS -> ReloadingBar(
                    reloadWaited,
                    onCancel = onCancelReload,
                )

                save == SaveState.Conflict -> ConflictBar(
                    conflictMessage(document),
                    onCancel = document::cancelSave,
                    onKeepMine = if (document.canKeepMine) ({ document.save(overwrite = true) }) else null,
                    onKeepTheirs = { onReloadSettingAside(top()) },
                )

                save == SaveState.Unchecked -> UncheckedBar(onCancel = document::cancelSave, onSave = { document.save(checked = true) })

                save is SaveState.Saving && waited != null && waited >= OFFER_CANCEL_MILLIS -> SavingBar(
                    save.fraction,
                    waited,
                    onCancel = document::cancelSave,
                )

                // Once the file is made, the document moves to it, which nothing stops.
                save is SaveState.Recreating && remakeWaited != null && remakeWaited >= OFFER_CANCEL_MILLIS -> SavingBar(
                    0f,
                    remakeWaited,
                    onCancel = if (save.cancellable) document::cancelSave else null,
                )

                save == SaveState.Deleted -> DeletedBar(
                    saveInFolder(),
                    onCancel = document::cancelSave,
                    onSaveIn = onSaveIn?.let { saveIn -> { saveIn(document.name, ::savedIn) } },
                )

                renaming && (if (savingAs) onSaveIn != null else onRename != null) -> Row(
                    Modifier.fillMaxSize().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NameField(
                        initial = document.name,
                        key = document,
                        refused = renameRefused,
                        action = if (savingAs) "Save" else "Rename",
                        actionTag = if (savingAs) "save-as" else "rename",
                        enabled = !renameBusy && if (savingAs) !document.isSaving else document.canRename,
                        onEdited = {
                            if (renameRefused) document.clearNotice()
                            renameRefused = false
                        },
                        onDone = onDone@{ name ->
                            renameBusy = true
                            if (savingAs) {
                                onSaveIn?.invoke(name, ::savedIn)
                                return@onDone
                            }
                            onRename?.invoke(name) { outcome ->
                                renameBusy = false
                                when (outcome) {
                                    Renamer.Outcome.Renamed -> stopRenaming()

                                    // Not once Back has closed the field, which would leave the reason without its name.
                                    is Renamer.Outcome.Refused -> if (renaming) {
                                        document.refuse(outcome.message)
                                        renameRefused = true
                                    }

                                    Renamer.Outcome.Cancelled -> Unit
                                }
                            }
                        },
                    )
                }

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

                // While a reload opens the file, the document takes no edits, and the bar offers only what reads it.
                else -> EditorBar(
                    canUndo = document.canUndo && !reloading,
                    canRedo = document.canRedo && !reloading,
                    canCopy = document.hasSelection,
                    canSave = canSave(document) && !reloading,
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
                    onTab = {
                        interactions.start("tab")
                        editor?.tab()
                    },
                    onSave = document::save,
                    onSelectAll = { editor?.selectAll() },
                    onGoToStart = { editor?.goToStart() },
                    onGoToEnd = { editor?.goToEnd() },
                    canCheckEdits = document.suspect && !reloading,
                    onCheckEdits = {
                        reviewing = true
                        change = 0
                        document.changes().firstOrNull()?.let { editor?.showSelected(it.offset, it.offset + it.length) }
                    },
                    canRename = if (onRename != null) document.canRename else null,
                    onRename = {
                        if (renameRefused) document.clearNotice()
                        renameRefused = false
                        renaming = true
                    },
                    onNew = onNew,
                    canReload = !document.isSaving && !reloading,
                    onReload = { onReload(top()) },
                    canClose = !document.isSaving && !reloading,
                    onClose = onClose,
                    canInsert = !reloading,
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
    // While a reload opens the file, the text shown is the old version's, whose state no longer matters.
    if (document.isReloading) return "Opening… · ${linesStatus(document.lineCount, document.indexed)}"
    if (notice != null && document.noticeTakesLine) return notice
    if (notice == null) document.arrivalStopped?.let { return it }
    val save = document.saveState
    val state =
        notice ?: when {
            document.changedOnDisk -> "Changed ${document.file.changedWhere}; Rune has stopped reading it"
            save is SaveState.Saving || save is SaveState.Recreating -> "Saving…"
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
 * What the bar that asks about a change to [document]'s file says: where it has changed, "Changed on disk" or "Changed on OneDrive",
 * or for a file in OneDrive that stopped arriving before it was whole, only that. It is shorter than [changedMessage], so that it
 * fits on two lines beside Cancel, Keep mine, and Keep theirs at the phone's width.
 */
internal fun conflictMessage(document: OpenDocument): String = if (document.arrivalStopped !=
    null
) {
    "Only part of it arrived"
} else {
    "Changed ${document.file.changedWhere}"
}

/**
 * Whether Save is enabled: while the document has unsaved edits, or a save failed, and no save is in progress, unless the document
 * is of a file in OneDrive that stopped arriving before it was whole, which cannot be saved.
 */
internal fun canSave(document: OpenDocument): Boolean {
    val save = document.saveState
    return !document.isSaving && (document.dirty || save is SaveState.Failed) && document.arrivalStopped == null
}

/**
 * How many lines the document has, if that is known. Until the line index is complete it says how far it has got. Once it is, the
 * count can still be unknown for a moment after an edit, while a page that counting needs is read, and the line says so rather
 * than show a count that is out of date.
 */
internal fun linesStatus(lineCount: Long?, indexed: Float): String = when {
    lineCount == 1L -> "1 line"
    lineCount != null -> "${NumberFormat.getIntegerInstance().format(lineCount)} lines"
    indexed < 1f -> "Counting lines, ${(indexed * 100).toInt()}%"
    else -> "Counting lines"
}

/**
 * Undo, Redo, Copy, Paste, Search, Save, Tab, and an overflow menu, as stamped icons. None of them takes focus, so tapping one never
 * closes the keyboard or ends what it is composing. A disabled button keeps its place. Search is not built yet, and is always
 * disabled. Tab types a tab, which Gboard has no key for; it and Paste are enabled while [canInsert] is.
 * The menu holds Select all, Go to start, Go to end, Check edits for a document whose edits were put back on a changed file,
 * New, Rename unless [canRename] is null, as it is for a file not in OneDrive, Reload, and Close, last; Rename, Reload, and Close
 * are disabled while the document is saving or reloading.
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
    onTab: () -> Unit,
    onSave: () -> Unit,
    onSelectAll: () -> Unit,
    onGoToStart: () -> Unit,
    onGoToEnd: () -> Unit,
    canCheckEdits: Boolean = false,
    onCheckEdits: () -> Unit = {},
    onNew: () -> Unit = {},
    canRename: Boolean? = null,
    onRename: () -> Unit = {},
    canReload: Boolean = true,
    onReload: () -> Unit = {},
    canClose: Boolean = true,
    onClose: () -> Unit = {},
    canInsert: Boolean = true,
) {
    Row(
        Modifier.fillMaxSize().testTag("bar"),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BarButton(Icons.Undo, "Undo", "undo", canUndo, onUndo)
        BarButton(Icons.Redo, "Redo", "redo", canRedo, onRedo)
        BarButton(Icons.Copy, "Copy", "copy", canCopy, onCopy)
        BarButton(Icons.Paste, "Paste", "paste", enabled = canInsert, onClick = onPaste)
        BarButton(Icons.Search, "Search", "search", enabled = false, onClick = {})
        BarButton(Icons.Save, "Save", "save", canSave, onSave)
        BarButton(Icons.Tab, "Tab", "tab", enabled = canInsert, onClick = onTab)
        BarMenu(onSelectAll, onGoToStart, onGoToEnd, canCheckEdits, onCheckEdits, onNew, canRename, onRename, canReload, onReload, canClose, onClose)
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
    onNew: () -> Unit,
    canRename: Boolean?,
    onRename: () -> Unit,
    canReload: Boolean,
    onReload: () -> Unit,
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
            // The file items follow the editing ones. New is never disabled: it leaves this document open, as Back does.
            MenuItem("New", "menu-new") {
                open = false
                onNew()
            }
            // Only for a file in OneDrive, and disabled while saving or reloading, as Reload is.
            if (canRename != null) {
                MenuItem("Rename", "menu-rename", enabled = canRename) {
                    open = false
                    onRename()
                }
            }
            // Disabled while saving, since a new version would take the place of what the save is writing.
            MenuItem("Reload", "menu-reload", enabled = canReload) {
                open = false
                onReload()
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

/**
 * In place of the bar when saving or Reload found the file changed on disk or on OneDrive, as [message] says, with buttons that say
 * which version wins: Cancel; Keep mine, which saves the document over the change, unless [onKeepMine] is null, as for a document
 * that has stopped reading its file and so cannot be saved; or Keep theirs, which opens the new version and sets the edits aside,
 * for Home to list.
 */
@Composable
internal fun ConflictBar(message: String, onCancel: () -> Unit, onKeepMine: (() -> Unit)?, onKeepTheirs: () -> Unit) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BarText(message, Modifier.weight(1f).testTag("conflict"), lines = 2)
        BarTextButton("Cancel", onCancel, Modifier.focusProperties { canFocus = false }.testTag("cancel"))
        if (onKeepMine != null) BarTextButton("Keep mine", onKeepMine, Modifier.focusProperties { canFocus = false }.testTag("keep-mine"))
        BarTextButton("Keep theirs", onKeepTheirs, Modifier.focusProperties { canFocus = false }.testTag("keep-theirs"))
    }
}

/**
 * In place of the bar when saving found the file deleted from OneDrive: Cancel, and Save in [folderName], the folder the file was
 * in, unless [onSaveIn] is null, or the folder is not known, which the bar then says. A long folder name is cut short, so that the
 * buttons keep their room.
 */
@Composable
internal fun DeletedBar(folderName: String?, onCancel: () -> Unit, onSaveIn: (() -> Unit)?) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val message = if (folderName == null) "Deleted from OneDrive; its folder is unknown" else "Deleted from OneDrive"
        BarText(message, Modifier.weight(1f).testTag("deleted"), lines = 2)
        BarTextButton("Cancel", onCancel, Modifier.focusProperties { canFocus = false }.testTag("cancel-deleted"))
        if (onSaveIn != null && folderName != null) {
            val shown = if (folderName.length <= FOLDER_NAME_SHOWN) folderName else folderName.take(FOLDER_NAME_SHOWN - 1) + "…"
            BarTextButton("Save in $shown", onSaveIn, Modifier.focusProperties { canFocus = false }.testTag("save-in"))
        }
    }
}

/** The most characters of a folder's name that Save in shows. */
private const val FOLDER_NAME_SHOWN = 14

/** In place of the bar while a reload has waited on the file's provider for more than a second: how long, and Cancel. */
@Composable
internal fun ReloadingBar(waited: Long, onCancel: () -> Unit) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BarText("Opening… ${formatWait(waited)}", Modifier.weight(1f).testTag("reloading"))
        BarTextButton("Cancel", onCancel, Modifier.padding(start = 8.dp).focusProperties { canFocus = false }.testTag("cancel-reload"))
    }
}

/**
 * In place of the bar while a save is slow: how long it has [waited], how far it has got, and Cancel, unless [onCancel] is null,
 * which never takes focus, so that tapping it never closes the keyboard.
 */
@Composable
internal fun SavingBar(fraction: Float, waited: Long, onCancel: (() -> Unit)?) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            BarText("Saving… ${formatWait(waited)}", Modifier.testTag("saving"))
            SaveProgress(fraction, Modifier.padding(top = 8.dp))
        }
        if (onCancel != null) {
            BarTextButton("Cancel", onCancel, Modifier.padding(start = 8.dp).focusProperties { canFocus = false }.testTag("cancel-save"))
        }
    }
}
