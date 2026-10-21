package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.readFully
import com.rkeelan.rune.runeLog
import java.io.IOException
import java.util.concurrent.CompletableFuture

/** Where to open a file: at its start, at a byte offset, or at the start of a zero-based line. */
sealed interface OpenAt {
    data object Start : OpenAt

    data class Offset(val offset: Long) : OpenAt

    data class Line(val line: Long) : OpenAt
}

/**
 * The documents open, most recently opened first, and the files opened before ([recents]). Opening reads the file's first screen
 * before the document is listed, so that the editor shows text in its first frame, and restores the unsaved edits an earlier
 * process kept for the file in its journal. Called on the main thread.
 *
 * Each open runs on a thread of its own, because a provider can take any time to answer, or never answer at all. Nothing waits
 * for an open, and none is timed out, since a provider still downloading a large file from the cloud is slow but not stuck;
 * instead Home offers to cancel it. A cancelled open is forgotten, and whatever it opens afterwards is closed unseen.
 *
 * A file has at most one document, open or closing, at a time, because a document's journal is in a directory named for its file.
 * Work on that directory runs in the order it was asked for: removing what earlier processes left, then each open's look for a
 * journal and each close's deletion of one. Opening a file just closed therefore never finds the journal its close is deleting,
 * and two opens of a file, one of them cancelled, never replay its journal at once.
 */
@Stable
class Documents(private val host: DocumentHost, val recents: Recents) {
    val open = mutableStateListOf<OpenDocument>()

    /** When the oldest open still waited for was asked for, in [SystemClock.elapsedRealtime] milliseconds, or null if none is. */
    var openingSince: Long? by mutableStateOf(null)
        private set

    /**
     * Why the last file could not be opened, or its unsaved edits not restored, or that opening was cancelled, until another is
     * opened.
     */
    var error: String? by mutableStateOf(null)
        private set

    /** Documents taken off the list by [close], whose files stay open until [finishClose]. */
    private val closing = ArrayList<OpenDocument>()

    /** The opens still waited for, by the key of the file each opens. */
    private val opening = HashMap<String, Opening>()

    /** By file key, the last work asked for on the file's journal directory, which the next waits for. Work done is dropped. */
    private val journalWork = HashMap<String, CompletableFuture<*>>()

    /** Removing the directories earlier processes left without a journal to recover, which every open waits for. */
    private val cleaned: CompletableFuture<*> =
        CompletableFuture.runAsync({
            try {
                host.removeUnusedDirectories()
            } catch (e: IOException) {
                runeLog("could not remove unused directories: $e")
            }
        }, host.opens)

    fun find(key: String): OpenDocument? = open.firstOrNull { it.key == key }

    /**
     * Opens [file] at [at], and calls [onOpened] once its first screen has been read. A file already open is not opened again; it
     * moves to [at] if that is not its start. A file whose document is closing gets that document back, as [undoClose] does, so
     * that [finishClose] leaves it open. A file already being opened is not opened again, unless that open was cancelled.
     */
    fun open(file: DocumentFile, at: OpenAt = OpenAt.Start, onOpened: (OpenDocument) -> Unit) {
        closing.firstOrNull { it.key == file.key }?.let { document ->
            closing.remove(document)
            open.add(0, document)
            recents.opened(document.file)
        }
        find(file.key)?.let { document ->
            if (at is OpenAt.Offset) document.position = document.position.jumpingTo(at.offset)
            onOpened(document)
            return
        }
        if (file.key in opening) return
        val attempt = Opening(file, at, onOpened, after = journalWork[file.key] ?: cleaned)
        followJournalWork(file.key, attempt.journalDone)
        opening[file.key] = attempt
        openingChanged()
        error = null
        host.opens.execute { load(attempt) }
    }

    /** Stops waiting for the files being opened, and says so. A file whose provider answers afterwards is closed unseen. */
    fun cancelOpening() {
        val since = openingSince ?: return
        for (attempt in opening.values) {
            runeLog("cancelled opening ${attempt.file.key} after ${attempt.waitedMillis()} ms")
            attempt.cancel()
        }
        opening.clear()
        openingChanged()
        error = "Opening cancelled after ${formatWait(SystemClock.elapsedRealtime() - since)}"
    }

    /**
     * Opens [attempt]'s file, reads its first screen, and lists it, unless the open is cancelled first. Runs on a thread of its
     * own, which may wait on the file's provider for as long as the provider takes.
     */
    private fun load(attempt: Opening) {
        val file = attempt.file
        var raw: ByteSource? = null
        val document =
            try {
                val source = file.open(attempt.signal)
                raw = source
                val stamp = file.stamp(attempt.signal)
                // Here rather than on the main thread, before Home and the recent files show the name.
                file.describe(attempt.signal)
                val start = resolve(source, attempt.at, attempt::isCancelled)
                attempt.after.join()
                if (!attempt.beginJournal()) {
                    runeLog("${file.key} opened ${attempt.waitedMillis()} ms after its open was cancelled, and was closed")
                    return
                }
                try {
                    OpenDocument(file, host, source, stamp, start).also { raw = null }
                } finally {
                    attempt.journalDone.complete(Unit)
                }
            } catch (e: OperationCanceledException) {
                if (attempt.isCancelled) runeLog("opening ${file.key} stopped when it was cancelled") else failed(attempt, e)
                return
            } catch (e: IOException) {
                failed(attempt, e)
                return
            } catch (e: SecurityException) {
                // A grant that has lapsed, as one from another app's "Open with" does when the app restarts.
                failed(attempt, e)
                return
            } catch (e: IllegalArgumentException) {
                // A provider that no longer knows the document.
                failed(attempt, e)
                return
            } finally {
                raw?.let { runCatching { it.close() } }
                // Unless this open looked for a journal, the next work on the directory need not wait for it.
                attempt.skipJournal()
            }
        try {
            document.openedAt = attempt.requested
            document.loadFirstScreen()
        } catch (e: IOException) {
            document.abandon()
            failed(attempt, e)
            return
        }
        if (attempt.isCancelled) {
            runeLog("${file.key} opened ${attempt.waitedMillis()} ms after its open was cancelled, and was closed")
            document.abandon()
            return
        }
        runeLog("opened ${file.name} in ${file.location} size=${document.document.length} ms=${attempt.waitedMillis()}")
        host.main.post {
            if (opening[file.key] !== attempt) {
                // Cancelled since.
                host.opens.execute { document.abandon() }
                return@post
            }
            opening.remove(file.key)
            openingChanged()
            open.add(0, document)
            recents.opened(file)
            document.startIndex()
            document.recoveryFailure?.let { error = it }
            attempt.onOpened(document)
        }
    }

    private fun failed(attempt: Opening, e: Exception) {
        val file = attempt.file
        runeLog("could not open ${file.key} after ${attempt.waitedMillis()} ms: $e")
        val message = "Could not open ${file.name}: ${e.message ?: e::class.java.simpleName}"
        host.main.post {
            // A cancelled open has said so already.
            if (opening[file.key] !== attempt) return@post
            opening.remove(file.key)
            openingChanged()
            error = message
        }
    }

    private fun openingChanged() {
        openingSince = opening.values.minOfOrNull { it.requested }?.let { it / 1_000_000 }
    }

    /** Makes [work] the last on [key]'s journal directory, and drops it once done, unless later work has followed it. */
    private fun followJournalWork(key: String, work: CompletableFuture<*>) {
        journalWork[key] = work
        work.whenComplete { _, _ -> host.main.post { journalWork.remove(key, work) } }
    }

    /** Takes [document] off the list, keeping it whole so that [undoClose] can bring it back until [finishClose]. */
    fun close(document: OpenDocument): Int {
        val index = open.indexOf(document)
        if (index >= 0) {
            open.removeAt(index)
            closing.add(document)
        }
        return index
    }

    /** Puts [document], closed with [close], back where it was. */
    fun undoClose(document: OpenDocument, index: Int) {
        closing.remove(document)
        if (document !in open) open.add(index.coerceIn(0, open.size), document)
    }

    /**
     * Closes [document]'s file and deletes its journal and private copies, unless it has been brought back. Its own open finished
     * with the journal directory before it was listed, so the deletion waits only for the document's own save, if one is running.
     */
    fun finishClose(document: OpenDocument) {
        closing.remove(document)
        if (document in open) return
        runeLog("closed ${document.name}")
        followJournalWork(document.key, document.release())
    }

    /** Checks each open document's file for changes made elsewhere, as on returning to the foreground. */
    fun checkForChanges() = open.forEach { it.checkForChanges() }

    /** Writes each open document's journal to storage, as on going to the background, where the app may be killed. */
    fun flushJournals() = open.forEach { it.flushJournal() }

    fun dismissError() {
        error = null
    }

    /**
     * A file being opened. Once [cancel] is called, its thread goes on waiting for the provider, since a call to another process
     * cannot be abandoned, but whatever it opens afterwards it closes again.
     */
    private class Opening(val file: DocumentFile, val at: OpenAt, val onOpened: (OpenDocument) -> Unit, val after: CompletableFuture<*>) {
        /** When the open was asked for, in [SystemClock.elapsedRealtimeNanos]. */
        val requested = SystemClock.elapsedRealtimeNanos()

        /** Asks the provider to give up, which it may ignore. */
        val signal = CancellationSignal()

        /** Completes once this open has finished with the file's journal directory, or once it is known never to touch it. */
        val journalDone = CompletableFuture<Unit>()

        // Guarded by this.
        private var cancelled = false
        private var inJournal = false

        val isCancelled: Boolean get() = synchronized(this) { cancelled }

        /** Called before looking for the file's journal: whether to go on, which a cancelled open must not. */
        fun beginJournal(): Boolean = synchronized(this) {
            if (!cancelled) inJournal = true
            inJournal
        }

        fun cancel() {
            val skip =
                synchronized(this) {
                    cancelled = true
                    !inJournal
                }
            signal.cancel()
            if (skip) skipJournal()
        }

        /** Lets the next work on the journal directory go ahead once the work before this open is done, since this one never starts. */
        fun skipJournal() {
            after.whenComplete { _, _ -> journalDone.complete(Unit) }
        }

        fun waitedMillis(): Long = (SystemClock.elapsedRealtimeNanos() - requested) / 1_000_000
    }

    private companion object {
        /**
         * The byte offset [at] names in [source]. A line is found by counting newlines from the start, off the main thread, until
         * the line is found or [cancelled].
         */
        fun resolve(source: ByteSource, at: OpenAt, cancelled: () -> Boolean): Long = when (at) {
            OpenAt.Start -> 0L

            is OpenAt.Offset -> at.offset.coerceIn(0, source.size)

            is OpenAt.Line -> {
                var remaining = at.line
                var position = 0L
                val chunk = ByteArray(1 shl 20)
                var found = if (remaining <= 0) 0L else -1L
                while (found < 0 && position < source.size) {
                    if (cancelled()) throw OperationCanceledException()
                    val n = minOf(chunk.size.toLong(), source.size - position).toInt()
                    readFully(source, position, chunk, 0, n)
                    for (i in 0 until n) {
                        if (chunk[i] == '\n'.code.toByte() && --remaining == 0L) {
                            found = position + i + 1
                            break
                        }
                    }
                    position += n
                }
                if (found < 0) source.size else found
            }
        }
    }
}

/** How long something has waited, to the second: "14 s", or "3 min 12 s". */
fun formatWait(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1_000
    return if (seconds < 60) "$seconds s" else "${seconds / 60} min ${seconds % 60} s"
}
