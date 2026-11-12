package com.rkeelan.rune

import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.onedrive.Listing
import com.rkeelan.rune.onedrive.OneDriveAccount

/**
 * Renames files in OneDrive, for the picker and the editor, with the sign-in [account] gives. A name that is empty, holds a
 * character OneDrive refuses, or is held by another item in the file's folder, whatever its case, is refused with the same words
 * as for a new file; the last is checked against the folder's kept listing first, and then against a listing made just before the
 * rename (see [OneDriveAccount.rename]). Once renamed, the folder's kept listing, the recent files, and the documents of the file
 * that [documents] lists take the new name, whatever became of the caller's wait for it.
 *
 * It is called on the main thread, and tells its callers on the main thread.
 */
class Renamer(private val documents: Documents, private val account: () -> OneDriveAccount) {
    /** What a rename came to. */
    sealed interface Outcome {
        data object Renamed : Outcome

        /** The rename was refused or failed, for the reason [message] gives, which names the file or the name wanted. */
        data class Refused(val message: String) : Outcome

        data object Cancelled : Outcome
    }

    /**
     * Why [wanted], trimmed, cannot be the name of the file [key] names in the folder called [folderName], whose kept listing is
     * [listing], if it cannot: the words the picker gives a new file's name.
     */
    fun refusal(wanted: String, key: String, folderName: String, listing: Listing?): String? = when {
        wanted.isEmpty() -> Picker.NO_NAME
        wanted.any { it in Picker.FORBIDDEN } -> Picker.FORBIDDEN_CHARACTERS
        listing?.items?.any { it.key != key && it.name.equals(wanted, ignoreCase = true) } == true -> Picker.taken(wanted, folderName)
        else -> null
    }

    /**
     * Renames the file [ref] names, called [current], in the folder called [folderName], to [name], trimmed, and tells [done] what
     * came of it. A refusal that needs no call to Graph is told at once, before this returns; so is a name that is [current]
     * already, as done. [listing] is the folder's kept listing, if known; otherwise any kept listing that holds the file is checked.
     */
    fun rename(ref: ItemRef, current: String, folderName: String, listing: Listing?, name: String, cancel: Cancellation, done: (Outcome) -> Unit) {
        val wanted = name.trim()
        val account = account()
        val kept = listing ?: account.kept.holding(ref.key)
        refusal(wanted, ref.key, folderName, kept)?.let { return done(Outcome.Refused(it)) }
        if (wanted == current) return done(Outcome.Renamed)
        if (!account.signedIn) return done(Outcome.Refused(signInToRename(current)))
        val generation = account.kept.generation
        account.rename(ref, wanted, cancel) { result ->
            if (result is GraphResult.Success) {
                val renamed = result.value
                // A listing that comes back after Sign out, or after the sign-in was pointed elsewhere, is not kept.
                if (account === this.account() && account.kept.generation == generation) {
                    renamed.listing?.let { account.kept.keep(renamed.folder, Listing.of(it, System.currentTimeMillis())) }
                }
                documents.renamed(ref.key, renamed.now.name, renamed.was.stamp, renamed.now.stamp)
            }
            done(
                when (result) {
                    is GraphResult.Success -> Outcome.Renamed
                    is GraphResult.Conflict -> Outcome.Refused(Picker.taken(wanted, folderName))
                    GraphResult.NotFound -> Outcome.Refused(gone(current))
                    GraphResult.SignInNeeded -> Outcome.Refused(signInToRename(current))
                    GraphResult.Cancelled -> Outcome.Cancelled
                    is GraphResult.Failed -> Outcome.Refused(if (result.offline) cannotRenameOffline(current) else cannotRename(current))
                    else -> Outcome.Refused(cannotRename(current))
                },
            )
        }
    }

    companion object {
        fun cannotRenameOffline(name: String) = "$name can't be renamed while offline"

        fun cannotRename(name: String) = "OneDrive couldn't rename $name"

        fun gone(name: String) = "$name is no longer in OneDrive"

        /** As opening says "Sign in again to open Log.md". */
        fun signInToRename(name: String) = "Sign in again to rename $name"

        /** The name of the folder at the end of [location], the way to it that a file in OneDrive shows: "OneDrive › Notes" gives "Notes". */
        fun folderNameOf(location: String): String = location.substringAfterLast(" › ")
    }
}
