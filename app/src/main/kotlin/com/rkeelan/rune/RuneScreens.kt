package com.rkeelan.rune

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.ReportDrawn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OneDriveFile
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.editor.EditorView
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.OneDriveAccount
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter

/** What the screens ask the activity to do beyond changing screens. */
class ScreenActions(
    /** Starts the system's file picker, for files on the phone and in other apps, as the picker's This phone does. */
    val openOnPhone: () -> Unit,
    /** Starts the system's file picker in the folder on the phone whose document URI it is given, as a recent folder does. */
    val openOnPhoneIn: (String) -> Unit = {},
    /** Starts the system's create-document picker, as This phone does in the picker that New shows. */
    val new: () -> Unit,
    /** Starts the system's create-document picker with the name given, as This phone does in the picker that Save as shows. */
    val saveAsOnPhone: (String) -> Unit = {},
    /** Opens a file opened before, a recent file or a restored document, by its key, and shows it once its first page is in. */
    val reopen: (String) -> Unit,
    /** Makes the editor view. */
    val createEditor: (Context) -> EditorView,
    /** Called as the editor view leaves the screen. */
    val editorReleased: (EditorView) -> Unit = {},
    /** Opens Microsoft's sign-in page over the activity (see [OneDriveAccount.signIn]). */
    val signIn: () -> Unit = {},
)

/**
 * The screen [navigation] has on top. Back closes it, and never closes a document; in the picker, it goes up a level. Returning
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
        // Android may kill the process once Rune is out of view, which would bring the document back as restored. An activity
        // stopped only to be made again for a change of configuration, such as the theme, leaves the offer to the next one.
        if (activity?.isChangingConfigurations != true) closing.finish()
    }
    BackHandler(enabled = navigation.canGoBack) {
        val top = navigation.current
        if (top.inPicker) picker.back(top) else navigation.back()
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
                    navigation.open(Screen.Editor(document.key), from = screen)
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
                onSettings = { navigation.open(Screen.Settings, from = screen) },
            )
        }

        is Screen.Editor -> {
            val document = documents.find(screen.key)
            if (document == null) {
                // A document that is no longer open, as after the system restarted the process: Home shows instead.
                SideEffect { navigation.closeEditorsExcept { documents.find(it) != null } }
            } else {
                // Keyed by the document, so that each has a view of its own.
                key(screen.key) {
                    EditorScreen(
                        document,
                        lineNumbers = preferences.lineNumbers,
                        createEditor = actions.createEditor,
                        onReleased = actions.editorReleased,
                        onBack = { navigation.back(from = screen) },
                        onClose = {
                            // Home first, so that the editor is never composed for a document no longer listed. Two taps that
                            // queue behind a slow frame close it once, and a save begun since the menu was drawn refuses it.
                            if (navigation.current == screen && !document.isSaving && !document.isReloading) {
                                navigation.keepBottom(1)
                                closing.close(document)
                            }
                        },
                        onNew = { picker.new(from = screen) },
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
                    )
                }
            }
        }

        Screen.Settings -> SettingsScreen(oneDrive, preferences, onSignIn = actions.signIn, onBack = { navigation.back(from = screen) })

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
                    else -> actions.openOnPhone()
                }
            },
            onBack = { picker.back(screen) },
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
            )
        }
    }
}
