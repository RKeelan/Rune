package com.rkeelan.rune.documents

import android.os.CancellationSignal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.Journal
import java.io.File
import java.nio.file.Path

/**
 * A journal that could not be replayed, set aside in a directory of its own (see [DocumentHost.KEPT]), where nothing deletes it
 * but discarding it on Home. Home lists it after the restored documents, by the name of the file it was made for. Opening it opens
 * its [RecoveredFile], the text typed into that file, worked out from the journal alone, as an ordinary document. Discarding it
 * deletes the journal, and the recovered text with any edits made to it.
 */
@Stable
class KeptJournal internal constructor(
    /** The directory the journal was set aside in. */
    val directory: File,
    /** The name of the file the journal was made for. */
    override val name: String,
    /** The name of the recovered text, if it has been written, which a later [name] must not change. */
    written: String? = null,
) : ListedDocument {
    /**
     * The recovered text, which [RecoveredFile] writes into the journal's directory when it is first opened, named for the type
     * of the file the journal was made for: `recovered.md` for Markdown, `recovered.log` for a log, and so on.
     */
    val recovered: File = File(directory, written ?: recoveredName(name))

    /** The recovered text's key, which its document has while it is open, so that Home lists the two as one. */
    override val key: String = recovered.path

    override val location: String get() = "Edits not put back"

    /** The recovered text's document, while it is open. */
    internal var document: OpenDocument? by mutableStateOf(null)

    /** Whether the recovered text's own journal holds unsaved edits, as found when the app started, until it is opened. */
    internal var journalled by mutableStateOf(false)

    override val dirty: Boolean get() = document?.dirty ?: journalled

    /** Whether the recovered text is being saved, which keeps the journal from being discarded, since that would delete the text. */
    override val isSaving: Boolean get() = document?.isSaving == true

    /** Whether the recovered text is being reloaded, which keeps the journal from being discarded, as it keeps a document from being closed. */
    override val isReloading: Boolean get() = document?.isReloading == true

    /** Whether its recovered text, should it have been put back on a changed file in its turn, is unchecked. */
    override val suspect: Boolean get() = document?.suspect == true

    /** Whether its recovered text, should it have been put back on a changed file in its turn, has overlaps to settle. */
    override val overlapsOpen: Boolean get() = document?.overlapsOpen == true

    companion object {
        /** What the name of the recovered text starts with, followed by its extension. */
        const val RECOVERED = "recovered."

        /**
         * The name of the text recovered for a file named [name]: `recovered.` and the file's extension, in lower case, or `txt`
         * if it has none, or one longer than [MAX_EXTENSION] or of anything but letters and digits, which keeps any path separator
         * out of the name.
         */
        fun recoveredName(name: String): String {
            val dot = name.lastIndexOf('.')
            val extension = if (dot > 0) name.substring(dot + 1).lowercase() else ""
            val valid = extension.length in 1..MAX_EXTENSION && extension.all { it in 'a'..'z' || it in '0'..'9' }
            return RECOVERED + if (valid) extension else "txt"
        }

        /** The recovered text in [directory], a kept journal's, if it has been written. Reads the directory, so call it off the main thread. */
        fun findRecovered(directory: File): String? = directory.list().orEmpty().filter { it.startsWith(RECOVERED) && !it.endsWith(".partial") }.minOrNull()

        private const val MAX_EXTENSION = 10
    }
}

/**
 * The text recovered from [kept], in its directory: a file of Rune's own, which opens as an ordinary document, with a journal of
 * its own, in a directory named by its own key, if it is edited. Opening it writes it from the journal first, if it has not been
 * written, which leaves the journal itself unchanged. Its type, which its highlighting and font follow, is its own name's.
 */
class RecoveredFile(private val kept: KeptJournal) : DocumentFile {
    private val file = PathFile(kept.recovered)

    override val key: String = file.key
    override val name: String = "Edits to ${kept.name}"
    override val typeName: String = kept.recovered.name
    override val location: String = "Kept by Rune"

    override fun describe(cancel: CancellationSignal?) = Unit

    override fun open(cancel: CancellationSignal?): ByteSource {
        if (!kept.recovered.exists()) Journal.recoverText(kept.directory.toPath()).write(kept.recovered.toPath(), kept.name)
        return file.open(cancel)
    }

    override fun stamp(cancel: CancellationSignal?): FileStamp? = file.stamp(cancel)

    override fun write(from: Path, cancel: CancellationSignal, progress: WriteProgress, recorded: FileStamp?): FileStamp? =
        file.write(from, cancel, progress, recorded)
}
