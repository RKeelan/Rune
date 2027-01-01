package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.Handler
import android.os.OperationCanceledException
import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.ClosesWhenIdle
import com.rkeelan.rune.core.Difference
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.EditsDoNotFitException
import com.rkeelan.rune.core.FileChannelByteSource
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.core.Mark
import com.rkeelan.rune.core.Merge
import com.rkeelan.rune.core.MergeLimits
import com.rkeelan.rune.core.MergedOverlap
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.OriginalIdentity
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PagePool
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.Replacement
import com.rkeelan.rune.core.Save
import com.rkeelan.rune.core.SourceChangedException
import com.rkeelan.rune.core.Span
import com.rkeelan.rune.core.graph.DownloadStoppedException
import com.rkeelan.rune.core.graph.Downloaded
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.core.highlight.Dialect
import com.rkeelan.rune.core.highlight.Highlighter
import com.rkeelan.rune.core.search.SearchQuery
import com.rkeelan.rune.editor.EditorPosition
import com.rkeelan.rune.editor.Highlights
import com.rkeelan.rune.runeLog
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** What saving is doing, which the editor shows in place of its bar. */
sealed interface SaveState {
    data object Idle : SaveState

    /** The file has changed on disk since it was opened; the bar asks what to do, with Cancel, Resolve, and Save as or Reload. */
    data object Conflict : SaveState

    /** The document's edits were put back on a changed file and have not been checked; saving waits for Save anyway or Cancel. */
    data object Unchecked : SaveState

    /** Saving, [fraction] of the way through, since [since], in [SystemClock.elapsedRealtime] milliseconds. */
    data class Saving(val fraction: Float, val since: Long) : SaveState

    /** Saving failed or was cancelled, and [message] says what became of the file. */
    data class Failed(val message: String) : SaveState

    /** Saving found the file deleted from OneDrive; it waits for the file to be made again in its folder, or for Cancel. */
    data object Deleted : SaveState

    /**
     * Making the file deleted from OneDrive again in its folder, since [since], in [SystemClock.elapsedRealtime] milliseconds, for
     * the document to move to and save to (see [OpenDocument.beginRecreate]). Cancel stops it while it is [cancellable], until the
     * file is made.
     */
    data class Recreating(val since: Long, val cancellable: Boolean = true) : SaveState
}

/** What the editor view showing a document needs to hear about it. Called on the main thread. */
interface DocumentListener {
    /** Pages it asked for have been read. */
    fun onPagesArrived()

    /**
     * The document reads the same text from a new source: a copy made on opening, a download once it is whole, or the file a save
     * wrote; or reads again a download that stopped and has been resumed. Pages it asked for and has yet to receive may now come
     * from the new source, a save's file has none read yet, and pages asked for while reading had stopped were never read.
     */
    fun onSourceChanged()

    /** The line index has counted further through the file, so that the numbers of lines it had not reached may now be known. */
    fun onLinesCounted()

    /** The line index is complete, and line numbers are known. */
    fun onLineIndexReady()

    /** The file has changed on disk, and reading it has stopped. */
    fun onChangedOnDisk()

    /** The marks of what a merge brought in and of overlaps settled have changed without the text, as when a save drops them. */
    fun onMarksChanged() {}

    /** What the search under way has found, or the match it is on, has changed. */
    fun onSearchChanged() {}

    /** The search has moved to the match from [start] until [end], to be brought into view. */
    fun onSearchMoved(start: Long, end: Long) {}

    /** Where the editor is in the document now. */
    fun position(): EditorPosition
}

/**
 * The threads and storage that open documents share. A file's provider can take any time to answer, or never answer, so no
 * thread waits on one file's provider for the sake of another file: each open has a thread of its own, and so does each open
 * document's work on its file.
 */
class DocumentHost(
    /** Posts to the main thread. */
    val main: Handler,
    /** Where each document keeps its journal and the private copies saving makes, in a directory of its own. */
    val privateDir: File,
    /**
     * Runs each open, and each copy of a file that an open makes, on a thread of its own, so that a provider that never answers
     * holds up nothing else. It is never shut down, since what it runs gives it more, such as deleting a copy no longer wanted,
     * which it must not refuse.
     */
    val opens: Executor,
    /** Makes the thread a document, named by its file's name, works on its file with: checking its stamp, saving, and closing. */
    val fileThread: (String) -> ExecutorService,
) {
    /**
     * The largest file, in bytes, that opening copies into the journal's directory, so that its journal never depends on the file
     * (see [OpenDocument.startCopy]). The dev flavour's launch extras can change it.
     */
    var copyLimit: Long = DEFAULT_COPY_LIMIT

    /** How far a reload goes in putting edits back on a new version of the file before it gives up ([Merge]), which tests lower. */
    var mergeLimits: MergeLimits = MergeLimits()

    /** The directory for the journal of the file [key] names, named by a hash of the key, so that opening the file again finds it. */
    fun journalDirectory(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return File(privateDir, hash.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })
    }

    /**
     * Deletes the directories in [privateDir] that hold no journal to recover, such as those of documents an earlier process
     * opened but never edited, and from those that do, the downloads of files in OneDrive that an earlier process left unfinished,
     * and the log of a move ([Journal.move]) that it left before that log took the journal's own log's place. Journals that could
     * not be replayed and were kept are left alone. [Documents] runs it when the app starts, before any open, and each open waits
     * for it before looking in [privateDir].
     */
    fun removeUnusedDirectories() {
        for (directory in privateDir.listFiles().orEmpty()) {
            // A reload's copy of a journal's text, left part way by a process that ended, whose journal is still where it was.
            if (KEEPING in directory.name || !Journal.exists(directory.toPath())) {
                directory.deleteRecursively()
            } else {
                directory.listFiles { file -> file.name.startsWith(OneDriveFile.DOWNLOAD_PREFIX) || file.name == Journal.MOVED_LOG }?.forEach { it.delete() }
            }
        }
    }

    /**
     * The journals earlier processes left in [privateDir], each with the key of its file, which its log's first record names.
     * Journals set aside as kept are not among them. A journal whose directory is not the one its key names was being moved there
     * when its process ended ([Journal.move]), and is moved there now, unless that directory exists, when it is left where it is,
     * as is a journal that names no file. [Documents] runs it when the app starts, after [removeUnusedDirectories].
     */
    fun findJournals(): List<FoundJournal> = privateDir.listFiles().orEmpty().mapNotNull { directory ->
        if (KEPT in directory.name) return@mapNotNull null
        val key =
            try {
                if (!Journal.exists(directory.toPath())) return@mapNotNull null
                Journal.peek(directory.toPath()).uri
            } catch (e: IOException) {
                runeLog("the journal in $directory names no file, and is left there: $e")
                return@mapNotNull null
            }
        val target = journalDirectory(key)
        if (target == directory) return@mapNotNull FoundJournal(key, directory)
        if (target.exists()) {
            runeLog("the journal in $directory is for $key, whose directory $target exists, and is left there")
            return@mapNotNull null
        }
        try {
            Journal.moveDirectory(directory.toPath(), target.toPath())
        } catch (e: IOException) {
            // Forcing the rename to storage can fail once the rename is done, which leaves the journal where it belongs.
            if (directory.exists() || !Journal.exists(target.toPath())) {
                runeLog("the journal in $directory is for $key, and could not be moved to $target, so is left there: $e")
                return@mapNotNull null
            }
            runeLog("moved the journal in $directory to $target, for $key, but could not force the move to storage: $e")
        }
        runeLog("finished moving the journal in $directory to $target, for $key")
        FoundJournal(key, target)
    }

    /**
     * Whether opening the file [key] names reads the file: it has no journal, or one whose replay reads it, recording neither a
     * copy of the file nor a save ([Journal.readsFile]). A journal that cannot be read counts as reading the file, since replaying
     * it fails, and the file then opens without it. Reads the journal, so call it off the main thread, once the work on the
     * journal's directory asked for before is done.
     */
    fun readsFile(key: String): Boolean {
        val directory = journalDirectory(key).toPath()
        return try {
            !Journal.exists(directory) || Journal.readsFile(directory)
        } catch (_: IOException) {
            true
        }
    }

    /** Deletes the journal of the file [key] names, and the private copies its saves made. */
    fun deleteJournal(key: String) = deleteLogFirst(journalDirectory(key))

    /**
     * Deletes [directory], a journal's, with all it holds, its log first, as [Journal.discard] does, so that a process killed part
     * way leaves no journal to list and then fail to replay: [removeUnusedDirectories] removes what is left.
     */
    private fun deleteLogFirst(directory: File) {
        try {
            Journal.discard(directory.toPath())
        } catch (e: IOException) {
            runeLog("could not delete the journal in $directory: $e")
        }
        if (!directory.deleteRecursively()) runeLog("could not delete all of $directory")
    }

    /**
     * The journals set aside as kept, newest first, each with the key of the file its log's first record names, and the name of
     * the text recovered from it, if that has been written. One whose first record is damaged names no file, and is left where it
     * is. [Documents] runs it when the app starts, after [findJournals].
     */
    fun findKept(): List<FoundJournal> = privateDir.listFiles().orEmpty()
        .filter { KEPT in it.name }
        .mapNotNull { directory ->
            try {
                if (!Journal.exists(directory.toPath())) return@mapNotNull null
                FoundJournal(Journal.peek(directory.toPath()).uri, directory, KeptJournal.findRecovered(directory))
            } catch (e: IOException) {
                runeLog("the kept journal in $directory names no file, and is left there: $e")
                null
            }
        }.sortedByDescending { it.directory.name.substringAfterLast(KEPT).toLongOrNull() ?: 0L }

    /**
     * Sets aside the text typed into the document of the file [key] names, as a kept journal, which Home lists for it to be
     * recovered from, and returns its directory. The journal's log and add buffer, which are all the text needs, are copied into
     * a directory of their own, and the directory is then renamed to a kept journal's name, so that a kept journal is never found
     * part way. The journal itself is left as it was, for the caller to discard once it no longer needs it, so that one or the
     * other holds the edits whenever the app is killed or the power is cut: the copy, the staging directory's entries, and the
     * rename are each forced to storage before this returns. Flush the journal first.
     */
    fun keepText(key: String): File {
        val directory = journalDirectory(key)
        val now = System.currentTimeMillis()
        val staging = File(privateDir, "${directory.name}$KEEPING$now")
        val kept = File(privateDir, "${directory.name}$KEPT$now")
        try {
            Journal.copyText(directory.toPath(), staging.toPath())
            Files.move(staging.toPath(), kept.toPath(), StandardCopyOption.ATOMIC_MOVE)
            // Before the journal is discarded, so that a power cut never leaves the edits in neither.
            Journal.forceDirectory(privateDir.toPath())
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw e
        }
        return kept
    }

    /** Deletes the kept journal in [directory], with the text recovered from it. */
    fun deleteKept(directory: File) = deleteLogFirst(directory)

    /** Whether [key] names a file in [privateDir], as the text recovered from a kept journal is. */
    fun isPrivate(key: String): Boolean = key.startsWith(privateDir.path + File.separator)

    companion object {
        /**
         * In the name of a journal's directory once it has been set aside, unreplayed, under a name nothing deletes but discarding
         * it on Home, followed by when it was set aside, in milliseconds since the epoch.
         */
        const val KEPT = "-kept-"

        /**
         * In the name of a directory a reload copies a journal's text into before renaming it to a kept journal's name ([keepText]),
         * which the app deletes when it starts, followed by when it was set aside.
         */
        const val KEEPING = "-keeping-"

        /** [copyLimit] unless changed: 64 MB, until copying has been timed on the phone. */
        const val DEFAULT_COPY_LIMIT = 64L shl 20
    }
}

/**
 * A journal an earlier process left in [directory], for the file [key] names, and for a kept journal, the name of the text
 * recovered from it, if that has been written.
 */
class FoundJournal(val key: String, val directory: File, val recovered: String? = null)

/**
 * An open document: its file, the text as edited, and what the screens show about it. It lives in the app's [Documents], not in
 * the screen that shows it, so it stays open, with its edits and undo history, when the editor is left for Home.
 *
 * The document reads its originals through [PageCache]s, which keep their pages in the document's [pages], and read the pages
 * the editor asks for while it draws on a background thread. Its edits, undos, and saves are recorded in a [Journal], kept in a
 * directory of its own in [DocumentHost.privateDir] and written to storage after each pause in typing and when the app goes to
 * the background, so that opening the file after the app was killed brings them back. Saving writes the text to a private copy, which becomes the original, and then copies it to the file. The
 * document, its undo history, and its journal last until it is closed.
 */
@Stable
class OpenDocument internal constructor(val file: DocumentFile, private val host: DocumentHost, raw: ByteSource?, stamp: FileStamp?) : ListedDocument {
    override val key: String get() = file.key

    /** The file's name as it was when the document opened, and as [describeFile] finds it afterwards. */
    override var name: String by mutableStateOf(file.name)
        private set
    override val location: String get() = file.location

    /** Markdown and MDX are set in a proportional font, which suits prose; everything else in a monospaced one. */
    val monospace: Boolean = !isMarkdown(file.typeName)

    // Declared before [document], since opening it can set them.

    /** The file's stamp when it was opened or last saved, or for a document opened without its file, as its journal records it. */
    private var stamp: FileStamp? = stamp

    /** [stamp], for a move to open the document again with. */
    internal val recordedStamp: FileStamp? get() = stamp

    private val reader: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "pages-$name").apply { isDaemon = true } }

    /**
     * Checks the file's stamp, saves, and finally closes the document, in order. A provider that stops answering holds up only
     * this document's own work on its file, and cancelling a save replaces the thread, in case the provider never answers it.
     */
    private var fileThread: ExecutorService = host.fileThread(name)
    private val journalDir = host.journalDirectory(key)

    /** Coalesces arrivals, so that many pages read together lay the editor out once. */
    private val arrivalPosted = AtomicBoolean(false)

    /**
     * The pages of the document's originals kept in memory. The pages the editor asks for while it draws are read on [reader], and
     * a read of the newest original that fails is taken for the file having changed on disk.
     */
    val pages =
        PagePool(
            reader = reader,
            onArrived = {
                if (arrivalPosted.compareAndSet(false, true)) {
                    host.main.post {
                        arrivalPosted.set(false)
                        if (released) return@post
                        fillLineCounts()
                        listener?.onPagesArrived()
                    }
                }
            },
            onFailed = { cache, e ->
                val reading = readings
                host.main.post { if (!released && reading == readings && cache === document.buffers.original?.cache) onChangedOnDisk("read failed: $e") }
            },
        )

    /**
     * The file the document was opened from, read until a copy of it or a save makes a file of Rune's own its original. Null if
     * the document opened without its file, as one whose journal records a copy or a save does.
     */
    private val held: HeldSource? = raw?.let(::HeldSource)
    private val fileSource: ByteSource? = held?.let(::closesWhenIdle)

    /** The download of a file in OneDrive that the document reads, if it reads one, which closing the document cancels. */
    private val download: OneDriveDownload? = raw as? OneDriveDownload

    /**
     * The download the document waits for to become its original, as a copy made on opening does (see [startCopy]), until it does or
     * stops. Main thread only, once the document is listed.
     */
    private var downloading: OneDriveDownload? by mutableStateOf(download)

    /** Whether the file in OneDrive the document reads is still arriving. */
    val isArriving: Boolean get() = downloading != null

    /**
     * Whether the document holds only part of its file in OneDrive: while it arrives, and once it has stopped arriving, when a
     * resume may yet bring the rest ([resumeArrival]).
     */
    val isPartial: Boolean get() = isArriving || arrivalStopped != null

    /**
     * Whether the document reads the file it was opened from, as it does until a copy made on opening (see [startCopy]) or a save
     * makes a file of Rune's own its original.
     */
    var readsFile = true
        private set

    /**
     * Whether the text reads the file itself, which another app can change under it, rather than a file of Rune's own or a download
     * of a file in OneDrive, which holds the file as it was opened. A change to the file then stops reading it ([onChangedOnDisk]).
     */
    private val readsChangingFile: Boolean get() = readsFile && download == null

    /**
     * Whether the file has changed on disk since it was opened or last saved, found while the document reads a file of Rune's own
     * rather than the file, so that it goes on showing the text as it was. The next save asks before overwriting the change.
     */
    var fileChanged by mutableStateOf(false)
        private set

    /**
     * Why a file in OneDrive stopped arriving before it was whole, as the line under the name says it, if it did once the editor
     * showed it. The document keeps the bytes that arrived, and stops reading beyond them, as it does a file that changed on disk.
     */
    var arrivalStopped: String? by mutableStateOf(null)
        private set

    /**
     * Whether the document's edits were put back on a file that another device changed while Rune was killed, so that they may
     * not be where they were meant to be, and have been neither checked ([markReviewed]) nor saved (see [Document.suspect]).
     */
    override var suspect by mutableStateOf(false)
        private set

    /**
     * Why the unsaved edits kept for the file could not be restored, if they could not. A document that opened with its file opens
     * without them; one that did not fails to open ([JournalSetAsideException]).
     */
    var recoveryFailure: String? = null
        private set

    /** Where the journal that could not be replayed was set aside, if one was. */
    var keptDirectory: File? = null
        private set

    val document: Document = openDocument()

    /** The flavour of Markdown the file is highlighted as, and whose lists Enter continues, or null for a file that is neither. */
    val dialect: Dialect? = Dialect.forFileName(file.typeName)

    /**
     * Highlights the document on a thread of its own until [release]. Lexing the lines around the screen keeps the pages it reads,
     * and lexing on through the document while idle keeps none, since it would otherwise evict those around the screen. A failed
     * read stops it until the file's download is resumed, and is logged; any other exception that stops it is a bug, logged with
     * its stack trace.
     */
    private val highlighter: Highlighter? =
        dialect?.let {
            Highlighter(it, document.tree) { e ->
                runeLog("highlighting $name stopped: ${if (e is IOException) e.toString() else e.stackTraceToString()}")
            }
        }

    /** The highlighting known for the current version, around where the editor last asked for it. */
    private var highlights: Highlights? = null

    /** The revision last reported to the highlighter. */
    private var reportedRevision = document.revision

    /** Where the editor was, so that it returns there. It opens at the start, unless the open asked for somewhere else. */
    var position: EditorPosition = EditorPosition.at(0)

    /** The editor view showing this document, if one is. */
    var listener: DocumentListener? = null

    override var dirty by mutableStateOf(document.isModified)
        private set
    var canUndo by mutableStateOf(document.canUndo)
        private set
    var canRedo by mutableStateOf(document.canRedo)
        private set
    var hasSelection by mutableStateOf(false)
        private set
    var changedOnDisk by mutableStateOf(false)
        private set
    var saveState: SaveState by mutableStateOf(SaveState.Idle)
        private set

    override val isSaving: Boolean get() = saveState is SaveState.Saving || saveState is SaveState.Recreating

    /**
     * When a reload of the file began ([Documents.reload]), in [SystemClock.elapsedRealtime] milliseconds, until the new version
     * replaces this document, or the reload fails or is cancelled. Meanwhile the document takes no edits and no save, and its
     * journal records nothing, so that the edits a reload sets aside are all it has.
     */
    var reloadingSince: Long? by mutableStateOf(null)
        private set

    override val isReloading: Boolean get() = reloadingSince != null

    /**
     * Whether the reload in progress can still be cancelled, as it can until it begins to close this document, once its file has
     * opened again and its edits have been set aside.
     */
    var canCancelReload by mutableStateOf(false)
        private set

    /** How many overlaps the current version has still to settle (see [Document.overlaps]). */
    var openOverlaps by mutableIntStateOf(document.overlaps.open.size)
        private set

    override val overlapsOpen: Boolean get() = openOverlaps > 0

    /** How many of the new version's changes the merge that opened the overlaps brought in, for as long as they are marked. */
    var mergedChanges by mutableIntStateOf(document.overlaps.marks.count { it.kind == Mark.Kind.MERGED })
        private set

    /** Whether every overlap has been settled and the settling is not yet saved, as a mark of an overlap resolved shows. */
    var overlapsResolved by mutableStateOf(false)
        private set

    /**
     * How many of the edits conflict with the file's changes, as a reload found before it stopped to ask about the change, or null
     * if that is not known, as when a save found the change. Cleared once the bar stops asking.
     */
    var conflictOverlaps: Int? by mutableStateOf(null)
        private set

    /**
     * Whether putting the edits back on the file's new version gave up, as it does beyond its limits ([Merge]), so that the bar
     * asks about the change with Resolve disabled. Cleared once the bar stops asking.
     */
    var mergeRefused by mutableStateOf(false)
        private set

    /** Why the bar that asks about a change to the file has Resolve disabled ([cannotResolve]). */
    enum class CannotResolve {
        /** The file stopped arriving from OneDrive before it was whole, which the line under the name says already. */
        ARRIVAL_STOPPED,

        /** The text still reads the file, which its stamp shows has changed under it, as a file too large to copy can. */
        STILL_READING,

        /** The text stopped reading the file, as when a read of it failed. */
        STOPPED_READING,

        /** The stamp of the version opened or last saved is not known, as after a write to the file that stopped part way. */
        VERSION_UNKNOWN,

        /** The document moved to a file made in place of one deleted from OneDrive, which holds none of it until a save is done. */
        NOT_YET_SAVED,

        /** Putting the edits back gave up ([mergeRefused]). */
        TOO_MANY_CHANGES,

        /** There are no unsaved edits to put back. */
        NO_EDITS,
    }

    /**
     * Why the bar that asks about a change to the file cannot offer Resolve, or null if it can, as it can while the document has
     * unsaved edits that a reload can put back on the new version, and putting them back has not given up.
     */
    val cannotResolve: CannotResolve?
        get() = when {
            arrivalStopped != null -> CannotResolve.ARRIVAL_STOPPED
            changedOnDisk && !stampChanged -> CannotResolve.STOPPED_READING
            readsFile -> CannotResolve.STILL_READING
            changedOnDisk -> CannotResolve.STOPPED_READING
            stamp == null -> CannotResolve.VERSION_UNKNOWN
            document.fileOriginal == null -> CannotResolve.NOT_YET_SAVED
            mergeRefused -> CannotResolve.TOO_MANY_CHANGES
            !dirty -> CannotResolve.NO_EDITS
            else -> null
        }

    /** Whether the bar that asks about a change to the file may offer Resolve ([cannotResolve]). */
    val canResolve: Boolean get() = cannotResolve == null

    /** What a download that ended during a reload was to do, which a reload that fails or is cancelled then does. */
    private var deferredDownload: (() -> Unit)? = null

    /** How much of the file the line index has read, from 0 to 1. */
    var indexed by mutableFloatStateOf(0f)
        private set
    var lineCount: Long? by mutableStateOf(null)
        private set

    @Volatile
    private var indexCancelled = false

    /** Whether a thread is building the line index, so that only one ever does. Main thread only. */
    private var indexing = false

    /**
     * How many times reading has started again after it stopped, as a resumed download makes it ([resumeArrival]), so that a failed
     * read reported from before then does not stop it again. Written on the main thread.
     */
    @Volatile
    private var readings = 0

    /** Whether a resume of the download that stopped is in progress and has yet to find the file unchanged. Main thread only. */
    private var resuming = false

    /** The save in progress, if one is. */
    private var saving: SaveAttempt? = null

    /** The making of the file again, while [SaveState.Recreating], if it is being made. Main thread only. */
    private var recreating: Remaking? = null

    /**
     * The last save, if whether the file holds it is unknown (see [leftUnconfirmed]), until a later save begins or the file is
     * found to hold it. Main thread only.
     */
    private var unconfirmed: Save? = null

    /** The copy of the file being made, if one is, which a save or closing the document cancels. */
    private var copying: CopyAttempt? = null

    /** Whether the document has been closed, after which nothing it started finishes. */
    private var released = false

    /** The version the journal was last asked to keep, so that only a change to the text waits for a pause to flush it. */
    private var editedRevision = document.revision
    private val flushAfterPause = Runnable { flushJournal() }

    /** When the file was asked to open, for timing the editor's first frame of text. */
    var openedAt = SystemClock.elapsedRealtimeNanos()
        internal set

    /**
     * Replays the journal an earlier process left for the file, or starts one if there is none to replay. A journal that needed no
     * file but could not be replayed has been set aside, and the file was not opened to open without it, so this throws
     * [JournalSetAsideException].
     */
    private fun openDocument(): Document {
        val directory = journalDir.toPath()
        if (Journal.exists(directory)) recover(directory)?.let { return it }
        if (fileSource == null) {
            val kept = keptDirectory ?: throw IOException("$name was not opened, and has no journal to replay")
            throw JournalSetAsideException(
                kept,
                recoveryFailure ?: "Could not reopen $name with its unsaved edits. They are kept, listed as Edits not put back.",
            )
        }
        val identity = OriginalIdentity(key, fileSource.size, stamp?.lastModified, stamp?.tag)
        val journal = Journal.create(directory, identity, pages, openSaved = ::openSaved)
        return Document(Buffers(OriginalBuffer(PageCache(fileSource, pages))), journal = journal)
    }

    /**
     * Rebuilds the document, with its edits and undo history, from the journal in [directory]. A journal that cannot be replayed,
     * as when the file has changed since it was made, is moved aside and kept, never deleted; [recoveryFailure] says so, and this
     * returns null for the file to open without it.
     */
    private fun recover(directory: Path): Document? {
        val started = SystemClock.elapsedRealtime()
        val opened = ArrayList<ByteSource>()
        var readsTheFile = false
        val document =
            try {
                // A file changed since the journal last read it has the journal replayed onto it as it now is.
                val current = fileSource?.let { OriginalIdentity(key, it.size, stamp?.lastModified, stamp?.tag) }
                Journal.recover(directory, pages, openSaved = { openSaved(it).also(opened::add) }, current = current) {
                    readsTheFile = true
                    fileSource ?: throw IOException("the journal reads the file, which was not opened")
                }
            } catch (e: Exception) {
                opened.forEach { val _ = runCatching { it.close() } }
                val kept = File(journalDir.parentFile, "${journalDir.name}${DocumentHost.KEPT}${System.currentTimeMillis()}")
                Files.move(directory, kept.toPath(), StandardCopyOption.ATOMIC_MOVE)
                keptDirectory = kept
                runeLog("journal of $name could not be replayed, and is kept in $kept: $e")
                val why =
                    when (e) {
                        is SourceChangedException -> "it has changed since"
                        is EditsDoNotFitException -> "it has changed since, too much for them to be put back"
                        else -> e.message ?: e::class.java.simpleName
                    }
                recoveryFailure = "Could not reopen $name with its unsaved edits: $why. They are kept, listed as Edits not put back."
                return null
            }
        // The file as it is now, which a journal that no longer reads it need not match.
        val now = stamp
        stamp = document.journal!!.identity.stamp
        // After a save, or once the file has been copied, the original is a file in the journal's directory, and the file is not read.
        if (!readsTheFile) {
            fileSource?.close()
            downloading = null
            readsFile = false
            if (now != null && stamp?.differsFrom(now) == true) fileChanged = true
        }
        suspect = document.suspect
        runeLog(
            "journal of $name replayed length=${document.length} modified=${document.isModified} suspect=$suspect " +
                "ms=${SystemClock.elapsedRealtime() - started}",
        )
        return document
    }

    /** Opens a file that saving wrote, which becomes the original, to read as the file itself is read. */
    private fun openSaved(path: Path): ByteSource = closesWhenIdle(FileChannelByteSource.open(path))

    /**
     * Reads, on the calling thread, the pages the editor needs to show the first screen from [at], which is [position]'s unless
     * given. Called before it is shown.
     */
    internal fun loadFirstScreen(at: Long = position.jump ?: position.anchor.start) {
        val tree = document.tree
        val from = (at - PageCache.DEFAULT_PAGE_SIZE / 8).coerceIn(0, tree.length)
        val to = (at + PageCache.DEFAULT_PAGE_SIZE / 4).coerceIn(from, tree.length)
        // Through the document rather than the file, whose offsets differ from the document's once a journal has been replayed.
        tree.read(from, ByteArray((to - from).toInt()), 0, (to - from).toInt())
    }

    /**
     * Updates what the screens show after the editor changed the text or the selection, and flushes the journal once the text
     * has gone a pause without changing. Called on the main thread.
     */
    fun onEdited(hasSelection: Boolean) {
        reportChanges()
        dirty = document.isModified
        refreshOverlaps()
        canUndo = document.canUndo
        canRedo = document.canRedo
        lineCount = document.tree.lineCount
        revision = document.revision
        this.hasSelection = hasSelection
        if (document.revision != editedRevision) {
            editedRevision = document.revision
            host.main.removeCallbacks(flushAfterPause)
            host.main.postDelayed(flushAfterPause, Document.PAUSE_MILLIS)
        }
    }

    private fun refreshOverlaps() {
        val overlaps = document.overlaps
        openOverlaps = overlaps.open.size
        mergedChanges = overlaps.marks.count { it.kind == Mark.Kind.MERGED }
        overlapsResolved = overlaps.open.isEmpty() && overlaps.marks.any { it.kind == Mark.Kind.RESOLVED }
        if (overlaps.marks.isEmpty() != marksShown.isEmpty()) listener?.onMarksChanged()
        marksShown = overlaps.marks
    }

    // The marks [refreshOverlaps] last found, to tell the editor when they go.
    private var marksShown: List<Mark> = emptyList()

    /**
     * Fills in the line counts that waited for pages now read. Counting lines on the main thread uses only the pages the cache
     * holds, so a count that needs another, as an edit that splits a piece of the file far from where the piece starts can, is
     * unknown until its page arrives.
     */
    private fun fillLineCounts() {
        if (indexed < 1f || document.tree.lineCount != null) return
        val revision = document.revision
        document.onLineIndexReady()
        if (document.revision == revision) return
        onEdited(hasSelection)
        listener?.onLineIndexReady()
    }

    /** What the line under the name says in place of its usual state, such as why Copy refused, until [clearNotice]. */
    var notice: String? by mutableStateOf(null)
        private set

    /** Whether [notice] takes the whole line under the name, leaving out the line count, to leave room on the phone. */
    var noticeTakesLine by mutableStateOf(false)
        private set

    // Whether the notice is one [announce] gave, which the next change to the text clears.
    private var announced = false

    /**
     * Says [message] in the line under the name, as when Copy refuses a selection, until [clearNotice]; [wholeLine] leaves out the
     * line count.
     */
    fun refuse(message: String, wholeLine: Boolean = false) {
        notice = message
        noticeTakesLine = wholeLine
        announced = false
    }

    /**
     * Says [message] in the line under the name until the text is next edited ([clearAnnouncement]), as Reload does; [wholeLine]
     * leaves out the line count.
     */
    internal fun announce(message: String, wholeLine: Boolean = false) {
        notice = message
        noticeTakesLine = wholeLine
        announced = true
    }

    fun clearNotice() {
        notice = null
        noticeTakesLine = false
        announced = false
    }

    /** Clears what [announce] said, as the editor does when the text is edited, undone, or redone. */
    fun clearAnnouncement() {
        if (announced) clearNotice()
    }

    // Each read for Copy has a number, so that only the latest puts its text on the clipboard. Main thread only.
    private var textReads = 0

    /**
     * Reads [from] until [to] of [version] as text on a thread of its own, which a provider that has stopped answering holds up
     * alone, and then calls [onRead] with it on the main thread, unless a later read has been asked for since, or the document has
     * closed. Copy uses it, so that the main thread never waits on storage.
     */
    fun readText(version: PieceTree, from: Long, to: Long, onRead: (String) -> Unit) {
        val read = ++textReads
        thread(name = "copy-$name", isDaemon = true) {
            val text =
                try {
                    String(version.bytes(from, (to - from).toInt()), Charsets.UTF_8)
                } catch (e: IOException) {
                    host.main.post { if (!released) onChangedOnDisk("copy could not read the file: $e") }
                    return@thread
                } catch (e: Exception) {
                    // Anything left uncaught on this thread would end the app.
                    runeLog("reading text of $name to copy failed: $e")
                    host.main.post { if (!released) refuse("Could not copy: ${e.message ?: e::class.java.simpleName}") }
                    return@thread
                }
            host.main.post { if (!released && read == textReads) onRead(text) }
        }
    }

    /**
     * Counts the words and characters of [version], and of [from] until [to] in it and the text before and after, on a thread of
     * its own, reading around the page cache as saving does, so that neither the main thread nor the pages on screen are touched.
     * The counts arrive on the main thread as each is made, unless the count is cancelled or the document closes. A read that fails
     * stops the count, which says why, as the file having changed or only part of it having arrived; the page cache tells the
     * document of the failure, as it does for any read. Nothing thrown escapes the thread.
     */
    fun countWords(version: PieceTree, from: Long, to: Long): WordCounting {
        val counting = WordCounting(hasSelection = from != to)
        val length = version.length
        thread(name = "count-$name", isDaemon = true) {
            fun post(action: () -> Unit) = host.main.post { if (!released && !counting.cancelled) action() }
            val buffer = ByteArray(WordCounting.CHUNK)
            var read = 0L
            var reported = 0f
            val progress = { n: Long ->
                read += n
                val fraction = if (length == 0L) 1f else read.toFloat() / length
                // Often enough for the percentage to move, and no more.
                if (fraction - reported >= 0.01f) {
                    reported = fraction
                    post { counting.fraction = fraction }
                }
            }
            try {
                val selection = WordCounting.count(version, from, to, counting, buffer, progress) ?: return@thread
                post { counting.selection = selection }
                val after = WordCounting.count(version, to, length, counting, buffer, progress) ?: return@thread
                post { counting.after = after }
                val before = WordCounting.count(version, 0, from, counting, buffer, progress) ?: return@thread
                val file = before.join(selection).join(after)
                post {
                    counting.before = before
                    counting.file = file
                    counting.fraction = 1f
                }
            } catch (e: IOException) {
                // A read of the file that fails is reported to the document by the read itself; the box says only why it stopped.
                runeLog("counting the words of $name could not read the file: $e")
                post {
                    // A download that stopped part way has the line under the name say so, and stops reads beyond what arrived.
                    counting.failed =
                        when {
                            e is DownloadStoppedException || arrivalStopped != null -> "Couldn't count: only part of the file arrived"
                            e is SourceChangedException -> "Couldn't count: the file changed"
                            else -> "Couldn't count: the file couldn't be read"
                        }
                }
            } catch (e: Exception) {
                // Anything left uncaught on this thread would end the app.
                runeLog("counting the words of $name failed: $e")
                post { counting.failed = "Couldn't count: ${e.message ?: e::class.java.simpleName}" }
            }
        }
        return counting
    }

    // Each search for a line has a number, so that only the latest reports, and a search overtaken stops scanning. Written on the
    // main thread, and by closing, and read by the search's thread.
    @Volatile
    private var lineSearch = 0

    /**
     * Finds the line holding [offset] in [version] on a thread of its own, as [readText] reads, for a line too long to find on the
     * main thread, and then calls [onFound] with its start and end, line break included, on the main thread. It reports nothing if
     * a later search has been asked for since, or [cancelLineSearch] called, or the document has closed, and stops scanning as soon
     * as it can once overtaken. A read that fails is taken for the file having changed on disk, and nothing thrown escapes the
     * thread.
     */
    fun findLine(version: PieceTree, offset: Long, onFound: (start: Long, end: Long) -> Unit) {
        val search = ++lineSearch
        thread(name = "line-$name", isDaemon = true) {
            val overtaken = { lineSearch != search }
            try {
                val start = version.lineStartOf(offset, stop = overtaken) ?: return@thread
                val end = version.lineEndOf(offset, stop = overtaken) ?: return@thread
                host.main.post { if (!released && search == lineSearch) onFound(start, end) }
            } catch (e: IOException) {
                host.main.post { if (!released) onChangedOnDisk("finding a line could not read the file: $e") }
            } catch (e: Exception) {
                runeLog("finding a line in $name failed: $e")
            }
        }
    }

    /** The search of this document under way, while the search bar is open over it, or null. */
    var search: DocumentSearch? by mutableStateOf(null)
        private set

    /**
     * Searches the document for [query], from [cursor], cancelling any other search of it, or goes on with the search under way if it
     * is for the same pattern and toggles. Called on the main thread.
     */
    fun search(query: SearchQuery, cursor: Long): DocumentSearch {
        reportChanges()
        search?.let { if (it.query.pattern == query.pattern && it.query.options == query.options && it.failure == null) return it }
        search?.stop()
        return startSearch(query, cursor).also { listener?.onSearchChanged() }
    }

    private fun startSearch(query: SearchQuery, cursor: Long, reveal: Boolean = true): DocumentSearch = DocumentSearch(
        query,
        document.tree,
        cursor,
        name,
        host.main,
        onFound = { listener?.onSearchChanged() },
        onMoved = { listener?.onSearchMoved(it.start, it.end) },
        reveal = reveal,
    ).also { search = it }

    /** Stops the search under way, if any. */
    fun stopSearch() {
        search?.stop()
        search = null
        listener?.onSearchChanged()
    }

    /** Drops the line [findLine] is looking for, if any, as when the selection changes before it is found. */
    fun cancelLineSearch() {
        lineSearch++
    }

    /** Whether the document is highlighted, as Markdown and MDX are. */
    val highlighted: Boolean get() = dialect != null

    /** The document's revision as the screens last heard of it, which changes with every edit, undo, and redo. */
    var revision by mutableLongStateOf(document.revision)
        private set

    // The version [changes] were last found in, and what they were.
    private var changesOf: PieceTree? = null
    private var changesFound: List<Difference> = emptyList()

    /**
     * Where the current version differs from the original, in order, for checking edits put back on a changed file: each run of
     * inserted text, and each place where bytes of the original were deleted (see [PieceTree.differencesFrom]). Found from the
     * pieces alone, without reading the document, and kept until the version changes.
     */
    fun changes(): List<Difference> {
        val tree = document.tree
        if (tree !== changesOf) {
            changesFound = document.buffers.original?.let(tree::differencesFrom).orEmpty()
            changesOf = tree
        }
        return changesFound
    }

    /** Records that the edits put back on a changed file have been checked, which the journal keeps. */
    fun markReviewed() {
        if (!suspect) return
        document.markReviewed()
        suspect = false
        runeLog("edits to $name checked")
        flushJournal()
    }

    /**
     * Reports the change to the document since the last report to the highlighter and the search, and moves [highlights] with it: the
     * document's [Document.lastChange] if it is the only change since, and otherwise a change whose extent is not known. Called
     * on the main thread after each change, and before the highlighting is read or asked for, so that a change nothing reported
     * is caught up then.
     */
    fun reportChanges() {
        val revision = document.revision
        if (revision == reportedRevision) return
        val change = if (revision == reportedRevision + 1) document.lastChange else null
        highlighter?.change(document.tree, change)
        highlights = change?.let { highlights?.edited(it, document.tree) }
        search?.let { running ->
            if (change != null) {
                running.edited(change, document.tree)
            } else {
                // A change whose extent is not known, as a reload makes, starts the search over.
                running.stop()
                startSearch(running.query, running.current?.start ?: 0, reveal = false)
            }
        }
        reportedRevision = revision
    }

    /** The highlighting known for the current version, after any change not yet reported; null if none is known. */
    fun highlights(): Highlights? {
        reportChanges()
        return highlights
    }

    /**
     * Asks for [lineCount] lines of the current version from [start], a line start, to be highlighted on the highlighter's
     * thread, and again once they are exact if they were not. As each result arrives, [highlights] takes it if it is for the
     * current version, and drops it if not, and then [onArrived] is called, on the main thread, either way. Does nothing for a
     * document that is not highlighted.
     */
    fun requestHighlighting(start: Long, lineCount: Int, onArrived: () -> Unit) {
        reportChanges()
        val highlighter = highlighter ?: return
        highlighter.request(document.tree, start, lineCount) { result ->
            val arrived = Highlights.of(result)
            host.main.post {
                if (released) return@post
                reportChanges()
                if (arrived.version === document.tree) highlights = arrived
                onArrived()
            }
        }
    }

    /**
     * Writes the journal to storage in the background, once the document has edits for it to keep. A document never edited
     * leaves no journal behind.
     */
    internal fun flushJournal() {
        host.main.removeCallbacks(flushAfterPause)
        if (released || !(document.canUndo || document.canRedo)) return
        document.journal?.flushInBackground { e -> runeLog("journal flush failed: $name: $e") }
    }

    /**
     * Whether reading the file stopped because its stamp was found changed while the text still read it ([onChangedOnDisk]), rather
     * than because a read of it failed.
     */
    var stampChanged = false
        private set

    /**
     * The file has changed on disk, as its stamp shows if [stampChanged], or a read of it failed: reading stops, and the editor keeps
     * drawing what it has.
     */
    fun onChangedOnDisk(why: String, stampChanged: Boolean = false) {
        if (changedOnDisk) return
        this.stampChanged = stampChanged
        runeLog("file changed on disk: $name: $why")
        document.buffers.original?.cache?.stop()
        indexCancelled = true
        changedOnDisk = true
        listener?.onChangedOnDisk()
    }

    /**
     * Asks for the file's name and stamp on the document's file thread, for a document that opened without its file, as one whose
     * journal records a copy or a save does. Until then it goes by the name the recent files remember, or a stand-in from its key; a
     * name that differs is shown from then on, and [onDescribed] hears of it, as it does of the folder a file in OneDrive is in. A
     * change to the file is found as on returning to the foreground ([checkForChanges]). A provider that fails to answer, or
     * answers nothing, changes nothing.
     */
    internal fun describeFile(onDescribed: () -> Unit) {
        fileThread.execute {
            try {
                file.describe()
            } catch (e: Exception) {
                // A provider can throw anything across Binder, and an exception left uncaught on this thread would end the app.
                runeLog("could not ask for the name of $name: $e")
                return@execute
            }
            val described = file.name
            host.main.post {
                if (released || (described == name && file !is OneDriveFile)) return@post
                name = described
                onDescribed()
            }
        }
        checkForChanges()
    }

    /**
     * Whether the file can be renamed from its editor: a file in OneDrive, while the document is neither saving nor reloading, and
     * once the whole file has arrived ([isPartial]). Renaming a file on the phone is not built.
     */
    val canRename: Boolean get() = file is OneDriveFile && !isSaving && !isReloading && !isPartial

    /**
     * Records that Rune renamed the file in OneDrive to [newName]. [before] is the file's stamp just before the rename, and [after]
     * the one the rename left. If the stamp recorded is still [before]'s, by its tag, the file had not changed since it was opened or
     * last saved, and [after] is recorded in its place, so that a tag the rename changed is not taken for a change by the next save.
     * Otherwise the stamp stays, and the next save finds the change as it would have.
     */
    internal fun renamed(newName: String, before: FileStamp, after: FileStamp) {
        (file as? OneDriveFile)?.renamed(newName)
        name = newName
        val recorded = stamp
        if (recorded?.tag != null && recorded.tag == before.tag && after.tag != null) stamp = after
    }

    /**
     * Checks the file's stamp, as on returning to the foreground. While the document reads the file itself ([readsChangingFile]), a
     * change is treated as [onChangedOnDisk] treats it. While it reads a file of Rune's own, or the download of a file in OneDrive,
     * which holds the file as it was opened, a change only sets [fileChanged], since the text shown is still whole, and the next
     * save asks before overwriting the change. A stamp that cannot be had changes nothing.
     *
     * After a save whose outcome was unknown ([unconfirmed]), it first asks whether the file holds that save, which then counts as
     * done, rather than as a change.
     */
    internal fun checkForChanges() {
        // A file in OneDrive that is still arriving is checked by its download, which holds the file as it was opened.
        if (saving != null || changedOnDisk || downloading != null || isReloading) return
        val before = stamp ?: return
        val pending = unconfirmed
        fileThread.execute {
            if (pending != null) {
                val held =
                    try {
                        file.holdsUnconfirmedWrite()
                    } catch (e: Exception) {
                        // A provider can throw anything across Binder, and an exception left uncaught on this thread would end the app.
                        runeLog("could not ask whether $name holds its last save: $e")
                        null
                    }
                if (held != null) {
                    host.main.post { if (unconfirmed === pending && saving == null && !released) confirmed(pending, held) }
                    return@execute
                }
            }
            val now =
                try {
                    file.stamp()
                } catch (e: Exception) {
                    // A provider can throw anything across Binder, and an exception left uncaught on this thread would end the app.
                    runeLog("could not ask for the stamp of $name: $e")
                    null
                } ?: return@execute
            if (!before.differsFrom(now)) return@execute
            host.main.post {
                if (stamp != before || released) return@post
                if (readsChangingFile) {
                    onChangedOnDisk("stamp $before is now $now", stampChanged = true)
                } else if (!fileChanged) {
                    runeLog("file changed on disk: $name, which shows its own copy: stamp $before is now $now")
                    fileChanged = true
                }
            }
        }
    }

    /**
     * Copies the file into the journal's directory, if it is no larger than [DocumentHost.copyLimit], and makes the copy the
     * original once it is whole and the file has not changed, so that the journal never depends on the file, which another device
     * can change while Rune is killed. Called once the document is listed, so that the editor's first frame never waits for the
     * copy, which runs on a thread of its own. Until the copy is the original, the document reads, and its journal records
     * against, the file.
     *
     * The copy is skipped without room for itself and for a save after it, which needs room for its own file while the copy is
     * still the original. A save or closing the document cancels it, and a copy cancelled or failed deletes what it wrote.
     *
     * A file in OneDrive is not copied: its download, already in the journal's directory, becomes the original once it is whole
     * (see [downloaded]).
     */
    internal fun startCopy() {
        if (!readsFile || released) return
        downloading?.let { download ->
            download.finished.whenComplete { result, _ -> host.main.post { downloaded(download, result) } }
            return
        }
        if (changedOnDisk || copying != null) return
        val file = document.buffers.original?.cache ?: return
        if (file.size > host.copyLimit) return
        val journal = document.journal ?: return
        val attempt = CopyAttempt(journal.newCopyFile(), stamp)
        copying = attempt
        host.opens.execute { copy(attempt, file, journal) }
    }

    /**
     * Writes [attempt]'s copy of the file, which [source] reads, into [journal]'s directory, and checks the file's stamp
     * afterwards. Runs on a thread of its own.
     */
    private fun copy(attempt: CopyAttempt, source: PageCache, journal: Journal) {
        if (attempt.isCancelled) return
        val size = source.size
        val free = journal.usableSpace
        if (free < 2 * size) {
            runeLog("copy of $name skipped: it needs ${2 * size} bytes free, for itself and a save, and $free are")
            host.main.post { if (copying === attempt) copying = null }
            return
        }
        val started = SystemClock.elapsedRealtime()
        val written =
            try {
                writeCopy(attempt, source)
            } catch (e: IOException) {
                // A read of the file that failed also reports the file as changed, through the cache.
                runeLog("copy of $name failed: $e")
                false
            }
        val millis = SystemClock.elapsedRealtime() - started
        val now =
            try {
                if (written) file.stamp(attempt.signal) else null
            } catch (_: OperationCanceledException) {
                null
            } catch (e: Exception) {
                // A provider can throw anything across Binder, and an exception left uncaught on this thread would end the app.
                // Without the stamp the copy cannot be checked against the file, so it is discarded, and the document goes on reading
                // the file, as one too large to copy does. Failing to ask is no sign that the file has changed.
                runeLog("copy of $name discarded: could not ask for the file's stamp: $e")
                discardCopy(attempt)
                return
            }
        if (!written || attempt.isCancelled) {
            discardCopy(attempt)
            return
        }
        host.main.post { adoptCopy(attempt, now, millis) }
    }

    /**
     * Writes the copy, forced to storage. Returns false once [attempt] is cancelled. It reads the whole file, so it keeps none of
     * the pages it reads, which would evict those around the screen.
     */
    private fun writeCopy(attempt: CopyAttempt, source: PageCache): Boolean {
        if (attempt.isCancelled) return false
        FileChannel.open(attempt.target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val chunk = ByteArray(1 shl 20)
            var position = 0L
            while (position < source.size) {
                if (attempt.isCancelled) return false
                val n = minOf(chunk.size.toLong(), source.size - position).toInt()
                source.readThrough(position, chunk, 0, n)
                val buffer = ByteBuffer.wrap(chunk, 0, n)
                var at = position
                while (buffer.hasRemaining()) at += channel.write(buffer, at)
                position += n
            }
            channel.force(true)
        }
        return !attempt.isCancelled
    }

    /**
     * Makes [attempt]'s copy the original, if it is still wanted and the file's stamp, [now], shows no change since the document
     * opened. A change found here stops reading the file, as one found on returning to the foreground does.
     */
    private fun adoptCopy(attempt: CopyAttempt, now: FileStamp?, millis: Long) {
        // Cancelled since, by a save or by closing the document.
        if (copying !== attempt || released) {
            discardCopy(attempt)
            return
        }
        copying = null
        val before = attempt.stamp
        val changed = before != null && now != null && before.differsFrom(now)
        if (changed || changedOnDisk) {
            discardCopy(attempt)
            if (changed) onChangedOnDisk("stamp $before is now $now, after copying", stampChanged = true)
            return
        }
        try {
            document.adoptCopy(attempt.target)
        } catch (e: IOException) {
            runeLog("copy of $name could not be read: $e")
            discardCopy(attempt)
            return
        }
        readsFile = false
        // Pages the editor asked for and has yet to receive are read from the copy, if the file's reader has not begun them.
        listener?.onSourceChanged()
        val from = if (key.startsWith("content:")) key.toUri().authority else "path"
        runeLog("copy name=$name bytes=${document.buffers.original?.size} ms=$millis from=$from")
        // So that the journal records the copy, once it has edits to keep.
        flushJournal()
    }

    /**
     * Once [download] has ended, makes it the original if it is whole ([adoptDownload]), and goes on with a save asked for while
     * it arrived, unless it stopped before it was whole, which the line under the name then says.
     */
    private fun downloaded(download: OneDriveDownload, result: GraphResult<Downloaded>) {
        if (released || downloading !== download) return
        // Making the download the original is recorded in the journal, which records nothing while a reload sets its edits aside.
        if (isReloading) {
            deferredDownload = { downloaded(download, result) }
            return
        }
        adoptDownload(download, result)
        val attempt = saving ?: return
        if (arrivalStopped != null) {
            saving = null
            saveState = SaveState.Idle
        } else {
            check(attempt)
        }
    }

    /**
     * Makes [download] the original once it is whole, as [adoptCopy] does a copy, so that the journal records it and replays
     * without the network. The download holds the file as it was opened, which every edit was made against, so it becomes the
     * original whether or not the file has changed on OneDrive since, and if it has, [fileChanged] says so. A download that stopped
     * before it was whole leaves the document reading what arrived, and [arrivalStopped] says why. One whose answer ran past the
     * file's size, as for a file changed during it, may hold bytes of two versions, and the document stops reading it
     * ([onChangedOnDisk]).
     */
    private fun adoptDownload(download: OneDriveDownload, result: GraphResult<Downloaded>) {
        downloading = null
        if (result !is GraphResult.Success) {
            val reason = download.stoppedBecause
            if (reason != null) {
                OneDriveFile.stoppedMessage(reason)?.let { arrivalStopped = it }
                onChangedOnDisk("its download stopped at ${download.arrived} of ${download.size} bytes: $reason")
            } else if (result is GraphResult.ChangedDuringDownload) {
                // Every byte arrived, but the answer ran on past them, which shows the file changed during the download, so the
                // bytes may be of two versions.
                onChangedOnDisk("its download ran past its ${download.size} bytes", stampChanged = true)
            }
            // Otherwise every byte arrived but the download could not be finished, as when it could not be forced to storage: the
            // document goes on reading it, and its journal depends on the file.
            return
        }
        val journal = document.journal ?: return
        val target = journal.newCopyFile()
        try {
            if (!download.take(target)) return
            document.adoptCopy(target)
        } catch (e: IOException) {
            runeLog("download of $name could not become its original: $e")
            discardCopy(target)
            return
        }
        readsFile = false
        // Pages the editor asked for and has yet to receive are read from the download where it now is.
        listener?.onSourceChanged()
        val (opened, now) = result.value
        if (now != null && opened.differsFrom(now)) {
            runeLog("file changed on OneDrive while it downloaded: $name: stamp $opened is now $now")
            fileChanged = true
        }
        // So that the journal records the download as the original, once it has edits to keep.
        flushJournal()
    }

    /**
     * Resumes the file in OneDrive that stopped arriving before it was whole, if it stopped for a reason a resume can mend: the
     * sign-in needed, the phone full, or OneDrive refusing the rest (see [OneDriveFile.resume]). It goes on in the same file, with
     * the same journal, from where it stopped, once Graph shows the file unchanged; until then the document stays as it is, and a
     * file found changed or deleted says so. Returning to the foreground and signing in call it. Nothing happens while the document
     * is reloading, or a resume is already in progress. Main thread only.
     */
    fun resumeArrival() {
        val download = download ?: return
        if (released || resuming || isReloading || downloading != null || arrivalStopped == null) return
        val onedrive = file as? OneDriveFile ?: return
        resuming = true
        val attempt = onedrive.resume(download) { host.main.post { arrivalResumed(download) } }
        if (attempt == null) {
            resuming = false
            return
        }
        attempt.whenComplete { result, _ -> host.main.post { resumeEnded(download, result) } }
    }

    /**
     * The resumed [download] has found the file unchanged, and its missing bytes are on their way: the document reads the file
     * again, waits for the download to become its original as it did when it opened, and lays the editor out again.
     */
    private fun arrivalResumed(download: OneDriveDownload) {
        if (released || !resuming) return
        resuming = false
        readings++
        arrivalStopped = null
        changedOnDisk = false
        downloading = download
        document.buffers.original?.cache?.restart()
        startIndex()
        // Highlighting starts again from the version reported last, so that each change reported later follows the version before.
        reportChanges()
        highlighter?.restart(document.tree)
        // Pages the editor asked for while reading had stopped were never read.
        listener?.onSourceChanged()
    }

    /**
     * The resume of [download] has ended with [result]. One that found the file unchanged goes on as the download it resumed would
     * have ([downloaded]). One that ended before that leaves the document as it was, but says why anew if the reason has changed.
     */
    private fun resumeEnded(download: OneDriveDownload, result: GraphResult<Downloaded>) {
        if (released) return
        if (resuming) {
            resuming = false
            download.stoppedBecause?.let { reason -> OneDriveFile.stoppedMessage(reason)?.let { arrivalStopped = it } }
            return
        }
        downloaded(download, result)
    }

    /** Deletes what [attempt] wrote, off the main thread. Its file has a name of its own, so nothing else is touched. */
    private fun discardCopy(attempt: CopyAttempt) = discardCopy(attempt.target)

    /** Deletes the copy [target], off the main thread. */
    private fun discardCopy(target: Path) {
        host.opens.execute {
            try {
                Files.deleteIfExists(target)
            } catch (e: IOException) {
                runeLog("could not delete $target: $e")
            }
        }
    }

    /** Cancels the copy being made, if one is, which then deletes what it wrote. */
    private fun cancelCopy() {
        copying?.cancel()
        copying = null
    }

    /**
     * Saves the text as it is now to the file. A file changed on disk since it was opened or last saved is left alone, and
     * [saveState] becomes [SaveState.Conflict] for the editor to ask what to do. Unless [checked], a [suspect] document is not saved
     * either, and [saveState] becomes [SaveState.Unchecked]. Editing carries on while it saves, and [cancelSave] stops it. Given
     * [savedAs], the name of the file the document was saved as a new file from, the line under the name says so once it is saved.
     *
     * A file in OneDrive is saved once it has arrived, since its download is what the save reads, and is not saved at all once it
     * has stopped arriving, as the line under the name says ([arrivalStopped]).
     *
     * A document that has stopped reading its file ([changedOnDisk]) cannot be saved at all, since a save reads the pieces of the
     * file the text still holds, which the file no longer has. A change that the save's own check finds while the text still reads
     * the file stops reading it, as one found on returning to the foreground does. [saveState] becomes [SaveState.Conflict], for
     * the editor to offer Reload, which sets the edits aside, or Cancel.
     */
    fun save(checked: Boolean = false, savedAs: String? = null) {
        if (saving != null || recreating != null || released || isReloading) return
        this.savedAs = savedAs
        conflictOverlaps = null
        mergeRefused = false
        // A file in OneDrive that stopped arriving is not whole, which the line under the name says.
        if (arrivalStopped != null) return
        // Overlaps still to settle are never saved.
        if (document.hasOpenOverlaps) return
        if (changedOnDisk) {
            saveState = SaveState.Conflict
            return
        }
        if (suspect && !checked) {
            saveState = SaveState.Unchecked
            return
        }
        // The save's own file becomes the original, which the copy would have been.
        cancelCopy()
        val attempt = SaveAttempt(SystemClock.elapsedRealtime())
        saving = attempt
        saveState = SaveState.Saving(0f, attempt.started)
        // A file in OneDrive still arriving is the document's only source, which the save reads, so the save waits for its
        // download, which becomes the original first ([downloaded]).
        if (downloading == null) check(attempt)
    }

    /**
     * Goes on with [attempt] by comparing the file's stamp with the one recorded, unless the file finds a change itself as it is
     * written ([DocumentFile.checksAsItWrites]), and then writing it.
     */
    private fun check(attempt: SaveAttempt) {
        // Null when not known, as after a copy to the file stopped part way, whose partial write is no change to ask about.
        val before = stamp
        attempt.recorded = before
        if (file.checksAsItWrites) {
            write(attempt)
            return
        }
        fileThread.execute {
            val now =
                try {
                    file.stamp(attempt.signal)
                } catch (_: OperationCanceledException) {
                    // Cancel has said what became of the file.
                    return@execute
                } catch (e: Exception) {
                    // A provider can throw anything across Binder, and an exception left uncaught on this thread would end the app.
                    // Nothing has been written yet.
                    runeLog("save failed: $name: could not ask for the file's stamp: $e")
                    failed(attempt, "Could not save ${file.name}, which is unchanged: ${e.message ?: e::class.java.simpleName}")
                    return@execute
                }
            val changed = before != null && now != null && before.differsFrom(now)
            host.main.post {
                if (saving !== attempt) return@post
                if (changed) {
                    saving = null
                    // The text reads pieces of the file, which no longer holds them.
                    if (readsChangingFile) onChangedOnDisk("stamp $before is now $now, found by a save", stampChanged = true)
                    saveState = SaveState.Conflict
                } else {
                    write(attempt)
                }
            }
        }
    }

    /**
     * Leaves the conflict that [save] found without saving, or stops the save in progress without waiting for the file's provider.
     * [saveState] then says what became of the file: unchanged if the save had not yet begun to write it, or if the file is written
     * whole ([DocumentFile.writesWhole]) and the write had not yet sent what completes it, and otherwise perhaps incomplete, or for
     * a file written whole, perhaps saved ([leftUnconfirmed]), after either of which the document counts as unsaved until a save
     * finishes.
     */
    fun cancelSave() {
        recreating?.let { making ->
            if (making.committed) return
            recreating = null
            making.cancel()
            val waited = formatWait(SystemClock.elapsedRealtime() - making.since)
            runeLog("cancelled making $name again after $waited")
            saveState = SaveState.Failed("Save cancelled after $waited. Edits kept.")
            return
        }
        val attempt = saving
        if (attempt == null) {
            val asking = saveState is SaveState.Conflict || saveState is SaveState.Unchecked || saveState is SaveState.Deleted
            if (asking || saveState is SaveState.Failed) saveState = SaveState.Idle
            conflictOverlaps = null
            mergeRefused = false
            return
        }
        val reached = attempt.cancel()
        saving = null
        replaceFileThread()
        val waited = formatWait(SystemClock.elapsedRealtime() - attempt.started)
        runeLog("cancelled saving $name after $waited at ${reached.name.lowercase()}")
        when (reached) {
            // The file, written whole, may have taken all of the save, or none of it.
            Stage.COMMITTING -> leftUnconfirmed(checkNotNull(attempt.finished), CANCELLED_AT_END)

            Stage.COPYING -> if (file.writesWhole) {
                saveState = SaveState.Failed("Save cancelled after $waited; ${file.name} is unchanged")
            } else {
                leftIncomplete("Save cancelled after $waited; ${file.name} may be incomplete")
            }

            // The file is complete; only its new stamp is not known.
            Stage.COPIED -> saved(checkNotNull(attempt.finished), stamp = null)

            else -> {
                attempt.begun?.let(::abandonSave)
                saveState = SaveState.Failed("Save cancelled after $waited; ${file.name} is unchanged")
            }
        }
    }

    /** Writes the private copy of the text that the file is to hold, if there is room for it, on [fileThread], and then finishes the save. */
    private fun write(attempt: SaveAttempt) {
        // Undo can return to a version with overlaps still to settle while the file's stamp is checked.
        if (document.hasOpenOverlaps) {
            saving = null
            saveState = SaveState.Idle
            return
        }
        val save = document.beginSave()
        // Whether the file holds an earlier save no longer matters to which version counts as saved, once this one is written.
        unconfirmed = null
        attempt.begun = save
        attempt.enter(Stage.WRITING)
        fileThread.execute {
            val written =
                try {
                    if (!save.hasSpace()) {
                        failed(attempt, "Not enough space to save $name: it needs ${formatSize(save.bytesNeeded)} free")
                        return@execute
                    }
                    val progress = Progress(attempt, 0f)
                    save.write(progress = progress::report, cancelled = { attempt.isCancelled })
                } catch (e: IOException) {
                    runeLog("save failed: $name: $e")
                    failed(attempt, "Could not save: ${e.message}")
                    return@execute
                }
            // Not written only once cancelled, and Cancel has said what became of the file.
            if (written) host.main.post { if (saving === attempt) finish(attempt) }
        }
    }

    /** Ends [attempt], which failed before it asked to open the file for writing, removing any private copy it began, and says why. */
    private fun failed(attempt: SaveAttempt, message: String) {
        host.main.post {
            if (saving !== attempt) return@post
            saving = null
            attempt.begun?.let(::abandonSave)
            saveState = SaveState.Failed(message)
        }
    }

    /**
     * Abandons [save], whose write failed, was cancelled, or may still be stuck on its provider, without waiting for the write. Its
     * file is deleted on [fileThread], ahead of any later save's write.
     */
    private fun abandonSave(save: Save) {
        document.cancelSave(save)
        fileThread.execute { save.discard() }
    }

    /**
     * Makes the private copy [attempt] wrote the original, which the document reads from now on, and then, once the journal
     * records the save, writes it to the file.
     */
    private fun finish(attempt: SaveAttempt) {
        val save = checkNotNull(attempt.begun)
        document.finishSave(save)
        attempt.begun = null
        attempt.finished = save
        readsFile = false
        onEdited(hasSelection)
        // None of the new original's pages has been read, so the editor keeps the text on screen, which is the same, until they are.
        listener?.onSourceChanged()
        val journal = checkNotNull(document.journal)
        attempt.enter(Stage.RECORDING)
        fileThread.execute { writeToFile(attempt, journal, save) }
    }

    /**
     * Writes the private copy [save] wrote over the file with [DocumentFile.write], once the journal records the save, reporting
     * progress as the second half of the save. Runs on [fileThread], and once [attempt] is cancelled, makes no further call to the
     * provider and no further write.
     */
    private fun writeToFile(attempt: SaveAttempt, journal: Journal, save: Save) {
        val recording = SystemClock.elapsedRealtime()
        try {
            // Until the journal records the save, replaying it after a crash would read the file as the original.
            journal.flush()
        } catch (e: IOException) {
            runeLog("save failed: $name: $e")
            failed(attempt, "Could not save: ${e.message}")
            return
        }
        if (!attempt.enter(Stage.COPYING)) return
        val copying = SystemClock.elapsedRealtime()
        val progress = Progress(attempt, 0.5f)
        val stamp =
            try {
                file.write(save.file, attempt.signal, progress, attempt.recorded)
            } catch (e: Exception) {
                // Besides an IOException, the OperationCanceledException of a write stopped by Cancel, which has already said what
                // became of the file.
                runeLog("save failed: $name: $e")
                host.main.post { if (saving === attempt) writeFailed(attempt, save, e) }
                return
            }
        val now = SystemClock.elapsedRealtime()
        // Each step's milliseconds: writing the private copy and the archive, recording the save, and copying it to the file, of
        // which forcing the file to storage is the last part.
        runeLog(
            "save $name bytes=${save.version.length} ms=${now - attempt.started} ${save.timings} record=${copying - recording} " +
                "copy=${now - copying} copyForce=${progress.forced}",
        )
        host.main.post { if (saving === attempt) saved(save, stamp) }
    }

    /** Ends [attempt], whose write of [save] to the file failed with [e], saying what became of the file. */
    private fun writeFailed(attempt: SaveAttempt, save: Save, e: Exception) {
        when {
            // The file holds the whole of the save, and only its new stamp, which the write was asking for, is not known.
            attempt.reached(Stage.COPIED) -> saved(save, stamp = null)

            e is WriteUnconfirmedException -> leftUnconfirmed(save, e.message.orEmpty())

            // As when the stamp was found changed before writing.
            e is FileChangedException -> {
                saving = null
                saveState = SaveState.Conflict
            }

            // Saving in the file's folder makes it again ([beginRecreate]).
            e is FileDeletedException -> {
                saving = null
                saveState = SaveState.Deleted
            }

            e is CannotSaveException -> {
                saving = null
                saveState = SaveState.Failed(e.message.orEmpty())
            }

            e is FileUnchangedException || file.writesWhole -> {
                saving = null
                val cause = if (e is FileUnchangedException) e.cause else e
                val message = if (cause is SecurityException) noAccessToSave(file.name) else "Could not write ${file.name}, which is unchanged: ${e.message}"
                saveState = SaveState.Failed(message)
            }

            else -> leftIncomplete("Could not write ${file.name}, which may be incomplete: ${e.message}")
        }
    }

    /**
     * Begins making the file again, once saving found it deleted from OneDrive ([SaveState.Deleted]), and returns whether it began,
     * as it does unless the document is saving, making the file already, reloading, or closed. Until [commitRecreate] or
     * [endRecreate], [saveState] is [SaveState.Recreating], the document takes edits but no save, and cannot be closed, and Cancel
     * calls [cancel] and says the save was cancelled.
     */
    internal fun beginRecreate(cancel: () -> Unit): Boolean {
        if (saving != null || recreating != null || released || isReloading) return false
        val making = Remaking(SystemClock.elapsedRealtime(), cancel)
        recreating = making
        clearNotice()
        saveState = SaveState.Recreating(making.since)
        return true
    }

    /**
     * Returns whether the file [beginRecreate] began to make is still wanted, as it is unless Cancel stopped it, and if it is, keeps
     * Cancel from stopping it, as once it is made and the document moves to it.
     */
    internal fun commitRecreate(): Boolean {
        val making = recreating ?: return false
        making.committed = true
        saveState = SaveState.Recreating(making.since, cancellable = false)
        return true
    }

    /**
     * Ends the making of the file without the document moving to it, and says [message], if any: in [saveState], as a failed save
     * does, or with [wholeLine], in the line under the name in place of the line count, until the text is next edited.
     */
    internal fun endRecreate(message: String?, wholeLine: Boolean = false) {
        recreating = null
        if (saveState !is SaveState.Recreating) return
        saveState = if (message != null && !wholeLine) SaveState.Failed(message) else SaveState.Idle
        if (message != null && wholeLine) announce(message, wholeLine = true)
    }

    /**
     * The name of the file the document was moved from, while the save that makes its new file is under way ([save]), so that the
     * line under the name says the new file was saved and the old one left as it was.
     */
    private var savedAs: String? = null

    /** Records that the file holds the version [save] saved, with its [stamp] if that is known. */
    private fun saved(save: Save, stamp: FileStamp?) {
        saving = null
        savedAs?.let { announce(savedAsMessage(it)) }
        savedAs = null
        document.markSaved(save, OriginalIdentity(key, stamp?.size ?: save.version.length, stamp?.lastModified, stamp?.tag))
        this.stamp = stamp
        fileChanged = false
        suspect = document.suspect
        saveState = SaveState.Idle
        onEdited(hasSelection)
        // So that the journal knows the file holds this version, should the app be killed.
        flushJournal()
    }

    /**
     * Says, with [message], that the file may hold only part of what saving wrote to it. The document counts as unsaved in every
     * version until a save finishes, so that undoing to the version last saved cannot make it look saved and let closing it
     * discard the only complete copy. The next save overwrites the file without asking, since its stamp now reflects Rune's own
     * partial write.
     */
    private fun leftIncomplete(message: String) {
        saving = null
        document.markUnsaved()
        stamp = null
        fileChanged = false
        saveState = SaveState.Failed(message)
        onEdited(hasSelection)
        // So that the journal knows the file holds no version, should the app be killed.
        document.journal?.flushInBackground { e -> runeLog("journal flush failed: $name: $e") }
    }

    /**
     * Says, with [message], that whether the file holds [save] is unknown, though the file, written whole, is whole either way, as
     * after an answer that was lost and could not be checked, or a Cancel once the save had sent everything. Every version counts
     * as unsaved until a save is known to have finished, as for a file left incomplete, but the stamp recorded stays, so that the
     * next save still writes only over the file as it was, or over this save. Returning to the foreground asks the file whether it
     * holds this save ([checkForChanges]), which then counts as done.
     */
    private fun leftUnconfirmed(save: Save, message: String) {
        saving = null
        document.markUnsaved()
        unconfirmed = save
        saveState = SaveState.Failed(message)
        onEdited(hasSelection)
        // So that the journal knows the file may hold no version it records, should the app be killed.
        document.journal?.flushInBackground { e -> runeLog("journal flush failed: $name: $e") }
    }

    /** Records that the file holds [save], whose outcome was unknown, as its [stamp] shows. */
    private fun confirmed(save: Save, stamp: FileStamp) {
        runeLog("$name holds its last save after all")
        unconfirmed = null
        saved(save, stamp)
    }

    /**
     * Gives the document a new thread for its work on the file, since the old one may be waiting on a provider that never answers.
     * The old one is shut down without an interrupt, which would close any FileChannel it is using, such as the original's or the
     * journal's. Whatever it was doing for a cancelled save stops before its next call to the provider and its next write.
     */
    private fun replaceFileThread() {
        fileThread.shutdown()
        fileThread = host.fileThread(name)
    }

    /** [source], closed once no read of it is in flight, since closing a file whose provider has stopped answering a read waits for it. */
    private fun closesWhenIdle(source: ByteSource): ByteSource =
        ClosesWhenIdle(source) { reads -> runeLog("source of $name left open, to close when its reads in flight return: reads=$reads") }

    /**
     * Builds the line index of the document's newest original on a thread of its own. It keeps none of the pages it reads, so as
     * not to evict those on screen, and reads through whatever holds the original's bytes, so that a save can overtake it.
     *
     * Only one thread builds it at a time. One that ends without finishing, once reading has started again since it began, as a
     * resumed download makes it, starts another, which goes on from where it stopped.
     */
    internal fun startIndex() {
        if (indexing || released) return
        val original = document.buffers.original ?: return
        if (original.index?.isComplete == true) return
        indexCancelled = false
        indexing = true
        val reading = readings
        val size = original.size
        // Once a thread that did not finish has ended: it starts again if reading has started again meanwhile.
        val unfinished: (IOException?) -> Unit = { failure ->
            val _ = host.main.post {
                indexing = false
                when {
                    released -> Unit
                    reading != readings -> if (!changedOnDisk) startIndex()
                    failure != null -> onChangedOnDisk("line index read failed: $failure")
                }
            }
        }
        thread(name = "index-$name", priority = Thread.MIN_PRIORITY, isDaemon = true) {
            val started = SystemClock.elapsedRealtime()
            var reported = 0L
            // When the scan had read each quarter of the file, which shows whether anything slowed it at the start or throughout.
            val quarters = LongArray(4)
            var quartersRead = 0
            val built =
                try {
                    original.buildIndex(progress = { done ->
                        val now = SystemClock.elapsedRealtime()
                        while (quartersRead < 4 && done * 4 >= size * (quartersRead + 1)) quarters[quartersRead++] = now - started
                        if (now - reported > 250) {
                            reported = now
                            host.main.post {
                                indexed = (done.toDouble() / maxOf(1L, size)).toFloat()
                                if (!released) listener?.onLinesCounted()
                            }
                        }
                    }, cancelled = { indexCancelled })
                } catch (e: IOException) {
                    unfinished(e)
                    return@thread
                } catch (e: Exception) {
                    // An exception left uncaught on this thread would end the app.
                    runeLog("line index of $name failed: $e")
                    unfinished(null)
                    return@thread
                }
            if (!built) {
                unfinished(null)
                return@thread
            }
            val ms = SystemClock.elapsedRealtime() - started
            runeLog("line index $name lines=${original.index!!.newlineCount + 1} bytes=$size ms=$ms quarters=${quarters.joinToString(",")}")
            host.main.post {
                indexing = false
                if (released) return@post
                try {
                    // Fills in line counts, which reads the partial pages at the ends of pieces of the file, if they are not cached.
                    document.onLineIndexReady()
                } catch (e: IOException) {
                    // The file has changed since the index read it, and reading it has stopped.
                    onChangedOnDisk("line counts could not read the file: $e")
                    return@post
                }
                indexed = 1f
                onEdited(hasSelection)
                listener?.onLineIndexReady()
            }
        }
    }

    /**
     * Closes the file, and deletes the journal and the private copies saving made. Returns what completes once they are deleted,
     * which the file's next open waits for before it looks for a journal. Never called while a save is in progress ([isSaving]),
     * whose edits the journal and the private copies hold until it completes.
     */
    internal fun release(): CompletableFuture<Unit> {
        check(saving == null) { "$name was closed while it saved" }
        stop()
        host.main.removeCallbacks(flushAfterPause)
        val closed = CompletableFuture<Unit>()
        // After the work on the file already asked for. Cancelling a save replaces the thread, so a save stuck on its provider never holds this up.
        fileThread.execute {
            try {
                document.close()
            } catch (e: Exception) {
                // Listing the journal's directory can throw an unchecked exception, which left uncaught on this thread would end the app.
                runeLog("could not delete the journal of $name: $e")
            } finally {
                closed.complete(Unit)
            }
        }
        fileThread.shutdown()
        return closed
    }

    /**
     * Whether a reload can put the document's unsaved edits back on a new version of its file ([Merge]): its original is a file of
     * Rune's own, which it still reads, and one of its originals holds the file as it was when opened or last saved
     * ([Document.fileOriginal]), as a known stamp says it does. A file made in place of one deleted holds none of them until a
     * save to it is done.
     */
    val canMerge: Boolean get() = !readsFile && !changedOnDisk && stamp != null && document.fileOriginal != null

    /**
     * Makes [replacements], the unsaved edits of the document this one replaces in a reload, as one undo step, with the [overlaps]
     * they leave open and the lines [fromTheirs] the new version brought in, and forces them to the journal. Called off the main
     * thread, before the document is listed.
     */
    internal fun putBack(replacements: List<Replacement>, overlaps: List<MergedOverlap> = emptyList(), fromTheirs: List<Span> = emptyList()) {
        if (replacements.isEmpty() && fromTheirs.isEmpty()) return
        val cursor = position.jump ?: 0
        document.replaceAll(replacements, cursor, overlaps, fromTheirs)
        document.journal?.flush()
        // Read on the main thread once the document is listed; nothing shows it before.
        refreshOverlaps()
    }

    /**
     * Asks the file, on the document's file thread, whether it has changed since it was opened or last saved, for Reload, and calls
     * [onChecked] on the main thread with the answer, or null if the file's stamp cannot be had. A document that has stopped reading
     * its file, or whose stamp is not known, as after a write to the file stopped part way, counts as changed without asking. A
     * change found while the text still reads the file stops reading it ([onChangedOnDisk]), so that nothing saves text read
     * partly from the changed file.
     */
    internal fun checkForReload(onChecked: (Boolean?) -> Unit) {
        if (changedOnDisk || stamp == null) {
            onChecked(true)
            return
        }
        fileThread.execute {
            val now =
                try {
                    file.stamp()
                } catch (e: Exception) {
                    // A provider can throw anything across Binder, and an exception left uncaught on this thread would end the app.
                    runeLog("could not ask for the stamp of $name to reload it: $e")
                    null
                }
            host.main.post {
                if (released) return@post
                // A save may have finished meanwhile, which records the stamp it left.
                val recorded = stamp
                val changed = if (now == null) null else recorded == null || recorded.differsFrom(now)
                // The text reads pieces of the file, which no longer holds them.
                if (changed == true && recorded != null &&
                    readsChangingFile
                ) {
                    onChangedOnDisk("stamp $recorded is now $now, found by a reload", stampChanged = true)
                }
                onChecked(changed)
            }
        }
    }

    /**
     * Shows the bar that asks about a change to the file, as a save that finds one does, for Reload to find too, with how many of
     * the edits [overlap] the file's changes, if the reload found that, or whether putting the edits back [refused].
     */
    internal fun askAboutChange(overlap: Int? = null, refused: Boolean = false) {
        if (saving != null) return
        saveState = SaveState.Conflict
        conflictOverlaps = overlap
        mergeRefused = refused
    }

    /**
     * Stops the document taking edits, saves, and journal records while a reload opens its file again, from [since]. A copy of the
     * file being made is cancelled, since adopting it would be recorded; [endReload] starts it again if the reload goes no further.
     */
    internal fun beginReload(since: Long) {
        reloadingSince = since
        canCancelReload = true
        clearNotice()
        cancelCopy()
        host.main.removeCallbacks(flushAfterPause)
    }

    /** The reload has begun to close the document, and can no longer be cancelled. */
    internal fun reloadCommitted() {
        canCancelReload = false
    }

    /** Lets the document take edits and saves again, after a reload that failed or was cancelled before it closed the document. */
    internal fun endReload() {
        reloadingSince = null
        canCancelReload = false
        deferredDownload?.let {
            deferredDownload = null
            it()
        }
        startCopy()
    }

    /**
     * Closes the document for a reload, leaving its journal as it is, flushed, for the reload to discard once it has set the edits
     * aside, or for a move to move ([releaseForMove]). Returns what completes once its files are closed. The work runs on
     * [DocumentHost.opens] rather than on the file thread, which a check of the file's stamp may hold up for good; no save is in
     * progress for it to wait for.
     */
    internal fun releaseForReload(): CompletableFuture<Unit> {
        check(saving == null) { "$name was reloaded while it saved" }
        stop()
        host.main.removeCallbacks(flushAfterPause)
        fileThread.shutdown()
        val closed = CompletableFuture<Unit>()
        host.opens.execute {
            try {
                // The reload flushed it before setting the edits aside, and nothing has been recorded since.
                document.journal?.flush()
            } catch (e: Exception) {
                runeLog("could not flush the journal of $name for its reload: $e")
            }
            try {
                document.abandon()
            } catch (e: Exception) {
                runeLog("could not close the journal of $name for its reload: $e")
            } finally {
                closed.complete(Unit)
            }
        }
        return closed
    }

    /**
     * Whether [Documents.move] can move the document to another key. Not while it saves or reloads, since either may already have
     * closed or replaced it, though it can while the file it is to move to is made ([beginRecreate]); nor while it holds only part of a file in OneDrive, or still reads a download, since a download is
     * written into the journal's directory; nor once it has stopped reading its file; nor for text recovered from a kept journal,
     * whose key is a file of Rune's own.
     */
    val canMove: Boolean
        get() = !released && saving == null && !isReloading && !isPartial && !changedOnDisk && !(readsFile && download != null) && !host.isPrivate(key)

    /**
     * Whether the text can be saved as a new file, which [Documents.move] then moves the document to: as for [canMove], though text
     * recovered from a kept journal can be, and not while it has overlaps to settle, which are never saved, nor while it is being
     * made again in place of a file deleted from OneDrive. Nor while the text still reads the file it was opened from, as a file
     * too large to copy does, or its download ([readsFile]), since the moved journal would then read the new file, which holds none
     * of it, should the app be killed before the save.
     */
    val canSaveAs: Boolean
        get() = !released && saving == null && recreating == null && !isReloading && !isPartial && !changedOnDisk && !readsFile &&
            !document.hasOpenOverlaps

    /**
     * Stops the document taking edits, saves, and journal records while [Documents.move] moves it, as a reload does once it can no
     * longer be cancelled. [endReload] lets it take them again if the move goes no further.
     */
    internal fun beginMove() {
        beginReload(SystemClock.elapsedRealtime())
        reloadCommitted()
    }

    /**
     * Closes the document for [Documents.move], leaving its journal as it is, flushed, as [releaseForReload] does. Returns what
     * completes once its files are closed, and the file it was opened from, if it still reads that file, which is left open for
     * the document that replaces this one, so that the move asks no provider anything.
     */
    internal fun releaseForMove(): Pair<CompletableFuture<Unit>, ByteSource?> {
        val file = if (readsFile) held?.keep() else null
        return releaseForReload() to file
    }

    /**
     * Takes on what [moved], the document this one replaces under another key, knew of its file that its journal does not record:
     * the stamp, which a rename can change, and whether the file has changed since, unless the journal was [restamped] as it moved,
     * for a file other than the one [moved] knew. [at] is where its editor was.
     */
    internal fun takeOver(moved: OpenDocument, at: EditorPosition, restamped: Boolean = false) {
        if (!restamped) {
            stamp = moved.stamp
            if (moved.fileChanged) fileChanged = true
        }
        position = at
    }

    /**
     * Closes a document that was opened but never listed, as when its open was cancelled, leaving its journal for the file's next
     * open. Called off the main thread, since closing a provider's file can wait on the provider.
     */
    internal fun abandon() {
        stop()
        fileThread.shutdown()
        try {
            document.abandon()
        } catch (e: Exception) {
            // Anything left uncaught on the thread that closes it would end the app.
            runeLog("could not close the journal of $name: $e")
        }
    }

    private fun stop() {
        released = true
        cancelCopy()
        // Reads waiting for bytes that will now never arrive then fail, so nothing waits for them.
        download?.cancel()
        indexCancelled = true
        lineSearch++
        listener = null
        highlighter?.close()
        search?.stop()
        // Pages asked for are not read. The reader is not interrupted, which would close the file's channel on this thread, and so
        // wait for any read of it stuck in its provider.
        pages.close()
        reader.shutdown()
    }

    /**
     * Reports a part of [attempt], as [from] to [from] + 0.5 of the whole, at most every quarter second. As the [WriteProgress] of
     * writing to the file, it moves the save on to [Stage.COPIED] once the file is whole.
     */
    private inner class Progress(private val attempt: SaveAttempt, private val from: Float) : WriteProgress {
        private var reported = 0L

        /** How long forcing the file took, for the log: "none" if it was not forced, as a file in OneDrive is not. */
        var forced = "none"
            private set

        fun report(done: Long, total: Long) {
            val now = SystemClock.elapsedRealtime()
            if (now - reported <= 250) return
            reported = now
            val fraction = from + 0.5f * (done.toDouble() / maxOf(1L, total)).toFloat()
            host.main.post { if (saving === attempt) saveState = SaveState.Saving(fraction, attempt.started) }
        }

        override fun wrote(done: Long, total: Long) = report(done, total)

        override fun written() {
            attempt.enter(Stage.COPIED)
        }

        override fun forced(millis: Long?) {
            forced = millis?.toString() ?: "unforcible"
        }

        override fun committing(): Boolean = attempt.enter(Stage.COMMITTING)
    }

    companion object {
        private val MARKDOWN = setOf("md", "mdx", "markdown")

        fun isMarkdown(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in MARKDOWN

        /** What a save cancelled once it had sent what completes the file says, since the file may then have taken it. */
        const val CANCELLED_AT_END = "Cancelled at the end; may have saved. Edits kept."

        /** What the line under the name says once the document has been saved as a new file, leaving [original] as it was. */
        fun savedAsMessage(original: String): String = "Saved as a new file; $original unchanged"

        /**
         * What a save refused for want of access to the file says, as when the grant from another app's "Open in another app" has
         * lapsed. Such a save fails before it changes the file.
         */
        internal fun noAccessToSave(name: String): String =
            "No access to $name, so it is unchanged. Your edits are kept: send it to Rune again from its app, or choose it with Open, then save."

        /** [bytes] in megabytes or gigabytes, to one decimal place: "1.5 GB". */
        private fun formatSize(bytes: Long): String = if (bytes >= 1L shl 30) {
            String.format(Locale.ROOT, "%.1f GB", bytes / (1L shl 30).toDouble())
        } else {
            String.format(Locale.ROOT, "%.1f MB", bytes / (1L shl 20).toDouble())
        }
    }
}

/**
 * The file a document was opened from, which closing the document closes, unless [keep] has handed it to the document that replaces
 * it under another key ([OpenDocument.releaseForMove]).
 */
private class HeldSource(private val base: ByteSource) : ByteSource by base {
    @Volatile
    private var kept = false

    /** Leaves [base] open when this is closed, and returns it. */
    fun keep(): ByteSource {
        kept = true
        return base
    }

    override fun close() {
        if (!kept) base.close()
    }
}

/**
 * A journal set aside in [directory] because it could not be replayed, as when a copy of the file it records is missing, for a
 * document whose file was not opened, since the journal needed none. Home lists the journal for its edits to be recovered, and
 * the file opens without it when next asked for.
 */
internal class JournalSetAsideException(val directory: File, message: String) : IOException(message)

/** How far a save has got, in order. */
private enum class Stage {
    /** Asking for the file's stamp, to compare it with the one recorded. */
    CHECKING,

    /** Writing the private copy that becomes the original. */
    WRITING,

    /** Recording the save in the journal, before the file is touched. */
    RECORDING,

    /** Writing to the file with [DocumentFile.write], until the file holds the whole of the save. */
    COPYING,

    /**
     * Sending what completes a file written whole, which it may take at any moment, until the write returns (see
     * [WriteProgress.committing]).
     */
    COMMITTING,

    /** Asking for the file's stamp once it holds the whole of the save. */
    COPIED,
}

/**
 * A save in progress, from checking the file's stamp to learning the stamp it left the file with. Its [Stage] advances on the
 * document's file thread and is read by Cancel on the main thread, under the attempt's lock, so that Cancel knows whether the file
 * has been asked to open for writing, and the file thread never asks once Cancel has run.
 */
private class SaveAttempt(
    /** When the save was asked for, in [SystemClock.elapsedRealtime] milliseconds. */
    val started: Long,
) {
    /**
     * The file's stamp as recorded when the save began to check it, which [DocumentFile.write] is given. Set on the main thread
     * before the write is queued.
     */
    var recorded: FileStamp? = null

    /**
     * Cancelled by Cancel. It asks the provider to give up, which it may ignore, and stops [DocumentFile.write] before its next
     * call to the provider and its next write.
     */
    val signal = CancellationSignal()

    /** The core save while its private copy is written, from beginning it until it is finished or discarded. Main thread only. */
    var begun: Save? = null

    /** The core save once its private copy is the document's original. Main thread only. */
    var finished: Save? = null

    // Guarded by this.
    private var stage = Stage.CHECKING

    val isCancelled: Boolean get() = signal.isCanceled

    /** Moves on to [next], and returns true, unless the save has been cancelled. */
    fun enter(next: Stage): Boolean = synchronized(this) {
        val goOn = !signal.isCanceled
        if (goOn) stage = next
        goOn
    }

    /** Whether the save has got as far as [stage]. */
    fun reached(stage: Stage): Boolean = synchronized(this) { this.stage >= stage }

    /**
     * Stops the save, and returns how far it had got. The signal is cancelled before the stage is read, so that a stage not yet
     * entered never is, and one entered meanwhile is the one returned.
     */
    fun cancel(): Stage {
        signal.cancel()
        return synchronized(this) { stage }
    }
}

/**
 * The making again of a file deleted from OneDrive ([OpenDocument.beginRecreate]), from [since], in [SystemClock.elapsedRealtime]
 * milliseconds, which [cancel] stops until it is [committed].
 */
private class Remaking(val since: Long, val cancel: () -> Unit) {
    var committed = false
}

/**
 * A copy of the file being made into [target], from starting it until it is adopted or discarded. [stamp] is the file's stamp
 * when it was opened, which the file must still have once the copy is written. Cancelling it, as a save or closing the document
 * does, stops it before its next read of the file and its next call to the provider.
 */
private class CopyAttempt(val target: Path, val stamp: FileStamp?) {
    /** Asks the provider to give up the stamp check, which it may ignore. */
    val signal = CancellationSignal()

    @Volatile
    var isCancelled = false
        private set

    fun cancel() {
        isCancelled = true
        signal.cancel()
    }
}
