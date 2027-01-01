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
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.search.Compiled
import com.rkeelan.rune.core.search.SearchQuery
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.OpenDocument.CannotResolve
import com.rkeelan.rune.documents.SaveState
import com.rkeelan.rune.documents.WordCounting
import com.rkeelan.rune.documents.formatWait
import com.rkeelan.rune.editor.EditorColours
import com.rkeelan.rune.editor.EditorView
import com.rkeelan.rune.editor.HighlightColours
import com.rkeelan.rune.editor.OverlapColours
import com.rkeelan.rune.editor.SearchColours
import java.text.NumberFormat

/**
 * The editor: the document's name and state at the top, its text, with its lines numbered beside it if [lineNumbers] and [snippets]
 * offered as their triggers are typed, and the bar of editing controls at the bottom, which rides above the keyboard while it is up. [createEditor] makes the editor view, which the
 * screen shows [document] in. [tabs], under the name, are the editor's tabs. Close in the bar's menu calls [onClose], except while the
 * document is saving or reloading. Save as in the bar's menu calls [onSaveAs], while the document can be saved as a new file
 * ([OpenDocument.canSaveAs]).
 *
 * While another tab's file opens, as one not yet opened again since Android killed Rune does when tapped, the line under the name
 * says "Opening…", and once it has waited [opening] a second or more the bar says how long, with Cancel, which calls
 * [onCancelOpening]. [notice], if given, takes the line under the name, as for why such a file could not be opened. [snackbar], if
 * given, lies over the foot of the text, saying what was closed, with Undo, which calls [onUndo].
 *
 * Reload in the bar's menu calls [onReload]. In the bar that asks about a change to the file, Resolve calls [onResolve], for a
 * document that can put its edits back on the new version ([OpenDocument.canResolve]), and is disabled for any other; Save as calls
 * [onSaveAs], as the menu's does; and for a document that can neither be resolved nor saved as a new file, or has no unsaved
 * edits, Reload takes Save as's place and calls [onReloadSettingAside]. Each that reloads passes the byte offset at the top of the screen, for the new version to
 * open at. A reload that waits more than a second on the file's provider shows how long it has waited in place of the bar, with
 * Cancel, which calls [onCancelReload].
 *
 * While the document has conflicts to settle, the bar counts them, with Undo, Redo, previous and next, which show each in turn,
 * Save, disabled, and the menu, in which Rename and Reload are disabled, and Close leaves the document open, as Back does, so that
 * its conflicts stay to be settled.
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
    snippets: List<Snippet> = emptyList(),
    searchSettings: SearchSettings = remember { MemorySearchSettings() },
    createEditor: (Context) -> EditorView,
    onReleased: (EditorView) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit = {},
    onSaveAs: () -> Unit = {},
    onReload: (Long?) -> Unit = {},
    onReloadSettingAside: (Long?) -> Unit = {},
    onResolve: (Long?) -> Unit = {},
    onCancelReload: () -> Unit = {},
    onRename: ((String, (Renamer.Outcome) -> Unit) -> Unit)? = null,
    onSaveIn: ((String, (Recreator.Outcome) -> Unit) -> Unit)? = null,
    saveInFolder: () -> String? = { null },
    tabs: (@Composable () -> Unit)? = null,
    opening: Long? = null,
    onCancelOpening: () -> Unit = {},
    notice: String? = null,
    snackbar: String? = null,
    onUndo: () -> Unit = {},
) {
    val interactions = LocalInteractions.current
    val host = LocalView.current
    var editor by remember { mutableStateOf<EditorView?>(null) }
    // Whether the changes to a document whose edits were put back on a changed file are being stepped through, and which. A
    // reload's new version starts afresh.
    var reviewing by remember(document) { mutableStateOf(false) }
    var change by remember(document) { mutableIntStateOf(0) }
    // Which of the overlaps still open the previous and next arrows last showed.
    var overlap by remember(document) { mutableIntStateOf(-1) }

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

    // The word count the box shows, while it is up. It counts the version shown when Word count was chosen, which the box, being
    // modal, keeps from being edited.
    var counting by remember(document) { mutableStateOf<WordCounting?>(null) }
    fun countWords() {
        val (version, from, to) = editor?.wordCountTarget() ?: return
        counting = document.countWords(version, from, to)
    }
    counting?.let { shown ->
        WordCountBox(shown) {
            shown.cancel()
            counting = null
        }
    }
    DisposableEffect(document) { onDispose { counting?.cancel() } }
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

    // The search bar: the pattern in its field, the last query that compiled, whose marks an invalid pattern leaves, and a request
    // for the field to take the focus.
    val searchFocus = remember { FocusRequester() }
    val searchField = remember { TextFieldState(searchSettings.lastSearch, TextRange(0, searchSettings.lastSearch.length)) }
    val pattern = searchField.text.toString()
    var focusSearch by remember { mutableIntStateOf(0) }
    val compiled = remember(pattern, searchSettings.searchOptions) { SearchQuery.compile(pattern, searchSettings.searchOptions) }
    val lastValid = remember { arrayOfNulls<SearchQuery>(1) }
    when (compiled) {
        is Compiled.Valid -> lastValid[0] = compiled.query
        null -> lastValid[0] = null
        is Compiled.Invalid -> Unit
    }
    val query = lastValid[0]
    val searching = searchSettings.searchOpen
    LaunchedEffect(searchField, searchSettings, searching) {
        if (searching) snapshotFlow { searchField.text.toString() }.collect { searchSettings.lastSearch = it }
    }
    LaunchedEffect(document, searching, query) {
        if (searching && query != null) document.search(query, editor?.searchFrom ?: 0) else document.stopSearch()
    }
    DisposableEffect(document) { onDispose { document.stopSearch() } }
    LaunchedEffect(focusSearch) { if (focusSearch > 0) searchFocus.requestFocus() }

    /** Opens the search bar with the selection in its field if it lies within one line, and otherwise the last pattern, selected. */
    fun openSearch() {
        if (searchSettings.searchOpen) {
            searchField.edit { selection = TextRange(0, length) }
        } else {
            val text = editor?.selectedLine()?.let { if (searchSettings.searchOptions.regex) escapeRegex(it) else it } ?: searchSettings.lastSearch
            searchField.setTextAndSelectAll(text)
            searchSettings.lastSearch = text
            searchSettings.searchOpen = true
        }
        focusSearch++
    }

    /** Closes the search bar, leaving the match it was on selected. */
    fun closeSearch() {
        val match = document.search?.current
        searchSettings.searchOpen = false
        document.stopSearch()
        // The editor takes the focus back from the field, which would otherwise pass to the top bar.
        editor?.requestFocus()
        if (match != null) editor?.select(match.start, match.end)
    }

    fun nextMatch() = document.search?.next(editor?.searchFrom ?: 0)

    fun previousMatch() = document.search?.previous(editor?.searchFrom ?: 0)

    /** Does what a key does to the search, from the editor or, if [inField], the search field, and returns whether it did anything. */
    fun searchKey(event: android.view.KeyEvent, inField: Boolean): Boolean {
        val options = searchSettings.searchOptions
        when (searchShortcut(event, searchSettings.searchOpen, inField)) {
            SearchKey.OPEN -> openSearch()
            SearchKey.CLOSE -> closeSearch()
            SearchKey.NEXT -> nextMatch()
            SearchKey.PREVIOUS -> previousMatch()
            SearchKey.MATCH_CASE -> searchSettings.searchOptions = options.copy(matchCase = !options.matchCase)
            SearchKey.WHOLE_WORD -> searchSettings.searchOptions = options.copy(wholeWord = !options.wholeWord)
            SearchKey.REGEX -> searchSettings.searchOptions = options.copy(regex = !options.regex)
            null -> return false
        }
        return true
    }
    // Back hides the keyboard first, which the keyboard does itself, and then closes the search bar, unless the field that names a
    // file is over it, which Back closes first, as the top bar's arrow does.
    BackHandler(enabled = searching && !renaming, onBack = ::closeSearch)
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
            overlap =
            OverlapColours(
                ground = colours.surfaceContainer.toArgb(),
                hairline = colours.outlineVariant.toArgb(),
                label = colours.onSurfaceVariant.toArgb(),
                action = colours.primary.toArgb(),
                current = runeColours.shade.toArgb(),
                yours = runeColours.yours.toArgb(),
                yoursBar = colours.primary.toArgb(),
                theirs = runeColours.theirs.toArgb(),
                theirsBar = colours.tertiary.toArgb(),
                caption = colours.tertiary.toArgb(),
                merged = colours.tertiary.toArgb(),
                resolved = colours.primary.toArgb(),
            ),
            search =
            SearchColours(
                match = runeColours.match.toArgb(),
                current = runeColours.currentMatch.toArgb(),
                onCurrent = runeColours.onCurrentMatch.toArgb(),
                tick = runeColours.matchTick.toArgb(),
                currentTick = colours.primary.toArgb(),
            ),
        )
    // The editor's text is in its first frame, since the screen opens only once its first page has been read.
    ReportDrawn()
    NavigationHandle(overCloth = true)
    Column(Modifier.fillMaxSize().windowInsetsPadding(screenInsets(typing = true))) {
        // Back, by the gesture or the arrow, closes the field that renames the file, or the bar that steps through the changes to
        // check, before it leaves the editor.
        val subtitle =
            when {
                opening != null && opening < OFFER_CANCEL_MILLIS -> "Opening…"
                notice != null -> notice
                else -> editorStatus(document)
            }
        ScreenTop(
            document.name,
            subtitle = subtitle,
            onBack = {
                when {
                    renaming -> stopRenaming()
                    searching -> closeSearch()
                    reviewing -> reviewing = false
                    else -> onBack()
                }
            },
            below = tabs,
        )
        // The snackbar lies over the foot of the text, so that the text keeps its size while it shows.
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { context -> createEditor(context).also { editor = it } },
                modifier = Modifier.fillMaxSize(),
                onRelease = { view ->
                    // Through the screen's own view, since this one has left the window by now, and has no token.
                    view.context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(host.windowToken, 0)
                    view.show(null)
                    onReleased(view)
                },
                update = { view ->
                    view.setColours(editorColours)
                    // Before the document is shown, so that it is laid out once, at the gutter's width.
                    view.lineNumbers = lineNumbers
                    view.snippets = snippets
                    view.onShortcut = { event -> searchKey(event, inField = false) }
                    view.show(document)
                },
            )
            if (snackbar != null) Box(Modifier.align(Alignment.BottomCenter)) { UndoSnackbar(snackbar, onUndo, undoTag = "snackbar-undo") }
        }
        val save = document.saveState
        // A save shows its progress, with Cancel, only once it has taken a second, as a slow open does on Home, and so does a reload.
        val waited = waitedFor((save as? SaveState.Saving)?.since)
        val remakeWaited = waitedFor((save as? SaveState.Recreating)?.since)
        val reloadWaited = waitedFor(document.reloadingSince)
        val reloading = document.isReloading
        ClothBar(EDITOR_BAR_HEIGHT) {
            when {
                opening != null && opening >= OFFER_CANCEL_MILLIS -> OpeningBar(opening, onCancel = onCancelOpening)

                reloading && document.canCancelReload && reloadWaited != null && reloadWaited >= OFFER_CANCEL_MILLIS -> ReloadingBar(
                    reloadWaited,
                    onCancel = onCancelReload,
                )

                save == SaveState.Conflict -> {
                    val canResolve = document.canResolve
                    val canSaveAs = document.canSaveAs
                    ConflictBar(
                        onCancel = document::cancelSave,
                        onResolve = { onResolve(top()) },
                        canResolve = canResolve,
                        onSaveAs = onSaveAs,
                        canSaveAs = canSaveAs,
                        // Reload where nothing else can go on, or where there are no edits for it to set aside.
                        onReload =
                        if ((!canResolve && !canSaveAs) || document.cannotResolve == CannotResolve.NO_EDITS) {
                            { onReloadSettingAside(top()) }
                        } else {
                            null
                        },
                    )
                }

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

                searching -> SearchBar(
                    field = searchField,
                    focus = searchFocus,
                    options = searchSettings.searchOptions,
                    onOptions = { searchSettings.searchOptions = it },
                    invalid = compiled as? Compiled.Invalid,
                    search = document.search,
                    onPrevious = ::previousMatch,
                    onNext = ::nextMatch,
                    onClose = ::closeSearch,
                    onKey = { event -> searchKey(event, inField = true) },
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

                document.overlapsOpen && !reloading -> {
                    fun show(step: Int) {
                        val open = document.document.overlaps.open
                        if (open.isEmpty()) return
                        overlap = Math.floorMod(if (overlap < 0 && step < 0) 0 else overlap + step, open.size)
                        editor?.showOverlap(open[overlap].number)
                    }
                    ConflictsBar(
                        count = document.openOverlaps,
                        canUndo = document.canUndo,
                        canRedo = document.canRedo,
                        onUndo = {
                            interactions.start("undo")
                            editor?.undo()
                        },
                        onRedo = {
                            interactions.start("redo")
                            editor?.redo()
                        },
                        onPrevious = { show(-1) },
                        onNext = { show(1) },
                    ) {
                        // Close leaves the document open, as Back does, so that its overlaps stay to be settled.
                        BarMenu(
                            onSelectAll = { editor?.selectAll() },
                            onGoToStart = { editor?.goToStart() },
                            onGoToEnd = { editor?.goToEnd() },
                            onWordCount = ::countWords,
                            canCheckEdits = false,
                            onCheckEdits = {},
                            canRename = if (onRename != null) false else null,
                            onRename = {},
                            canSaveAs = false,
                            onSaveAs = {},
                            canReload = false,
                            onReload = {},
                            canClose = true,
                            onClose = onBack,
                        )
                    }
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
                    onOpenLine = {
                        interactions.start("open line")
                        editor?.openLine()
                    },
                    onSave = document::save,
                    onSelectAll = { editor?.selectAll() },
                    onGoToStart = { editor?.goToStart() },
                    onGoToEnd = { editor?.goToEnd() },
                    onSearch = ::openSearch,
                    onWordCount = ::countWords,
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
                    canSaveAs = document.canSaveAs,
                    onSaveAs = onSaveAs,
                    canReload = !document.isSaving && !reloading && !document.overlapsOpen,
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
 * being saved, or what became of it when a save failed or was cancelled; what the bar that asks about a change to the file is
 * asking about; what a merge brought in while conflicts are open, and that none are left once they are settled; whether the edits
 * were put back on a file changed since they were made; whether it has changed while the editor shows a copy of Rune's own; unsaved
 * edits; and its lines. Why a file in OneDrive stopped arriving before it was whole takes the whole line, after any notice, since
 * its lines are never counted to its end, and the reason needs the room on the phone; so do the bar's question and what a merge
 * brought in.
 */
internal fun editorStatus(document: OpenDocument): String {
    val notice = document.notice
    // While a reload opens the file, the text shown is the old version's, whose state no longer matters.
    if (document.isReloading) return "Opening… · ${linesStatus(document.lineCount, document.indexed)}"
    if (notice != null && document.noticeTakesLine) return notice
    if (notice == null) document.arrivalStopped?.let { return it }
    val save = document.saveState
    if (notice == null && save == SaveState.Conflict) return conflictMessage(document)
    if (notice == null && document.overlapsOpen && save !is SaveState.Failed && !document.isSaving) return mergedMessage(document)
    val state =
        notice ?: when {
            document.changedOnDisk -> "Changed ${document.file.changedWhere}; Rune has stopped reading it"
            save is SaveState.Saving || save is SaveState.Recreating -> "Saving…"
            save is SaveState.Failed -> save.message
            document.suspect -> "Edits put back on a changed file"
            document.fileChanged -> changedMessage(document)
            document.overlapsResolved -> "No conflicts left"
            document.dirty -> "Unsaved edits"
            else -> document.file.location
        }
    return "$state · ${linesStatus(document.lineCount, document.indexed)}"
}

/** That [document]'s file has changed since it was opened or last saved, and where: "Changed on disk since opened", or on OneDrive. */
internal fun changedMessage(document: OpenDocument): String = "Changed ${document.file.changedWhere} since opened"

/**
 * What the line under the name says while the bar asks about a change to [document]'s file: why Resolve is disabled, if it is
 * ([OpenDocument.cannotResolve]), as "Too many changes to merge" or "Changed on disk while Rune was still reading it"; or where it
 * has changed, with how many edits conflict with the changes if a reload found that, as "Changed on OneDrive since opened; 3 edits
 * conflict".
 */
internal fun conflictMessage(document: OpenDocument): String {
    val where = document.file.changedWhere
    return when (document.cannotResolve) {
        CannotResolve.TOO_MANY_CHANGES -> "Too many changes to merge"

        CannotResolve.STILL_READING -> "Changed $where while Rune was still reading it"

        CannotResolve.STOPPED_READING -> "Changed $where; Rune has stopped reading it"

        CannotResolve.VERSION_UNKNOWN -> "Changed $where; can't compare: the version opened is unknown"

        CannotResolve.NOT_YET_SAVED -> "Changed $where before this new file was first saved"

        CannotResolve.NO_EDITS -> "${changedMessage(document)}; no unsaved edits"

        else -> {
            val conflicting = document.conflictOverlaps
            if (conflicting != null && conflicting > 0) {
                "${changedMessage(document)}; ${countOf(conflicting, "edit")} ${if (conflicting == 1) "conflicts" else "conflict"}"
            } else {
                changedMessage(document)
            }
        }
    }
}

/**
 * What the line under the name says while [document] has conflicts to settle: how many of the new version's changes the merge
 * brought in, as "Merged 2 changes from OneDrive", or, if it brought in none, that the edits conflict with the changes.
 */
internal fun mergedMessage(document: OpenDocument): String {
    val from = document.file.changedWhere.replaceFirst("on ", "from ")
    val merged = document.mergedChanges
    return if (merged == 0) "Your edits conflict with the changes $from" else "Merged ${countOf(merged, "change")} $from"
}

/** [count] of [noun], in words a person would say, as "1 change" or "2 changes". */
private fun countOf(count: Int, noun: String): String = "${NumberFormat.getIntegerInstance().format(count)} $noun${if (count == 1) "" else "s"}"

/**
 * Whether Save is enabled: while the document has unsaved edits, or a save failed, and no save is in progress, unless the document
 * is of a file in OneDrive that stopped arriving before it was whole, which cannot be saved, or has overlaps still to settle.
 */
internal fun canSave(document: OpenDocument): Boolean {
    val save = document.saveState
    return !document.isSaving && (document.dirty || save is SaveState.Failed) && document.arrivalStopped == null && !document.overlapsOpen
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
 * Undo, Redo, Copy, Paste, Search, Save, Tab, Open line, and an overflow menu, as stamped icons. None of them takes focus, so tapping
 * one never closes the keyboard or ends what it is composing. A disabled button keeps its place. Search opens the search
 * bar. Tab types a tab, which Gboard has no key for, and Open line breaks the line after the cursor; they and Paste are
 * enabled while [canInsert] is. The menu holds Select all, Go to start, Go to end, Word count, Check edits for a document whose edits
 * were put back on a changed file, Rename unless [canRename] is null, as it is for a file not in OneDrive, Save as, Reload, and Close,
 * last; Rename, Save as, Reload, and Close are disabled while the document is saving or reloading.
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
    onOpenLine: () -> Unit,
    onSave: () -> Unit,
    onSelectAll: () -> Unit,
    onGoToStart: () -> Unit,
    onGoToEnd: () -> Unit,
    onSearch: () -> Unit = {},
    onWordCount: () -> Unit = {},
    canCheckEdits: Boolean = false,
    onCheckEdits: () -> Unit = {},
    canRename: Boolean? = null,
    onRename: () -> Unit = {},
    canSaveAs: Boolean = false,
    onSaveAs: () -> Unit = {},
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
        BarButton(Icons.Search, "Search", "search", enabled = true, onClick = onSearch)
        BarButton(Icons.Save, "Save", "save", canSave, onSave)
        BarButton(Icons.Tab, "Tab", "tab", enabled = canInsert, onClick = onTab)
        BarButton(Icons.OpenLine, "Open line", "open-line", enabled = canInsert, onClick = onOpenLine)
        BarMenu(
            onSelectAll,
            onGoToStart,
            onGoToEnd,
            onWordCount,
            canCheckEdits,
            onCheckEdits,
            canRename,
            onRename,
            canSaveAs,
            onSaveAs,
            canReload,
            onReload,
            canClose,
            onClose,
        )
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
    onWordCount: () -> Unit,
    canCheckEdits: Boolean,
    onCheckEdits: () -> Unit,
    canRename: Boolean?,
    onRename: () -> Unit,
    canSaveAs: Boolean,
    onSaveAs: () -> Unit,
    canReload: Boolean,
    onReload: () -> Unit,
    canClose: Boolean,
    onClose: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    // A popup that takes no focus gets no Back, which goes to the activity, so Back closes the menu here, as it closes Home's.
    BackHandler(enabled = open) { open = false }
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
            MenuItem("Word count", "menu-word-count") {
                open = false
                onWordCount()
            }
            // Only for a document whose edits were put back on a changed file.
            if (canCheckEdits) {
                MenuItem("Check edits", "menu-check-edits") {
                    open = false
                    onCheckEdits()
                }
            }
            // Only for a file in OneDrive, and disabled while saving or reloading, as Reload is.
            if (canRename != null) {
                MenuItem("Rename", "menu-rename", enabled = canRename) {
                    open = false
                    onRename()
                }
            }
            // Disabled while the text cannot be saved as a new file ([OpenDocument.canSaveAs]).
            MenuItem("Save as", "menu-save-as", enabled = canSaveAs) {
                open = false
                onSaveAs()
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
 * In place of the bar when saving or Reload found the file changed on disk or on OneDrive, which the line under the name says:
 * Cancel; Save as, which saves the edits as a new file, enabled while [canSaveAs], or in its place Reload, given [onReload], which
 * opens the new version and sets the edits aside; and Resolve, which shows where the edits conflict with the changes, to settle one
 * at a time, enabled while [canResolve]. A disabled button keeps its place, and the line under the name says why Resolve is.
 */
@Composable
internal fun ConflictBar(
    onCancel: () -> Unit,
    onResolve: () -> Unit,
    canResolve: Boolean,
    onSaveAs: () -> Unit,
    canSaveAs: Boolean,
    onReload: (() -> Unit)? = null,
) {
    Row(Modifier.fillMaxSize().padding(horizontal = 8.dp).testTag("conflict"), verticalAlignment = Alignment.CenterVertically) {
        BarTextButton("Cancel", onCancel, Modifier.focusProperties { canFocus = false }.testTag("cancel"))
        Box(Modifier.weight(1f))
        if (onReload != null) {
            BarTextButton("Reload", onReload, Modifier.focusProperties { canFocus = false }.testTag("reload"))
        } else {
            BarTextButton("Save as", onSaveAs, Modifier.focusProperties { canFocus = false }.testTag("conflict-save-as"), enabled = canSaveAs)
        }
        BarTextButton("Resolve", onResolve, Modifier.focusProperties { canFocus = false }.testTag("resolve"), enabled = canResolve)
    }
}

/**
 * In place of the bar while the document has conflicts to settle: Undo and Redo, previous, how many are left, as "2 conflicts left",
 * next, which show each conflict in turn, Save, disabled until none are left, as stamped icons, and the [menu]. None takes focus.
 */
@Composable
internal fun ConflictsBar(
    count: Int,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    menu: @Composable () -> Unit = {},
) {
    Row(Modifier.fillMaxSize().testTag("conflicts-bar"), verticalAlignment = Alignment.CenterVertically) {
        BarButton(Icons.Undo, "Undo", "undo", canUndo, onUndo)
        BarButton(Icons.Redo, "Redo", "redo", canRedo, onRedo)
        BarButton(Icons.Previous, "Previous conflict", "previous-conflict", enabled = count > 0, onClick = onPrevious)
        val left = "${countOf(count, "conflict")} left"
        Text(
            left,
            Modifier.weight(1f).testTag("conflicts-left"),
            style = barTextStyle(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        BarButton(Icons.Next, "Next conflict", "next-conflict", enabled = count > 0, onClick = onNext)
        BarButton(Icons.Save, "Save", "save", enabled = false, onClick = {})
        menu()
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

/** In place of the bar while another tab's file has taken more than a second to open: how long, and Cancel. */
@Composable
internal fun OpeningBar(waited: Long, onCancel: () -> Unit) {
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BarText("Opening… ${formatWait(waited)}", Modifier.weight(1f).testTag("opening"))
        BarTextButton("Cancel", onCancel, Modifier.padding(start = 8.dp).focusProperties { canFocus = false }.testTag("cancel-opening"))
    }
}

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
