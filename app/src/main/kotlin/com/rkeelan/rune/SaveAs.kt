package com.rkeelan.rune

import android.os.Handler
import android.webkit.MimeTypeMap
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.GraphItem
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.documents.DocumentFile
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OneDriveFile
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.ListedItem
import com.rkeelan.rune.onedrive.OneDriveAccount
import kotlin.concurrent.thread

/**
 * Saves a document as a new file, leaving the file it was opened from as it was: in a folder in OneDrive, with the sign-in
 * [account] gives, or as a file the system's create-document picker made. Either way the new file is made empty first, the
 * document moves to its key with [documents], with its edits, undo history, and journal, which records the new file's stamp as it
 * moves, and it is then saved as usual, so that the journal has moved before anything is written. [fileOf] is the file an item
 * listed in OneDrive is, given the way to its folder.
 *
 * It is called on the main thread, which [main] posts to, and tells its callers there.
 */
class SaveAs(
    private val documents: Documents,
    private val account: () -> OneDriveAccount,
    private val fileOf: (ListedItem, List<FolderStep>) -> DocumentFile,
    private val main: Handler,
) {
    /** What saving as a new file came to. */
    sealed interface Outcome {
        /** The document has moved to the new file, as [document], and is saving to it. */
        data class Saving(val document: OpenDocument) : Outcome

        /** Nothing was made or moved, as [message] says, which also says the edits are kept where they could seem at risk. */
        data class Refused(val message: String) : Outcome

        /** The folder is no longer in OneDrive. */
        data object FolderGone : Outcome

        /** Cancel stopped it, which has said so. */
        data object Stopped : Outcome
    }

    /**
     * The key of the file in OneDrive that the last attempt made and then could not move the document to, which is empty, so that
     * saving again under its name saves to it rather than refusing the name as taken.
     */
    private var madeEmpty: String? = null

    /**
     * Saves [document] as a file called [name], trimmed, in the folder at the end of [chain], and tells [done] what came of it. A
     * name that is empty, holds a character OneDrive refuses, or is in the folder already, whatever its case, as the folder's kept
     * listing or a listing made just before the file is made shows, is refused, as New refuses it. The file is made with
     * `conflictBehavior=fail`, so that it never replaces another. The one exception is the empty file of exactly that name that an
     * earlier attempt made and could not save to, which this one saves to.
     */
    fun toOneDrive(document: OpenDocument, chain: List<FolderStep>, name: String, cancel: Cancellation, done: (Outcome) -> Unit) {
        val account = account()
        val folder = chain.last()
        val wanted = name.trim()
        val refusal =
            when {
                wanted.isEmpty() -> Picker.NO_NAME

                wanted.any { it in Picker.FORBIDDEN } -> Picker.FORBIDDEN_CHARACTERS

                account.kept[folder]?.items?.any { it.name.equals(wanted, ignoreCase = true) && it.key != madeEmpty } == true ->
                    Picker.taken(wanted, folder.name)

                else -> null
            }
        if (refusal != null) return done(Outcome.Refused(refusal))
        if (!document.canSaveAs) return done(Outcome.Refused(cannotSave(wanted)))
        fun failed(result: GraphResult<*>) = done(
            when (result) {
                is GraphResult.Conflict -> Outcome.Refused(Picker.taken(wanted, folder.name))
                GraphResult.NotFound -> Outcome.FolderGone
                GraphResult.SignInNeeded -> Outcome.Refused(OneDriveFile.SAVE_SIGN_IN)
                is GraphResult.Failed -> Outcome.Refused(if (result.offline) cannotSaveOffline(wanted) else cannotSave(wanted))
                GraphResult.Cancelled -> Outcome.Stopped
                else -> Outcome.Refused(cannotSave(wanted))
            },
        )
        account.list(folder, cancel) { listed ->
            if (cancel.isCancelled) return@list done(Outcome.Stopped)
            if (listed !is GraphResult.Success) return@list failed(listed)
            fun saveTo(item: GraphItem) {
                val made = ListedItem(item.name, item.ref.driveId, item.ref.itemId, isFolder = false, item.stamp.size ?: 0, item.stamp.lastModified)
                moveAndSave(document, fileOf(made, chain), item.stamp, done)
            }
            val same = listed.value.filter { it.name.equals(wanted, ignoreCase = true) }
            val earlier = same.singleOrNull()?.takeIf { it.ref.key == madeEmpty && it.name == wanted && it.stamp.size == 0L }
            if (earlier != null) return@list saveTo(earlier)
            if (same.isNotEmpty()) return@list failed(GraphResult.Conflict(NAME_TAKEN))
            account.create(folder, wanted, cancel) { created ->
                if (created is GraphResult.Success) madeEmpty = created.value.ref.key
                // Cancelled once made, the file stays, empty, and the document stays where it was.
                if (cancel.isCancelled) return@create done(Outcome.Stopped)
                if (created !is GraphResult.Success) return@create failed(created)
                saveTo(created.value)
            }
        }
    }

    /**
     * Saves [document] as [file], an empty file the system's create-document picker has just made, and tells [done] what came of
     * it. The file's stamp is asked for first, off the main thread, so that the moved document's save compares the file with it.
     */
    fun toFile(document: OpenDocument, file: DocumentFile, done: (Outcome) -> Unit) {
        // The system's picker hands back a file already there when asked to replace it, which may be this document's own.
        if (file.key == document.key || documents.find(file.key) != null) return done(Outcome.Refused(openInRune(file.name)))
        if (!document.canSaveAs) return done(Outcome.Refused(madeNotSaved(file.name)))
        thread(name = "stamp-${file.name}", isDaemon = true) {
            val stamp =
                try {
                    file.stamp(null)
                } catch (e: Exception) {
                    // A provider can throw anything across Binder, and an exception left uncaught on this thread would end the app.
                    runeLog("could not ask for the stamp of the new file ${file.name}: $e")
                    null
                }
            // A file whose stamp cannot be had is taken for one just made, and so empty; a stamp of its size alone still marks it as
            // other than the original.
            main.post { moveAndSave(document, file, stamp ?: FileStamp(0, null), done) }
        }
    }

    /**
     * Moves [document] to [file], made empty for it, whose stamp is [stamp], and saves it there. A document that can no longer be
     * saved as a new file, as one that has begun to reload meanwhile, or a file whose key is in use, leaves the file empty, which
     * [done] is told.
     */
    private fun moveAndSave(document: OpenDocument, file: DocumentFile, stamp: FileStamp, done: (Outcome) -> Unit) {
        val original = document.name
        val moving =
            documents.move(document, file, stamp, savingAs = true, onFailed = { why -> done(Outcome.Refused(why)) }) { moved ->
                if (madeEmpty == file.key) madeEmpty = null
                // Nothing is overwritten, so a document whose edits were put back on a changed file needs no check first.
                moved.save(checked = true, savedAs = original)
                done(Outcome.Saving(moved))
            }
        if (!moving) done(Outcome.Refused(madeNotSaved(file.name)))
    }

    companion object {
        // Graph's code for a name already taken in a folder, as its 409 gives it.
        private const val NAME_TAKEN = "nameAlreadyExists"

        // What a device's name cannot give a file's name: what OneDrive refuses, quotes, and spaces.
        private val NOT_IN_DEVICE = Regex("[\\\\/:*?\"<>|'’\\s]")

        fun cannotSaveOffline(name: String) = "Can't save $name while offline. Edits kept."

        /** What saving as [name] says when the file was made, empty, but the document could not be saved to it. */
        fun madeNotSaved(name: String) = "$name was made but not saved. Edits kept."

        /** What saving as [name] says when the system's picker gave a file Rune has open, as one chosen to be replaced can be. */
        fun openInRune(name: String) = "$name is open in Rune, so not saved. Edits kept."

        fun cannotSave(name: String) = "OneDrive couldn't save $name. Edits kept."

        /** The first word of the device's [model], as "Pixel" of "Pixel 10 Pro XL", less what a file's name cannot hold, or "Phone". */
        fun deviceWord(model: String?): String = model.orEmpty().trim().split(Regex("\\s+")).first().replace(NOT_IN_DEVICE, "").ifEmpty { "Phone" }

        /** The name the field offers for saving [name] as a new file: its stem, the device's word, and its extension, as "Log-Pixel.md". */
        fun proposedName(name: String, model: String?): String {
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val extension = if (dot > 0) name.substring(dot) else ""
            return "$stem-${deviceWord(model)}$extension"
        }

        /**
         * The type the system's create-document picker is given for a file called [name]: Markdown's, or the type Android knows for
         * its extension, or else bytes, so that no provider adds an extension of its own to the name.
         */
        fun mimeTypeOf(name: String): String {
            val extension = name.substringAfterLast('.', "").lowercase()
            if (extension == "md" || extension == "markdown") return "text/markdown"
            val known = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            return if (known != null && MimeTypeMap.getSingleton().getExtensionFromMimeType(known) == extension) known else "application/octet-stream"
        }
    }
}
