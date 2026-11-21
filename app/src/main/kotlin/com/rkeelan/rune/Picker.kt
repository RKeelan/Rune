package com.rkeelan.rune

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.GraphItem
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.documents.DocumentFile
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OneDriveFile
import com.rkeelan.rune.documents.OpenAt
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.PhoneFolder
import com.rkeelan.rune.documents.SafFile
import com.rkeelan.rune.documents.formatWait
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.ListedItem
import com.rkeelan.rune.onedrive.Listing
import com.rkeelan.rune.onedrive.OneDriveAccount

/**
 * What Rune's file picker is doing, over the screens [navigation] holds: Open shows its top level, OneDrive and This phone, and
 * each folder in OneDrive is a [Screen.Folder] of its own, so that Back goes up a level. It lists folders through the sign-in
 * [account] gives, which follows the dev flavour's debug receiver when it points the sign-in elsewhere.
 *
 * A folder whose listing is kept (see [com.rkeelan.rune.onedrive.KeptListings]) appears at once, and is listed again in the
 * background when entered and when Rune returns to the foreground. One whose listing is not kept appears once it has been listed,
 * and meanwhile [waiting] says which it is, with a Cancel. Entering a folder remembers it as the last one entered, where Open
 * starts, with the folders on the way to it behind it, each listed when Back reaches it if its listing is not kept.
 *
 * A file tapped in a folder opens with [opener], and its editor appears in the picker's place, over the screen it was shown over,
 * once its first page has been read; meanwhile [waiting] says which it is, as for a folder.
 *
 * Each folder can also make a new, empty file, named in a field in place of its bar ([naming]), which opens once made, as a tapped
 * file does. New, on Home or in an editor's menu, shows the picker for that ([new]): at the last folder entered, with the field
 * open. The same field renames a file long pressed in the folder ([startRenaming]), through [renamer], and names a new, empty folder
 * ([startNamingFolder]), which is entered once made.
 *
 * Save as, in an editor's menu, shows the picker to save its document as a new file ([saveAs]): at the folder its file is in, with
 * the field open and filled with a name of the device's, and Save; or, for a file not in OneDrive, at the top level, titled Save
 * as, where This phone hands the name to the system's create-document picker ([saveToFile]). Tapping a file fills the field with
 * its name. Once saved, the document's editor shows in the picker's place, under the new file's name.
 *
 * Its state is read and changed on the main thread.
 */
@Stable
class Picker(private val navigation: Navigation, private val opener: FileOpener, private val account: () -> OneDriveAccount) {
    /**
     * A folder being listed, or a file being opened, made, renamed, or saved, before it is shown: [name] and [key] are the folder's or the
     * file's, [from] was on top when it was tapped, [since] is a [SystemClock.elapsedRealtime], and [cancel] stops waiting for it.
     * A file being made ([Act.CREATE]) has no key yet, and no row to shade.
     */
    class Waiting(val name: String, val key: String, val from: Screen, val since: Long, val act: Act = Act.OPEN, val cancel: () -> Unit)

    /** What the picker waits for, as the screens say it: "Opening Log.md… 3 s". */
    enum class Act(val doing: String) {
        OPEN("Opening"),
        CREATE("Creating"),
        RENAME("Renaming"),
        SAVE("Saving"),
    }

    /**
     * A document being saved as a new file: its [key] when Save as was chosen, the name of its file, [original], and the name the
     * field offers, [proposed].
     */
    data class SavingAs(val key: String, val original: String, val proposed: String) : java.io.Serializable

    /**
     * Where the top level's This phone and New file on this phone start Android's pickers, for a file on the phone that + was
     * tapped over: its [folder], and the name New file on this phone offers there, [newName], "Untitled" with the file's extension.
     */
    data class PhoneStart(val folder: PhoneFolder, val newName: String) : java.io.Serializable

    /** What the picker opens a file in OneDrive with: [documents], and the file each listed item is, given the way to its folder. */
    class FileOpener(val documents: Documents, val fileOf: (ListedItem, List<FolderStep>) -> DocumentFile)

    /** What the picker waits for, if anything: a folder being listed before it is shown, or a file being opened, made, renamed, or saved. */
    var waiting: Waiting? by mutableStateOf(null)
        private set

    /** What a folder's last listing in the background came to, while it is not a success. */
    enum class Refresh { LISTING, OFFLINE, FAILED }

    // By folder key.
    private val refreshes = mutableStateMapOf<String, Refresh>()

    // What the line under a screen's title says in place of its usual line, until the picker moves.
    private var message: Pair<Screen, String>? by mutableStateOf(null)

    // The sign-in, and the generation of its kept listings, that refreshes and waiting belong to.
    private var seen: OneDriveAccount? = null
    private var seenGeneration = 0

    // Counts the times the picker has been asked to show, so that an Open still finding its folder knows if it has been overtaken.
    private var shows = 0

    /** Whether the picker was shown by New, so that its top level is titled New file and This phone makes a file. */
    var forNew: Boolean by mutableStateOf(false)
        private set

    /**
     * Where the top level's This phone and New file on this phone start Android's pickers: beside the file shown when + was tapped
     * over a file in the phone's storage ([openBeside]), or null, when Android's pickers start where they last were. Kept as the
     * activity is made again.
     */
    var phoneStart: PhoneStart? by mutableStateOf(null)
        private set

    /** The folder whose bar holds the field that names a new file, or renames [renaming], if any. */
    var naming: Screen.Folder? by mutableStateOf(null)
        private set

    /** The file the field in [naming]'s bar renames, or null for a field that names a new file or folder. */
    var renaming: ListedItem? by mutableStateOf(null)
        private set

    /** Whether the field in [naming]'s bar names a new folder, rather than a file. */
    var namingFolder: Boolean by mutableStateOf(false)
        private set

    /** The document the picker saves as a new file, while it is shown for that ([saveAs]). Kept as the activity is made again. */
    var savingAs: SavingAs? by mutableStateOf(null)
        private set

    /**
     * Takes up [saved], the document the picker was saving as a new file when the activity was last made, if it is still open. One
     * that is not, as after Android killed the process, leaves the picker as Open shows it, and a file the system's
     * create-document picker then makes opens as New's does ([saveToFile]).
     */
    fun restore(saved: SavingAs?, start: PhoneStart? = null) {
        savingAs = saved?.takeIf { opener.documents.find(it.key) != null }
        phoneStart = start
    }

    /** The document [savingAs] names, if it is still open; if it is not, the picker stops saving as a new file. */
    private fun savingDocument(): OpenDocument? {
        val saving = savingAs ?: return null
        return opener.documents.find(saving.key) ?: run {
            savingAs = null
            naming = null
            namingFolder = false
            null
        }
    }

    /**
     * What the field that names a file holds when it opens, while the picker saves a document as a new file, and how many times it
     * has been filled, as tapping a file fills it, which starts it afresh.
     */
    var field: Pair<String, Int> by mutableStateOf("" to 0)
        private set

    /** Renames files in OneDrive, here and in the editor. */
    val renamer = Renamer(opener.documents, account)

    /** Saves a document whose file has been deleted from OneDrive in the folder the file was in, for the editor. */
    val recreator = Recreator(opener.documents, account)

    /** Saves a document as a new file, for Save as. */
    private val saver = SaveAs(opener.documents, account, opener.fileOf, Handler(Looper.getMainLooper()))

    /** What the line under [screen]'s title says in place of its usual line, if anything. */
    fun messageFor(screen: Screen): String? = message?.takeIf { it.first == screen }?.second

    /** What the last listing of [folder] in the background came to, unless it succeeded. */
    fun refreshOf(folder: FolderStep): Refresh? = refreshes[folder.key]

    /**
     * Shows the picker over [from], Home or an editor, if it is still on top: at the last folder entered, with the folders on the way
     * to it behind it, or else at its top level. A file opened from it opens as a tab of the editor.
     */
    fun open(from: Screen = Screen.Home) = show(from, forNew = false)

    /**
     * Shows the picker over [from], an editor, if it is still on top, where [document]'s file is, as the + after the editor's tabs
     * does. A file in OneDrive has it shown at the folder the file is in, found as [saveAs] finds it, with the folders on the way to
     * it behind it; it becomes the last folder entered. A file in the phone's storage has it shown at its top level, with This phone
     * and New file on this phone starting Android's pickers in the file's folder ([phoneStart]). Any other file, or one in OneDrive
     * whose folder cannot be found that way, has it shown as [open] shows it. Should [from] be covered, or the picker be shown
     * otherwise, while the folder is being found, nothing is shown.
     */
    fun openBeside(from: Screen, document: OpenDocument) {
        val onPhone = (document.file as? SafFile)?.let { SafFile.folderOf(it.uri) }
        if (onPhone != null) {
            if (navigation.current != from) return
            current()
            stop()
            shows++
            forNew = false
            savingAs = null
            val extension = document.name.substringAfterLast('.', "")
            phoneStart = PhoneStart(onPhone, if (extension.isEmpty()) "Untitled" else "Untitled.$extension")
            navigation.open(listOf(Screen.Picker), from)
            return
        }
        val file = document.file as? OneDriveFile ?: return open(from)
        if (navigation.current != from) return
        val account = current()
        stop()
        val ticket = ++shows
        account.kept.whenLoaded {
            account.kept.load(account.kept.last.orEmpty()) {
                if (shows != ticket || navigation.current != from) return@load
                show(from, forNew = false, at = chainOf(account, file, document.location))
            }
        }
    }

    /**
     * Shows the picker over [from], Home or an editor, if it is still on top, to make a new file: at the last folder entered, as
     * [open] does, with the field that names it open if Rune is signed in, or else at its top level, titled New file. The file made
     * opens as a tab of the editor.
     */
    fun new(from: Screen = Screen.Home) = show(from, forNew = true)

    /**
     * Shows the picker over Home, which is on top, at the folder at the end of [chain], a recent folder, with the folders on the way to
     * it behind it, so that Back goes up from it. It becomes the last folder entered.
     */
    fun openAt(chain: List<FolderStep>) = show(Screen.Home, forNew = false, at = chain)

    /**
     * Shows the picker over [from], an editor, if it is still on top, to save [document] as a new file, with the field filled with
     * its name and the first word of the device's [model], as "Log-Pixel.md". A file in OneDrive has it shown at the folder the file
     * is in, as the recent files or the folders the picker has listed give the way there (see [chainOf]), with the field open if Rune is signed in. Any other file, or
     * one whose folder cannot be found that way, has it shown at the top level.
     */
    fun saveAs(from: Screen, document: OpenDocument, model: String? = Build.MODEL) {
        if (!document.canSaveAs || navigation.current != from) return
        val account = current()
        stop()
        shows++
        forNew = false
        val proposed = SaveAs.proposedName(document.name, model)
        savingAs = SavingAs(document.key, document.name, proposed)
        phoneStart = null
        field = proposed to field.second + 1
        val file = document.file as? OneDriveFile
        if (file == null) {
            navigation.open(listOf(Screen.Picker), from)
            return
        }
        account.kept.whenLoaded {
            val last = account.kept.last.orEmpty()
            account.kept.load(last) {
                val chain = chainOf(account, file, document.location)
                if (chain == null) {
                    navigation.open(listOf(Screen.Picker), from)
                    return@load
                }
                account.kept.load(chain) {
                    val folders = chain.indices.map { Screen.Folder(chain.subList(0, it + 1).toList()) }
                    navigation.open(listOf(Screen.Picker) + folders, from)
                    val top = (navigation.current as? Screen.Folder)?.takeIf { it in folders } ?: return@load
                    refresh(top)
                    if (account.signedIn) naming = top
                }
            }
        }
    }

    /**
     * The way from the root to the folder [file] is in, whose way there it shows as [location]: as the recent files know it, from
     * the picker or a recent folder (see [Recents.chainOf]); on the way to the last folder entered; as the listings read give it; or,
     * while [location] is current, the root and the folder for a folder in the root. Null if none of these finds it.
     */
    private fun chainOf(account: OneDriveAccount, file: OneDriveFile, location: String): List<FolderStep>? {
        opener.documents.recents.chainOf(file)?.let { return it }
        val parent = file.parent ?: return null
        val last = account.kept.last.orEmpty()
        val at = last.indexOfFirst { it.key == parent.key }
        if (at >= 0) return last.subList(0, at + 1).toList()
        account.kept.chainTo(parent.key)?.let { return it }
        if (!file.locationIsCurrent) return null
        if (location == FolderStep.ROOT.name) return listOf(FolderStep.ROOT)
        val names = location.split(" › ")
        return if (names.size == 2 && names[0] == FolderStep.ROOT.name) listOf(FolderStep.ROOT, FolderStep(names[1], parent.driveId, parent.itemId)) else null
    }

    /** Shows the picker over [from] at [at], or else at the last folder entered, as [open] and [new] do. */
    private fun show(from: Screen, forNew: Boolean, at: List<FolderStep>? = null) {
        val account = current()
        stop()
        shows++
        this.forNew = forNew
        savingAs = null
        phoneStart = null
        account.kept.whenLoaded {
            val chain = at ?: account.kept.last.orEmpty()
            // Read from storage first, so that the folder on top appears with its listing, and those behind it have theirs for Back.
            account.kept.load(chain) {
                val folders = chain.indices.map { Screen.Folder(chain.subList(0, it + 1).toList()) }
                navigation.open(listOf(Screen.Picker) + folders, from)
                val top = (navigation.current as? Screen.Folder)?.takeIf { it in folders } ?: return@load
                if (at != null) account.kept.remember(chain)
                refresh(top)
                if (forNew && account.signedIn) naming = top
            }
        }
    }

    /**
     * Enters [folder] from [from], the screen on top: at once if its listing is kept, or if Rune is not signed in, when it asks to
     * sign in; otherwise once it has been listed.
     */
    fun enter(from: Screen, folder: FolderStep) {
        val account = current()
        stop()
        val screen = Screen.Folder((from as? Screen.Folder)?.chain.orEmpty() + folder)
        account.kept.load(listOf(folder)) {
            if (navigation.current != from) return@load
            when {
                !account.signedIn -> show(screen, from, refresh = false)

                account.kept[folder] != null -> show(screen, from, refresh = true)

                else -> {
                    val cancellation = Cancellation()
                    val waiting = Waiting(folder.name, folder.key, from, SystemClock.elapsedRealtime(), cancel = cancellation::cancel)
                    this.waiting = waiting
                    list(account, folder, cancellation) { result ->
                        if (this.waiting !== waiting) return@list
                        this.waiting = null
                        when (result) {
                            is GraphResult.Success -> show(screen, from, refresh = false)

                            GraphResult.NotFound -> gone(account, screen.chain)

                            is GraphResult.Failed -> message = from to (if (result.offline) cannotListOffline(folder) else cannotList(folder))

                            // Without a sign-in, the screens ask for one; and Cancel has said what it stopped.
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    /**
     * Opens [item], a file tapped in [screen], and once its first page has been read, shows it as a tab of the editor in the picker's
     * place, so that Back goes Home. A file that cannot be opened says why under the title, and its folder is listed again, in case it
     * is gone.
     */
    fun tapFile(screen: Screen.Folder, item: ListedItem) {
        current()
        if (savingDocument() != null) {
            // Fills the field with the file's name, to name the new file after it.
            if (waiting != null || navigation.current != screen) return
            message = null
            renaming = null
            namingFolder = false
            naming = screen
            field = item.name to field.second + 1
            return
        }
        stop()
        openFile(screen, item)
    }

    /** Opens [item], a file in [screen]'s folder, as [tapFile] does. */
    private fun openFile(screen: Screen.Folder, item: ListedItem) {
        val file = opener.fileOf(item, screen.chain)
        val documents = opener.documents
        val waiting = Waiting(item.name, file.key, screen, SystemClock.elapsedRealtime()) { documents.cancelOpening(file.key) }
        this.waiting = waiting
        val opens =
            documents.open(file, OpenAt.Remembered, onFailed = { why ->
                if (this.waiting !== waiting) return@open
                this.waiting = null
                if (navigation.current == screen) message = screen to why
                refresh(screen)
            }) { document ->
                if (this.waiting !== waiting) return@open
                this.waiting = null
                if (navigation.current == screen) navigation.showOverPicker(Screen.Editor(document.key))
            }
        // Being opened already, from Home, which says how long it is taking.
        if (!opens && this.waiting === waiting) this.waiting = null
    }

    /** Puts the field that names a new file in [screen]'s bar, in place of New file here, or Save here. */
    fun startNaming(screen: Screen.Folder) {
        if (navigation.current != screen) return
        message = null
        naming = screen
        renaming = null
        namingFolder = false
        savingAs?.let { field = it.proposed to field.second + 1 }
    }

    /** Puts the field that names a new folder in [screen]'s bar, in place of New folder. */
    fun startNamingFolder(screen: Screen.Folder) {
        if (navigation.current != screen) return
        message = null
        naming = screen
        renaming = null
        namingFolder = true
    }

    /**
     * Saves the document [savingAs] names as a file called [name] in [screen]'s folder (see [SaveAs.toOneDrive]), and once it has
     * moved to the new file, shows its editor in the picker's place. A name refused, or a save that fails, says why under the title,
     * and the field stays.
     */
    fun saveHere(screen: Screen.Folder, name: String) {
        val account = current()
        if (naming != screen || namingFolder || navigation.current != screen || waiting != null) return
        val document = savingDocument() ?: return
        message = null
        val cancellation = Cancellation()
        val waiting = Waiting(name.trim(), "", screen, SystemClock.elapsedRealtime(), Act.SAVE, cancellation::cancel)
        this.waiting = waiting
        saver.toOneDrive(document, screen.chain, name, cancellation) { outcome -> saved(screen, waiting, outcome) { gone(account, screen.chain) } }
    }

    /**
     * Saves the document [savingAs] names as [file], which the system's create-document picker has just made, as This phone in the
     * picker that Save as shows asks, and returns whether the picker was saving a document as a new file.
     */
    fun saveToFile(file: DocumentFile): Boolean {
        val document = savingDocument() ?: return false
        val screen = navigation.current
        message = null
        val waiting = Waiting(file.name, "", screen, SystemClock.elapsedRealtime(), Act.SAVE) {}
        this.waiting = waiting
        saver.toFile(document, file) { outcome -> saved(screen, waiting, outcome) {} }
        return true
    }

    /** What saving as a new file from [screen], which [waiting] waited for, came to; [gone] forgets a folder no longer in OneDrive. */
    private fun saved(screen: Screen, waiting: Waiting, outcome: SaveAs.Outcome, gone: () -> Unit) {
        if (outcome is SaveAs.Outcome.Saving) {
            // The document has moved, whether or not Cancel stopped waiting, so its editor shows under the new file's name.
            if (this.waiting === waiting) this.waiting = null
            savingAs = null
            naming = null
            message = null
            (screen as? Screen.Folder)?.let(::refresh)
            if (navigation.current.inPicker) navigation.closePicker()
            return
        }
        if (this.waiting !== waiting) return
        this.waiting = null
        when (outcome) {
            is SaveAs.Outcome.Refused -> message = screen to outcome.message
            SaveAs.Outcome.FolderGone -> gone()
            else -> Unit
        }
    }

    /**
     * Whether [item], a file listed in a folder, can be renamed: with a sign-in, while its document, if it is open, is neither
     * saving, reloading, nor holding only part of the file (see [OpenDocument.isPartial]), and while the picker waits for nothing.
     */
    fun canRename(item: ListedItem): Boolean {
        val document = opener.documents.find(item.key)
        return current().signedIn && waiting == null && document?.isSaving != true && document?.isReloading != true && document?.isPartial != true
    }

    /** Puts the field that renames [item], a file in [screen]'s folder, in [screen]'s bar, as a long press on it asks. */
    fun startRenaming(screen: Screen.Folder, item: ListedItem) {
        if (navigation.current != screen || item.isFolder || !canRename(item)) return
        message = null
        naming = screen
        renaming = item
        namingFolder = false
    }

    /**
     * Renames the file the field in [screen]'s bar renames to [name] (see [Renamer]), and closes the field once it is renamed. A
     * name refused, or a rename that fails, says why under the title, and the field stays. A file no longer in OneDrive has its
     * folder listed again. A rename that was made closes the field even if Cancel had stopped waiting for it, since the file has
     * been renamed.
     */
    fun rename(screen: Screen.Folder, name: String) {
        val account = current()
        val item = renaming
        if (item == null || naming != screen || navigation.current != screen || waiting != null) return
        if (!canRename(item)) return
        message = null
        val cancellation = Cancellation()
        val waiting = Waiting(item.name, item.key, screen, SystemClock.elapsedRealtime(), Act.RENAME, cancellation::cancel)
        this.waiting = waiting
        val ref = ItemRef(item.driveId, item.itemId)
        renamer.rename(ref, item.name, screen.folder.name, account.kept[screen.folder], name, cancellation) done@{ outcome ->
            if (outcome == Renamer.Outcome.Renamed) {
                if (this.waiting === waiting) this.waiting = null
                if (renaming?.key == item.key) {
                    naming = null
                    renaming = null
                }
                if (message?.first == screen) message = null
                return@done
            }
            if (this.waiting !== waiting) return@done
            this.waiting = null
            when (outcome) {
                Renamer.Outcome.Renamed -> Unit

                is Renamer.Outcome.Refused -> {
                    message = screen to outcome.message
                    if (outcome.message == Renamer.gone(item.name)) refresh(screen)
                }

                // Cancel has said what it stopped.
                Renamer.Outcome.Cancelled -> Unit
            }
        }
    }

    /** Clears what the line under [screen]'s title says, as editing the name it was about does. */
    fun clearMessage(screen: Screen) {
        if (message?.first == screen) message = null
    }

    /**
     * Makes an empty file called [name] in [screen]'s folder, and opens it as a tapped file opens. A name that is empty, holds a
     * character OneDrive refuses, or is already in the folder says so under the title, and the field stays for another. The folder
     * is listed again first, and the file made only if that listing lacks the name, so that a file of that name is never replaced
     * even if Graph overlooked the `conflictBehavior=fail` that [OneDriveAccount.create] sends; Graph's own 409 says the same.
     */
    fun create(screen: Screen.Folder, name: String) {
        val account = current()
        if (naming != screen || renaming != null || namingFolder || navigation.current != screen || waiting != null) return
        val wanted = name.trim()
        val folder = screen.folder
        refusal(account, folder, wanted, NO_NAME)?.let {
            message = screen to it
            return
        }
        message = null
        val cancellation = Cancellation()
        val waiting = Waiting(wanted, "", screen, SystemClock.elapsedRealtime(), Act.CREATE, cancellation::cancel)
        this.waiting = waiting
        fun failed(result: GraphResult<*>) = createFailed(account, screen, wanted, result)
        list(account, folder, cancellation) { listed ->
            if (this.waiting !== waiting) return@list
            if (listed !is GraphResult.Success) return@list failed(listed)
            if (listed.value.any { it.name.equals(wanted, ignoreCase = true) }) return@list failed(GraphResult.Conflict(NAME_TAKEN))
            account.create(folder, wanted, cancellation) { created ->
                if (this.waiting !== waiting) return@create
                if (created !is GraphResult.Success) return@create failed(created)
                this.waiting = null
                naming = null
                // So that the folder's listing holds the file, for when the picker shows it again.
                refresh(screen)
                val item = created.value
                openFile(
                    screen,
                    ListedItem(item.name, item.ref.driveId, item.ref.itemId, isFolder = false, item.stamp.size ?: 0, item.stamp.lastModified),
                )
            }
        }
    }

    /**
     * Makes an empty folder called [name] in [screen]'s folder, and enters it, with the field that names a new file open there if the
     * picker was shown by New or for Save as. A name is refused as [create] refuses one, and the folder is listed again first, as
     * [create] lists it, so that only a name it lacks is sent. A creation whose answer was lost may have been made all the same (see
     * [OneDriveAccount.createFolder]); one that Cancel stopped is not entered, but the folder is listed again so that it shows there
     * if it was made.
     */
    fun createFolder(screen: Screen.Folder, name: String) {
        val account = current()
        if (naming != screen || !namingFolder || navigation.current != screen || waiting != null) return
        val wanted = name.trim()
        val folder = screen.folder
        refusal(account, folder, wanted, NO_FOLDER_NAME)?.let {
            message = screen to it
            return
        }
        message = null
        val cancellation = Cancellation()
        val waiting = Waiting(wanted, "", screen, SystemClock.elapsedRealtime(), Act.CREATE, cancellation::cancel)
        this.waiting = waiting
        fun failed(result: GraphResult<*>) = createFailed(account, screen, wanted, result)
        list(account, folder, cancellation) { listed ->
            if (this.waiting !== waiting) return@list
            if (listed !is GraphResult.Success) return@list failed(listed)
            if (listed.value.any { it.name.equals(wanted, ignoreCase = true) }) return@list failed(GraphResult.Conflict(NAME_TAKEN))
            account.createFolder(folder, wanted, cancellation) { created ->
                if (this.waiting !== waiting) {
                    if (created is GraphResult.Success) refresh(screen)
                    return@createFolder
                }
                if (created !is GraphResult.Success) return@createFolder failed(created)
                this.waiting = null
                naming = null
                namingFolder = false
                // So that the folder's listing holds the new folder, for Back.
                refresh(screen)
                enterMade(screen, created.value)
            }
        }
    }

    /**
     * Enters [made], a folder just made in [from]'s folder, which holds nothing, so its listing is kept as empty and it shows at
     * once. It becomes the last folder entered. Shown by New or for Save as, the picker opens the field that names a new file there.
     */
    private fun enterMade(from: Screen.Folder, made: GraphItem) {
        val account = current()
        val step = FolderStep(made.name, made.ref.driveId, made.ref.itemId)
        if (account.kept[step] == null) account.kept.keep(step, Listing(emptyList(), System.currentTimeMillis()))
        val screen = Screen.Folder(from.chain + step)
        show(screen, from, refresh = true)
        if ((forNew || savingAs != null) && account.signedIn) startNaming(screen)
    }

    /** Why [wanted], a name for a new file or folder in [folder], is refused, if it is: [noName] for an empty one. */
    private fun refusal(account: OneDriveAccount, folder: FolderStep, wanted: String, noName: String): String? = when {
        wanted.isEmpty() -> noName
        wanted.any { it in FORBIDDEN } -> FORBIDDEN_CHARACTERS
        account.kept[folder]?.holds(wanted) == true -> taken(wanted, folder.name)
        else -> null
    }

    /** Says why making [wanted], a file or folder in [screen]'s folder, failed with [result], and stops waiting for it. */
    private fun createFailed(account: OneDriveAccount, screen: Screen.Folder, wanted: String, result: GraphResult<*>) {
        waiting = null
        when (result) {
            is GraphResult.Conflict -> message = screen to taken(wanted, screen.folder.name)

            GraphResult.NotFound -> gone(account, screen.chain)

            is GraphResult.Failed -> message = screen to (if (result.offline) cannotCreateOffline(wanted) else cannotCreate(wanted))

            // Without a sign-in, the screens ask for one; and Cancel has said what it stopped.
            else -> Unit
        }
    }

    /**
     * Stops waiting for the folder being listed or the file being opened, made, or renamed, and says so under the title of the screen
     * on top.
     */
    fun cancel() {
        val waiting = waiting ?: return
        this.waiting = null
        waiting.cancel()
        val top = navigation.current
        val waited = formatWait(SystemClock.elapsedRealtime() - waiting.since)
        if (top.inPicker) message = top to "Stopped ${waiting.act.doing.lowercase()} ${waiting.name} after $waited"
    }

    /**
     * Stops waiting for a folder or a file, without saying so, closes the field that names or renames a file, and clears what the
     * line under the title said, as the picker moves.
     */
    fun stop() {
        waiting?.cancel?.invoke()
        waiting = null
        message = null
        naming = null
        renaming = null
        namingFolder = false
    }

    /**
     * Closes the field that names or renames a file, if [from] holds it, and otherwise closes [from], if it is on top, and lists the
     * folder that Back reaches if its listing is not kept.
     */
    fun back(from: Screen) {
        if (naming == from && navigation.current == from) {
            waiting?.cancel?.invoke()
            waiting = null
            message = null
            naming = null
            renaming = null
            namingFolder = false
            return
        }
        stop()
        navigation.back(from)
        if (!navigation.current.inPicker) savingAs = null
        val revealed = navigation.current as? Screen.Folder ?: return
        val kept = current().kept
        kept.load(listOf(revealed.folder)) { if (kept[revealed.folder] == null) refresh(revealed) }
    }

    /**
     * Closes the whole picker, if [from], one of its screens, is on top, as its × asks: stops waiting for whatever it waits for,
     * without saying so, closes the field that names or renames a file, and shows the screen it was shown over, Home or an editor,
     * in a single frame. A file whose open is stopped this way is not shown when its provider answers.
     */
    fun close(from: Screen) {
        if (!from.inPicker || navigation.current != from) return
        stop()
        navigation.closePicker()
        savingAs = null
    }

    /** Lists the folder on top again, as Rune returns to the foreground. */
    fun foreground() {
        (navigation.current as? Screen.Folder)?.let(::refresh)
    }

    /**
     * Lists [screen]'s folder again in the background, if Rune is signed in and it is not being listed already, having first read
     * its kept listing from storage so that the screen shows it meanwhile.
     */
    fun refresh(screen: Screen.Folder) {
        val account = current()
        val folder = screen.folder
        account.kept.load(listOf(folder)) {
            if (!account.signedIn || refreshes[folder.key] == Refresh.LISTING) return@load
            refreshes[folder.key] = Refresh.LISTING
            list(account, folder, Cancellation()) { result ->
                refreshes -= folder.key
                when (result) {
                    is GraphResult.Success -> Unit

                    GraphResult.NotFound -> gone(account, screen.chain)

                    is GraphResult.Failed -> refreshes[folder.key] = if (result.offline) Refresh.OFFLINE else Refresh.FAILED

                    // Without a sign-in, the screens ask for one.
                    else -> Unit
                }
            }
        }
    }

    /** Shows [screen] over [from], if [from] is still on top, and remembers it as the last folder entered. */
    private fun show(screen: Screen.Folder, from: Screen, refresh: Boolean) {
        navigation.open(screen, from)
        if (navigation.current != screen) return
        current().kept.remember(screen.chain)
        if (refresh) refresh(screen)
    }

    /**
     * Lists [folder], keeps its listing if that succeeds, and tells [done] what came of it. A listing that comes back after Sign out,
     * or after the sign-in was pointed elsewhere, is not kept, and [done] is told it was cancelled.
     */
    private fun list(account: OneDriveAccount, folder: FolderStep, cancel: Cancellation, done: (GraphResult<List<GraphItem>>) -> Unit) {
        val generation = account.kept.generation
        account.list(folder, cancel) { result ->
            if (account !== this.account() || account.kept.generation != generation) return@list done(GraphResult.Cancelled)
            if (result is GraphResult.Success) account.kept.keep(folder, Listing.of(result.value, System.currentTimeMillis()))
            done(result)
        }
    }

    /**
     * Forgets the folder at the end of [chain], which OneDrive no longer holds, and the folders in it: closes their screens, drops
     * their listings and their places among the recent folders, and makes its parent the last folder entered if it was on the way to
     * the last. The screen then on top says so.
     */
    private fun gone(account: OneDriveAccount, chain: List<FolderStep>) {
        val folder = chain.last()
        val keys = chain.map { it.key }
        val stack = navigation.stack
        val first = stack.indexOfFirst { it is Screen.Folder && it.chain.startsWith(keys) }
        if (first >= 0) {
            stack.drop(first).forEach { (it as? Screen.Folder)?.let { inside -> account.kept.drop(inside.folder) } }
            navigation.keepBottom(first)
        }
        account.kept.drop(folder)
        if (account.kept.last?.startsWith(keys) == true) account.kept.remember(chain.dropLast(1))
        opener.documents.recents.forgetFoldersWithin(keys)
        if (naming?.chain?.startsWith(keys) == true) {
            naming = null
            renaming = null
            namingFolder = false
        }
        val top = navigation.current
        if (top.inPicker) message = top to "${folder.name} is no longer in OneDrive"
        (top as? Screen.Folder)?.let(::refresh)
    }

    /** The sign-in, having forgotten what the picker was doing if it is not the one it was doing it for. */
    private fun current(): OneDriveAccount {
        val now = account()
        if (now !== seen || now.kept.generation != seenGeneration) {
            seen = now
            seenGeneration = now.kept.generation
            refreshes.clear()
            stop()
        }
        return now
    }

    companion object {
        /** What the field that names a new file holds when it opens, with its stem selected. */
        const val UNTITLED = "Untitled.md"

        /** The characters OneDrive refuses in a name. */
        const val FORBIDDEN = "\\/:*?\"<>|"

        /** What the field that names a new folder holds when it opens, all of it selected. */
        const val NEW_FOLDER = "New folder"

        const val NO_NAME = "Give the new file a name"
        const val NO_FOLDER_NAME = "Give the new folder a name"
        const val FORBIDDEN_CHARACTERS = "A name can't hold \\ / : * ? \" < > or |"

        // Graph's code for a name already taken in a folder, as its 409 gives it.
        private const val NAME_TAKEN = "nameAlreadyExists"

        /** The way to the folder at the end of [chain] from the drive's root, as the picker and the recent files show it: "OneDrive › Notes". */
        fun pathOf(chain: List<FolderStep>): String = chain.joinToString(" › ") { it.name }

        fun cannotListOffline(folder: FolderStep) = "${folder.name} can't be listed while offline"

        fun cannotList(folder: FolderStep) = "OneDrive couldn't list ${folder.name}"

        fun taken(name: String, folderName: String) = "$name is already in $folderName, so choose another name"

        fun cannotCreateOffline(name: String) = "$name can't be created while offline"

        fun cannotCreate(name: String) = "OneDrive couldn't create $name"

        /** Whether this listing holds an item called [name], whatever its case, as OneDrive compares names. */
        private fun Listing.holds(name: String): Boolean = items.any { it.name.equals(name, ignoreCase = true) }

        private fun List<FolderStep>.startsWith(keys: List<String>): Boolean = size >= keys.size && keys.indices.all { this[it].key == keys[it] }
    }
}
