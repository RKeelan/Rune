package com.rkeelan.rune

import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.OneDriveFile
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.SaveState
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.onedrive.OneDriveAccount

/**
 * Saves a document whose file has been deleted from OneDrive in the folder the file was last in, as the bar that saving shows once
 * it finds the file deleted ([SaveState.Deleted]) asks, with the sign-in [account] gives. It makes an empty file in that folder,
 * with `conflictBehavior=fail`, moves the document to the new file's key with [documents], with its edits, undo history, and
 * journal, which records the new file's stamp as it moves, and then saves the document as usual, with `If-Match` on the new file's
 * tag, so that the journal has moved before anything is uploaded.
 *
 * It is called on the main thread, and tells its callers on the main thread.
 */
class Recreator(private val documents: Documents, private val account: () -> OneDriveAccount) {
    /** What saving in the folder came to. */
    sealed interface Outcome {
        /** The document has moved to the new file, and is saving to it. */
        data object Saving : Outcome

        /** The folder holds the name, as [message] says, which also says the edits are kept; another name is wanted. */
        data class NameTaken(val message: String) : Outcome

        /** The name was refused before anything was asked of OneDrive, as [message] says. */
        data class Refused(val message: String) : Outcome

        /** Nothing was saved, as the line under the document's name says, or Cancel stopped it. */
        data object NotSaved : Outcome
    }

    /** The folder a file is made in: [step], which Graph lists, its [name], and [location], the way to it that the file shows. */
    class Folder(val step: FolderStep, val name: String, val location: String)

    /**
     * The folder [document]'s file in OneDrive was last in, and its name, if both are known, so that what Save in says is where the
     * file is made. The folder is the one Graph or the recent files last gave; or, while the way to it the file shows is current, the
     * one whose kept listing holds the file, or the drive's root for a file whose way there is only the root. Its name is the one
     * Graph gave once saving found the file deleted, or else the last on that way, while it is current.
     */
    fun folderOf(document: OpenDocument): Folder? {
        val file = document.file as? OneDriveFile ?: return null
        val current = file.locationIsCurrent
        val name = file.deletedFrom ?: Renamer.folderNameOf(document.location).takeIf { current } ?: return null
        val location =
            when {
                current && name == Renamer.folderNameOf(document.location) -> document.location
                name == FolderStep.ROOT.name -> FolderStep.ROOT.name
                else -> "${FolderStep.ROOT.name} › … › $name"
            }
        file.parent?.let { return Folder(FolderStep(name, it.driveId, it.itemId), name, location) }
        if (!current) return null
        account().kept.folderHolding(file.key)?.let { return Folder(it.copy(name = name), name, location) }
        return if (document.location == FolderStep.ROOT.name) Folder(FolderStep.ROOT, name, location) else null
    }

    /**
     * Saves [document], whose file has been deleted from OneDrive, as a file called [name], trimmed, in the folder the file was last
     * in, and tells [done] what came of it. A name refused without asking Graph is told at once, before this returns.
     *
     * The folder holding an item of the name, whatever its case, is told as [Outcome.NameTaken], unless that item is an empty file
     * of exactly the name, which an earlier attempt made before Rune was killed or its answer was lost, and which the document then
     * saves to. A folder no longer in OneDrive, and any other failure, leave the document as it was, under the key it had, with its
     * edits, and the line under its name says why.
     */
    fun saveIn(document: OpenDocument, name: String, done: (Outcome) -> Unit) {
        val file = document.file as? OneDriveFile ?: return done(Outcome.NotSaved)
        val wanted = name.trim()
        when {
            wanted.isEmpty() -> return done(Outcome.Refused(Picker.NO_NAME))
            wanted.any { it in Picker.FORBIDDEN } -> return done(Outcome.Refused(Picker.FORBIDDEN_CHARACTERS))
        }
        val account = account()
        val folder = folderOf(document)
        val cancellation = Cancellation()
        if (!document.beginRecreate(cancellation::cancel)) return done(Outcome.NotSaved)
        if (folder == null) {
            document.endRecreate(folderUnknown(document.name), wholeLine = true)
            return done(Outcome.NotSaved)
        }
        if (!account.signedIn) {
            document.endRecreate(OneDriveFile.SAVE_SIGN_IN)
            return done(Outcome.NotSaved)
        }
        val folderName = folder.name
        account.createInPlace(folder.step, wanted, cancellation) { result ->
            // Cancel has said so. A file made meanwhile is empty, and the next attempt saves to it.
            if (!document.commitRecreate()) return@createInPlace done(Outcome.NotSaved)
            when (result) {
                is GraphResult.Success -> {
                    val made = result.value
                    val moving =
                        documents.move(document, file.madeAs(made, folder.location), made.stamp, onFailed = {
                            // The move has said why, under the document's name.
                            document.endRecreate(null)
                            done(Outcome.NotSaved)
                        }) { moved ->
                            // Saving was asked for, and Save anyway already answered for edits put back on a changed file.
                            moved.save(checked = true)
                            done(Outcome.Saving)
                        }
                    if (!moving) {
                        document.endRecreate(OneDriveFile.SAVE_FAILED)
                        done(Outcome.NotSaved)
                    }
                }

                is GraphResult.Conflict -> {
                    document.endRecreate(null)
                    done(Outcome.NameTaken(taken(wanted, folderName)))
                }

                else -> {
                    val why =
                        when (result) {
                            GraphResult.NotFound -> folderGone(folderName)
                            GraphResult.SignInNeeded -> OneDriveFile.SAVE_SIGN_IN
                            is GraphResult.Failed -> if (result.offline) OneDriveFile.SAVE_OFFLINE else OneDriveFile.SAVE_FAILED
                            else -> OneDriveFile.SAVE_FAILED
                        }
                    document.endRecreate(why, wholeLine = result == GraphResult.NotFound)
                    done(Outcome.NotSaved)
                }
            }
        }
    }

    companion object {
        /** What the line under the name says when the folder holds [name] already. */
        fun taken(name: String, folderName: String) = "$name is already in $folderName, so not saved. Edits kept."

        /** What the line under the name says when the folder the file was in has gone from OneDrive too. */
        fun folderGone(folderName: String) = "$folderName is no longer in OneDrive, so not saved. Edits kept."

        /** What the line under the name says when where the file [name] was is not known. */
        fun folderUnknown(name: String) = "Couldn't find where $name was in OneDrive, so not saved. Edits kept."
    }
}
