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
}

/**
 * A document an earlier process had open, whose journal holds its edits and undo history. Home lists it among the open documents
 * until it is opened, which opens its file and replays the journal, or closed, which deletes the journal. It holds no file, so
 * nothing asks its provider anything until it is opened.
 */
@Stable
class RestoredDocument internal constructor(override val key: String, override val name: String, override val location: String) : ListedDocument {
    /** Assumed until the journal has been read, so that Home never says a document has no unsaved edits when it has. */
    override var dirty by mutableStateOf(true)
        internal set
}
