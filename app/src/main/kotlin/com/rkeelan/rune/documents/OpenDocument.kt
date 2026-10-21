package com.rkeelan.rune.documents

import android.os.Handler
import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.FileChannelByteSource
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.OriginalIdentity
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.Save
import com.rkeelan.rune.core.SourceChangedException
import com.rkeelan.rune.core.highlight.Dialect
import com.rkeelan.rune.core.highlight.Highlighter
import com.rkeelan.rune.editor.EditorPosition
import com.rkeelan.rune.editor.Highlights
import com.rkeelan.rune.editor.PagedSource
import com.rkeelan.rune.runeLog
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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

    /** The file has changed on disk since it was opened; saving waits for Overwrite or Cancel. */
    data object Conflict : SaveState

    /** Saving, [fraction] of the way through. */
    data class Saving(val fraction: Float) : SaveState

    data class Failed(val message: String) : SaveState
}

/** What the editor view showing a document needs to hear about it. Called on the main thread. */
interface DocumentListener {
    /** Pages it asked for have been read, or saving has given the document a new source to read them from. */
    fun onPagesArrived()

    /** The line index is complete, and line numbers are known. */
    fun onLineIndexReady()

    /** The file has changed on disk, and reading it has stopped. */
    fun onChangedOnDisk()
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
    /** Runs each open on a thread of its own, so that an open whose provider never answers holds up nothing else. */
    val opens: Executor,
    /** Makes the thread a document, named by its file's name, works on its file with: checking its stamp, saving, and closing. */
    val fileThread: (String) -> ExecutorService,
) {
    /** The directory for the journal of the file [key] names, named by a hash of the key, so that opening the file again finds it. */
    fun journalDirectory(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return File(privateDir, hash.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })
    }

    /**
     * Deletes the directories in [privateDir] that hold no journal to recover, such as those of documents an earlier process
     * opened but never edited. Journals that could not be replayed and were kept are left alone. [Documents] runs it when the app
     * starts, and each open waits for it before looking in [privateDir].
     */
    fun removeUnusedDirectories() {
        privateDir.listFiles()?.filterNot { Journal.exists(it.toPath()) }?.forEach { it.deleteRecursively() }
    }
}

/**
 * An open document: its file, the text as edited, and what the screens show about it. It lives in the app's [Documents], not in
 * the screen that shows it, so it stays open, with its edits and undo history, when the editor is left for Home.
 *
 * The document reads its original through a [PagedSource], which reads pages on a background thread, under a [PageCache]. Its
 * edits, undos, and saves are recorded in a [Journal], kept in a directory of its own in [DocumentHost.privateDir] and written to
 * storage after each pause in typing and when the app goes to the background, so that opening the file after the app was killed
 * brings them back. Saving writes the text to a private copy, which becomes the original, and then copies it to the file. The
 * document, its undo history, and its journal last until it is closed.
 */
@Stable
class OpenDocument internal constructor(val file: DocumentFile, private val host: DocumentHost, raw: ByteSource, stamp: FileStamp?, start: Long) {
    val key: String get() = file.key
    val name: String get() = file.name

    /** Markdown and MDX are set in a proportional font, which suits prose; everything else in a monospaced one. */
    val monospace: Boolean = !isMarkdown(file.name)

    // Declared before [document], since opening it can set them.

    /** The file's stamp when it was opened or last saved. */
    private var stamp: FileStamp? = stamp

    private val reader: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "pages-$name").apply { isDaemon = true } }

    /**
     * Checks the file's stamp, saves, and finally closes the document, in order. A provider that stops answering holds up only
     * this document's own work on its file.
     */
    private val fileThread: ExecutorService = host.fileThread(name)
    private val journalDir = host.journalDirectory(key)

    var pages: PagedSource = pagedSource(raw)
        private set

    /** Whether the document reads the file it was opened from, as it does until a save makes a private copy its original. */
    private var readsFile = true

    /** Why the unsaved edits kept for the file could not be restored, if they could not; the file opens without them. */
    var recoveryFailure: String? = null
        private set

    val document: Document = openDocument(raw)

    /** The flavour of Markdown the file is highlighted as, or null for a file that is not highlighted. */
    private val dialect: Dialect? = Dialect.forFileName(file.name)

    /**
     * Highlights the document on a thread of its own until [release]. Its reads keep none of the pages they read, since lexing
     * on through the document while idle would otherwise evict those around the screen.
     */
    private val highlighter: Highlighter? = dialect?.let { Highlighter(it, document.tree) { run -> PagedSource.whileScanning(run) } }

    /** The highlighting known for the current version, around where the editor last asked for it. */
    private var highlights: Highlights? = null

    /** The revision last reported to the highlighter. */
    private var reportedRevision = document.revision

    /** Where the editor was, so that it returns there; it opens at [start]. */
    var position: EditorPosition = EditorPosition.at(start.coerceIn(0, document.length))

    /** The editor view showing this document, if one is. */
    var listener: DocumentListener? = null

    var dirty by mutableStateOf(document.isModified)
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

    /** How much of the file the line index has read, from 0 to 1. */
    var indexed by mutableFloatStateOf(0f)
        private set
    var lineCount: Long? by mutableStateOf(null)
        private set

    @Volatile
    private var indexCancelled = false

    @Volatile
    private var saveCancelled = false

    /** Whether the document has been closed, after which nothing it started finishes. */
    private var released = false

    /** The version the journal was last asked to keep, so that only a change to the text waits for a pause to flush it. */
    private var editedRevision = document.revision
    private val flushAfterPause = Runnable { flushJournal() }

    /** When the file was asked to open, for timing the editor's first frame of text. */
    var openedAt = SystemClock.elapsedRealtimeNanos()
        internal set

    /** Replays the journal an earlier process left for the file, or starts one if there is none to replay. */
    private fun openDocument(raw: ByteSource): Document {
        val directory = journalDir.toPath()
        if (Journal.exists(directory)) recover(raw, directory)?.let { return it }
        val identity = OriginalIdentity(key, raw.size, stamp?.lastModified ?: -1)
        val journal = Journal.create(directory, identity, maxPages = CACHE_PAGES, openSaved = ::openSaved)
        return Document(Buffers(OriginalBuffer(PageCache(pages, maxPages = CACHE_PAGES))), journal = journal)
    }

    /**
     * Rebuilds the document, with its edits and undo history, from the journal in [directory]. A journal that cannot be replayed,
     * as when the file has changed since it was made, is moved aside and kept, never deleted; [recoveryFailure] says so, and this
     * returns null for the file to open without it.
     */
    private fun recover(raw: ByteSource, directory: Path): Document? {
        val started = SystemClock.elapsedRealtime()
        val opened = ArrayList<ByteSource>()
        val document =
            try {
                Journal.recover(directory, maxPages = CACHE_PAGES, openSaved = { openSaved(it).also(opened::add) }) { identity ->
                    // The journal's edits are positions in the file as it was when the journal was made.
                    val recorded = identity.toStamp()
                    val now = FileStamp(raw.size, stamp?.lastModified)
                    if (recorded.differsFrom(now)) throw SourceChangedException("$name has changed since its journal was made: $recorded is now $now")
                    pages
                }
            } catch (e: Exception) {
                opened.forEach { runCatching { it.close() } }
                val kept = File(journalDir.parentFile, "${journalDir.name}-kept-${System.currentTimeMillis()}")
                Files.move(directory, kept.toPath(), StandardCopyOption.ATOMIC_MOVE)
                runeLog("journal of $name could not be replayed, and is kept in $kept: $e")
                val why = if (e is SourceChangedException) "it has changed since" else e.message ?: e::class.java.simpleName
                recoveryFailure = "Could not restore the unsaved edits to $name: $why"
                return null
            }
        stamp = document.journal!!.identity.toStamp()
        // After a save, the original is the journal's own copy, and the file is not read.
        val current = document.buffers.original?.cache?.source
        if (current is PagedSource && current !== pages) {
            pages.close()
            pages = current
            readsFile = false
        }
        runeLog("journal of $name replayed length=${document.length} modified=${document.isModified} ms=${SystemClock.elapsedRealtime() - started}")
        return document
    }

    /** Opens a file that saving wrote, which becomes the original, to read through a [PagedSource] as the file itself is read. */
    private fun openSaved(path: Path): ByteSource = pagedSource(FileChannelByteSource.open(path))

    /** Reads, on the calling thread, the pages the editor needs to show [position]'s first screen. Called before it is shown. */
    internal fun loadFirstScreen() {
        val tree = document.tree
        val at = position.jump ?: 0L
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
        canUndo = document.canUndo
        canRedo = document.canRedo
        lineCount = document.tree.lineCount
        this.hasSelection = hasSelection
        if (document.revision != editedRevision) {
            editedRevision = document.revision
            host.main.removeCallbacks(flushAfterPause)
            host.main.postDelayed(flushAfterPause, Document.PAUSE_MILLIS)
        }
    }

    /** Whether the document is highlighted, as Markdown and MDX are. */
    val highlighted: Boolean get() = dialect != null

    /**
     * Reports the change to the document since the last report to the highlighter, and moves [highlights] with it: the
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

    /** The file has changed on disk, or a read of it failed: reading stops, and the editor keeps drawing what it has. */
    fun onChangedOnDisk(why: String) {
        if (changedOnDisk) return
        runeLog("file changed on disk: $name: $why")
        pages.stop()
        indexCancelled = true
        changedOnDisk = true
        listener?.onChangedOnDisk()
    }

    /**
     * Checks the file's stamp, as on returning to the foreground, and treats a change as [onChangedOnDisk] does. Once the
     * document has been saved, it no longer reads the file, and a change matters only to the next save, which checks for itself.
     */
    internal fun checkForChanges() {
        if (!readsFile || saveState is SaveState.Saving || changedOnDisk) return
        val before = stamp ?: return
        fileThread.execute {
            val now = file.stamp() ?: return@execute
            if (before.differsFrom(now)) host.main.post { if (stamp == before) onChangedOnDisk("stamp $before is now $now") }
        }
    }

    /**
     * Saves the text as it is now to the file. Unless [overwrite], a file changed on disk since it was opened or last saved is
     * left alone, and [saveState] becomes [SaveState.Conflict] for the editor to ask what to do. Editing carries on while it saves.
     */
    fun save(overwrite: Boolean = false) {
        if (saveState is SaveState.Saving || released) return
        saveState = SaveState.Saving(0f)
        val before = stamp
        val started = SystemClock.elapsedRealtime()
        fileThread.execute {
            val now = file.stamp()
            if (!overwrite && before != null && now != null && before.differsFrom(now)) {
                host.main.post { if (!released) saveState = SaveState.Conflict }
                return@execute
            }
            host.main.post { if (!released) write(document.beginSave(), started) }
        }
    }

    /** Leaves the conflict that [save] found without saving. */
    fun cancelSave() {
        if (saveState is SaveState.Conflict || saveState is SaveState.Failed) saveState = SaveState.Idle
    }

    /** Writes the private copy [save] makes, if there is room for it, on [fileThread], and then finishes the save. */
    private fun write(save: Save, started: Long) {
        fileThread.execute {
            val written =
                try {
                    if (!save.hasSpace()) {
                        abandon(save, "Not enough space to save $name: it needs ${formatSize(save.bytesNeeded)} free")
                        return@execute
                    }
                    val progress = Progress(0f)
                    // Reads the whole document, so it keeps none of the pages it reads, which would evict those around the screen.
                    PagedSource.whileScanning { save.write(progress = progress::report, cancelled = { saveCancelled }) }
                } catch (e: IOException) {
                    runeLog("save failed: $name: $e")
                    abandon(save, "Could not save: ${e.message}")
                    return@execute
                }
            if (!written) {
                abandon(save, "Saving was cancelled")
                return@execute
            }
            host.main.post { if (!released) finish(save, started) }
        }
    }

    /** Abandons [save], which did not finish writing, removing what it wrote, and says why. */
    private fun abandon(save: Save, message: String) {
        host.main.post {
            if (released) return@post
            document.cancelSave(save)
            saveState = SaveState.Failed(message)
        }
    }

    /**
     * Makes the private copy [save] wrote the original, which the document reads from now on, and then, once the journal records
     * the save, copies it to the file.
     */
    private fun finish(save: Save, started: Long) {
        document.finishSave(save)
        (document.buffers.original?.cache?.source as? PagedSource)?.let { pages = it }
        readsFile = false
        onEdited(hasSelection)
        listener?.onPagesArrived()
        val journal = document.journal ?: return
        fileThread.execute {
            try {
                // Until the journal records the save, replaying it after a crash would read the file as the original.
                journal.flush()
                copy(save.file)
            } catch (e: IOException) {
                runeLog("save failed: $name: $e")
                host.main.post { if (!released) saveState = SaveState.Failed("Could not write ${file.name}: ${e.message}") }
                return@execute
            }
            val stamp = file.stamp()
            runeLog("save $name bytes=${save.version.length} ms=${SystemClock.elapsedRealtime() - started}")
            host.main.post {
                if (released) return@post
                document.markSaved(save, OriginalIdentity(key, stamp?.size ?: save.version.length, stamp?.lastModified ?: -1))
                this.stamp = stamp
                saveState = SaveState.Idle
                onEdited(hasSelection)
                // So that the journal knows the file holds this version, should the app be killed.
                flushJournal()
            }
        }
    }

    /** Copies [from] over the file, opened with truncation, reporting progress as the second half of the save. */
    private fun copy(from: Path) {
        val total = Files.size(from)
        val progress = Progress(0.5f)
        file.openForWriting().use { out ->
            Files.newInputStream(from).use { input ->
                val buffer = ByteArray(1 shl 20)
                var done = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    done += n
                    progress.report(done, total)
                }
            }
        }
    }

    private fun pagedSource(source: ByteSource): PagedSource {
        lateinit var paged: PagedSource
        // Coalesces arrivals, so that many pages read together lay the editor out once.
        val arrivalPosted = AtomicBoolean(false)
        paged =
            PagedSource(
                source,
                reader,
                onArrived = {
                    if (arrivalPosted.compareAndSet(false, true)) {
                        host.main.post {
                            arrivalPosted.set(false)
                            if (paged === pages) listener?.onPagesArrived()
                        }
                    }
                },
                onFailed = { e -> host.main.post { if (paged === pages) onChangedOnDisk("read failed: $e") } },
            )
        return paged
    }

    /**
     * Builds the line index of the document's newest original on a thread of its own. It keeps none of the pages it reads, so as
     * not to evict those on screen, and reads through whatever holds the original's bytes, so that a save can overtake it.
     */
    internal fun startIndex() {
        val original = document.buffers.original ?: return
        if (original.index?.isComplete == true) return
        indexCancelled = false
        val size = original.size
        thread(name = "index-$name", priority = Thread.MIN_PRIORITY, isDaemon = true) {
            val started = SystemClock.elapsedRealtime()
            var reported = 0L
            val built =
                try {
                    PagedSource.whileScanning {
                        original.buildIndex(progress = { done ->
                            val now = SystemClock.elapsedRealtime()
                            if (now - reported > 250) {
                                reported = now
                                host.main.post { indexed = (done.toDouble() / maxOf(1L, size)).toFloat() }
                            }
                        }, cancelled = { indexCancelled })
                    }
                } catch (e: IOException) {
                    host.main.post { if (!released) onChangedOnDisk("line index read failed: $e") }
                    false
                }
            if (!built) return@thread
            val ms = SystemClock.elapsedRealtime() - started
            runeLog("line index $name lines=${original.index!!.newlineCount + 1} bytes=$size ms=$ms")
            host.main.post {
                if (released) return@post
                document.onLineIndexReady()
                indexed = 1f
                onEdited(hasSelection)
                listener?.onLineIndexReady()
            }
        }
    }

    /**
     * Closes the file, abandons a save in progress, and deletes the journal and the private copies saving made. Returns what
     * completes once they are deleted, which the file's next open waits for before it looks for a journal.
     */
    internal fun release(): CompletableFuture<Unit> {
        stop()
        saveCancelled = true
        host.main.removeCallbacks(flushAfterPause)
        val closed = CompletableFuture<Unit>()
        // On the thread that saves, so that a save in progress has stopped first.
        fileThread.execute {
            try {
                document.close()
            } catch (e: IOException) {
                runeLog("could not delete the journal of $name: $e")
            } finally {
                closed.complete(Unit)
            }
        }
        fileThread.shutdown()
        return closed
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
        } catch (e: IOException) {
            runeLog("could not close the journal of $name: $e")
        }
    }

    private fun stop() {
        released = true
        indexCancelled = true
        listener = null
        highlighter?.close()
        reader.shutdownNow()
    }

    /** Reports a part of the save, as [from] to [from] + 0.5 of the whole, at most every quarter second. */
    private inner class Progress(private val from: Float) {
        private var reported = 0L

        fun report(done: Long, total: Long) {
            val now = SystemClock.elapsedRealtime()
            if (now - reported <= 250) return
            reported = now
            val fraction = from + 0.5f * (done.toDouble() / maxOf(1L, total)).toFloat()
            host.main.post { if (saveState is SaveState.Saving) saveState = SaveState.Saving(fraction) }
        }
    }

    companion object {
        /** Pages held by the document's [PageCache], above the [PagedSource]'s 64. */
        const val CACHE_PAGES = 16

        private val MARKDOWN = setOf("md", "mdx", "markdown")

        fun isMarkdown(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in MARKDOWN

        /** [bytes] in megabytes or gigabytes, to one decimal place: "1.5 GB". */
        private fun formatSize(bytes: Long): String = if (bytes >= 1L shl 30) {
            String.format(Locale.ROOT, "%.1f GB", bytes / (1L shl 30).toDouble())
        } else {
            String.format(Locale.ROOT, "%.1f MB", bytes / (1L shl 20).toDouble())
        }
    }
}

/** The stamp this identity records, in which a last-modified time recorded as -1 is not known. */
private fun OriginalIdentity.toStamp() = FileStamp(size, lastModified.takeIf { it >= 0 })
