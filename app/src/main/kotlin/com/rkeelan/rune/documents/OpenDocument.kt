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
import com.rkeelan.rune.core.LineIndex
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.editor.EditorPosition
import com.rkeelan.rune.editor.PagedSource
import com.rkeelan.rune.runeLog
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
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
    /** Pages it asked for have been read. */
    fun onPagesArrived()

    /** The line index is complete, and line numbers are known. */
    fun onLineIndexReady()

    /** Saving has given the document a new original with the same text, so everything read from the old one is stale. */
    fun onReplaced()

    /** The file has changed on disk, and reading it has stopped. */
    fun onChangedOnDisk()
}

/** The threads and storage that open documents share. */
class DocumentHost(
    /** Posts to the main thread. */
    val main: Handler,
    /** Opens files and saves them, one at a time. */
    val io: ExecutorService,
    /** Where each document keeps the private copies saving makes, in a directory of its own. */
    val privateDir: File,
)

/**
 * An open document: its file, the text as edited, and what the screens show about it. It lives in the app's [Documents], not in
 * the screen that shows it, so it stays open, with its edits and undo history, when the editor is left for Home.
 *
 * The document reads its original through a [PagedSource], which reads pages on a background thread, under a [PageCache]. Saving
 * writes the text to a private copy, which becomes the original, and then copies it to the file.
 */
@Stable
class OpenDocument internal constructor(val file: DocumentFile, private val host: DocumentHost, raw: ByteSource, stamp: FileStamp?, start: Long) {
    val key: String get() = file.key
    val name: String get() = file.name

    /** Markdown and MDX are set in a proportional font, which suits prose; everything else in a monospaced one. */
    val monospace: Boolean = !isMarkdown(file.name)

    /** The file's stamp when it was opened or last saved. */
    private var stamp: FileStamp? = stamp

    private var raw: ByteSource = raw
    private val reader: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "pages-$name").apply { isDaemon = true } }
    private val dir = File(host.privateDir, "${System.currentTimeMillis()}-${key.hashCode().toUInt().toString(16)}")
    private var privateOriginal: File? = null

    var pages: PagedSource = pagedSource(raw)
        private set
    private var original = OriginalBuffer(PageCache(pages, maxPages = CACHE_PAGES))
    var document: Document = Document(Buffers(original))
        private set

    /** The version the file holds, or null when that is not known, as after a failed save. */
    private var cleanTree: PieceTree? = document.tree

    /** Where the editor was, so that it returns there; it opens at [start]. */
    var position: EditorPosition = EditorPosition.at(start)

    /** The editor view showing this document, if one is. */
    var listener: DocumentListener? = null

    var dirty by mutableStateOf(false)
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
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

    /** While saving writes its private copy, the text must not change, so the editor takes no edits. */
    var writing = false
        private set

    @Volatile
    private var indexCancelled = false

    /** When the file was asked to open, for timing the editor's first frame of text. */
    var openedAt = SystemClock.elapsedRealtimeNanos()
        internal set

    /** Reads, on the calling thread, the pages the editor needs to show [position]'s first screen. Called before it is shown. */
    internal fun loadFirstScreen() {
        val at = position.jump ?: 0L
        for (offset in longArrayOf(at - PageCache.DEFAULT_PAGE_SIZE / 8, at, at + PageCache.DEFAULT_PAGE_SIZE / 4)) pages.load(offset)
    }

    /** Updates what the screens show after the editor changed the text or the selection. Called on the main thread. */
    fun onEdited(hasSelection: Boolean) {
        val tree = document.tree
        dirty = tree !== cleanTree
        canUndo = document.canUndo && !writing
        canRedo = document.canRedo && !writing
        this.hasSelection = hasSelection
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

    /** Checks the file's stamp, as on returning to the foreground, and treats a change as [onChangedOnDisk] does. */
    internal fun checkForChanges() {
        if (saveState is SaveState.Saving || changedOnDisk) return
        val before = stamp ?: return
        host.io.execute {
            val now = file.stamp() ?: return@execute
            if (before.differsFrom(now)) host.main.post { if (stamp == before) onChangedOnDisk("stamp $before is now $now") }
        }
    }

    /**
     * Saves the text to the file. Unless [overwrite], a file changed on disk since it was opened is left alone, and [saveState]
     * becomes [SaveState.Conflict] for the editor to ask what to do.
     */
    fun save(overwrite: Boolean = false) {
        if (saveState is SaveState.Saving) return
        saveState = SaveState.Saving(0f)
        writing = true
        onEdited(hasSelection)
        val snapshot = document.tree
        val before = stamp
        val started = SystemClock.elapsedRealtime()
        host.io.execute {
            val now = file.stamp()
            if (!overwrite && before != null && now != null && before.differsFrom(now)) {
                host.main.post {
                    writing = false
                    saveState = SaveState.Conflict
                    onEdited(hasSelection)
                }
                return@execute
            }
            dir.mkdirs()
            val copy = File(dir, "original-${System.nanoTime()}")
            try {
                Progress(copy.outputStream(), snapshot.length, 0f) { saveState = SaveState.Saving(it) }.buffered(1 shl 20).use { snapshot.writeTo(it) }
            } catch (e: IOException) {
                copy.delete()
                failSave("Could not save: ${e.message}", e)
                return@execute
            }
            host.main.post { adopt(copy, snapshot.length, started) }
        }
    }

    /** Leaves the conflict that [save] found without saving. */
    fun cancelSave() {
        if (saveState is SaveState.Conflict || saveState is SaveState.Failed) saveState = SaveState.Idle
    }

    /** Makes [copy], which holds the text as it was saved, the original, and copies it to the file. */
    private fun adopt(copy: File, length: Long, started: Long) {
        val oldRaw = raw
        val oldCopy = privateOriginal
        indexCancelled = true
        raw = FileChannelByteSource.open(copy.toPath())
        privateOriginal = copy
        pages = pagedSource(raw)
        original = OriginalBuffer(PageCache(pages, maxPages = CACHE_PAGES))
        document = Document(Buffers(original))
        cleanTree = document.tree
        lineCount = null
        indexed = 0f
        writing = false
        changedOnDisk = false
        listener?.onReplaced()
        onEdited(hasSelection)
        oldRaw.close()
        oldCopy?.delete()
        startIndex()
        host.io.execute {
            try {
                Progress(file.openForWriting(), length, 0.5f) { saveState = SaveState.Saving(it) }.use { out ->
                    copy.inputStream().use { it.copyTo(out, 1 shl 20) }
                }
            } catch (e: IOException) {
                host.main.post { cleanTree = null }
                failSave("Could not write ${file.name}: ${e.message}", e)
                return@execute
            }
            val stamp = file.stamp()
            runeLog("save $name bytes=$length ms=${SystemClock.elapsedRealtime() - started}")
            host.main.post {
                this.stamp = stamp
                saveState = SaveState.Idle
                onEdited(hasSelection)
            }
        }
    }

    private fun failSave(message: String, e: IOException) {
        runeLog("save failed: $name: $e")
        host.main.post {
            writing = false
            saveState = SaveState.Failed(message)
            onEdited(hasSelection)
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

    /** Builds the line index on a thread of its own, reading the original directly so as not to evict the pages on screen. */
    internal fun startIndex() {
        indexCancelled = false
        val source = raw
        val index = original
        val size = source.size
        thread(name = "index-$name", priority = Thread.MIN_PRIORITY, isDaemon = true) {
            val started = SystemClock.elapsedRealtime()
            var reported = 0L
            val built =
                try {
                    LineIndex.build(source, progress = { done ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - reported > 250) {
                            reported = now
                            host.main.post { if (original === index) indexed = (done.toDouble() / maxOf(1L, size)).toFloat() }
                        }
                    }, cancelled = { indexCancelled })
                } catch (e: IOException) {
                    host.main.post { if (original === index) onChangedOnDisk("line index read failed: $e") }
                    null
                } ?: return@thread
            val ms = SystemClock.elapsedRealtime() - started
            runeLog("line index $name lines=${built.newlineCount + 1} bytes=$size ms=$ms")
            host.main.post {
                if (original !== index) return@post
                index.index = built
                val wasClean = document.tree === cleanTree
                document.onLineIndexReady()
                if (wasClean) cleanTree = document.tree
                indexed = 1f
                lineCount = document.tree.lineCount
                listener?.onLineIndexReady()
            }
        }
    }

    /** Closes the file and deletes the private copies saving made. */
    internal fun release() {
        indexCancelled = true
        listener = null
        reader.shutdownNow()
        raw.close()
        dir.deleteRecursively()
    }

    /** An output stream that reports how far through [total] bytes it is, at most every quarter second, as [from] to [from] + 0.5. */
    private inner class Progress(out: OutputStream, private val total: Long, private val from: Float, private val report: (Float) -> Unit) :
        FilterOutputStream(out) {
        private var written = 0L
        private var reported = 0L

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            written += len
            val now = SystemClock.elapsedRealtime()
            if (now - reported > 250) {
                reported = now
                val fraction = from + 0.5f * (written.toDouble() / maxOf(1L, total)).toFloat()
                host.main.post { if (saveState is SaveState.Saving) report(fraction) }
            }
        }
    }

    companion object {
        /** Pages held by the document's [PageCache], above the [PagedSource]'s 64. */
        const val CACHE_PAGES = 16

        private val MARKDOWN = setOf("md", "mdx", "markdown")

        fun isMarkdown(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in MARKDOWN
    }
}
