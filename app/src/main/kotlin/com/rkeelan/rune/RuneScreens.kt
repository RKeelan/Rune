package com.rkeelan.rune

import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.ReportDrawn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.ListedDocument
import com.rkeelan.rune.documents.OneDriveFile
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.editor.EditorView
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.OneDriveAccount
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter

/**
 * Takes focus from the text, whose view is about to leave the screen, and hides the keyboard, through [host], a view that stays. A
 * focused view taken off the screen has Android give focus to the first view that can take it, which would be the next tab's text,
 * and the keyboard would stay up, or come back, for it. Focus cleared in touch mode goes nowhere, so the keyboard comes up again only
 * when the text is tapped.
 */
internal fun leaveText(host: View) {
    host.rootView.findFocus()?.clearFocus()
    host.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(host.windowToken, 0)
}

/** What the screens ask the activity to do beyond changing screens. */
class ScreenActions(
    /** Starts the system's file picker, for files on the phone and in other apps, as the picker's This phone does. */
    val openOnPhone: () -> Unit,
    /**
     * Starts the system's file picker in the folder on the phone whose document URI it is given, as a recent folder does, and as This
     * phone does for a file in that folder.
     */
    val openOnPhoneIn: (String) -> Unit = {},
    /** Starts the system's create-document picker, as This phone does in the picker that New shows. */
    val new: () -> Unit,
    /**
     * Starts the system's create-document picker in the folder on the phone whose document URI it is given, offering the name given
     * with the type its extension has, as New file on this phone does for a file in that folder.
     */
    val newOnPhoneIn: (String, String) -> Unit = { _, _ -> },
    /** Starts the system's create-document picker with the name given, as This phone does in the picker that Save as shows. */
    val saveAsOnPhone: (String) -> Unit = {},
    /**
     * Opens a file opened before, a recent file or a restored document, by its key, where the editor was when Rune last left it, and
     * shows it once its first page is in.
     */
    val reopen: (String) -> Unit,
    /**
     * Opens a restored document by its key, as tapping its tab does in the editor shown on [Screen], and shows its tab once its first
     * page is in, if that editor is still on top. Why it could not be opened goes to the function given.
     */
    val reopenTab: (String, Screen, (String) -> Unit) -> Unit = { key, _, _ -> reopen(key) },
    /** Makes the editor view. */
    val createEditor: (Context) -> EditorView,
    /** Called as the editor view leaves the screen. */
    val editorReleased: (EditorView) -> Unit = {},
    /** Opens Microsoft's sign-in page over the activity (see [OneDriveAccount.signIn]). */
    val signIn: () -> Unit = {},
    /** Asks Play for a newer version, and starts it or opens Rune's page in the Play Store (see [AppUpdates.checkNow]). */
    val checkForUpdates: () -> Unit = {},
)

/**
 * The screen [navigation] has on top. Back closes it, and never closes a document; in the picker, it goes up a level, and from the
 * editor it goes Home. The editor shows the open documents as tabs, in [Documents.tabs]' order, of which it shows one. Returning
 * to the foreground checks the open documents' files for changes made elsewhere, resumes those in OneDrive that stopped arriving,
 * and lists again the folder the picker shows, and going to the background writes the documents' journals to storage and closes
 * for good the document whose close Undo was offered for. Signing in resumes those that stopped arriving too.
 */
@Composable
fun RuneScreens(
    navigation: Navigation,
    documents: Documents,
    closing: Closing,
    picker: Picker,
    oneDrive: OneDriveAccount,
    preferences: Preferences,
    actions: ScreenActions,
) {
    val interactions = LocalInteractions.current
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        documents.checkForChanges()
        documents.resumeArrivals()
        picker.foreground()
    }
    LaunchedEffect(oneDrive) {
        snapshotFlow { oneDrive.signedIn }.drop(1).filter { it }.collect { documents.resumeArrivals() }
    }
    val activity = LocalActivity.current
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        documents.flushJournals()
        documents.rememberPositions()
        // Android may kill the process once Rune is out of view, which would bring the document back as restored. An activity
        // stopped only to be made again for a change of configuration, such as the theme, leaves the offer to the next one.
        if (activity?.isChangingConfigurations != true) {
            closing.finish()
            preferences.deletedSnippet?.let(preferences::expire)
        }
    }
    UndoOffers(documents, closing)
    SnippetUndoOffer(preferences)
    // So that the record of the tabs keeps the one the editor showed last.
    SideEffect { navigation.lastEditor?.let { documents.shown = it } }
    // Outside the editor's screen, which is made afresh for each tab, so that the tabs keep their scroll as the shown one changes.
    val tabStrip = rememberLazyListState()
    // Why the tab last tapped could not be opened, or that its open was cancelled, which the editor says until another tab shows.
    var tabNotice: Pair<String, String>? by remember { mutableStateOf(null) }
    val host = LocalView.current
    BackHandler(enabled = navigation.canGoBack) {
        val top = navigation.current
        when {
            top.inPicker -> picker.back(top)

            else -> {
                if (top is Screen.Editor || top is Screen.Snippet) leaveText(host)
                navigation.back()
            }
        }
    }
    when (val screen = navigation.current) {
        Screen.Home -> {
            ReportDrawn()
            HomeRoute(
                documents,
                closing,
                preferences,
                onOpenDocument = { document: OpenDocument ->
                    interactions.start("show-document")
                    navigation.showEditor(Screen.Editor(document.key), from = screen)
                },
                onReopen = actions.reopen,
                onOpenFolder = { folder ->
                    val chain = folder.chain
                    val uri = folder.uri
                    when {
                        chain != null -> picker.openAt(chain)
                        uri != null -> actions.openOnPhoneIn(uri)
                    }
                },
                onOpen = picker::open,
                onNew = picker::new,
                onTabs = {
                    // The tab the editor showed last, if it is still open, or else the first; one not yet opened again opens.
                    val tabs = documents.tabs
                    val last = navigation.lastEditor ?: documents.shown
                    val tab = tabs.firstOrNull { it.key == last } ?: tabs.firstOrNull()
                    when (tab) {
                        null -> Unit
                        is OpenDocument -> navigation.showEditor(Screen.Editor(tab.key), from = screen)
                        else -> actions.reopen(tab.key)
                    }
                },
                onSettings = { navigation.open(Screen.Settings, from = screen) },
            )
        }

        is Screen.Editor -> {
            val document = documents.find(screen.key)
            if (document == null) {
                // A document that is no longer open, as after the system restarted the process: Home shows instead.
                SideEffect { navigation.closeEditorsExcept { documents.find(it) != null } }
            } else {
                /** Shows [tab], opening it first if it is a restored document. */
                fun select(tab: ListedDocument) {
                    if (navigation.current != screen || tab.key == screen.key) return
                    if (tab is OpenDocument) {
                        tabNotice = null
                        leaveText(host)
                        navigation.showEditor(Screen.Editor(tab.key), from = screen)
                    } else {
                        tabNotice = null
                        actions.reopenTab(tab.key, screen) { why -> tabNotice = screen.key to why }
                    }
                }

                /**
                 * Closes [tab]: one shown gives way, in the same frame, to the next tab to its right, or else to its left, that is open,
                 * or to Home if none is, so that the editor is never composed for a document no longer listed. Two taps that queue
                 * behind a slow frame close it once, and a save or a reload begun since refuses it. A restored tab whose file is being
                 * opened stops being opened first, so that the open, finishing, does not bring it back.
                 */
                fun close(tab: ListedDocument) {
                    if (navigation.current != screen || tab.isSaving || tab.isReloading || tab !in documents.tabs) return
                    if (tab.key in documents.openingKeys) documents.cancelOpening(tab.key)
                    if (tab.key == screen.key) {
                        leaveText(host)
                        val tabs = documents.tabs.toList()
                        val at = tabs.indexOf(tab)
                        val next = (tabs.drop(at + 1) + tabs.take(at).asReversed()).firstOrNull { it is OpenDocument }
                        if (next != null) navigation.showEditor(Screen.Editor(next.key), from = screen) else navigation.keepBottom(1)
                        tabNotice = null
                    }
                    closing.close(tab)
                }
                // A file opened from the editor, as a restored tab is, or one chosen in the system's picker shown over it.
                val opening = waitedFor(documents.openingSince)
                // Keyed by the document, so that each has a view of its own.
                key(screen.key) {
                    EditorScreen(
                        document,
                        lineNumbers = preferences.lineNumbers,
                        snippets = preferences.snippets,
                        searchSettings = preferences,
                        createEditor = actions.createEditor,
                        onReleased = actions.editorReleased,
                        onBack = {
                            leaveText(host)
                            navigation.back(from = screen)
                        },
                        onClose = { close(document) },
                        onSaveAs = { picker.saveAs(screen, document) },
                        onReload = { at -> documents.reload(document, at) },
                        onReloadSettingAside = { at -> documents.reloadSettingAside(document, at) },
                        onResolve = { at -> documents.resolve(document, at) },
                        onCancelReload = { documents.cancelReload(document) },
                        onRename = (document.file as? OneDriveFile)?.let { file ->
                            { name, done ->
                                val folderName = Renamer.folderNameOf(document.location)
                                picker.renamer.rename(file.ref, document.name, folderName, listing = null, name, Cancellation(), done)
                            }
                        },
                        onSaveIn = if (document.file is OneDriveFile) ({ name, done -> picker.recreator.saveIn(document, name, done) }) else null,
                        saveInFolder = { picker.recreator.folderOf(document)?.name },
                        tabs = {
                            TabStrip(
                                documents.tabs,
                                screen.key,
                                documents.openingKeys,
                                tabStrip,
                                onSelect = ::select,
                                onClose = ::close,
                                onPlus = { picker.openBeside(screen, document) },
                            )
                        },
                        opening = opening,
                        onCancelOpening = {
                            documents.cancelOpening()
                            tabNotice = screen.key to documents.error.orEmpty()
                        },
                        notice = tabNotice?.takeIf { it.first == screen.key }?.second,
                        snackbar = closing.message,
                        onUndo = {
                            // A document brought back shows, as the tab closed was.
                            val undone = closing.undo()
                            if (undone is OpenDocument && navigation.current == screen && undone.key != screen.key) {
                                leaveText(host)
                                navigation.showEditor(Screen.Editor(undone.key), from = screen)
                            }
                        },
                    )
                }
            }
        }

        Screen.Settings ->
            SettingsScreen(
                oneDrive,
                preferences,
                onSignIn = actions.signIn,
                onCheckForUpdates = actions.checkForUpdates,
                onBack = { navigation.back(from = screen) },
                onSnippets = { navigation.open(Screen.Snippets, from = screen) },
            )

        Screen.Snippets ->
            SnippetsScreen(
                preferences.snippets,
                onOpen = { index -> navigation.open(Screen.Snippet(index), from = screen) },
                onBack = { navigation.back(from = screen) },
                snackbar = preferences.deletedSnippet?.message,
                onUndo = preferences::undoDeleteSnippet,
            )

        // Keyed by the snippet, so that each edit starts from the snippet as it is kept.
        is Screen.Snippet -> key(screen) {
            SnippetScreen(
                screen.index,
                preferences,
                recentTypes = documents.recents.files.map { Snippet.fileType(it.name) }.filter { it.isNotEmpty() },
                onDone = {
                    leaveText(host)
                    navigation.back(from = screen)
                },
            )
        }

        Screen.Picker -> PickerScreen(
            picker,
            oneDrive,
            onOneDrive = { picker.enter(screen, FolderStep.ROOT) },
            onPhone = {
                picker.stop()
                val savingAs = picker.savingAs
                when {
                    savingAs != null -> actions.saveAsOnPhone(savingAs.proposed)
                    picker.forNew -> actions.new()
                    else -> picker.phoneStart?.let { actions.openOnPhoneIn(it.folder.uri) } ?: actions.openOnPhone()
                }
            },
            onNewOnPhone = {
                picker.stop()
                picker.phoneStart?.let { actions.newOnPhoneIn(it.folder.uri, it.newName) } ?: actions.new()
            },
            onBack = { picker.back(screen) },
            onClose = { picker.close(screen) },
        )

        // Keyed by the folder, so that each has its own list's scroll position.
        is Screen.Folder -> key(screen) {
            FolderScreen(
                screen,
                picker,
                oneDrive,
                onFolder = { picker.enter(screen, it) },
                onFile = { picker.tapFile(screen, it) },
                onSignIn = actions.signIn,
                onBack = { picker.back(screen) },
                onClose = { picker.close(screen) },
            )
        }
    }
}
