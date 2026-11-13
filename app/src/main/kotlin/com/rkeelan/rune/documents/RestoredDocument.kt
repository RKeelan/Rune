package com.rkeelan.rune.documents

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** A document Home lists as open: one open in this process, or one restored from the journal an earlier process left. */
sealed interface ListedDocument {
    val key: String
    val name: String

    /** Where the file is, such as "Download/rune-test" or "OneDrive", or empty if not known. */
    val location: String

    /** Whether it has unsaved edits. */
    val dirty: Boolean

    /**
     * Whether a save is in progress, from checking the file's stamp until the save completes, fails, is cancelled, or stops to ask
     * about a file changed on disk. The document cannot be closed meanwhile, since closing deletes the journal and the private
     * copies that hold the edits the save is writing.
     */
    val isSaving: Boolean

    /**
     * Whether the document is being opened again, as Reload does, with its text shown as it was meanwhile. It cannot be closed
     * meanwhile, since the reload may already have set its edits aside and closed its file; its editor offers to cancel a reload
     * that waits on the file's provider.
     */
    val isReloading: Boolean get() = false

    /** Whether its edits were put back on a file changed since they were made, and have been neither checked nor saved since. */
    val suspect: Boolean

    /** Whether its edits overlap changes to the file that are still to be settled, which keeps it from being saved. */
    val overlapsOpen: Boolean get() = false
}

/**
 * A document an earlier process had open, whose journal holds its edits and undo history. Home lists it among the open documents
 * until it is opened, which replays the journal, or closed, which deletes the journal. It holds no file, so nothing asks its
 * provider anything until it is opened, and opening it opens the file only if the journal needs it: a journal that records a copy
 * of the file or a save replays from Rune's own files.
 */
@Stable
class RestoredDocument internal constructor(override val key: String, name: String, override val location: String) : ListedDocument {
    /** The name the recent files remember, or one Rune has renamed the file to since. */
    override var name by mutableStateOf(name)
        internal set

    /** Assumed until the journal has been read, so that Home never says a document has no unsaved edits when it has. */
    override var dirty by mutableStateOf(true)
        internal set

    /** Never, since it holds no file. */
    override val isSaving: Boolean get() = false

    /** As its journal last recorded; a change to the file since is found only when it is opened. */
    override var suspect by mutableStateOf(false)
        internal set

    /** As its journal last recorded. */
    override var overlapsOpen by mutableStateOf(false)
        internal set
}
